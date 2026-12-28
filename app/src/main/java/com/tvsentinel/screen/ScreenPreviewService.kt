package com.tvsentinel.screen

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.tvsentinel.R
import com.tvsentinel.TvSentinelApp
import java.io.ByteArrayOutputStream

class ScreenPreviewService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var idleWatchdog: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        projection = mp

        thread = HandlerThread("ScreenPreviewThread").apply { start() }
        handler = Handler(thread!!.looper)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, handler)

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        // Downscale to ~960px wide to keep TV CPU cool and Tailscale bandwidth super light
        val scale = if (metrics.widthPixels > 960) 960f / metrics.widthPixels else 1f
        val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(320)
        val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(180)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        var lastCaptureMs = 0L
        var reusableBmp: Bitmap? = null
        val jpegOut = ByteArrayOutputStream(64 * 1024)

        reader.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                // Throttle to ~1 fps (lightweight on TV CPU and mobile data)
                if (now - lastCaptureMs < 850L) return@setOnImageAvailableListener
                lastCaptureMs = now

                val plane = img.planes[0]
                val buffer = plane.buffer
                buffer.rewind()
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * img.width
                val paddedWidth = img.width + rowPadding / pixelStride

                val bmp = reusableBmp?.takeIf {
                    !it.isRecycled && it.width == paddedWidth && it.height == img.height
                } ?: Bitmap.createBitmap(paddedWidth, img.height, Bitmap.Config.ARGB_8888).also {
                    reusableBmp?.recycle()
                    reusableBmp = it
                }
                bmp.copyPixelsFromBuffer(buffer)

                val toEncode = if (rowPadding > 0) {
                    Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
                } else {
                    bmp
                }
                jpegOut.reset()
                toEncode.compress(Bitmap.CompressFormat.JPEG, 70, jpegOut)
                if (toEncode !== bmp) toEncode.recycle()
                latestFrame = jpegOut.toByteArray()
                latestFrameAtMs = now
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "TvSentinelPreview",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        isRunning = true
        lastRequestedMs = System.currentTimeMillis()
        // Auto-exit MediaProjection if nobody views the preview for 60s (prevents zombie service/RAM waste)
        val wd = object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() - lastRequestedMs > 60_000L) {
                    stopSelf()
                } else {
                    handler?.postDelayed(this, 10_000L)
                }
            }
        }
        idleWatchdog = wd
        handler?.postDelayed(wd, 10_000L)
    }

    private fun stopCapture() {
        isRunning = false
        idleWatchdog?.let { handler?.removeCallbacks(it) }
        idleWatchdog = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        thread?.quitSafely()
        thread = null
        handler = null
        latestFrame = null
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, TvSentinelApp.CHANNEL_PREVIEW)
            .setSmallIcon(R.drawable.ic_stat_tv)
            .setContentTitle("TV Screen Preview Active")
            .setContentText("Sharing non-DRM preview over Tailscale")
            .setOngoing(true)
            .build()

    companion object {
        const val ACTION_STOP = "com.tvsentinel.STOP_PREVIEW"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val NOTIF_ID = 2002

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var latestFrame: ByteArray? = null
            private set

        @Volatile
        var latestFrameAtMs: Long = 0L
            private set

        @Volatile
        var lastRequestedMs: Long = 0L

        fun markViewerActive() {
            lastRequestedMs = System.currentTimeMillis()
        }
    }
}
