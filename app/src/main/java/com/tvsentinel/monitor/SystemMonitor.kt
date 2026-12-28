package com.tvsentinel.monitor

import android.app.ActivityManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

class SystemMonitor(private val context: Context) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    @Volatile
    private var cachedLanIp: String = ""

    @Volatile
    private var lastLanIpCheckMs: Long = 0L

    fun snapshot(): JSONObject {
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val stat = StatFs(Environment.getDataDirectory().path)
        val totalStorageBytes = stat.blockCountLong * stat.blockSizeLong
        val freeStorageBytes = stat.availableBlocksLong * stat.blockSizeLong

        val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volPct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).toInt().coerceIn(0, 100)
        val isMuted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audio.isStreamMute(AudioManager.STREAM_MUSIC) || curVol == 0
            } else {
                curVol == 0
            }
        } catch (_: Exception) {
            curVol == 0
        }

        return JSONObject().apply {
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("androidVersion", Build.VERSION.RELEASE ?: "")
            put("sdkInt", Build.VERSION.SDK_INT)
            put("screenOn", power.isInteractive)
            put("uptimeSec", SystemClock.elapsedRealtime() / 1000L)
            put("volumePercent", volPct)
            put("volumeRaw", curVol)
            put("volumeMax", maxVol)
            put("muted", isMuted)
            put("ramTotalMb", memInfo.totalMem / (1024L * 1024L))
            put("ramAvailableMb", memInfo.availMem / (1024L * 1024L))
            put("ramUsedMb", (memInfo.totalMem - memInfo.availMem) / (1024L * 1024L))
            put("storageTotalGb", roundOneDecimal(totalStorageBytes / (1024.0 * 1024.0 * 1024.0)))
            put("storageFreeGb", roundOneDecimal(freeStorageBytes / (1024.0 * 1024.0 * 1024.0)))
            put("lanIp", getLanIp() ?: "")
        }
    }

    private fun roundOneDecimal(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0

    private fun getLanIp(): String? {
        val now = System.currentTimeMillis()
        if (now - lastLanIpCheckMs < 30_000L && cachedLanIp.isNotEmpty()) {
            return cachedLanIp
        }
        lastLanIpCheckMs = now
        val found = try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var result: String? = null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("100.")) {
                            result = ip
                            break
                        }
                    }
                }
                if (result != null) break
            }
            result
        } catch (_: Exception) {
            null
        }
        cachedLanIp = found ?: ""
        return found
    }
}
