package com.tvsentinel.monitor

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.tvsentinel.PrefsStore
import com.tvsentinel.control.TvAccessibilityService
import org.json.JSONObject
import java.net.URLEncoder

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

        fun getActiveMedia(context: Context, foregroundPkg: String = ""): JSONObject {
            val enabled = isEnabled(context)
            val appMonitor = AppMonitor(context)
            val prefs = PrefsStore(context)

            var active = false
            var playing = false
            var title = ""
            var artist = ""
            var pkg = ""
            var posMs = 0L
            var durMs = 0L
            var stateLabel = "none"
            var source = "none"

            // Tier 1: MediaSessionManager active session
            if (enabled) {
                try {
                    val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                    val component = ComponentName(context, MediaMonitorService::class.java)
                    val preferred = pickController(msm.getActiveSessions(component))
                    if (preferred != null) {
                        val meta = preferred.metadata
                        val pb = preferred.playbackState
                        val stateCode = pb?.state ?: PlaybackState.STATE_NONE
                        stateLabel = when (stateCode) {
                            PlaybackState.STATE_PLAYING -> "playing"
                            PlaybackState.STATE_PAUSED -> "paused"
                            PlaybackState.STATE_BUFFERING -> "buffering"
                            PlaybackState.STATE_STOPPED -> "stopped"
                            else -> "idle"
                        }
                        pkg = preferred.packageName ?: ""
                        title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                            ?: ""
                        artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                            ?: ""
                        posMs = pb?.position?.coerceAtLeast(0L) ?: 0L
                        durMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
                        active = true
                        playing = stateCode == PlaybackState.STATE_PLAYING
                        if (title.isNotBlank()) source = "media_session"
                    }
                } catch (_: Exception) {
                }
            }

            // Tier 2: Active notification extras fallback (catches apps with empty MediaMetadata)
            if (title.isBlank()) {
                val svc = instance
                if (svc != null) {
                    try {
                        val notifs = svc.activeNotifications
                        val targetPkg = pkg.ifBlank { foregroundPkg }
                        val match = notifs?.firstOrNull {
                            targetPkg.isNotBlank() && it.packageName == targetPkg
                        } ?: notifs?.firstOrNull {
                            it.notification.category == Notification.CATEGORY_TRANSPORT
                        }
                        if (match != null) {
                            val extras = match.notification.extras
                            val nTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                            val nText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                            if (nTitle.isNotBlank()) {
                                title = nTitle
                                if (artist.isBlank()) artist = nText
                                if (pkg.isBlank()) pkg = match.packageName ?: ""
                                active = true
                                source = "notification"
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            // Tier 3: Accessibility visible UI text fallback (for YouTube TV Cobalt player)
            if (title.isBlank() && foregroundPkg.isNotBlank()) {
                if (TvAccessibilityService.lastVisibleTitlePkg == foregroundPkg &&
                    TvAccessibilityService.lastVisibleTitle.isNotBlank()
                ) {
                    title = TvAccessibilityService.lastVisibleTitle
                    pkg = foregroundPkg
                    active = true
                    source = "screen_text"
                }
            }

            // Resolve best link: exact shared URL if applicable, otherwise YouTube search link
            val effectivePkg = pkg.ifBlank { foregroundPkg }
            val isYouTube = effectivePkg.contains("youtube", ignoreCase = true) ||
                effectivePkg.contains("smarttube", ignoreCase = true)
            val sharedUrl = prefs.lastSharedUrl
            val url = when {
                isYouTube && sharedUrl.contains("youtu", ignoreCase = true) && title.isBlank() -> sharedUrl
                isYouTube && title.isNotBlank() -> {
                    "https://www.youtube.com/results?search_query=" + URLEncoder.encode(title, "UTF-8")
                }
                sharedUrl.isNotBlank() && active && isYouTube -> sharedUrl
                else -> ""
            }
            val urlIsExact = url.isNotBlank() && url == sharedUrl

            return JSONObject().apply {
                put("hasAccess", enabled)
                put("active", active)
                put("playing", playing)
                put("title", title)
                put("artist", artist)
                put("appPackage", effectivePkg)
                put("appLabel", if (effectivePkg.isNotBlank()) appMonitor.getAppLabel(effectivePkg) else "")
                put("positionMs", posMs)
                put("durationMs", durMs)
                put("state", stateLabel)
                put("source", source)
                put("url", url)
                put("urlIsExact", urlIsExact)
                put("lastSharedUrl", sharedUrl)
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
