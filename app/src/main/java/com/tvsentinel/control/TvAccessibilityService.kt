package com.tvsentinel.control

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TvAccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val screenshotInFlight = AtomicBoolean(false)
    private val jpegOut = ByteArrayOutputStream(64 * 1024)

    @Volatile
    private var lastShotMs = 0L

    @Volatile
    private var cachedShot: ByteArray? = null

    @Volatile
    private var lastTextScanMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
            if (pkg != currentPackageName) {
                currentPackageName = pkg
                // Reset cached title when switching apps
                lastVisibleTitle = ""
                lastVisibleTitlePkg = pkg
            }
            val now = System.currentTimeMillis()
            // Lightly sample visible title text at most once every 3s to avoid CPU churn on 934 MB TV
            if (now - lastTextScanMs > 3000L && isVideoLikePackage(pkg)) {
                lastTextScanMs = now
                extractVisibleTitle()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        screenshotExecutor.shutdownNow()
        cachedShot = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun performRemoteAction(action: String): Boolean {
        return when (action) {
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "RECENTS", "MENU" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "POWER", "SLEEP" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                }
            }
            "POWER_DIALOG" -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            "OK", "DPAD_CENTER", "ENTER" -> clickFocusedNode()
            "DPAD_UP" -> moveFocus(View.FOCUS_UP)
            "DPAD_DOWN" -> moveFocus(View.FOCUS_DOWN)
            "DPAD_LEFT" -> moveFocus(View.FOCUS_LEFT)
            "DPAD_RIGHT" -> moveFocus(View.FOCUS_RIGHT)
            else -> false
        }
    }

    /**
     * Zero-consent, zero-disk screenshot capture on Android 11+ (API 30).
     * Survives reboots and captures static screens immediately with minimal RAM churn.
     */
    fun captureScreenshotJpeg(maxWidth: Int = 960, quality: Int = 68): Pair<ByteArray?, String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null to "Requires Android 11+ (or enable MediaProjection preview on TV)"
        }
        val now = System.currentTimeMillis()
        val recent = cachedShot
        if (recent != null && now - lastShotMs < 750L) {
            return recent to ""
        }
        if (!screenshotInFlight.compareAndSet(false, true)) {
            return recent to if (recent == null) "Screenshot busy, retry" else ""
        }

        val latch = CountDownLatch(1)
        var resultBytes: ByteArray? = null
        var errorMsg = ""

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hwBmp: Bitmap? = null
                        var softBmp: Bitmap? = null
                        var scaledBmp: Bitmap? = null
                        val hb = screenshot.hardwareBuffer
                        try {
                            hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            if (hwBmp == null) {
                                errorMsg = "Unable to wrap hardware buffer"
                                return
                            }
                            softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                            if (softBmp == null) {
                                errorMsg = "Unable to copy screenshot buffer"
                                return
                            }
                            val target = if (softBmp.width > maxWidth) {
                                val ratio = maxWidth.toFloat() / softBmp.width.toFloat()
                                val h = (softBmp.height * ratio).toInt().coerceAtLeast(180)
                                scaledBmp = Bitmap.createScaledBitmap(softBmp, maxWidth, h, true)
                                scaledBmp
                            } else {
                                softBmp
                            }
                            synchronized(jpegOut) {
                                jpegOut.reset()
                                target.compress(Bitmap.CompressFormat.JPEG, quality, jpegOut)
                                resultBytes = jpegOut.toByteArray()
                            }
                            lastShotMs = System.currentTimeMillis()
                            cachedShot = resultBytes
                        } catch (e: Throwable) {
                            errorMsg = e.message ?: "Screenshot encode failed"
                        } finally {
                            try { if (scaledBmp != null && scaledBmp !== softBmp) scaledBmp.recycle() } catch (_: Exception) {}
                            try { softBmp?.recycle() } catch (_: Exception) {}
                            try { hwBmp?.recycle() } catch (_: Exception) {}
                            try { hb.close() } catch (_: Exception) {}
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        errorMsg = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "Protected/DRM screen (blocked by OS)"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Rate-limited, retrying…"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Enable TvSentinel Accessibility on TV"
                            else -> "Screenshot failed (code $errorCode)"
                        }
                        latch.countDown()
                    }
                }
            )
            if (!latch.await(3, TimeUnit.SECONDS)) {
                errorMsg = "Screenshot timed out"
            }
        } catch (e: Throwable) {
            errorMsg = e.message ?: "takeScreenshot error"
        } finally {
            screenshotInFlight.set(false)
        }
        return (resultBytes ?: if (errorMsg.startsWith("Rate-limited")) cachedShot else null) to errorMsg
    }

    private fun extractVisibleTitle() {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return
        try {
            val candidates = ArrayList<String>(4)
            collectText(root, candidates, depth = 0, limit = 16)
            val best = candidates.firstOrNull { isPlausibleTitle(it) }
            if (!best.isNullOrBlank()) {
                lastVisibleTitle = best
                lastVisibleTitlePkg = currentPackageName
            }
        } catch (_: Exception) {
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int, limit: Int) {
        if (depth > 6 || out.size >= limit) return
        val txt = node.text?.toString()?.trim()
        if (!txt.isNullOrBlank() && txt.length in 5..120) {
            out.add(txt)
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= limit) break
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            try {
                collectText(child, out, depth + 1, limit)
            } finally {
                try { child.recycle() } catch (_: Exception) {}
            }
        }
    }

    private fun isPlausibleTitle(s: String): Boolean {
        val low = s.lowercase()
        if (low.matches(Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$"))) return false
        if (low in IGNORED_LABELS) return false
        if (low.startsWith("search") || low.startsWith("skip ad")) return false
        return s.count { it.isLetter() } >= 4
    }

    private fun isVideoLikePackage(pkg: String): Boolean {
        val l = pkg.lowercase()
        return l.contains("youtube") || l.contains("smarttube") || l.contains("netflix") ||
            l.contains("prime") || l.contains("hotstar") || l.contains("jiocinema") ||
            l.contains("sonyliv") || l.contains("zee5") || l.contains("vlc") || l.contains("mxtech")
    }

    private fun clickFocusedNode(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                ?: return false
            try {
                return focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } finally {
                try { focused.recycle() } catch (_: Exception) {}
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun moveFocus(direction: Int): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
                ?: return false
            try {
                val next = focused.focusSearch(direction) ?: return false
                try {
                    return next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) ||
                        next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                } finally {
                    try { next.recycle() } catch (_: Exception) {}
                }
            } finally {
                try { focused.recycle() } catch (_: Exception) {}
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    companion object {
        private val IGNORED_LABELS = setOf(
            "home", "search", "library", "settings", "subscriptions", "music", "gaming",
            "news", "sports", "movies", "live", "pause", "play", "next", "previous",
            "mute", "unmute", "captions", "more options", "back", "ok", "cancel", "sign in"
        )

        @Volatile
        var instance: TvAccessibilityService? = null

        @Volatile
        var currentPackageName: String = ""

        @Volatile
        var lastVisibleTitle: String = ""

        @Volatile
        var lastVisibleTitlePkg: String = ""

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val target = ComponentName(context, TvAccessibilityService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(target, ignoreCase = true) }
        }
    }
}
