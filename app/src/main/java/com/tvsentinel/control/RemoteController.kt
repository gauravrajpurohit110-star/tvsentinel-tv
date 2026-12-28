package com.tvsentinel.control

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import com.tvsentinel.monitor.MediaMonitorService

data class ControlResult(val ok: Boolean, val message: String)

class RemoteController(private val context: Context) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun setVolumePercent(percent: Int): ControlResult {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = kotlin.math.round((percent.coerceIn(0, 100) / 100f) * max).toInt()
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return ControlResult(true, "Volume set to ${percent.coerceIn(0, 100)}%")
    }

    fun stepVolume(delta: Int): ControlResult {
        val dir = when {
            delta > 0 -> AudioManager.ADJUST_RAISE
            delta < 0 -> AudioManager.ADJUST_LOWER
            else -> AudioManager.ADJUST_SAME
        }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        return ControlResult(true, "Volume adjusted")
    }

    fun setMute(mute: Boolean?): ControlResult {
        val dir = when (mute) {
            true -> AudioManager.ADJUST_MUTE
            false -> AudioManager.ADJUST_UNMUTE
            null -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        } else {
            @Suppress("DEPRECATION")
            audio.setStreamMute(AudioManager.STREAM_MUSIC, mute ?: false)
        }
        return ControlResult(true, "Mute toggled")
    }

    fun launchApp(packageName: String): ControlResult {
        if (packageName.isBlank()) return ControlResult(false, "Package name required")
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return ControlResult(false, "App not launchable: $packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(intent)
            ControlResult(true, "Launched $packageName")
        } catch (e: Exception) {
            ControlResult(false, "Launch blocked (enable Display over other apps): ${e.message}")
        }
    }

    fun sendKey(rawKey: String): ControlResult {
        val key = rawKey.trim().uppercase()
        return when (key) {
            "VOL_UP", "VOLUME_UP" -> stepVolume(1)
            "VOL_DOWN", "VOLUME_DOWN" -> stepVolume(-1)
            "MUTE", "VOLUME_MUTE" -> setMute(null)
            "PLAY_PAUSE", "PLAY", "PAUSE", "NEXT", "PREV", "STOP" -> {
                if (MediaMonitorService.sendTransportAction(context, key)) {
                    ControlResult(true, "Media $key sent")
                } else {
                    dispatchMediaKeyFallback(key)
                }
            }
            "HOME", "BACK", "RECENTS", "MENU", "NOTIFICATIONS", "POWER", "SLEEP", "POWER_DIALOG",
            "OK", "DPAD_CENTER", "ENTER", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT" -> {
                val acc = TvAccessibilityService.instance
                    ?: return ControlResult(
                        false,
                        "Enable TvSentinel Accessibility on TV (or use port 6466 Android TV Remote v2 relay)"
                    )
                val ok = acc.performRemoteAction(key)
                ControlResult(
                    ok,
                    if (ok) "$key sent" else "$key not supported in current TV screen (use port 6466 relay for full D-pad)"
                )
            }
            else -> ControlResult(false, "Unknown key: $key")
        }
    }

    private fun dispatchMediaKeyFallback(key: String): ControlResult {
        val code = when (key) {
            "PLAY_PAUSE" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "PLAY" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "PAUSE" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "NEXT" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "PREV" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "STOP" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return ControlResult(false, "No active media session")
        }
        return try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            ControlResult(true, "Dispatched media key $key")
        } catch (e: Exception) {
            ControlResult(false, "Media key failed: ${e.message}")
        }
    }
}
