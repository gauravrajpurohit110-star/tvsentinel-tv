package com.tvsentinel.popup

import org.json.JSONObject
import java.util.UUID

data class PopupPayload(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val message: String,
    val mode: String = "sticky", // "sticky" (OK button required) or "banner" (auto-hide)
    val durationSec: Int = 10,
    val chime: Boolean = true,
    val tts: Boolean = false,
    val sentAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("message", message)
        put("mode", mode)
        put("durationSec", durationSec)
        put("chime", chime)
        put("tts", tts)
        put("sentAtMs", sentAtMs)
    }
}

data class PopupReceipt(
    val id: String = "",
    val active: Boolean = false,
    val title: String = "",
    val message: String = "",
    val mode: String = "sticky",
    val sentAtMs: Long = 0L,
    val dismissedAtMs: Long = 0L,
    val dismissedBy: String = "" // "ok", "back", "remote", "timeout", "replaced"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("active", active)
        put("title", title)
        put("message", message)
        put("mode", mode)
        put("sentAtMs", sentAtMs)
        put("dismissedAtMs", dismissedAtMs)
        put("dismissedBy", dismissedBy)
    }
}
