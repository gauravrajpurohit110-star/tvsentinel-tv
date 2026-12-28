package com.tvsentinel.cast

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.tvsentinel.service.TvSentinelService
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Zero-disk full-screen media viewer for gallery photos and long videos streamed
 * via HTTP Range chunks from TvSentinelPhone.
 * - Video uses Media3/ExoPlayer with a tight RAM-only ring buffer (~4-12 MB on a 934 MB TV).
 * - Image decodes directly into memory (scaled to TV resolution), zero files written to disk.
 * - Exits and releases all memory/player resources immediately on end, Back, or Stop Cast.
 */
class StreamPlayerActivity : AppCompatActivity() {
    private var exoPlayer: ExoPlayer? = null
    private var currentBitmap: Bitmap? = null
    private var imageExecutor = Executors.newSingleThreadExecutor()
    private var statusText: TextView? = null
    private var spinner: ProgressBar? = null
    private var currentUrl: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startFromIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cleanupResources()
        imageExecutor = Executors.newSingleThreadExecutor()
        startFromIntent(intent)
    }

    private fun startFromIntent(intent: android.content.Intent) {
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val mime = intent.getStringExtra(EXTRA_MIME).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        currentUrl = url

        if (url.isBlank()) {
            finishAndRemoveTask()
            return
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        spinner = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        statusText = TextView(this).apply {
            text = if (title.isNotBlank()) title else "Streaming from phone…"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(24, 16, 24, 24)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        if (mime.startsWith("image/")) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(iv)
            root.addView(spinner)
            root.addView(statusText)
            setContentView(root)
            updateCastState("loading", url, mime, title)
            loadImageInMemory(url, mime, title, iv)
        } else {
            val playerView = PlayerView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                useController = true
                controllerAutoShow = false
            }
            root.addView(playerView)
            root.addView(spinner)
            root.addView(statusText)
            setContentView(root)
            updateCastState("loading", url, mime, title)
            startRamVideoPlayer(url, mime, title, playerView)
        }
    }

    private fun startRamVideoPlayer(url: String, mime: String, title: String, view: PlayerView) {
        // Strict RAM ring buffer: as each chunk plays, ExoPlayer automatically drops it
        // and fetches the next HTTP Range chunk from the phone!
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs */ 4_000,
                /* maxBufferMs */ 12_000,
                /* bufferForPlaybackMs */ 1_500,
                /* bufferForPlaybackAfterRebufferMs */ 2_500
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
        exoPlayer = player
        view.player = player

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        spinner?.visibility = View.GONE
                        statusText?.visibility = View.GONE
                        updateCastState("playing", url, mime, title)
                    }
                    Player.STATE_BUFFERING -> {
                        spinner?.visibility = View.VISIBLE
                    }
                    Player.STATE_ENDED -> {
                        updateCastState("ended", "", "", "")
                        finishAndRemoveTask()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                spinner?.visibility = View.GONE
                statusText?.visibility = View.VISIBLE
                statusText?.text = "Stream error: ${error.message}"
                updateCastState("error", "", "", error.message ?: "Stream error")
            }
        })

        player.setMediaItem(MediaItem.fromUri(url))
        player.playWhenReady = true
        player.prepare()
    }

    private fun loadImageInMemory(url: String, mime: String, title: String, iv: ImageView) {
        imageExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6_000
                    readTimeout = 15_000
                    instanceFollowRedirects = true
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                // Measure bounds first to prevent OOM on 934 MB RAM TV
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 1280 || bounds.outHeight / sample > 720) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    ?: error("Unsupported image")

                runOnUiThread {
                    if (isDestroyed || isFinishing) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    currentBitmap?.recycle()
                    currentBitmap = bmp
                    iv.setImageBitmap(bmp)
                    spinner?.visibility = View.GONE
                    statusText?.visibility = View.GONE
                    updateCastState("playing", url, mime, title)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    spinner?.visibility = View.GONE
                    statusText?.text = "Image error: ${e.message}"
                    updateCastState("error", "", "", e.message ?: "Image error")
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            finishAndRemoveTask()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun cleanupResources() {
        exoPlayer?.let { p ->
            try { p.stop() } catch (_: Exception) {}
            try { p.release() } catch (_: Exception) {}
        }
        exoPlayer = null

        currentBitmap?.let { if (!it.isRecycled) it.recycle() }
        currentBitmap = null

        imageExecutor.shutdownNow()
    }

    override fun onDestroy() {
        cleanupResources()
        if (active === this) active = null
        updateCastState("idle", "", "", "")
        super.onDestroy()
    }

    private fun updateCastState(state: String, url: String, mime: String, title: String) {
        val obj = JSONObject().apply {
            put("state", state)
            put("url", url)
            put("mimeType", mime)
            put("title", title)
            put("atMs", System.currentTimeMillis())
        }
        castStatus = obj
        TvSentinelService.instance?.notifyCastChanged(obj)
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_MIME = "mime"
        const val EXTRA_TITLE = "title"

        @Volatile
        private var active: StreamPlayerActivity? = null

        @Volatile
        var castStatus: JSONObject = JSONObject().put("state", "idle")
            private set

        fun stopActive() {
            active?.runOnUiThread { active?.finishAndRemoveTask() }
        }
    }
}
