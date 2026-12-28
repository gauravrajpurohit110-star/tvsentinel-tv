package com.tvsentinel.monitor

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import org.json.JSONObject

class MediaMonitorService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) instance = null
    }

    companion object {
        @Volatile
        private var instance: MediaMonitorService? = null

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val target = ComponentName(context, MediaMonitorService::class.java).flattenToString()
            return flat.split(':').any { it.equals(target, ignoreCase = true) }
        }

        fun getActiveMedia(context: Context): JSONObject {
            val enabled = isEnabled(context)
            val result = JSONObject().apply {
                put("hasAccess", enabled)
                put("active", false)
                put("playing", false)
                put("title", "")
                put("artist", "")
                put("appPackage", "")
                put("appLabel", "")
                put("positionMs", 0L)
                put("durationMs", 0L)
                put("state", "none")
            }
            if (!enabled) return result

            return try {
                val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val component = ComponentName(context, MediaMonitorService::class.java)
                val controllers = msm.getActiveSessions(component)
                val preferred = pickController(controllers) ?: return result

                val meta = preferred.metadata
                val pb = preferred.playbackState
                val stateCode = pb?.state ?: PlaybackState.STATE_NONE
                val stateLabel = when (stateCode) {
                    PlaybackState.STATE_PLAYING -> "playing"
                    PlaybackState.STATE_PAUSED -> "paused"
                    PlaybackState.STATE_BUFFERING -> "buffering"
                    PlaybackState.STATE_STOPPED -> "stopped"
                    else -> "idle"
                }

                val pkg = preferred.packageName ?: ""
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                    ?: ""
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                    ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?: ""

                result.apply {
                    put("active", true)
                    put("playing", stateCode == PlaybackState.STATE_PLAYING)
                    put("title", title)
                    put("artist", artist)
                    put("appPackage", pkg)
                    put("appLabel", AppMonitor(context).getAppLabel(pkg))
                    put("positionMs", pb?.position?.coerceAtLeast(0L) ?: 0L)
                    put("durationMs", meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L)
                    put("state", stateLabel)
                }
            } catch (_: Exception) {
                result
            }
        }

        fun sendTransportAction(context: Context, action: String): Boolean {
            if (!isEnabled(context)) return false
            return try {
                val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val component = ComponentName(context, MediaMonitorService::class.java)
                val controller = pickController(msm.getActiveSessions(component)) ?: return false
                val controls = controller.transportControls
                when (action) {
                    "PLAY_PAUSE" -> {
                        if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
                            controls.pause()
                        } else {
                            controls.play()
                        }
                    }
                    "PLAY" -> controls.play()
                    "PAUSE" -> controls.pause()
                    "NEXT" -> controls.skipToNext()
                    "PREV" -> controls.skipToPrevious()
                    "STOP" -> controls.stop()
                    else -> return false
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun pickController(controllers: List<MediaController>): MediaController? {
            if (controllers.isEmpty()) return null
            return controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                ?: controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
                ?: controllers.firstOrNull()
        }
    }
}
