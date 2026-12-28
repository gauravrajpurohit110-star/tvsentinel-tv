package com.tvsentinel.voice

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Ephemeral RAM-only voice message player.
 * Uses MediaDataSource so audio bytes NEVER touch TV disk, ducks background video audio,
 * zeros the byte buffer immediately after playback, and releases MediaPlayer + overlay view.
 */
class VoicePlayerManager(
    private val context: Context,
    private val onStatusChanged: (JSONObject) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var player: MediaPlayer? = null
    private var bannerView: View? = null
    private var currentBytes: ByteArray? = null
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    var lastStatus: JSONObject = JSONObject().put("state", "idle")
        private set

    fun playFromRam(id: String, sender: String, audioBytes: ByteArray): JSONObject {
        val started = JSONObject().apply {
            put("id", id)
            put("sender", sender)
            put("state", "playing")
            put("bytes", audioBytes.size)
            put("atMs", System.currentTimeMillis())
        }
        lastStatus = started
        onStatusChanged(started)

        mainHandler.post {
            stopAndCleanupInternal(null)
            currentBytes = audioBytes
            requestAudioDuck()
            showBanner(sender)

            try {
                val mp = MediaPlayer()
                player = mp
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(object : MediaDataSource() {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        val src = currentBytes ?: return -1
                        if (position >= src.size) return -1
                        val available = (src.size - position).toInt()
                        val toCopy = minOf(size, available)
                        System.arraycopy(src, position.toInt(), buffer, offset, toCopy)
                        return toCopy
                    }

                    override fun getSize(): Long = (currentBytes?.size ?: 0).toLong()
                    override fun close() {}
                })
                mp.setOnPreparedListener { it.start() }
                mp.setOnCompletionListener {
                    stopAndCleanupInternal(JSONObject().apply {
                        put("id", id)
                        put("sender", sender)
                        put("state", "played")
                        put("atMs", System.currentTimeMillis())
                    })
                }
                mp.setOnErrorListener { _, what, extra ->
                    stopAndCleanupInternal(JSONObject().apply {
                        put("id", id)
                        put("sender", sender)
                        put("state", "error")
                        put("error", "MediaPlayer error $what/$extra")
                        put("atMs", System.currentTimeMillis())
                    })
                    true
                }
                mp.prepareAsync()
            } catch (e: Exception) {
                stopAndCleanupInternal(JSONObject().apply {
                    put("id", id)
                    put("sender", sender)
                    put("state", "error")
                    put("error", e.message ?: "Voice playback failed")
                    put("atMs", System.currentTimeMillis())
                })
            }
        }
        return started
    }

    fun stop() {
        mainHandler.post {
            stopAndCleanupInternal(JSONObject().apply {
                put("state", "stopped")
                put("atMs", System.currentTimeMillis())
            })
        }
    }

    fun destroy() {
        mainHandler.post { stopAndCleanupInternal(null) }
    }

    private fun stopAndCleanupInternal(statusEvent: JSONObject?) {
        player?.let { mp ->
            try { mp.setOnPreparedListener(null) } catch (_: Exception) {}
            try { mp.setOnCompletionListener(null) } catch (_: Exception) {}
            try { mp.setOnErrorListener(null) } catch (_: Exception) {}
            try { if (mp.isPlaying) mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        player = null

        // Securely wipe audio bytes from RAM immediately after playback ends
        currentBytes?.fill(0)
        currentBytes = null

        abandonAudioDuck()
        hideBanner()

        if (statusEvent != null) {
            lastStatus = statusEvent
            onStatusChanged(statusEvent)
        }
    }

    private fun requestAudioDuck() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        } catch (_: Exception) {}
    }

    private fun abandonAudioDuck() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun showBanner(sender: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) return
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(28)
            }

            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(12), dp(22), dp(12))
                elevation = dp(16).toFloat()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(Color.parseColor("#F0131926"))
                    setStroke(dp(1), Color.parseColor("#6638BDF8"))
                }
            }
            pill.addView(TextView(context).apply {
                text = "🎤  Voice message from ${sender.ifBlank { "Phone" }}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                paint.isFakeBoldText = true
            })
            wm.addView(pill, lp)
            bannerView = pill
        } catch (_: Exception) {}
    }

    private fun hideBanner() {
        bannerView?.let { v ->
            try { wm.removeViewImmediate(v) } catch (_: Exception) {
                try { wm.removeView(v) } catch (_: Exception) {}
            }
        }
        bannerView = null
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}
