package com.tvsentinel.monitor

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject

class AppMonitor(private val context: Context) {
    private val pm: PackageManager = context.packageManager
    private val usageStats = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    @Volatile
    private var lastKnownPackage: String = ""
    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun getForegroundApp(): JSONObject {
        val pkg = resolveForegroundPackage()
        val label = if (pkg.isNotBlank()) getAppLabel(pkg) else "Unknown"
        val isDrmLikely = DRM_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

        return JSONObject().apply {
            put("package", pkg)
            put("label", label)
            put("hasUsageAccess", hasUsageAccess())
            put("drmLikely", isDrmLikely)
        }
    }

    private fun resolveForegroundPackage(): String {
        if (hasUsageAccess() && usageStats != null) {
            val end = System.currentTimeMillis()
            // Fast 3-minute window on steady polls; 6h fallback only once before first hit.
            val lookbackMs = if (lastKnownPackage.isBlank()) 1000L * 60L * 60L * 6L else 1000L * 60L * 3L
            val begin = end - lookbackMs
            try {
                val events = usageStats.queryEvents(begin, end)
                val event = UsageEvents.Event()
                var latestPkg = ""
                var latestTs = 0L
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    @Suppress("DEPRECATION")
                    val isResume = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                        event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                    if (isResume && event.timeStamp >= latestTs && !event.packageName.isNullOrBlank()) {
                        latestTs = event.timeStamp
                        latestPkg = event.packageName
                    }
                }
                if (latestPkg.isNotBlank()) {
                    lastKnownPackage = latestPkg
                    return latestPkg
                }
            } catch (_: Exception) {
            }
        }
        // Fallback to accessibility window package if available
        val accPkg = com.tvsentinel.control.TvAccessibilityService.currentPackageName
        if (accPkg.isNotBlank()) {
            lastKnownPackage = accPkg
            return accPkg
        }
        return lastKnownPackage
    }

    fun getLaunchableApps(): JSONArray {
        val seen = LinkedHashMap<String, JSONObject>()

        val categories = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
        for (cat in categories) {
            val intent = Intent(Intent.ACTION_MAIN).apply { addCategory(cat) }
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || seen.containsKey(pkg)) continue
                val label = info.loadLabel(pm)?.toString()?.trim().takeUnless { it.isNullOrBlank() } ?: pkg
                seen[pkg] = JSONObject().apply {
                    put("package", pkg)
                    put("label", label)
                    put("isTvApp", cat == Intent.CATEGORY_LEANBACK_LAUNCHER)
                }
            }
        }

        val sorted = seen.values.sortedBy { it.optString("label").lowercase() }
        val arr = JSONArray()
        sorted.forEach { arr.put(it) }
        return arr
    }

    fun getDailyUsageReport(): JSONObject {
        val appsArr = JSONArray()
        if (!hasUsageAccess() || usageStats == null) {
            return JSONObject().apply {
                put("hasUsageAccess", false)
                put("totalMinutes", 0)
                put("apps", appsArr)
            }
        }

        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val startMs = cal.timeInMillis
        val nowMs = System.currentTimeMillis()
        val durationsMs = HashMap<String, Long>()
        val openSince = HashMap<String, Long>()

        try {
            val events = usageStats.queryEvents(startMs, nowMs)
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                if (pkg == context.packageName || isLauncherNoise(pkg)) continue
                @Suppress("DEPRECATION")
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED,
                    UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                        if (!openSince.containsKey(pkg)) {
                            openSince[pkg] = event.timeStamp
                        }
                    }
                    UsageEvents.Event.ACTIVITY_PAUSED,
                    UsageEvents.Event.ACTIVITY_STOPPED,
                    UsageEvents.Event.MOVE_TO_BACKGROUND -> {
                        val started = openSince.remove(pkg)
                        if (started != null && event.timeStamp > started) {
                            durationsMs[pkg] = (durationsMs[pkg] ?: 0L) + (event.timeStamp - started)
                        }
                    }
                }
            }
            // Credit any currently open app up to now
            for ((pkg, started) in openSince) {
                if (nowMs > started) {
                    durationsMs[pkg] = (durationsMs[pkg] ?: 0L) + (nowMs - started)
                }
            }
        } catch (_: Exception) {
        }

        val filtered = durationsMs.entries
            .map { it.key to (it.value / 60_000L) }
            .filter { it.second >= 1L }
            .sortedByDescending { it.second }
            .take(10)

        val totalMin = filtered.sumOf { it.second }
        for ((pkg, mins) in filtered) {
            val pct = if (totalMin > 0) ((mins * 100L) / totalMin).toInt() else 0
            appsArr.put(JSONObject().apply {
                put("package", pkg)
                put("label", getAppLabel(pkg))
                put("minutes", mins)
                put("percent", pct)
            })
        }

        return JSONObject().apply {
            put("hasUsageAccess", true)
            put("totalMinutes", totalMin)
            put("apps", appsArr)
        }
    }

    private fun isLauncherNoise(pkg: String): Boolean {
        val l = pkg.lowercase()
        return l == "android" || l.contains("systemui") || l.contains("tvlauncher") ||
            l.contains("leanbacklauncher") || l.contains("packageinstaller")
    }

    fun getAppLabel(pkg: String): String {
        labelCache[pkg]?.let { return it }
        val resolved = try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
        labelCache[pkg] = resolved
        return resolved
    }

    companion object {
        private val DRM_PACKAGES = listOf(
            "netflix",
            "amazon.avod",
            "primevideo",
            "disney",
            "hotstar",
            "jiocinema",
            "sonyliv",
            "zee5",
            "apple.atve",
            "hbo",
            "max"
        )
    }
}
