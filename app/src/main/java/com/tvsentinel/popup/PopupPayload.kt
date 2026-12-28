package com.tvsentinel.popup

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PopupPayload(
    val id: String = UUID.randomUUID().toString(),
    val type: String = "message", // "message" or "question"
    val title: String,
    val message: String,
    val options: List<String> = emptyList(),
    val mode: String = "sticky", // "sticky" (OK button required) or "banner" (auto-hide)
    val durationSec: Int = 10,
    val chime: Boolean = true,
    val tts: Boolean = false,
    val sentAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("title", title)
        put("message", message)
        put("options", JSONArray(options))
        put("mode", mode)
        put("durationSec", durationSec)
        put("chime", chime)
        put("tts", tts)
        put("sentAtMs", sentAtMs)
    }
}

data class PopupReceipt(
    val id: String = "",
    val type: String = "message",
    val active: Boolean = false,
    val title: String = "",
    val message: String = "",
    val options: List<String> = emptyList(),
    val mode: String = "sticky",
    val sentAtMs: Long = 0L,
    val dismissedAtMs: Long = 0L,
    val dismissedBy: String = "", // "ok", "back", "remote", "timeout", "answer", "skipped"
    val selectedIndex: Int = -1,
    val selectedText: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("active", active)
        put("title", title)
        put("message", message)
        put("options", JSONArray(options))
        put("mode", mode)
        put("sentAtMs", sentAtMs)
        put("dismissedAtMs", dismissedAtMs)
        put("dismissedBy", dismissedBy)
        put("selectedIndex", selectedIndex)
        put("selectedText", selectedText)
    }
}
