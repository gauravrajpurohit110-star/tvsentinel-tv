package com.tvsentinel.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
import com.tvsentinel.timer.BedtimeTimerManager
import com.tvsentinel.ui.SetupActivity
import com.tvsentinel.voice.VoicePlayerManager
import org.json.JSONArray
import org.json.JSONObject
import tsnetbridge.InterfaceProvider
import tsnetbridge.Tsnetbridge
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TvSentinelService : Service() {
    lateinit var prefs: PrefsStore
        private set
    lateinit var popupManager: PopupOverlayManager
        private set
    lateinit var voiceManager: VoicePlayerManager
        private set
    lateinit var timerManager: BedtimeTimerManager
        private set
    private lateinit var systemMonitor: SystemMonitor
    private lateinit var appMonitor: AppMonitor
    private lateinit var remoteController: RemoteController

    private var apiServer: LocalApiServer? = null
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val statusExecutor = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tsStarting = AtomicBoolean(false)

    private var retryDelayMs = 5_000L
    private var retryRunnable: Runnable? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wakeReceiver: BroadcastReceiver? = null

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
        voiceManager = VoicePlayerManager(this) { st ->
            apiServer?.broadcastJson("voice", st)
        }
        timerManager = BedtimeTimerManager(this, prefs, remoteController, popupManager) { st ->
            apiServer?.broadcastJson("timer", st)
        }
        timerManager.restoreIfPending()

        startForegroundSafely()
        startApiServer()
        registerNetworkWatchdog()
        registerWakeReceiver()
        if (prefs.tailscaleEnabled) {
            ensureTailscaleOnline(forceRestart = false)
        }
        startStatusBroadcastLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TAILSCALE -> {
                prefs.tailscaleEnabled = true
                retryDelayMs = 5_000L
                ensureTailscaleOnline(forceRestart = true)
            }
            ACTION_STOP_TAILSCALE -> {
                prefs.tailscaleEnabled = false
                cancelRetry()
                bgExecutor.execute {
                    try { Tsnetbridge.stop() } catch (_: Throwable) {}
                }
            }
            ACTION_RESET_TAILSCALE -> {
                prefs.authKey = ""
                prefs.resetPairing()
                cancelRetry()
                bgExecutor.execute {
                    try { Tsnetbridge.resetState(tsStateDir().absolutePath) } catch (_: Throwable) {}
                    if (prefs.tailscaleEnabled) {
                        ensureTailscaleOnline(forceRestart = true)
                    }
                }
            }
            ACTION_RESTART_API -> {
                apiServer?.stop()
                startApiServer()
            }
            else -> {
                // Re-triggered by BootReceiver, wake, or OS START_STICKY restart
                if (prefs.tailscaleEnabled) {
                    ensureTailscaleOnline(forceRestart = false)
                }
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

    fun notifyCastChanged(status: JSONObject) {
        apiServer?.broadcastJson("cast", status)
    }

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
            voiceManager = voiceManager,
            timerManager = timerManager,
            tsStatusProvider = { getTailscaleStatus() },
            onPairedChanged = { phoneName ->
                mainHandler.post {
                    onPairedCallback?.invoke(phoneName)
                }
            }
        ).also { it.start() }
    }

    private fun ensureTailscaleOnline(forceRestart: Boolean) {
        if (!prefs.tailscaleEnabled) return
        if (!forceRestart) {
            val st = getTailscaleStatus()
            val backend = st.optString("backendState", "")
            val isRunning = st.optBoolean("running", false)
            if (isRunning && (backend.equals("Running", true) || backend.equals("NeedsLogin", true) || backend.equals("Starting", true))) {
                retryDelayMs = 5_000L
                return
            }
        }

        if (!hasUsableNetwork()) {
            // Wi-Fi is still connecting after boot/wake; retry shortly and also wake on NetworkCallback.
            scheduleRetry()
            return
        }

        if (!tsStarting.compareAndSet(false, true)) return
        val targetPort = if (prefs.allowLanAccess) PUBLIC_PORT else LOOPBACK_PORT
        val stateDir = tsStateDir().absolutePath
        val host = prefs.hostname
        val key = prefs.authKey

        bgExecutor.execute {
            try {
                Tsnetbridge.setInterfaceProvider(object : InterfaceProvider {
                    override fun getInterfacesJSON(): String = buildAndroidInterfacesJson()
                })
                Tsnetbridge.start(
                    stateDir,
                    host,
                    key,
                    "127.0.0.1:$targetPort",
                    "127.0.0.1:6466",
                    PUBLIC_PORT.toLong(),
                    6466L
                )
                retryDelayMs = 5_000L
                cancelRetry()
            } catch (_: Throwable) {
                scheduleRetry()
            } finally {
                tsStarting.set(false)
            }
        }
    }

    private fun scheduleRetry() {
        mainHandler.post {
            if (!prefs.tailscaleEnabled) return@post
            cancelRetry()
            val delay = retryDelayMs
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
            val r = Runnable { ensureTailscaleOnline(forceRestart = false) }
            retryRunnable = r
            mainHandler.postDelayed(r, delay)
        }
    }

    private fun cancelRetry() {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
    }

    private fun registerNetworkWatchdog() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!prefs.tailscaleEnabled) return
                // Give DHCP/DNS a brief moment to settle after Wi-Fi connects on TV boot
                mainHandler.postDelayed({
                    retryDelayMs = 5_000L
                    ensureTailscaleOnline(forceRestart = false)
                }, 2500L)
            }

            override fun onLost(network: Network) {
                // Keep retrying once a network comes back
                if (prefs.tailscaleEnabled) scheduleRetry()
            }
        }
        try {
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun registerWakeReceiver() {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_ON && prefs.tailscaleEnabled) {
                    mainHandler.postDelayed({
                        retryDelayMs = 5_000L
                        ensureTailscaleOnline(forceRestart = false)
                    }, 3000L)
                }
            }
        }
        try {
            registerReceiver(rx, IntentFilter(Intent.ACTION_SCREEN_ON))
            wakeReceiver = rx
        } catch (_: Exception) {
        }
    }

    private fun hasUsableNetwork(): Boolean {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return true
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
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
        }, 2500L, 2500L, TimeUnit.MILLISECONDS)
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
        cancelRetry()
        networkCallback?.let { cb ->
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        wakeReceiver?.let { rx ->
            try { unregisterReceiver(rx) } catch (_: Exception) {}
        }
        wakeReceiver = null
        statusExecutor.shutdownNow()
        apiServer?.stop()
        timerManager.destroy()
        voiceManager.destroy()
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
