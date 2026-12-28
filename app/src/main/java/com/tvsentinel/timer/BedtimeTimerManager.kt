package com.tvsentinel.timer

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.tvsentinel.PrefsStore
import com.tvsentinel.control.RemoteController
import com.tvsentinel.popup.PopupOverlayManager
import com.tvsentinel.popup.PopupPayload
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BedtimeTimerManager(
    private val context: Context,
    private val prefs: PrefsStore,
    private val remoteController: RemoteController,
    private val popupManager: PopupOverlayManager,
    private val onTimerChanged: (JSONObject) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var warnRunnable: Runnable? = null
    private var triggerRunnable: Runnable? = null

    fun restoreIfPending() {
        val target = prefs.bedtimeTargetMs
        if (target > System.currentTimeMillis()) {
            scheduleInternal(target, prefs.bedtimeSleepAction, notify = false)
        } else if (target > 0L) {
            prefs.bedtimeTargetMs = 0L
        }
    }

    fun setCountdownMinutes(minutes: Int, sleepAfterPause: Boolean): JSONObject {
        val target = System.currentTimeMillis() + minutes.coerceIn(1, 720) * 60_000L
        return setTargetEpoch(target, sleepAfterPause)
    }

    fun setTargetEpoch(targetMs: Long, sleepAfterPause: Boolean): JSONObject {
        val safeTarget = targetMs.coerceAtLeast(System.currentTimeMillis() + 10_000L)
        prefs.bedtimeTargetMs = safeTarget
        prefs.bedtimeSleepAction = sleepAfterPause
        scheduleInternal(safeTarget, sleepAfterPause, notify = true)
        return statusJson()
    }

    fun cancel(): JSONObject {
        clearCallbacks()
        prefs.bedtimeTargetMs = 0L
        val st = statusJson()
        onTimerChanged(st)
        return st
    }

    fun statusJson(): JSONObject {
        val target = prefs.bedtimeTargetMs
        val now = System.currentTimeMillis()
        val active = target > now
        val remainingSec = if (active) ((target - now) / 1000L).coerceAtLeast(0L) else 0L
        return JSONObject().apply {
            put("active", active)
            put("targetAtMs", if (active) target else 0L)
            put("remainingSec", remainingSec)
            put("sleepAction", prefs.bedtimeSleepAction)
        }
    }

    fun destroy() {
        clearCallbacks()
    }

    private fun scheduleInternal(targetMs: Long, sleepAfterPause: Boolean, notify: Boolean) {
        clearCallbacks()
        val now = System.currentTimeMillis()
        val totalDelay = (targetMs - now).coerceAtLeast(1_000L)

        // Show 5-minute warning banner if timer is longer than 5 minutes
        val warnDelay = totalDelay - 5L * 60_000L
        if (warnDelay > 5_000L) {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(targetMs))
            val wr = Runnable {
                popupManager.show(
                    PopupPayload(
                        title = "Bedtime Reminder",
                        message = "TV will ${if (sleepAfterPause) "turn off" else "pause"} in 5 minutes (at $fmt).",
                        mode = "banner",
                        durationSec = 14,
                        chime = true
                    )
                )
            }
            warnRunnable = wr
            handler.postDelayed(wr, warnDelay)
        }

        val tr = Runnable {
            prefs.bedtimeTargetMs = 0L
            clearCallbacks()
            remoteController.sendKey("PAUSE")
            if (sleepAfterPause) {
                handler.postDelayed({ remoteController.sendKey("SLEEP") }, 800L)
            }
            onTimerChanged(statusJson().put("triggered", true))
        }
        triggerRunnable = tr
        handler.postDelayed(tr, totalDelay)

        if (notify) onTimerChanged(statusJson())
    }

    private fun clearCallbacks() {
        warnRunnable?.let { handler.removeCallbacks(it) }
        warnRunnable = null
        triggerRunnable?.let { handler.removeCallbacks(it) }
        triggerRunnable = null
    }
}
