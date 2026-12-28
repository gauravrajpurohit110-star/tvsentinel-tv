package com.tvsentinel.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.tvsentinel.PrefsStore
import com.tvsentinel.cast.StreamPlayerActivity
import com.tvsentinel.control.RemoteController
import com.tvsentinel.control.TvAccessibilityService
import com.tvsentinel.monitor.AppMonitor
import com.tvsentinel.monitor.MediaMonitorService
import com.tvsentinel.monitor.SystemMonitor
import com.tvsentinel.popup.PopupOverlayManager
import com.tvsentinel.popup.PopupPayload
import com.tvsentinel.screen.ScreenPreviewService
import com.tvsentinel.timer.BedtimeTimerManager
import com.tvsentinel.voice.VoicePlayerManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Lightweight zero-dependency HTTP/1.1 + RFC 6455 WebSocket server.
 * Uses a bounded thread pool so burst traffic can never exhaust threads on a 934 MB RAM TV.
 */
class LocalApiServer(
    private val context: Context,
    private val prefs: PrefsStore,
    private val port: Int,
    private val bindAllInterfaces: Boolean,
    private val systemMonitor: SystemMonitor,
    private val appMonitor: AppMonitor,
    private val remoteController: RemoteController,
    private val popupManager: PopupOverlayManager,
    private val voiceManager: VoicePlayerManager,
    private val timerManager: BedtimeTimerManager,
    private val tsStatusProvider: () -> JSONObject,
    private val onPairedChanged: (String) -> Unit
) {
    // Bounded pool (max 10 concurrent sockets) prevents thread leaks on low-RAM TVs
    private val executor = ThreadPoolExecutor(
        2, 10, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(24),
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val acceptExecutor = Executors.newSingleThreadExecutor()
    private val broadcastExecutor = Executors.newSingleThreadExecutor()
    private val wsClients = CopyOnWriteArrayList<OutputStream>()
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    fun hasWsClients(): Boolean = wsClients.isNotEmpty()

    fun start() {
        if (running) return
        running = true
        val bindAddr = if (bindAllInterfaces) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("127.0.0.1")
        }
        serverSocket = ServerSocket(port, 32, bindAddr)
        acceptExecutor.execute {
            while (running) {
                val client = try { serverSocket?.accept() } catch (_: Exception) { null } ?: break
                try {
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    try { client.close() } catch (_: Exception) {}
                }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        for (out in wsClients) {
            try { out.close() } catch (_: Exception) {}
        }
        wsClients.clear()
        broadcastExecutor.shutdownNow()
        acceptExecutor.shutdownNow()
        executor.shutdownNow()
    }

    fun broadcastJson(type: String, data: JSONObject) {
        if (!running || wsClients.isEmpty()) return
        val frame = encodeWsText(JSONObject().apply {
            put("type", type)
            put("data", data)
        }.toString())
        try {
            broadcastExecutor.execute {
                for (out in wsClients) {
                    try {
                        synchronized(out) {
                            out.write(frame)
                            out.flush()
                        }
                    } catch (_: Exception) {
                        wsClients.remove(out)
                        try { out.close() } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun buildStatusPayload(): JSONObject {
        val fg = appMonitor.getForegroundApp()
        val fgPkg = fg.optString("package", "")
        return JSONObject().apply {
            put("system", systemMonitor.snapshot())
            put("foregroundApp", fg)
            put("media", MediaMonitorService.getActiveMedia(context, fgPkg))
            put("tailscale", tsStatusProvider())
            put("popup", popupManager.currentReceipt.toJson())
            put("voice", voiceManager.lastStatus)
            put("timer", timerManager.statusJson())
            put("cast", StreamPlayerActivity.castStatus)
            put("permissions", JSONObject().apply {
                put("overlay", popupManager.canDrawOverlays())
                put("usageAccess", appMonitor.hasUsageAccess())
                put("notificationAccess", MediaMonitorService.isEnabled(context))
                put("accessibility", TvAccessibilityService.isEnabled(context))
                put("screenPreview", ScreenPreviewService.isRunning || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && TvAccessibilityService.isEnabled(context)))
            })
            put("pairing", JSONObject().apply {
                put("paired", prefs.paired)
                put("phoneName", prefs.pairedPhoneName)
                put("pairedAtMs", prefs.pairedAtMs)
            })
            put("pinRequired", prefs.pinRequired)
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())

            val reqLine = readLineAscii(input) ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]

            val headers = HashMap<String, String>()
            while (headers.size < 64) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) parseQuery(fullTarget.substring(qIdx + 1)) else emptyMap()

            if (method == "OPTIONS") {
                sendResponse(output, 204, "No Content", "text/plain", ByteArray(0))
                return
            }

            if (path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                if (!isAuthorized(headers, query)) {
                    sendJson(output, 401, JSONObject().put("error", "Invalid pairing token or PIN"))
                    return
                }
                handleWebSocket(s, input, output, headers["sec-websocket-key"] ?: return)
                return
            }

            if (!path.startsWith("/api/")) {
                sendJson(output, 200, JSONObject().apply {
                    put("app", "TvSentinel-TV")
                    put("version", "2.0.0")
                    put("api", "v2")
                    put("pinRequired", prefs.pinRequired)
                })
                return
            }

            if (path == "/api/auth/verify" && method == "POST") {
                val body = readBodyJson(input, headers)
                val supplied = body.optString("token", body.optString("pin", ""))
                val valid = prefs.isValidToken(supplied)
                sendJson(output, if (valid) 200 else 401, JSONObject().put("ok", valid).put("pinRequired", prefs.pinRequired))
                return
            }

            if (!isAuthorized(headers, query)) {
                sendJson(output, 401, JSONObject().put("error", "Invalid pairing token or PIN"))
                return
            }

            when {
                path == "/api/pair/confirm" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val phoneName = body.optString("phoneName", "Android Phone").trim().take(48)
                    prefs.markPaired(phoneName)
                    val ts = tsStatusProvider()
                    val tsIp = extractIpv4(ts)
                    val resp = JSONObject().apply {
                        put("ok", true)
                        put("tvName", android.os.Build.MODEL ?: prefs.hostname)
                        put("hostname", prefs.hostname)
                        put("dnsName", ts.optString("dnsName", ""))
                        put("tailscaleIp", tsIp)
                        put("port", TvSentinelService.PUBLIC_PORT)
                        put("pairToken", prefs.pairToken)
                        put("pairedPhoneName", prefs.pairedPhoneName)
                    }
                    onPairedChanged(prefs.pairedPhoneName)
                    broadcastJson("paired", resp)
                    sendJson(output, 200, resp)
                }
                path == "/api/status" && method == "GET" -> sendJson(output, 200, buildStatusPayload())
                path == "/api/usage/today" && method == "GET" -> sendJson(output, 200, appMonitor.getDailyUsageReport())
                path == "/api/apps" && method == "GET" -> sendJson(output, 200, JSONObject().put("apps", appMonitor.getLaunchableApps()))
                path == "/api/launch" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val res = remoteController.launchApp(body.optString("package", ""))
                    sendJson(output, if (res.ok) 200 else 400, JSONObject().put("ok", res.ok).put("message", res.message))
                }
                path == "/api/open-url" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val url = body.optString("url", "").trim()
                    val res = openUrlOnTv(url)
                    sendJson(output, if (res.first) 200 else 400, JSONObject().put("ok", res.first).put("message", res.second).put("url", url))
                }
                path == "/api/volume" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val res = when {
                        body.has("level") -> remoteController.setVolumePercent(body.optInt("level", 30))
                        body.has("delta") -> remoteController.stepVolume(body.optInt("delta", 0))
                        body.has("mute") -> remoteController.setMute(body.optBoolean("mute"))
                        else -> remoteController.setMute(null)
                    }
                    sendJson(output, 200, JSONObject().put("ok", res.ok).put("message", res.message).put("system", systemMonitor.snapshot()))
                }
                path == "/api/key" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val res = remoteController.sendKey(body.optString("key", ""))
                    sendJson(output, if (res.ok) 200 else 400, JSONObject().put("ok", res.ok).put("message", res.message))
                }
                path == "/api/popup" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val msg = body.optString("message", "").trim()
                    if (msg.isEmpty()) {
                        sendJson(output, 400, JSONObject().put("error", "Message cannot be empty"))
                        return
                    }
                    val payload = PopupPayload(
                        type = "message",
                        title = body.optString("title", "").trim(),
                        message = msg,
                        mode = if (body.optString("mode") == "banner") "banner" else "sticky",
                        durationSec = body.optInt("durationSec", 10).coerceIn(3, 120),
                        chime = body.optBoolean("chime", true),
                        tts = body.optBoolean("tts", false)
                    )
                    val receipt = popupManager.show(payload)
                    sendJson(output, 200, JSONObject().put("ok", true).put("popup", receipt.toJson()))
                }
                path == "/api/question" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val q = body.optString("question", "").trim()
                    val optsJson = body.optJSONArray("options")
                    val opts = ArrayList<String>()
                    if (optsJson != null) {
                        for (i in 0 until optsJson.length()) {
                            val o = optsJson.optString(i).trim()
                            if (o.isNotBlank()) opts.add(o)
                        }
                    }
                    if (q.isEmpty() || opts.size < 2) {
                        sendJson(output, 400, JSONObject().put("error", "Question and at least 2 options required"))
                        return
                    }
                    val payload = PopupPayload(
                        type = "question",
                        title = body.optString("title", "Quick Question").trim(),
                        message = q,
                        options = opts.take(5),
                        mode = "sticky",
                        chime = body.optBoolean("chime", true),
                        tts = body.optBoolean("tts", false)
                    )
                    val receipt = popupManager.show(payload)
                    sendJson(output, 200, JSONObject().put("ok", true).put("popup", receipt.toJson()))
                }
                path == "/api/popup/dismiss" && method == "POST" -> {
                    popupManager.dismiss("remote")
                    sendJson(output, 200, JSONObject().put("ok", true).put("popup", popupManager.currentReceipt.toJson()))
                }
                path == "/api/popup/status" && method == "GET" -> sendJson(output, 200, popupManager.currentReceipt.toJson())
                path == "/api/voice" && method == "POST" -> {
                    val audioBytes = readBodyBytes(input, headers, maxBytes = 2 * 1024 * 1024)
                    if (audioBytes.isEmpty()) {
                        sendJson(output, 400, JSONObject().put("error", "Empty or oversized voice clip (max 2 MB / ~60s)"))
                        return
                    }
                    val sender = headers["x-voice-sender"]?.take(40) ?: "Phone"
                    val id = headers["x-voice-id"]?.take(64) ?: UUID.randomUUID().toString()
                    val status = voiceManager.playFromRam(id, sender, audioBytes)
                    sendJson(output, 200, JSONObject().put("ok", true).put("voice", status))
                }
                path == "/api/voice/stop" && method == "POST" -> {
                    voiceManager.stop()
                    sendJson(output, 200, JSONObject().put("ok", true))
                }
                path == "/api/timer" && method == "GET" -> sendJson(output, 200, timerManager.statusJson())
                path == "/api/timer" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val sleepAfter = body.optBoolean("sleepAction", true)
                    val st = when {
                        body.has("targetAtMs") && body.optLong("targetAtMs") > 0L ->
                            timerManager.setTargetEpoch(body.optLong("targetAtMs"), sleepAfter)
                        else ->
                            timerManager.setCountdownMinutes(body.optInt("minutes", 30), sleepAfter)
                    }
                    sendJson(output, 200, JSONObject().put("ok", true).put("timer", st))
                }
                path == "/api/timer/cancel" && method == "POST" -> {
                    sendJson(output, 200, JSONObject().put("ok", true).put("timer", timerManager.cancel()))
                }
                path == "/api/cast/stream" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val url = body.optString("url", "").trim()
                    val mime = body.optString("mimeType", "video/mp4").trim()
                    val title = body.optString("title", "Shared Media").trim()
                    if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                        sendJson(output, 400, JSONObject().put("error", "Valid stream URL required"))
                        return
                    }
                    val intent = Intent(context, StreamPlayerActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra(StreamPlayerActivity.EXTRA_URL, url)
                        putExtra(StreamPlayerActivity.EXTRA_MIME, mime)
                        putExtra(StreamPlayerActivity.EXTRA_TITLE, title)
                    }
                    try {
                        context.startActivity(intent)
                        sendJson(output, 200, JSONObject().put("ok", true).put("cast", StreamPlayerActivity.castStatus))
                    } catch (e: Exception) {
                        sendJson(output, 500, JSONObject().put("error", "Cannot start player: ${e.message}"))
                    }
                }
                path == "/api/cast/stop" && method == "POST" -> {
                    StreamPlayerActivity.stopActive()
                    sendJson(output, 200, JSONObject().put("ok", true))
                }
                path == "/api/screen.jpg" && method == "GET" -> {
                    // 1) Try active MediaProjection frame if fresh
                    val mpFrame = ScreenPreviewService.latestFrame
                    val mpFresh = ScreenPreviewService.isRunning && mpFrame != null &&
                        (System.currentTimeMillis() - ScreenPreviewService.latestFrameAtMs < 4000L)
                    if (mpFresh && mpFrame != null) {
                        ScreenPreviewService.markViewerActive()
                        sendResponse(output, 200, "OK", "image/jpeg", mpFrame, mapOf("Cache-Control" to "no-store", "X-Preview-Source" to "media_projection"))
                        return
                    }
                    // 2) Zero-consent Android 11+ AccessibilityService.takeScreenshot fallback (survives reboots & works on static screens!)
                    val acc = TvAccessibilityService.instance
                    if (acc != null) {
                        val (shot, err) = acc.captureScreenshotJpeg(maxWidth = 960, quality = 68)
                        if (shot != null) {
                            sendResponse(output, 200, "OK", "image/jpeg", shot, mapOf("Cache-Control" to "no-store", "X-Preview-Source" to "accessibility"))
                            return
                        }
                        sendJson(output, 409, JSONObject().put("error", err.ifBlank { "Unable to capture screen" }))
                        return
                    }
                    sendJson(output, 409, JSONObject().put("error", "Enable TvSentinel Accessibility (Android 11+) or start Screen Preview on TV"))
                }
                path == "/api/screen.mjpeg" && method == "GET" -> {
                    if (!ScreenPreviewService.isRunning) {
                        sendJson(output, 409, JSONObject().put("error", "Screen Preview service not active on TV"))
                    } else {
                        streamMjpeg(s, output)
                    }
                }
                else -> sendJson(output, 404, JSONObject().put("error", "Not found: $path"))
            }
        }
    }

    private fun openUrlOnTv(url: String): Pair<Boolean, String> {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return false to "Only http/https URLs supported"
        }
        val uri = try { Uri.parse(url) } catch (_: Exception) { return false to "Invalid URL" }
        prefs.lastSharedUrl = url
        val lower = url.lowercase()
        val isYt = lower.contains("youtube.com") || lower.contains("youtu.be")
        val pm = context.packageManager

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (isYt) {
                val ytPkg = listOf(
                    "com.google.android.youtube.tv",
                    "com.liskovsoft.smarttubetv.beta",
                    "com.liskovsoft.smarttubetv",
                    "org.smarttube.beta",
                    "org.smarttube.stable"
                ).firstOrNull { pkg ->
                    try { pm.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }
                }
                if (ytPkg != null) `package` = ytPkg
            }
        }
        return try {
            context.startActivity(intent)
            true to "Opened on TV"
        } catch (_: Exception) {
            // Retry without explicit package in case OEM uses another YouTube handler
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true to "Opened on TV"
            } catch (e: Exception) {
                false to "No app on TV can open this link: ${e.message}"
            }
        }
    }

    private fun extractIpv4(ts: JSONObject): String {
        val ipsArr = ts.optJSONArray("tailscaleIPs") ?: return ""
        for (i in 0 until ipsArr.length()) {
            val cand = ipsArr.optString(i)
            if (cand.contains('.')) return cand
        }
        return if (ipsArr.length() > 0) ipsArr.optString(0) else ""
    }

    private fun isAuthorized(headers: Map<String, String>, query: Map<String, String>): Boolean {
        val token = headers["x-tv-token"] ?: query["token"] ?: ""
        return prefs.isValidToken(token)
    }

    private fun streamMjpeg(socket: Socket, output: OutputStream) {
        socket.soTimeout = 0
        val boundary = "frameboundary"
        val hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(Charsets.US_ASCII))
        output.flush()

        var lastSent = 0L
        while (running && ScreenPreviewService.isRunning) {
            ScreenPreviewService.markViewerActive()
            val frame = ScreenPreviewService.latestFrame
            val ts = ScreenPreviewService.latestFrameAtMs
            if (frame != null && ts != lastSent) {
                lastSent = ts
                val partHdr = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n"
                try {
                    output.write(partHdr.toByteArray(Charsets.US_ASCII))
                    output.write(frame)
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                } catch (_: Exception) {
                    break
                }
            }
            try { Thread.sleep(250) } catch (_: Exception) { break }
        }
    }

    private fun handleWebSocket(socket: Socket, input: InputStream, output: OutputStream, wsKey: String) {
        socket.soTimeout = 0
        val acceptRaw = MessageDigest.getInstance("SHA-1")
            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        val accept = Base64.getEncoder().encodeToString(acceptRaw)

        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()

        wsClients.add(output)
        try {
            val initFrame = encodeWsText(JSONObject().apply {
                put("type", "status")
                put("data", buildStatusPayload())
            }.toString())
            synchronized(output) {
                output.write(initFrame)
                output.flush()
            }

            while (running) {
                val b0 = input.read()
                if (b0 == -1) break
                val opcode = b0 and 0x0F
                val b1 = input.read()
                if (b1 == -1) break
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    len = ((input.read() shl 8) or input.read()).toLong()
                } else if (len == 127L) {
                    var l = 0L
                    repeat(8) { l = (l shl 8) or (input.read().toLong() and 0xFF) }
                    len = l
                }
                if (masked) repeat(4) { if (input.read() == -1) return }
                if (len < 0 || len > 1024L * 1024L) break
                var remaining = len
                val skipBuf = ByteArray(1024)
                while (remaining > 0) {
                    val toRead = minOf(remaining, skipBuf.size.toLong()).toInt()
                    val n = input.read(skipBuf, 0, toRead)
                    if (n <= 0) return
                    remaining -= n
                }
                if (opcode == 0x8) break
                if (opcode == 0x9) {
                    synchronized(output) {
                        output.write(byteArrayOf(0x8A.toByte(), 0x00))
                        output.flush()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            wsClients.remove(output)
        }
    }

    private fun encodeWsText(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(0x81)
        when {
            payload.size <= 125 -> out.write(payload.size)
            payload.size <= 65535 -> {
                out.write(126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(127)
                val l = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((l shr (i * 8)) and 0xFF).toInt())
            }
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun readBodyBytes(input: InputStream, headers: Map<String, String>, maxBytes: Int): ByteArray {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0 || len > maxBytes) return ByteArray(0)
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        return if (read == len) buf else buf.copyOf(read)
    }

    private fun readBodyJson(input: InputStream, headers: Map<String, String>): JSONObject {
        val bytes = readBodyBytes(input, headers, maxBytes = 1024 * 1024)
        if (bytes.isEmpty()) return JSONObject()
        return try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
    }

    private fun sendJson(output: OutputStream, status: Int, json: JSONObject) {
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        sendResponse(output, status, statusText, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(
        output: OutputStream,
        status: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, X-Tv-Token, X-Voice-Sender, X-Voice-Id\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        extraHeaders.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun readLineAscii(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (out.size() < 8192) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("US-ASCII")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("US-ASCII")
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }
}
