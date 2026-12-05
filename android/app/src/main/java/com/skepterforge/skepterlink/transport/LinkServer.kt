package com.skepterforge.skepterlink.transport

import android.content.Context
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import com.skepterforge.skepterlink.store.LinkStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local transport: minimal embedded HTTP server (plain ServerSocket, no
 * third-party dependency) on port 53319, plus NSD/mDNS service
 * _skepterlink._tcp. LocalSend-compatible subset: register/announce +
 * send/receive files via REST, chunked streaming so big videos do not blow
 * the 4 GB RAM on the OPPO.
 *
 * Endpoints (all plain HTTP on the local network only, pairing PIN + stored
 * peer fingerprint gate writes):
 *   GET  /            PWA page (assets/pwa.html)
 *   GET  /info        {name, version, port, fingerprint}
 *   GET  /ping        {"ok":true}
 *   GET  /battery     own battery {level, charging}
 *   POST /battery     peer reports its battery
 *   POST /clipboard   {"text": "..."}  (PIN required)
 *   GET  /clipboard   last received clipboard text
 *   POST /link        {"url": "...", "title": "..."}  (PIN required)
 *   POST /note        {"text": "..."}  (PIN required)
 *   POST /ring        ring this phone  (PIN required)
 *   POST /sms         {"from": "...", "body": "..."}  (PIN required, one-way)
 *   POST /files       raw body, X-Filename header, streamed to disk (PIN required)
 *   GET  /files       list received files
 *   GET  /files/<name>  download a received file
 */
class LinkServer(private val context: Context, private val store: LinkStore) {

