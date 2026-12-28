package com.tvsentinel.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.tvsentinel.BuildConfig
import com.tvsentinel.PrefsStore
import com.tvsentinel.R
import com.tvsentinel.control.TvAccessibilityService
import com.tvsentinel.monitor.AppMonitor
import com.tvsentinel.monitor.MediaMonitorService
import com.tvsentinel.popup.PopupPayload
import com.tvsentinel.screen.ScreenPreviewService
import com.tvsentinel.service.TvSentinelService
import org.json.JSONObject
import java.net.URLEncoder

class SetupActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: PrefsStore
    private lateinit var appMonitor: AppMonitor

    // Full-screen onboarding views
    private lateinit var dashboardView: View
    private lateinit var onboardingView: View
    private lateinit var onboardQrImage: ImageView
    private lateinit var onboardQrWaitText: TextView
    private lateinit var onboardStepBadge: TextView
    private lateinit var onboardTitle: TextView
    private lateinit var onboardSubtitle: TextView
    private lateinit var onboardMeta: TextView

    // Dashboard views
    private lateinit var pairedPhoneLabel: TextView
    private lateinit var tsBadge: TextView
    private lateinit var tsHeadline: TextView
    private lateinit var tsDetail: TextView
    private lateinit var tsLog: TextView
    private lateinit var qrImage: ImageView
    private lateinit var qrCaption: TextView
    private lateinit var pinValue: TextView
    private lateinit var abiBadge: TextView

    private lateinit var permOverlayBadge: TextView
    private lateinit var permUsageBadge: TextView
    private lateinit var permNotifBadge: TextView
    private lateinit var permAccBadge: TextView
    private lateinit var permScreenBadge: TextView
    private lateinit var btnToggleTs: Button

    private var forceShowOnboarding = false
    private var showingPairedSuccess = false
    private var lastQrText: String = ""
    private var lastOnboardQrText: String = ""

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, ScreenPreviewService::class.java).apply {
                putExtra(ScreenPreviewService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenPreviewService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Toast.makeText(this, "Screen preview active (non-DRM)", Toast.LENGTH_SHORT).show()
        }
    }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        prefs = PrefsStore(this)
        appMonitor = AppMonitor(this)
        forceShowOnboarding = !prefs.paired

        bindViews()
        ensureServiceRunning()
        wireActions()
        updateModeVisibility()
        updateUi()
    }

    override fun onResume() {
        super.onResume()
        TvSentinelService.onPairedCallback = { phoneName ->
            showingPairedSuccess = true
            playSuccessChime()
            onboardStepBadge.text = "✓ CONNECTED PERMANENTLY"
            onboardStepBadge.setBackgroundResource(R.drawable.bg_badge_ok)
            onboardStepBadge.setTextColor(Color.parseColor("#34D399"))
            onboardTitle.text = "Paired with $phoneName"
            onboardSubtitle.text = "Both devices are now permanently linked via Tailscale."
            onboardMeta.text = "Opening dashboard…"
            Toast.makeText(this, "Paired permanently with $phoneName", Toast.LENGTH_LONG).show()
            handler.postDelayed({
                showingPairedSuccess = false
                forceShowOnboarding = false
                updateModeVisibility()
                updateUi()
            }, 2200L)
        }
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        TvSentinelService.onPairedCallback = null
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun bindViews() {
        dashboardView = findViewById(R.id.dashboardView)
        onboardingView = findViewById(R.id.onboardingView)
        onboardQrImage = findViewById(R.id.onboardQrImage)
        onboardQrWaitText = findViewById(R.id.onboardQrWaitText)
        onboardStepBadge = findViewById(R.id.onboardStepBadge)
        onboardTitle = findViewById(R.id.onboardTitle)
        onboardSubtitle = findViewById(R.id.onboardSubtitle)
        onboardMeta = findViewById(R.id.onboardMeta)

        pairedPhoneLabel = findViewById(R.id.pairedPhoneLabel)
        tsBadge = findViewById(R.id.tsBadge)
        tsHeadline = findViewById(R.id.tsHeadline)
        tsDetail = findViewById(R.id.tsDetail)
        tsLog = findViewById(R.id.tsLog)
        qrImage = findViewById(R.id.qrImage)
        qrCaption = findViewById(R.id.qrCaption)
        pinValue = findViewById(R.id.pinValue)
        abiBadge = findViewById(R.id.abiBadge)
        permOverlayBadge = findViewById(R.id.permOverlayBadge)
        permUsageBadge = findViewById(R.id.permUsageBadge)
        permNotifBadge = findViewById(R.id.permNotifBadge)
        permAccBadge = findViewById(R.id.permAccBadge)
        permScreenBadge = findViewById(R.id.permScreenBadge)
        btnToggleTs = findViewById(R.id.btnToggleTs)
        abiBadge.text = "ABI: ${BuildConfig.TV_ABI}"
    }

    private fun wireActions() {
        // Onboarding buttons
        findViewById<Button>(R.id.btnOnboardAuthKey).setOnClickListener { showAuthKeyDialog() }
        findViewById<Button>(R.id.btnSkipToDashboard).setOnClickListener {
            forceShowOnboarding = false
            updateModeVisibility()
            btnToggleTs.requestFocus()
        }

        // Dashboard buttons
        btnToggleTs.setOnClickListener {
            val action = if (prefs.tailscaleEnabled) {
                TvSentinelService.ACTION_STOP_TAILSCALE
            } else {
                TvSentinelService.ACTION_START_TAILSCALE
            }
            sendServiceAction(action)
            handler.postDelayed({ updateUi() }, 300L)
        }
        findViewById<Button>(R.id.btnShowQrFull).setOnClickListener {
            forceShowOnboarding = true
            updateModeVisibility()
            updateUi()
        }
        findViewById<Button>(R.id.btnResetTs).setOnClickListener {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Reset Tailscale & Pairing?")
                .setMessage("Clears saved Tailscale credentials and unpairs your phone so you can scan a fresh QR code.")
                .setPositiveButton("Reset") { _, _ ->
                    prefs.resetPairing()
                    forceShowOnboarding = true
                    sendServiceAction(TvSentinelService.ACTION_RESET_TAILSCALE)
                    updateModeVisibility()
                    updateUi()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        findViewById<Button>(R.id.btnTestPopup).setOnClickListener {
            TvSentinelService.instance?.popupManager?.show(
                PopupPayload(
                    title = "Popup Preview",
                    message = "Remote notifications from your phone will look like this. Press OK on your TV remote to dismiss.",
                    mode = "sticky",
                    chime = true
                )
            )
        }
        findViewById<Button>(R.id.btnRegenPin).setOnClickListener {
            prefs.regeneratePin()
            updateUi()
            Toast.makeText(this, "New manual PIN generated (existing QR pairing stays active)", Toast.LENGTH_SHORT).show()
        }

        findViewById<LinearLayout>(R.id.rowOverlay).setOnClickListener { openOverlaySettings() }
        findViewById<LinearLayout>(R.id.rowUsage).setOnClickListener { openSafeSettings(Settings.ACTION_USAGE_ACCESS_SETTINGS) }
        findViewById<LinearLayout>(R.id.rowNotif).setOnClickListener { openSafeSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
        findViewById<LinearLayout>(R.id.rowAccessibility).setOnClickListener { openSafeSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
        findViewById<LinearLayout>(R.id.rowScreenPreview).setOnClickListener { toggleScreenPreview() }
        findViewById<TextView>(R.id.linkGithub).setOnClickListener { openExternalUrl("https://github.com/gauravrajpurohit110-star") }
        findViewById<TextView>(R.id.linkLinkedin).setOnClickListener { openExternalUrl("https://www.linkedin.com/in/gaurav-rajpurohit-2795a53b7") }

        if (onboardingView.visibility == View.VISIBLE) {
            findViewById<Button>(R.id.btnOnboardAuthKey).requestFocus()
        } else {
            btnToggleTs.requestFocus()
        }
    }

    private fun updateModeVisibility() {
        if (forceShowOnboarding) {
            onboardingView.visibility = View.VISIBLE
            dashboardView.visibility = View.GONE
        } else {
            onboardingView.visibility = View.GONE
            dashboardView.visibility = View.VISIBLE
        }
    }

    private fun updateUi() {
        pinValue.text = prefs.accessPin
        btnToggleTs.text = if (prefs.tailscaleEnabled) "Pause Tailscale" else "Start Tailscale"
        pairedPhoneLabel.text = if (prefs.paired) {
            "Paired permanently with ${prefs.pairedPhoneName}  •  Built-in Tailscale"
        } else {
            "Not paired yet  •  Tap Pair QR to link your phone"
        }

        val ts = TvSentinelService.instance?.getTailscaleStatus() ?: JSONObject()
        val backend = ts.optString("backendState", "Starting")
        val authUrl = ts.optString("authURL", "")
        val dnsName = ts.optString("dnsName", "")
        val ipsArr = ts.optJSONArray("tailscaleIPs")
        var tsIp = ""
        if (ipsArr != null) {
            for (i in 0 until ipsArr.length()) {
                val candidate = ipsArr.optString(i)
                if (candidate.contains('.')) {
                    tsIp = candidate
                    break
                }
            }
            if (tsIp.isBlank() && ipsArr.length() > 0) tsIp = ipsArr.optString(0)
        }
        val lastError = ts.optString("lastError", "")
        val lastLog = ts.optString("lastLog", "Waiting…")

        val isRunning = backend.equals("Running", ignoreCase = true) && tsIp.isNotBlank()
        val pairUri = if (isRunning) buildPairUri(tsIp, dnsName) else ""

        // Update both Full-Screen Onboarding QR and compact Dashboard QR
        when {
            isRunning -> {
                tsBadge.text = "ONLINE"
                tsBadge.setBackgroundResource(R.drawable.bg_badge_ok)
                tsBadge.setTextColor(Color.parseColor("#34D399"))
                tsHeadline.text = dnsName.ifBlank { prefs.hostname }
                tsDetail.text = "Tailscale IP: $tsIp:${TvSentinelService.PUBLIC_PORT}\nRemote v2 relay: $tsIp:6466"
                showQr(qrImage, qrCaption, pairUri, "Scan to pair permanently", isOnboard = false)

                if (!showingPairedSuccess && (!prefs.paired || forceShowOnboarding)) {
                    val stepText = if (prefs.authKey.isNotBlank()) "READY TO PAIR" else "STEP 2 OF 2  •  PAIR PHONE"
                    onboardStepBadge.text = stepText
                    onboardStepBadge.setBackgroundResource(R.drawable.bg_badge_ok)
                    onboardStepBadge.setTextColor(Color.parseColor("#34D399"))
                    onboardTitle.text = "Scan to connect permanently"
                    onboardSubtitle.text = "Open TvSentinel Phone and tap Scan TV QR Code. Both devices will stay permanently linked over Tailscale."
                    onboardMeta.text = "$tsIp  •  ${dnsName.ifBlank { prefs.hostname }}  •  PIN ${prefs.accessPin}"
                    onboardQrWaitText.text = "TvSentinel Permanent Pair QR"
                    showQr(onboardQrImage, null, pairUri, "", isOnboard = true)
                }
            }
            authUrl.isNotBlank() -> {
                tsBadge.text = "SIGN IN"
                tsBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                tsBadge.setTextColor(Color.parseColor("#FBBF24"))
                tsHeadline.text = "Approve this TV in Tailscale"
                tsDetail.text = "Scan the QR code on your phone to join your tailnet."
                showQr(qrImage, qrCaption, authUrl, "Tailscale login QR", isOnboard = false)

                onboardStepBadge.text = "STEP 1 OF 2  •  TAILSCALE LOGIN"
                onboardStepBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                onboardStepBadge.setTextColor(Color.parseColor("#FBBF24"))
                onboardTitle.text = "Sign in TV to Tailscale"
                onboardSubtitle.text = "Scan this QR with TvSentinel Phone (or phone camera) and tap Approve. This screen will automatically switch to your Pair QR."
                onboardMeta.text = "Waiting for Tailscale approval…"
                onboardQrWaitText.text = "Step 1: Tailscale Sign-In"
                showQr(onboardQrImage, null, authUrl, "", isOnboard = true)
            }
            backend.equals("Stopped", ignoreCase = true) -> {
                tsBadge.text = "PAUSED"
                tsBadge.setBackgroundResource(R.drawable.bg_badge_muted)
                tsBadge.setTextColor(Color.parseColor("#94A3B8"))
                tsHeadline.text = "Embedded Tailscale Paused"
                tsDetail.text = "Press Start Tailscale to reconnect."
                qrImage.setImageDrawable(null)
                qrImage.visibility = View.INVISIBLE
                qrCaption.text = "Tailscale paused"
                lastQrText = ""

                onboardQrImage.visibility = View.INVISIBLE
                onboardQrWaitText.text = "Tailscale is paused"
                onboardMeta.text = "Open Settings to start Tailscale."
                lastOnboardQrText = ""
            }
            else -> {
                tsBadge.text = backend.uppercase()
                tsBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                tsBadge.setTextColor(Color.parseColor("#38BDF8"))
                tsHeadline.text = "Connecting built-in Tailscale…"
                tsDetail.text = if (lastError.isNotBlank()) lastError else "Starting userspace WireGuard node (${prefs.hostname})"
                qrImage.visibility = View.INVISIBLE
                qrCaption.text = "Waiting for Tailscale URL…"

                onboardQrImage.visibility = View.INVISIBLE
                onboardStepBadge.text = "STARTING TAILSCALE…"
                onboardStepBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                onboardStepBadge.setTextColor(Color.parseColor("#38BDF8"))
                onboardQrWaitText.text = "Preparing secure QR…"
                onboardMeta.text = if (lastError.isNotBlank()) "Error: $lastError" else lastLog
            }
        }
        tsLog.text = if (lastError.isNotBlank()) "Error: $lastError" else lastLog

        // Live permission checklist
        setPermBadge(permOverlayBadge, Settings.canDrawOverlays(this), "READY", "ENABLE")
        setPermBadge(permUsageBadge, appMonitor.hasUsageAccess(), "READY", "ENABLE")
        setPermBadge(permNotifBadge, MediaMonitorService.isEnabled(this), "READY", "ENABLE")
        setPermBadge(permAccBadge, TvAccessibilityService.isEnabled(this), "READY", "OPTIONAL")
        setPermBadge(permScreenBadge, ScreenPreviewService.isRunning, "SHARING", "START")
    }

    private fun buildPairUri(tsIp: String, dnsName: String): String {
        val encDns = URLEncoder.encode(dnsName, "UTF-8")
        val encName = URLEncoder.encode(Build.MODEL ?: prefs.hostname, "UTF-8")
        val encToken = URLEncoder.encode(prefs.pairToken, "UTF-8")
        return "tvsentinel://pair?ip=$tsIp&dns=$encDns&port=${TvSentinelService.PUBLIC_PORT}&token=$encToken&pin=${prefs.accessPin}&name=$encName"
    }

    private fun setPermBadge(view: TextView, granted: Boolean, okLabel: String, offLabel: String) {
        view.text = if (granted) okLabel else offLabel
        view.setBackgroundResource(if (granted) R.drawable.bg_badge_ok else R.drawable.bg_badge_warn)
        view.setTextColor(Color.parseColor(if (granted) "#34D399" else "#FBBF24"))
    }

    private fun showQr(
        target: ImageView,
        captionView: TextView?,
        content: String,
        caption: String,
        isOnboard: Boolean
    ) {
        captionView?.text = caption
        val last = if (isOnboard) lastOnboardQrText else lastQrText
        if (content == last) return
        if (isOnboard) lastOnboardQrText = content else lastQrText = content

        try {
            val size = if (isOnboard) 512 else 320
            val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size)
            val dark = Color.parseColor("#0B1120")
            val light = Color.WHITE
            for (y in 0 until size) {
                val rowOffset = y * size
                for (x in 0 until size) {
                    pixels[rowOffset + x] = if (matrix.get(x, y)) dark else light
                }
            }
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            target.setImageBitmap(bmp)
            target.visibility = View.VISIBLE
        } catch (_: Exception) {
        }
    }

    private fun playSuccessChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 260)
            handler.postDelayed({
                try { tone.release() } catch (_: Exception) {}
            }, 420)
        } catch (_: Exception) {
        }
    }

    private fun showAuthKeyDialog() {
        val input = EditText(this).apply {
            hint = "tskey-auth-..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(prefs.authKey)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tailscale Auth Key")
            .setMessage("Optional: paste a reusable or one-time auth key to skip Step 1 login and show only the single Pair QR.")
            .setView(input)
            .setPositiveButton("Save & Connect") { _, _ ->
                prefs.authKey = input.text.toString().trim()
                prefs.tailscaleEnabled = true
                sendServiceAction(TvSentinelService.ACTION_START_TAILSCALE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleScreenPreview() {
        if (ScreenPreviewService.isRunning) {
            val stopIntent = Intent(this, ScreenPreviewService::class.java).apply {
                action = ScreenPreviewService.ACTION_STOP
            }
            startService(stopIntent)
            Toast.makeText(this, "Screen preview stopped", Toast.LENGTH_SHORT).show()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun openOverlaySettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Grant via ADB: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    private fun openSafeSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            Toast.makeText(this, "Settings page hidden on this TV; grant via ADB if needed", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensureServiceRunning() {
        val intent = Intent(this, TvSentinelService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, TvSentinelService::class.java).apply { this.action = action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
