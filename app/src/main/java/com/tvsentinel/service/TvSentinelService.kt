package com.tvsentinel.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.tvsentinel.PrefsStore
import com.tvsentinel.R
import com.tvsentinel.TvSentinelApp
import com.tvsentinel.control.RemoteController
import com.tvsentinel.monitor.AppMonitor
import com.tvsentinel.monitor.SystemMonitor
import com.tvsentinel.popup.PopupOverlayManager
import com.tvsentinel.ui.SetupActivity
import org.json.JSONArray
import org.json.JSONObject
import tsnetbridge.InterfaceProvider
import tsnetbridge.Tsnetbridge
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.Executors

class TvSentinelService : Service() {
    lateinit var prefs: PrefsStore
        private set
    lateinit var popupManager: PopupOverlayManager
        private set
    private lateinit var systemMonitor: SystemMonitor
    private lateinit var appMonitor: AppMonitor
    private lateinit var remoteController: RemoteController

    private var apiServer: LocalApiServer? = null
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val statusExecutor = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = PrefsStore(this)
        systemMonitor = SystemMonitor(this)
        appMonitor = AppMonitor(this)
        remoteController = RemoteController(this)
        popupManager = PopupOverlayManager(this) { receipt ->
            apiServer?.broadcastJson("popup", receipt.toJson())
        }

        startForegroundSafely()
        startApiServer()
        if (prefs.tailscaleEnabled) {
            startEmbeddedTailscale()
        }
        startStatusBroadcastLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TAILSCALE -> {
                prefs.tailscaleEnabled = true
                startEmbeddedTailscale()
            }
            ACTION_STOP_TAILSCALE -> {
                prefs.tailscaleEnabled = false
                bgExecutor.execute {
                    try { Tsnetbridge.stop() } catch (_: Throwable) {}
                }
            }
            ACTION_RESET_TAILSCALE -> {
                prefs.authKey = ""
                prefs.resetPairing()
                bgExecutor.execute {
                    try { Tsnetbridge.resetState(tsStateDir().absolutePath) } catch (_: Throwable) {}
                    if (prefs.tailscaleEnabled) startEmbeddedTailscale()
                }
            }
            ACTION_RESTART_API -> {
                apiServer?.stop()
                startApiServer()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun getTailscaleStatus(): JSONObject {
        return try {
            JSONObject(Tsnetbridge.getStatusJSON())
        } catch (t: Throwable) {
            JSONObject().apply {
                put("running", false)
                put("backendState", "Unavailable")
                put("lastError", t.message ?: "tsnet library not loaded")
            }
        }
    }

    fun getFullStatus(): JSONObject = apiServer?.buildStatusPayload() ?: JSONObject()

    private fun startApiServer() {
        val port = if (prefs.allowLanAccess) PUBLIC_PORT else LOOPBACK_PORT
        apiServer = LocalApiServer(
            context = this,
            prefs = prefs,
            port = port,
            bindAllInterfaces = prefs.allowLanAccess,
            systemMonitor = systemMonitor,
            appMonitor = appMonitor,
            remoteController = remoteController,
            popupManager = popupManager,
            tsStatusProvider = { getTailscaleStatus() },
            onPairedChanged = { phoneName ->
                mainHandler.post {
                    onPairedCallback?.invoke(phoneName)
                }
            }
        ).also { it.start() }
    }

    private fun startEmbeddedTailscale() {
        val targetPort = if (prefs.allowLanAccess) PUBLIC_PORT else LOOPBACK_PORT
        val stateDir = tsStateDir().absolutePath
        val host = prefs.hostname
        val key = prefs.authKey
        bgExecutor.execute {
            try {
                // Bypass Android 11+ SELinux netlink_route_socket denial by supplying
                // network interfaces from Java's NetworkInterface API (same pattern as tailscale-android).
                Tsnetbridge.setInterfaceProvider(object : InterfaceProvider {
                    override fun getInterfacesJSON(): String = buildAndroidInterfacesJson()
                })
                Tsnetbridge.start(
                    stateDir,
                    host,
                    key,
                    "127.0.0.1:$targetPort",
                    "127.0.0.1:6466", // Optional Android TV Remote v2 relay over Tailscale!
                    PUBLIC_PORT.toLong(),
                    6466L
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildAndroidInterfacesJson(): String {
        val arr = JSONArray()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "[]"
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                val addrs = JSONArray()
                for (ia in ni.interfaceAddresses) {
                    val hostAddr = ia.address?.hostAddress?.substringBefore('%') ?: continue
                    val prefix = ia.networkPrefixLength.toInt()
                    if (prefix > 0) addrs.put("$hostAddr/$prefix")
                }
                val hw = try {
                    ni.hardwareAddress?.joinToString(":") { "%02x".format(it) } ?: ""
                } catch (_: Exception) {
                    ""
                }
                arr.put(JSONObject().apply {
                    put("index", ni.index)
                    put("mtu", try { ni.mtu } catch (_: Exception) { 1500 })
                    put("name", ni.name ?: "")
                    put("hwAddr", hw)
                    put("up", try { ni.isUp } catch (_: Exception) { false })
                    put("loopback", try { ni.isLoopback } catch (_: Exception) { false })
                    put("multicast", try { ni.supportsMulticast() } catch (_: Exception) { false })
                    put("pointToPoint", try { ni.isPointToPoint } catch (_: Exception) { false })
                    put("addrs", addrs)
                })
            }
        } catch (_: Exception) {
        }
        return arr.toString()
    }

    private fun startStatusBroadcastLoop() {
        statusExecutor.scheduleWithFixedDelay({
            val srv = apiServer ?: return@scheduleWithFixedDelay
            if (!srv.hasWsClients()) return@scheduleWithFixedDelay
            try {
                srv.broadcastJson("status", srv.buildStatusPayload())
            } catch (_: Exception) {
            }
        }, 2500L, 2500L, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun tsStateDir(): File = File(filesDir, "tsnet-state")

    private fun startForegroundSafely() {
        val openIntent = Intent(this, SetupActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, TvSentinelApp.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_tv)
            .setContentTitle("TvSentinel Active")
            .setContentText("Built-in Tailscale & TV popup listener running")
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        statusExecutor.shutdownNow()
        apiServer?.stop()
        popupManager.destroy()
        Thread {
            try { Tsnetbridge.stop() } catch (_: Throwable) {}
        }.start()
        bgExecutor.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val LOOPBACK_PORT = 18765
        const val PUBLIC_PORT = 8765
        private const val NOTIF_ID = 1001

        const val ACTION_START_TAILSCALE = "com.tvsentinel.START_TS"
        const val ACTION_STOP_TAILSCALE = "com.tvsentinel.STOP_TS"
        const val ACTION_RESET_TAILSCALE = "com.tvsentinel.RESET_TS"
        const val ACTION_RESTART_API = "com.tvsentinel.RESTART_API"

        @Volatile
        var instance: TvSentinelService? = null

        @Volatile
        var onPairedCallback: ((String) -> Unit)? = null
    }
}