    companion object { const val PORT = 53319 }

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO)

    var onClipboard: ((String) -> Unit)? = null
    var onLink: ((String, String?) -> Unit)? = null
    var onNote: ((String) -> Unit)? = null
    var onSms: ((String, String) -> Unit)? = null
    var onFile: ((String, Long) -> Unit)? = null
    var onRing: (() -> Unit)? = null
    var onPeerBattery: ((Int, Boolean) -> Unit)? = null

    val isRunning: Boolean get() = running.get()

    fun localIp(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        } catch (_: Exception) { null }
    }

    fun start() {
        if (running.get()) return
        running.set(true)
        acceptThread = Thread({
            try {
                serverSocket = ServerSocket(PORT)
                while (running.get()) {
                    val socket = serverSocket?.accept() ?: break
                    scope.launch { handle(socket) }
                }
            } catch (_: Exception) {
                // Socket closed on stop.
            }
        }, "skepterlink-server").also { it.start() }
        registerNsd()
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        try { registrationListener?.let { nsdManager?.unregisterService(it) } } catch (_: Exception) {}
        registrationListener = null
    }

    private fun registerNsd() {
        try {
            nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "Skepter Link"
                serviceType = "_skepterlink._tcp."
                port = PORT
            }
            registrationListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo) {}
                override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(si: NsdServiceInfo) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
            }
            nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (_: Exception) {
            // NSD is best-effort; manual IP + QR still work.
        }
    }

    // --- HTTP handling ---

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 120_000
            val input = BufferedInputStream(socket.getInputStream())
            val out = BufferedOutputStream(socket.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawPath = parts[1]
            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[key] = value
                    if (key == "content-length") contentLength = value.toIntOrNull() ?: 0
                }
            }
            val path = rawPath.substringBefore('?')
            val query = rawPath.substringAfter('?', "")
            val pinOk = headers["x-skepter-pin"] == store.pairPin ||
                headers["x-skepter-fingerprint"] == store.peerFingerprint
            when {
                method == "GET" && path == "/" -> servePwa(out)
                method == "GET" && path == "/info" -> sendJson(out, 200, JSONObject().apply {
                    put("name", "Skepter Link")
                    put("version", "1.0")
                    put("port", PORT)
                    put("fingerprint", store.deviceFingerprint)
                }.toString())
                method == "GET" && path == "/ping" -> sendJson(out, 200, """{"ok":true}""")
                method == "GET" && path == "/battery" -> sendJson(out, 200, batteryJson())
                method == "POST" && path == "/battery" -> {
                    val body = readBody(input, contentLength)
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    if (json != null) {
                        val level = json.optInt("level", -1)
                        val charging = json.optBoolean("charging", false)
                        store.peerBattery = level
                        store.peerBatteryCharging = charging
                        store.peerLastSeen = System.currentTimeMillis()
                        onPeerBattery?.invoke(level, charging)
                    }
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "GET" && path == "/clipboard" -> sendJson(out, 200, JSONObject().apply {
                    put("text", store.lastClipboard ?: "")
                }.toString())
                method == "POST" && path == "/clipboard" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    val body = readBody(input, contentLength)
                    val text = runCatching { JSONObject(body).optString("text", "") }.getOrNull() ?: body
                    store.lastClipboard = text
                    onClipboard?.invoke(text)
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "POST" && path == "/link" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    val body = readBody(input, contentLength)
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val url = json?.optString("url", "") ?: ""
                    val title = json?.optString("title", null)
                    if (url.isNotBlank()) { store.addLink(url, title); onLink?.invoke(url, title) }
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "POST" && path == "/note" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    val body = readBody(input, contentLength)
                    val text = runCatching { JSONObject(body).optString("text", "") }.getOrNull() ?: body
                    if (text.isNotBlank()) { store.addNote(text); onNote?.invoke(text) }
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "POST" && path == "/ring" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    onRing?.invoke()
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "POST" && path == "/sms" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    val body = readBody(input, contentLength)
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val from = json?.optString("from", "Unknown") ?: "Unknown"
                    val text = json?.optString("body", "") ?: ""
                    if (text.isNotBlank()) { store.addSms(from, text); onSms?.invoke(from, text) }
                    sendJson(out, 200, """{"ok":true}""")
                }
                method == "POST" && path == "/files" -> {
                    if (!pinOk) { sendJson(out, 403, """{"error":"bad pin"}"""); return }
                    val filename = headers["x-filename"]?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.replace("/", "_")?.takeIf { it.isNotBlank() } ?: "file-${System.currentTimeMillis()}"
                    val dest = File(receivedDir(), filename)
                    var total = 0L
                    FileOutputStream(dest).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        var remaining = contentLength.toLong()
                        while (remaining > 0) {
                            val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (read <= 0) break
                            fos.write(buf, 0, read)
                            total += read
                            remaining -= read
                        }
                    }
                    onFile?.invoke(filename, total)
                    sendJson(out, 200, JSONObject().apply {
                        put("ok", true); put("name", filename); put("size", total)
                    }.toString())
                }
                method == "GET" && path == "/files" -> {
                    val files = receivedDir().listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
                    val arr = org.json.JSONArray()
                    files.forEach { f -> arr.put(JSONObject().apply {
                        put("name", f.name); put("size", f.length()); put("modified", f.lastModified())
                    }) }
                    sendJson(out, 200, arr.toString())
                }
                method == "GET" && path.startsWith("/files/") -> {
                    val name = URLDecoder.decode(path.removePrefix("/files/"), "UTF-8").replace("/", "_")
                    val file = File(receivedDir(), name)
                    if (!file.exists()) { sendJson(out, 404, """{"error":"not found"}"""); return }
                    sendFile(out, file)
                }
                else -> sendJson(out, 404, """{"error":"not found"}""")
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    fun receivedDir(): File = File(context.getExternalFilesDir(null), "received").also { it.mkdirs() }

    fun batteryJson(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        return JSONObject().apply {
            put("level", level)
            put("charging", charging)
        }.toString()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var c: Int
        while (input.read().also { c = it } != -1) {
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        if (c == -1 && sb.isEmpty()) return null
        return sb.toString()
    }

    private fun readBody(input: BufferedInputStream, length: Int): String {
        if (length <= 0) return ""
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val r = input.read(bytes, read, length - read)
            if (r <= 0) break
            read += r
        }
        return String(bytes, 0, read, Charsets.UTF_8)
    }

    private fun sendJson(out: BufferedOutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
    }

    private fun sendFile(out: BufferedOutputStream, file: File) {
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"${file.name}\"\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (fis.read(buf).also { n = it } > 0) out.write(buf, 0, n)
        }
    }

    private fun servePwa(out: BufferedOutputStream) {
        val html = try {
            context.assets.open("pwa.html").bufferedReader().readText()
        } catch (_: Exception) {
            "<html><body><h1>Skepter Link</h1><p>PWA page missing.</p></body></html>"
        }
        val bytes = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
    }

    /** Play the default ringtone once (used when a ring request arrives). */
    fun playRing(context: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val player = MediaPlayer.create(context, uri)
            player?.setOnCompletionListener { it.release() }
            player?.start()
        } catch (_: Exception) {
        }
    }
}
