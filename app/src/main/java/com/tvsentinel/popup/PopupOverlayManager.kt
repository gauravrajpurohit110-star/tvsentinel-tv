package com.tvsentinel.popup

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PopupOverlayManager(
    private val context: Context,
    private val onStatusChanged: (PopupReceipt) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var overlayView: View? = null
    private var autoHideRunnable: Runnable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var currentReceipt: PopupReceipt = PopupReceipt()
        private set

    fun canDrawOverlays(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true

    fun show(payload: PopupPayload): PopupReceipt {
        // Update and return the new receipt synchronously so POST /api/popup reports the active popup.
        val receipt = PopupReceipt(
            id = payload.id,
            active = true,
            title = payload.title,
            message = payload.message,
            mode = payload.mode,
            sentAtMs = payload.sentAtMs
        )
        currentReceipt = receipt
        onStatusChanged(receipt)

        mainHandler.post {
            clearOverlayInternal(null)
            if (currentReceipt.id != payload.id) return@post

            if (payload.chime) playChime()
            if (payload.tts) speak(payload)

            if (canDrawOverlays()) {
                val ok = showSystemOverlay(payload)
                if (!ok && payload.mode == "sticky") {
                    launchActivityFallback(payload)
                }
            } else {
                launchActivityFallback(payload)
            }
        }
        return receipt
    }

    fun dismiss(reason: String = "remote") {
        mainHandler.post {
            PopupActivity.dismissActive(reason)
            clearOverlayInternal(reason)
        }
    }

    fun notifyActivityDismissed(id: String, reason: String) {
        mainHandler.post {
            if (currentReceipt.id == id && currentReceipt.active) {
                val updated = currentReceipt.copy(
                    active = false,
                    dismissedAtMs = System.currentTimeMillis(),
                    dismissedBy = reason
                )
                currentReceipt = updated
                onStatusChanged(updated)
            }
        }
    }

    fun destroy() {
        mainHandler.post {
            clearOverlayInternal("shutdown")
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
    }

    private fun showSystemOverlay(payload: PopupPayload): Boolean {
        return try {
            val isSticky = payload.mode != "banner"
            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val flags = if (isSticky) {
                // Omitting FLAG_NOT_FOCUSABLE lets the TV remote press OK / Back to dismiss!
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }

            val lp = WindowManager.LayoutParams(
                if (isSticky) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
                if (isSticky) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = if (isSticky) Gravity.CENTER else Gravity.TOP or Gravity.END
                if (!isSticky) {
                    x = dp(32)
                    y = dp(32)
                }
            }

            val root = buildOverlayView(payload, isSticky)
            root.alpha = 0f
            root.scaleX = 0.94f
            root.scaleY = 0.94f

            wm.addView(root, lp)
            overlayView = root

            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()

            if (isSticky) {
                root.findViewWithTag<Button>("ok_btn")?.let { btn ->
                    btn.isFocusable = true
                    btn.isFocusableInTouchMode = true
                    btn.post { btn.requestFocus() }
                }
            } else {
                val delayMs = payload.durationSec.coerceIn(3, 120) * 1000L
                val runnable = Runnable { clearOverlayInternal("timeout") }
                autoHideRunnable = runnable
                mainHandler.postDelayed(runnable, delayMs)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildOverlayView(payload: PopupPayload, isSticky: Boolean): View {
        val wrapper = FrameLayout(context).apply {
            if (isSticky) {
                setBackgroundColor(Color.parseColor("#B305080F"))
                isFocusable = true
                isFocusableInTouchMode = true
            }
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(22))
            elevation = dp(20).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#F0131926"))
                setStroke(dp(1), Color.parseColor("#4438BDF8"))
            }
        }

        // Accent top pill bar + live timestamp
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(10)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38BDF8"))
            }
        }
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(payload.sentAtMs))
        val badgeText = TextView(context).apply {
            text = if (isSticky) "MESSAGE  •  $timeFmt" else "NOTICE  •  $timeFmt"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.12f
        }
        topRow.addView(dot)
        topRow.addView(badgeText)
        card.addView(topRow)

        if (payload.title.isNotBlank()) {
            val titleView = TextView(context).apply {
                text = payload.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSticky) 26f else 18f)
                paint.isFakeBoldText = true
                setPadding(0, dp(12), 0, dp(6))
            }
            card.addView(titleView)
        }

        val msgView = TextView(context).apply {
            text = payload.message
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSticky) 22f else 16f)
            setLineSpacing(dp(4).toFloat(), 1.12f)
            setPadding(0, if (payload.title.isBlank()) dp(12) else dp(2), 0, if (isSticky) dp(20) else dp(2))
        }
        card.addView(msgView)

        if (isSticky) {
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            val hint = TextView(context).apply {
                text = "Press OK on remote to dismiss"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(16)
                }
            }
            val okBtn = Button(context).apply {
                tag = "ok_btn"
                text = "OK"
                isAllCaps = false
                setTextColor(Color.parseColor("#06101B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                paint.isFakeBoldText = true
                setPadding(dp(34), dp(10), dp(34), dp(10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#38BDF8"))
                }
                setOnClickListener { clearOverlayInternal("ok") }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_UP) {
                        when (keyCode) {
                            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                                clearOverlayInternal("back")
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                clearOverlayInternal("ok")
                                true
                            }
                            else -> false
                        }
                    } else {
                        false
                    }
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().scaleX(if (hasFocus) 1.07f else 1f).scaleY(if (hasFocus) 1.07f else 1f)
                        .setDuration(120).start()
                    v.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor(if (hasFocus) "#7DD3FC" else "#38BDF8"))
                        if (hasFocus) setStroke(dp(2), Color.WHITE)
                    }
                }
            }
            footer.addView(hint)
            footer.addView(okBtn)
            card.addView(footer)
        }

        val cardParams = FrameLayout.LayoutParams(
            if (isSticky) dp(580) else dp(380),
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (isSticky) Gravity.CENTER else Gravity.TOP or Gravity.END
        }
        wrapper.addView(card, cardParams)

        if (isSticky) {
            wrapper.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP) {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            clearOverlayInternal("ok")
                            true
                        }
                        KeyEvent.KEYCODE_BACK,
                        KeyEvent.KEYCODE_ESCAPE -> {
                            clearOverlayInternal("back")
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            }
            // Intercept Back dispatched straight to View tree
            wrapper.isFocusableInTouchMode = true
        }

        return wrapper
    }

    private fun launchActivityFallback(payload: PopupPayload) {
        val intent = Intent(context, PopupActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("id", payload.id)
            putExtra("title", payload.title)
            putExtra("message", payload.message)
            putExtra("mode", payload.mode)
            putExtra("durationSec", payload.durationSec)
            putExtra("sentAtMs", payload.sentAtMs)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun clearOverlayInternal(reason: String?) {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null

        overlayView?.let { v ->
            try {
                wm.removeViewImmediate(v)
            } catch (_: Exception) {
                try {
                    wm.removeView(v)
                } catch (_: Exception) {
                }
            }
        }
        overlayView = null

        if (reason != null && currentReceipt.active) {
            val updated = currentReceipt.copy(
                active = false,
                dismissedAtMs = System.currentTimeMillis(),
                dismissedBy = reason
            )
            currentReceipt = updated
            onStatusChanged(updated)
        }
    }

    private fun playChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 260)
            mainHandler.postDelayed({
                try { tone.release() } catch (_: Exception) {}
            }, 420)
        } catch (_: Exception) {
        }
    }

    private fun speak(payload: PopupPayload) {
        val text = listOf(payload.title, payload.message).filter { it.isNotBlank() }.joinToString(". ")
        if (text.isBlank()) return
        if (tts == null) {
            tts = TextToSpeech(context) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, payload.id)
                }
            }
        } else if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, payload.id)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
