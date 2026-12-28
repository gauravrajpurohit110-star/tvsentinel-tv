package com.tvsentinel

import android.content.Context
import android.os.Build
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("tvsentinel_prefs", Context.MODE_PRIVATE)
    private val rng = SecureRandom()

    var accessPin: String
        get() {
            val existing = prefs.getString(KEY_PIN, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = generatePin()
            prefs.edit().putString(KEY_PIN, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_PIN, value.trim()).apply()
        }

    /** Long-lived random token encoded in the pairing QR for permanent passwordless reconnect. */
    var pairToken: String
        get() {
            val existing = prefs.getString(KEY_PAIR_TOKEN, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = generateToken()
            prefs.edit().putString(KEY_PAIR_TOKEN, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_PAIR_TOKEN, value.trim()).apply()
        }

    var paired: Boolean
        get() = prefs.getBoolean(KEY_PAIRED, false)
        set(value) = prefs.edit().putBoolean(KEY_PAIRED, value).apply()

    var pairedPhoneName: String
        get() = prefs.getString(KEY_PAIRED_PHONE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PAIRED_PHONE_NAME, value.trim()).apply()

    var pairedAtMs: Long
        get() = prefs.getLong(KEY_PAIRED_AT_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_PAIRED_AT_MS, value).apply()

    var pinRequired: Boolean
        get() = prefs.getBoolean(KEY_PIN_REQUIRED, true)
        set(value) = prefs.edit().putBoolean(KEY_PIN_REQUIRED, value).apply()

    var hostname: String
        get() = prefs.getString(KEY_HOSTNAME, null)?.takeIf { it.isNotBlank() }
            ?: defaultHostname()
        set(value) = prefs.edit().putString(KEY_HOSTNAME, sanitizeHostname(value)).apply()

    var authKey: String
        get() = prefs.getString(KEY_AUTH_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_AUTH_KEY, value.trim()).apply()

    var tailscaleEnabled: Boolean
        get() = prefs.getBoolean(KEY_TS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TS_ENABLED, value).apply()

    var allowLanAccess: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_LAN, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_LAN, value).apply()

    var bedtimeTargetMs: Long
        get() = prefs.getLong(KEY_BEDTIME_TARGET_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_BEDTIME_TARGET_MS, value).apply()

    var bedtimeSleepAction: Boolean
        get() = prefs.getBoolean(KEY_BEDTIME_SLEEP, true)
        set(value) = prefs.edit().putBoolean(KEY_BEDTIME_SLEEP, value).apply()

    var lastSharedUrl: String
        get() = prefs.getString(KEY_LAST_SHARED_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SHARED_URL, value.trim()).apply()

    var lastSharedTitle: String
        get() = prefs.getString(KEY_LAST_SHARED_TITLE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SHARED_TITLE, value.trim()).apply()

    fun isValidToken(supplied: String): Boolean {
        if (!pinRequired) return true
        val candidate = supplied.trim()
        if (candidate.isEmpty()) return false
        return constantTimeEquals(candidate, pairToken) || constantTimeEquals(candidate, accessPin)
    }

    fun markPaired(phoneName: String) {
        val cleanName = phoneName.trim().ifBlank { "Paired Phone" }
        prefs.edit()
            .putBoolean(KEY_PAIRED, true)
            .putString(KEY_PAIRED_PHONE_NAME, cleanName)
            .putLong(KEY_PAIRED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    fun resetPairing() {
        prefs.edit()
            .putBoolean(KEY_PAIRED, false)
            .putString(KEY_PAIRED_PHONE_NAME, "")
            .putLong(KEY_PAIRED_AT_MS, 0L)
            .putString(KEY_PAIR_TOKEN, generateToken())
            .putString(KEY_PIN, generatePin())
            .apply()
    }

    fun regeneratePin(): String {
        val pin = generatePin()
        accessPin = pin
        return pin
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun generatePin(): String {
        val num = rng.nextInt(900000) + 100000
        return num.toString()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        rng.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun defaultHostname(): String {
        val model = Build.MODEL ?: "android-tv"
        return sanitizeHostname(model).ifBlank { "living-room-tv" }
    }

    private fun sanitizeHostname(raw: String): String {
        val clean = raw.lowercase()
            .replace(Regex("[^a-z0-9-]+"), "-")
            .trim('-')
            .take(32)
        return clean.ifBlank { "living-room-tv" }
    }

    companion object {
        private const val KEY_PIN = "access_pin"
        private const val KEY_PAIR_TOKEN = "pair_token"
        private const val KEY_PAIRED = "is_paired"
        private const val KEY_PAIRED_PHONE_NAME = "paired_phone_name"
        private const val KEY_PAIRED_AT_MS = "paired_at_ms"
        private const val KEY_PIN_REQUIRED = "pin_required"
        private const val KEY_HOSTNAME = "ts_hostname"
        private const val KEY_AUTH_KEY = "ts_auth_key"
        private const val KEY_TS_ENABLED = "ts_enabled"
        private const val KEY_ALLOW_LAN = "allow_lan"
        private const val KEY_BEDTIME_TARGET_MS = "bedtime_target_ms"
        private const val KEY_BEDTIME_SLEEP = "bedtime_sleep"
        private const val KEY_LAST_SHARED_URL = "last_shared_url"
        private const val KEY_LAST_SHARED_TITLE = "last_shared_title"
    }
}
