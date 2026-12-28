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
import android.view.ViewGroup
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
    private var ttsIdleRunnable: Runnable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    @Volatile
    var currentReceipt: PopupReceipt = PopupReceipt()
        private set

    fun canDrawOverlays(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true

    fun show(payload: PopupPayload): PopupReceipt {
        val receipt = PopupReceipt(
            id = payload.id,
            type = payload.type,
            active = true,
            title = payload.title,
            message = payload.message,
            options = payload.options,
            mode = if (payload.type == "question") "sticky" else payload.mode,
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
                if (!ok && receipt.mode == "sticky" && payload.type != "question") {
                    launchActivityFallback(payload)
                }
            } else if (payload.type != "question") {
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
            shutdownTts()
        }
    }

    private fun showSystemOverlay(payload: PopupPayload): Boolean {
        return try {
            val isQuestion = payload.type == "question" && payload.options.isNotEmpty()
            val isSticky = isQuestion || payload.mode != "banner"
            val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val flags = if (isSticky) {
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

            val root = buildOverlayView(payload, isSticky, isQuestion)
            root.alpha = 0f
            root.scaleX = 0.94f
            root.scaleY = 0.94f

            wm.addView(root, lp)
            overlayView = root
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()

            if (isSticky) {
                val firstTarget = root.findViewWithTag<View>(if (isQuestion) "opt_0" else "ok_btn")
                firstTarget?.let { v ->
                    v.isFocusable = true
                    v.isFocusableInTouchMode = true
                    v.post { v.requestFocus() }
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

    private fun buildOverlayView(payload: PopupPayload, isSticky: Boolean, isQuestion: Boolean): View {
        val wrapper = FrameLayout(context).apply {
            if (isSticky) {
                setBackgroundColor(Color.parseColor("#B805080F"))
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
                setColor(Color.parseColor("#F2131926"))
                setStroke(dp(1), Color.parseColor(if (isQuestion) "#6634D399" else "#4438BDF8"))
            }
        }

        val accentColor = if (isQuestion) "#34D399" else "#38BDF8"
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(accentColor))
            }
        })
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(payload.sentAtMs))
        val badgeLabel = when {
            isQuestion -> "QUESTION  •  $timeFmt"
            isSticky -> "MESSAGE  •  $timeFmt"
            else -> "NOTICE  •  $timeFmt"
        }
        topRow.addView(TextView(context).apply {
            text = badgeLabel
            setTextColor(Color.parseColor(accentColor))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.12f
        })
        card.addView(topRow)

        if (payload.title.isNotBlank()) {
            card.addView(TextView(context).apply {
                text = payload.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSticky) 25f else 18f)
                paint.isFakeBoldText = true
                setPadding(0, dp(12), 0, dp(6))
            })
        }

        card.addView(TextView(context).apply {
            text = payload.message
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSticky) 22f else 15f)
            setLineSpacing(dp(4).toFloat(), 1.12f)
            setPadding(0, if (payload.title.isBlank()) dp(12) else dp(2), 0, if (isSticky) dp(18) else dp(2))
        })

        if (isQuestion) {
            payload.options.take(5).forEachIndexed { idx, optText ->
                val optBtn = Button(context).apply {
                    tag = "opt_$idx"
                    text = optText
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    setPadding(dp(20), dp(12), dp(20), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(10) }
                    background = optionDrawable(focused = false)
                    setOnClickListener {
                        clearOverlayInternal("answer", selectedIndex = idx, selectedText = optText)
                    }
                    setOnFocusChangeListener { v, hasFocus ->
                        v.animate().scaleX(if (hasFocus) 1.03f else 1f).scaleY(if (hasFocus) 1.03f else 1f)
                            .setDuration(110).start()
                        v.background = optionDrawable(hasFocus)
                        setTextColor(if (hasFocus) Color.parseColor("#06101B") else Color.WHITE)
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_UP &&
                            (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)
                        ) {
                            clearOverlayInternal("skipped")
                            true
                        } else {
                            false
                        }
                    }
                }
                card.addView(optBtn)
            }
            card.addView(TextView(context).apply {
                text = "Use ▲/▼ + OK to answer  •  Back to skip"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, 0)
            })
        } else if (isSticky) {
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            footer.addView(TextView(context).apply {
                text = "Press OK on remote to dismiss"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(16)
                }
            })
            val okBtn = Button(context).apply {
                tag = "ok_btn"
                text = "OK"
                isAllCaps = false
                setTextColor(Color.parseColor("#06101B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                paint.isFakeBoldText = true
                setPadding(dp(34), dp(10), dp(34), dp(10))
                background = okDrawable(focused = true)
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
                        .setDuration(110).start()
                    v.background = okDrawable(hasFocus)
                }
            }
            footer.addView(okBtn)
            card.addView(footer)
        }

        wrapper.addView(
            card,
            FrameLayout.LayoutParams(
                if (isSticky) dp(600) else dp(400),
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = if (isSticky) Gravity.CENTER else Gravity.TOP or Gravity.END
            }
        )

        if (isSticky) {
            wrapper.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE)
                ) {
                    clearOverlayInternal(if (isQuestion) "skipped" else "back")
                    true
                } else {
                    false
                }
            }
        }
        return wrapper
    }

    private fun optionDrawable(focused: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12).toFloat()
        setColor(Color.parseColor(if (focused) "#34D399" else "#1E293B"))
        setStroke(dp(if (focused) 2 else 1), Color.parseColor(if (focused) "#FFFFFF" else "#334155"))
    }

    private fun okDrawable(focused: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12).toFloat()
        setColor(Color.parseColor(if (focused) "#7DD3FC" else "#38BDF8"))
        if (focused) setStroke(dp(2), Color.WHITE)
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
        try { context.startActivity(intent) } catch (_: Exception) {}
    }

    private fun clearOverlayInternal(reason: String?, selectedIndex: Int = -1, selectedText: String = "") {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null

        overlayView?.let { v ->
            detachListenersRecursively(v)
            v.animate().cancel()
            try { wm.removeViewImmediate(v) } catch (_: Exception) {
                try { wm.removeView(v) } catch (_: Exception) {}
            }
        }
        overlayView = null

        if (reason != null && currentReceipt.active) {
            val updated = currentReceipt.copy(
                active = false,
                dismissedAtMs = System.currentTimeMillis(),
                dismissedBy = reason,
                selectedIndex = selectedIndex,
                selectedText = selectedText
            )
            currentReceipt = updated
            onStatusChanged(updated)
        }
    }

    private fun detachListenersRecursively(v: View) {
        v.animate().cancel()
        v.setOnClickListener(null)
        v.setOnKeyListener(null)
        v.onFocusChangeListener = null
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) detachListenersRecursively(v.getChildAt(i))
        }
    }

    private fun playChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 260)
            mainHandler.postDelayed({
                try { tone.release() } catch (_: Exception) {}
            }, 420)
        } catch (_: Exception) {}
    }

    private fun speak(payload: PopupPayload) {
        val text = listOf(payload.title, payload.message).filter { it.isNotBlank() }.joinToString(". ")
        if (text.isBlank()) return
        scheduleTtsIdleShutdown()
        if (tts == null) {
            tts = TextToSpeech(context.applicationContext) { status ->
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

    /** Auto-release TTS engine after 45s idle so we free ~15-20 MB RAM on low-RAM Android TV. */
    private fun scheduleTtsIdleShutdown() {
        ttsIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { shutdownTts() }
        ttsIdleRunnable = r
        mainHandler.postDelayed(r, 45_000L)
    }

    private fun shutdownTts() {
        ttsIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        ttsIdleRunnable = null
        try { tts?.stop() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
