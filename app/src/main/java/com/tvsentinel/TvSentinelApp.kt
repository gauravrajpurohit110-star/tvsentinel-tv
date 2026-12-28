package com.tvsentinel

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class TvSentinelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "TV Sentinel Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps embedded Tailscale and remote popup listener active"
                setShowBadge(false)
            }
            val previewChannel = NotificationChannel(
                CHANNEL_PREVIEW,
                "Screen Preview",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active while streaming non-DRM screen preview to your phone"
                setShowBadge(false)
            }
            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(previewChannel)
        }
    }

    companion object {
        const val CHANNEL_SERVICE = "tvsentinel_service"
        const val CHANNEL_PREVIEW = "tvsentinel_preview"
    }
}
