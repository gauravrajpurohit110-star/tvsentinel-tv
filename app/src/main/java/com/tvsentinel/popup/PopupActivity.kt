package com.tvsentinel.popup

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.tvsentinel.service.TvSentinelService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PopupActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var popupId: String = ""
    private var reported = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        active = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        popupId = intent.getStringExtra("id") ?: ""
        val title = intent.getStringExtra("title") ?: ""
        val message = intent.getStringExtra("message") ?: ""
        val mode = intent.getStringExtra("mode") ?: "sticky"
        val durationSec = intent.getIntExtra("durationSec", 10)
        val sentAtMs = intent.getLongExtra("sentAtMs", System.currentTimeMillis())

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#BA05080F"))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(22))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#F5131926"))
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
        }

        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sentAtMs))
        card.addView(TextView(this).apply {
            text = "MESSAGE  •  $timeFmt"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.12f
        })

        if (title.isNotBlank()) {
            card.addView(TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                paint.isFakeBoldText = true
                setPadding(0, dp(10), 0, dp(6))
            })
        }

        card.addView(TextView(this).apply {
            text = message
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(0, dp(4), 0, dp(20))
        })

        val okBtn = Button(this).apply {
            text = "OK"
            isAllCaps = false
            setTextColor(Color.parseColor("#06101B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            paint.isFakeBoldText = true
            setPadding(dp(36), dp(10), dp(36), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#7DD3FC"))
                setStroke(dp(2), Color.WHITE)
            }
            setOnClickListener { finishWithReason("ok") }
        }
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        footer.addView(TextView(this).apply {
            text = "Press OK on remote to dismiss"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        footer.addView(okBtn)
        card.addView(footer)

        root.addView(
            card,
            FrameLayout.LayoutParams(dp(580), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        setContentView(root)
        okBtn.post { okBtn.requestFocus() }

        if (mode == "banner") {
            handler.postDelayed({ finishWithReason("timeout") }, durationSec.coerceIn(3, 120) * 1000L)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                finishWithReason("ok")
                true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                finishWithReason("back")
                true
            }
            else -> super.onKeyUp(keyCode, event)
        }
    }

    fun finishWithReason(reason: String) {
        if (!reported) {
            reported = true
            TvSentinelService.instance?.popupManager?.notifyActivityDismissed(popupId, reason)
        }
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!reported) {
            TvSentinelService.instance?.popupManager?.notifyActivityDismissed(popupId, "closed")
        }
        if (active === this) active = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        @Volatile
        private var active: PopupActivity? = null

        fun dismissActive(reason: String) {
            active?.runOnUiThread { active?.finishWithReason(reason) }
        }
    }
}
