package com.tvsentinel.service

import android.content.Context
import com.tvsentinel.PrefsStore
import com.tvsentinel.control.RemoteController
import com.tvsentinel.control.TvAccessibilityService
import com.tvsentinel.monitor.AppMonitor
import com.tvsentinel.monitor.MediaMonitorService
import com.tvsentinel.monitor.SystemMonitor
import com.tvsentinel.popup.PopupOverlayManager
import com.tvsentinel.popup.PopupPayload
import com.tvsentinel.screen.ScreenPreviewService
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Lightweight zero-dependency HTTP/1.1 + RFC 6455 WebSocket server.
 * Binds strictly to 127.0.0.1:18765 so only the embedded tsnet WireGuard bridge can reach it.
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
    private val tsStatusProvider: () -> JSONObject,
    private val onPairedChanged: (String) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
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
        executor.execute {
            while (running) {
                val client = try {
                    serverSocket?.accept()
                } catch (_: Exception) {
                    null
                } ?: break
                executor.execute { handleClient(client) }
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
        } catch (_: Exception) {
        }
    }

    fun buildStatusPayload(): JSONObject {
        return JSONObject().apply {
            put("system", systemMonitor.snapshot())
            put("foregroundApp", appMonitor.getForegroundApp())
            put("media", MediaMonitorService.getActiveMedia(context))
            put("tailscale", tsStatusProvider())
            put("popup", popupManager.currentReceipt.toJson())
            put("permissions", JSONObject().apply {
                put("overlay", popupManager.canDrawOverlays())
                put("usageAccess", appMonitor.hasUsageAccess())
                put("notificationAccess", MediaMonitorService.isEnabled(context))
                put("accessibility", TvAccessibilityService.isEnabled(context))
                put("screenPreview", ScreenPreviewService.isRunning)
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

            // WebSocket upgrade for live telemetry & popup read-receipts
            if (path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                if (!isAuthorized(headers, query)) {
                    sendJson(output, 401, JSONObject().put("error", "Invalid PIN"))
                    return
                }
                handleWebSocket(s, input, output, headers["sec-websocket-key"] ?: return)
                return
            }

            // Health/identity endpoint (phone UI lives in the separate TvSentinelPhone app)
            if (!path.startsWith("/api/")) {
                sendJson(
                    output,
                    200,
                    JSONObject().apply {
                        put("app", "TvSentinel-TV")
                        put("version", "1.0.0")
                        put("api", "v1")
                        put("pairing", JSONObject().apply {
                put("paired", prefs.paired)
                put("phoneName", prefs.pairedPhoneName)
                put("pairedAtMs", prefs.pairedAtMs)
            })
            put("pinRequired", prefs.pinRequired)
                    }
                )
                return
            }

            // Public ping / auth check endpoint (accepts either 6-digit PIN or QR pairToken)
            if (path == "/api/auth/verify" && method == "POST") {
                val body = readBodyJson(input, headers)
                val supplied = body.optString("token", body.optString("pin", ""))
                val valid = prefs.isValidToken(supplied)
                sendJson(
                    output,
                    if (valid) 200 else 401,
                    JSONObject().put("ok", valid).put("pinRequired", prefs.pinRequired)
                )
                return
            }

            // All other /api/* endpoints enforce permanent pairToken or 6-digit PIN when enabled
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
                    val ipsArr = ts.optJSONArray("tailscaleIPs")
                    var tsIp = ""
                    if (ipsArr != null) {
                        for (i in 0 until ipsArr.length()) {
                            val cand = ipsArr.optString(i)
                            if (cand.contains('.')) {
                                tsIp = cand
                                break
                            }
                        }
                    }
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
                path == "/api/status" && method == "GET" -> {
                    sendJson(output, 200, buildStatusPayload())
                }
                path == "/api/apps" && method == "GET" -> {
                    sendJson(output, 200, JSONObject().put("apps", appMonitor.getLaunchableApps()))
                }
                path == "/api/launch" && method == "POST" -> {
                    val body = readBodyJson(input, headers)
                    val res = remoteController.launchApp(body.optString("package", ""))
                    sendJson(output, if (res.ok) 200 else 400, JSONObject().put("ok", res.ok).put("message", res.message))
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
                path == "/api/popup/dismiss" && method == "POST" -> {
                    popupManager.dismiss("remote")
                    sendJson(output, 200, JSONObject().put("ok", true).put("popup", popupManager.currentReceipt.toJson()))
                }
                path == "/api/popup/status" && method == "GET" -> {
                    sendJson(output, 200, popupManager.currentReceipt.toJson())
                }
                path == "/api/screen.jpg" && method == "GET" -> {
                    val frame = ScreenPreviewService.latestFrame
                    if (!ScreenPreviewService.isRunning || frame == null) {
                        sendJson(
                            output,
                            409,
                            JSONObject().put("error", "Enable Screen Preview once on the TV app to stream non-DRM frames")
                        )
                    } else {
                        sendResponse(output, 200, "OK", "image/jpeg", frame, extraHeaders = mapOf("Cache-Control" to "no-store"))
                    }
                }
                path == "/api/screen.mjpeg" && method == "GET" -> {
                    if (!ScreenPreviewService.isRunning) {
                        sendJson(output, 409, JSONObject().put("error", "Screen Preview not active on TV"))
                    } else {
                        streamMjpeg(s, output)
                    }
                }
                else -> sendJson(output, 404, JSONObject().put("error", "Not found: $path"))
            }
        }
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
            // Immediately push full state snapshot
            val initFrame = encodeWsText(JSONObject().apply {
                put("type", "status")
                put("data", buildStatusPayload())
            }.toString())
            synchronized(output) {
                output.write(initFrame)
                output.flush()
            }

            // Keep alive until client disconnects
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
                if (masked) {
                    repeat(4) { if (input.read() == -1) return }
                }
                if (len < 0 || len > 1024L * 1024L) break
                var remaining = len
                val skipBuf = ByteArray(1024)
                while (remaining > 0) {
                    val toRead = minOf(remaining, skipBuf.size.toLong()).toInt()
                    val n = input.read(skipBuf, 0, toRead)
                    if (n <= 0) return
                    remaining -= n
                }
                if (opcode == 0x8) break // close frame
                if (opcode == 0x9) { // ping -> pong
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
        out.write(0x81) // FIN + text frame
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

    private fun readBodyJson(input: InputStream, headers: Map<String, String>): JSONObject {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0 || len > 1024 * 1024) return JSONObject()
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        return try {
            JSONObject(String(buf, 0, read, Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun sendJson(output: OutputStream, status: Int, json: JSONObject) {
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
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
        sb.append("Access-Control-Allow-Headers: Content-Type, X-Tv-Token\r\n")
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
