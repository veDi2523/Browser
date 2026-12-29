package com.rustybrowser.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Clean-room companion client for Ghost Downloader 3 (protocol v2).
 *
 * - Talks strictly to `127.0.0.1` over pure-stdlib RFC 6455 WebSocket frames
 *   (no extra Maven dependencies, no GPL-3.0 code bundled).
 * - Uses Rust core (`NativeBridge`) to build all protocol v2 JSON messages and
 *   keep `pairToken` inside Rust.
 * - Never logs `pairToken`, cookies, or request headers.
 * - Falls back cleanly to Android `Intent` handoff when RPC is unreachable or unpaired.
 */
object GhostDownloaderClient {

    const val GD3_PACKAGE = "com.xychr.ghostdownloader"
    private const val GD3_WAKE_URI = "ghostdownloader://wake"
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val CLIENT_VERSION = "1.0.0"

    private val defaultPorts = intArrayOf(14370, 24370, 34370, 44370, 38370)
    private val executor = Executors.newCachedThreadPool()
    private val rng = SecureRandom()

    data class Config(
        val enabled: Boolean,
        val autoHandoffDownloads: Boolean,
        val openAsDraft: Boolean,
        val port: Int,
        val paired: Boolean
    )

    sealed class SendResult {
        data class RpcAccepted(val port: Int, val draft: Boolean) : SendResult()
        data class IntentLaunched(val scheme: String) : SendResult()
        data class Unavailable(val reason: String) : SendResult()
    }

    sealed class PairResult {
        data class Paired(val port: Int, val message: String) : PairResult()
        data class Failed(val reason: String) : PairResult()
    }

    fun getConfig(): Config {
        val obj = NativeBridge.call("gd3Config")
        return Config(
            enabled = obj.optBoolean("enabled", true),
            autoHandoffDownloads = obj.optBoolean("autoHandoffDownloads", false),
            openAsDraft = obj.optBoolean("openAsDraft", false),
            port = obj.optInt("port", defaultPorts[0]).takeIf { it in 1..65535 } ?: defaultPorts[0],
            paired = obj.optBoolean("paired", false)
        )
    }

    fun saveConfig(
        enabled: Boolean? = null,
        autoHandoffDownloads: Boolean? = null,
        openAsDraft: Boolean? = null,
        port: Int? = null,
        pairToken: String? = null
    ): Config {
        val patch = JSONObject()
        if (enabled != null) patch.put("enabled", enabled)
        if (autoHandoffDownloads != null) patch.put("autoHandoffDownloads", autoHandoffDownloads)
        if (openAsDraft != null) patch.put("openAsDraft", openAsDraft)
        if (port != null) patch.put("port", port)
        if (pairToken != null) patch.put("pairToken", pairToken)
        val obj = NativeBridge.call("gd3SaveConfig", patch)
        return Config(
            enabled = obj.optBoolean("enabled", true),
            autoHandoffDownloads = obj.optBoolean("autoHandoffDownloads", false),
            openAsDraft = obj.optBoolean("openAsDraft", false),
            port = obj.optInt("port", defaultPorts[0]).takeIf { it in 1..65535 } ?: defaultPorts[0],
            paired = obj.optBoolean("paired", false)
        )
    }

    fun isInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    GD3_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(GD3_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun isExternalDownloadScheme(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.startsWith("magnet:") ||
            lower.startsWith("ed2k://") ||
            lower.startsWith("thunder://") ||
            lower.startsWith("flashget://") ||
            lower.startsWith("qqdl://") ||
            lower.startsWith("ftp://") ||
            lower.startsWith("ftps://")
    }

    /**
     * Fast Kotlin pre-filter for `shouldInterceptRequest` so normal JS/CSS/image
     * requests incur zero extra JNI overhead. Returns a MIME hint or `null` to skip.
     */
    fun sniffMimeHint(url: String, secFetchDest: String, accept: String): String? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val lowerPath = url.substringBefore('?').substringBefore('#').lowercase()
        if (lowerPath.endsWith(".ts") || lowerPath.endsWith(".m4s")) return null

        val dest = secFetchDest.lowercase().trim()
        val acc = accept.lowercase()
        if (lowerPath.endsWith(".m3u8") || acc.contains("application/vnd.apple.mpegurl") || acc.contains("application/x-mpegurl")) {
            return "application/vnd.apple.mpegurl"
        }
        if (lowerPath.endsWith(".mpd") || acc.contains("application/dash+xml")) {
            return "application/dash+xml"
        }
        if (dest == "video" ||
            lowerPath.endsWith(".mp4") || lowerPath.endsWith(".webm") ||
            lowerPath.endsWith(".mkv") || lowerPath.endsWith(".mov") ||
            lowerPath.endsWith(".flv")
        ) {
            return "video/*"
        }
        if (dest == "audio" ||
            lowerPath.endsWith(".mp3") || lowerPath.endsWith(".m4a") ||
            lowerPath.endsWith(".aac") || lowerPath.endsWith(".ogg") ||
            lowerPath.endsWith(".flac") || lowerPath.endsWith(".wav")
        ) {
            return "audio/*"
        }
        return null
    }

    fun wakeApp(context: Context): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GD3_WAKE_URI)).apply {
                setPackage(GD3_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun handoffIntent(context: Context, url: String, title: String = ""): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        val appInstalled = isInstalled(context)
        return try {
            val intent = if (scheme == "http" || scheme == "https") {
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                    if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
                    if (appInstalled) setPackage(GD3_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(Intent.ACTION_VIEW, uri).apply {
                    if (appInstalled) setPackage(GD3_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun pair(context: Context, onResult: (PairResult) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            if (!isInstalled(appCtx)) {
                onResult(PairResult.Failed("Ghost Downloader 3 is not installed."))
                return@execute
            }
            val cfg = getConfig()
            val ports = candidatePorts(cfg.port)
            val pairReq = NativeBridge.call(
                "gd3BuildPairRequest",
                JSONObject()
                    .put("requestId", UUID.randomUUID().toString())
                    .put("clientVersion", CLIENT_VERSION)
            ).optString("message")
            if (pairReq.isEmpty()) {
                onResult(PairResult.Failed("Failed to build pairing request."))
                return@execute
            }

            var ws = connectFirstAvailable(ports, readTimeoutMs = 15_000)
            if (ws == null) {
                wakeApp(appCtx)
                Thread.sleep(900)
                ws = connectFirstAvailable(ports, readTimeoutMs = 15_000)
            }
            if (ws == null) {
                onResult(PairResult.Failed("Could not reach Ghost Downloader 3 local server. Open GD3 and enable Browser Pairing."))
                return@execute
            }

            val result = try {
                ws.use { conn ->
                    conn.sendText(pairReq)
                    val reply = conn.readJsonMatching("pair_result")
                        ?: return@use PairResult.Failed("Timed out waiting for pairing approval in Ghost Downloader 3.")
                    if (reply.optBoolean("ok", false)) {
                        val token = reply.optString("token")
                        if (token.isNotEmpty()) {
                            saveConfig(port = conn.port, pairToken = token)
                            PairResult.Paired(
                                port = conn.port,
                                message = reply.optString("message", "Paired with Ghost Downloader 3.")
                            )
                        } else {
                            PairResult.Failed("Pairing succeeded but returned an empty token.")
                        }
                    } else {
                        PairResult.Failed(reply.optString("message", "Pairing rejected by Ghost Downloader 3."))
                    }
                }
            } catch (e: Exception) {
                PairResult.Failed("Pairing error: ${e.javaClass.simpleName}")
            }
            onResult(result)
        }
    }

    @Suppress("LongParameterList")
    fun sendTask(
        context: Context,
        source: String,
        url: String,
        title: String,
        filename: String = "",
        size: Long = 0L,
        supportsRange: Boolean = false,
        draftOverride: Boolean? = null,
        userAgent: String = "",
        cookie: String = "",
        referer: String = "",
        allowIntentFallback: Boolean = true,
        onResult: (SendResult) -> Unit
    ) {
        val appCtx = context.applicationContext
        executor.execute {
            val cfg = getConfig()
            val draft = draftOverride ?: cfg.openAsDraft
            val installed = isInstalled(appCtx)
            if (!installed) {
                onResult(SendResult.Unavailable("Ghost Downloader 3 is not installed."))
                return@execute
            }

            if (cfg.paired) {
                val rpc = trySendViaRpc(
                    appCtx = appCtx,
                    cfg = cfg,
                    source = source,
                    url = url,
                    title = title,
                    filename = filename,
                    size = size,
                    supportsRange = supportsRange,
                    draft = draft,
                    userAgent = userAgent,
                    cookie = cookie,
                    referer = referer
                )
                if (rpc != null) {
                    onResult(rpc)
                    return@execute
                }
            }

            if (allowIntentFallback && handoffIntent(appCtx, url, title)) {
                val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull().orEmpty()
                onResult(SendResult.IntentLaunched(scheme))
            } else {
                onResult(SendResult.Unavailable("Ghost Downloader 3 RPC unavailable."))
            }
        }
    }

    @Suppress("LongParameterList")
    private fun trySendViaRpc(
        appCtx: Context,
        cfg: Config,
        source: String,
        url: String,
        title: String,
        filename: String,
        size: Long,
        supportsRange: Boolean,
        draft: Boolean,
        userAgent: String,
        cookie: String,
        referer: String
    ): SendResult.RpcAccepted? {
        val ports = candidatePorts(cfg.port)
        var ws = connectFirstAvailable(ports, readTimeoutMs = 2_500)
        if (ws == null) {
            wakeApp(appCtx)
            Thread.sleep(700)
            ws = connectFirstAvailable(ports, readTimeoutMs = 2_500)
        }
        val conn = ws ?: return null
        return try {
            conn.use { socket ->
                val helloMsg = NativeBridge.call(
                    "gd3BuildHello",
                    JSONObject()
                        .put("requestId", UUID.randomUUID().toString())
                        .put("clientVersion", CLIENT_VERSION)
                ).optString("message")
                if (helloMsg.isEmpty()) return null
                socket.sendText(helloMsg)
                val ack = socket.readJsonMatching("hello_ack") ?: return null
                if (ack.optString("type") != "hello_ack" || ack.optInt("protocolVersion", 0) != 2) return null

                val taskReq = JSONObject()
                    .put("requestId", UUID.randomUUID().toString())
                    .put("source", source)
                    .put("url", url)
                    .put("title", title)
                    .put("filename", filename)
                    .put("size", size)
                    .put("supportsRange", supportsRange)
                    .put("draft", draft)
                    .put("userAgent", userAgent)
                    .put("cookie", cookie)
                    .put("referer", referer)
                val createMsg = NativeBridge.call("gd3BuildCreateTask", taskReq).optString("message")
                if (createMsg.isEmpty()) return null
                socket.sendText(createMsg)
                val result = socket.readJsonMatching("create_task_result") ?: return null
                if (result.optString("type") == "error" || !result.optBoolean("ok", true)) return null
                if (socket.port != cfg.port) saveConfig(port = socket.port)
                SendResult.RpcAccepted(socket.port, draft)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun candidatePorts(preferred: Int): List<Int> {
        val out = ArrayList<Int>(defaultPorts.size + 1)
        if (preferred in 1..65535) out.add(preferred)
        for (p in defaultPorts) {
            if (!out.contains(p)) out.add(p)
        }
        return out
    }

    private fun connectFirstAvailable(ports: List<Int>, readTimeoutMs: Int): LocalWebSocket? {
        for (port in ports) {
            val ws = LocalWebSocket.connect(port, connectTimeoutMs = 500, readTimeoutMs = readTimeoutMs)
            if (ws != null) return ws
        }
        return null
    }

    /** Minimal RFC 6455 loopback client restricted strictly to `127.0.0.1`. */
    private class LocalWebSocket(
        val port: Int,
        private val socket: Socket,
        private val input: BufferedInputStream,
        private val output: OutputStream
    ) : AutoCloseable {

        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            val mask = ByteArray(4).also { rng.nextBytes(it) }
            val header = ByteArrayOutputStream(14)
            header.write(0x81) // FIN + text opcode
            when {
                payload.size < 126 -> header.write(0x80 or payload.size)
                payload.size <= 0xFFFF -> {
                    header.write(0x80 or 126)
                    header.write((payload.size ushr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val len = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            header.write(mask)
            val masked = ByteArray(payload.size)
            for (i in payload.indices) {
                masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            output.write(header.toByteArray())
            output.write(masked)
            output.flush()
        }

        private fun sendControl(opcode: Int, payload: ByteArray) {
            val mask = ByteArray(4).also { rng.nextBytes(it) }
            val len = payload.size.coerceAtMost(125)
            output.write(0x80 or opcode)
            output.write(0x80 or len)
            output.write(mask)
            for (i in 0 until len) {
                output.write(payload[i].toInt() xor mask[i and 3].toInt())
            }
            output.flush()
        }

        fun readJsonMatching(expectedType: String, maxFrames: Int = 12): JSONObject? {
            for (i in 0 until maxFrames) {
                val text = readTextFrame() ?: return null
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
                if (obj.optString("type") == expectedType) return obj
                if (obj.optString("type") == "error") return obj
            }
            return null
        }

        private fun readTextFrame(): String? {
            val message = ByteArrayOutputStream()
            var inText = false
            while (true) {
                val b0 = input.read()
                if (b0 < 0) return null
                val b1 = input.read()
                if (b1 < 0) return null
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val hi = input.read()
                    val lo = input.read()
                    if (hi < 0 || lo < 0) return null
                    len = ((hi shl 8) or lo).toLong()
                } else if (len == 127L) {
                    var v = 0L
                    for (j in 0 until 8) {
                        val nb = input.read()
                        if (nb < 0) return null
                        v = (v shl 8) or nb.toLong()
                    }
                    len = v
                }
                if (len > 4 * 1024 * 1024) return null
                val maskKey = if (masked) readExact(input, 4) else null
                val payload = readExact(input, len.toInt())
                if (maskKey != null) {
                    for (k in payload.indices) {
                        payload[k] = (payload[k].toInt() xor maskKey[k and 3].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x8 -> return null // close
                    0x9 -> sendControl(0xA, payload) // ping -> pong
                    0xA -> continue // pong
                    0x1 -> {
                        inText = true
                        message.write(payload)
                        if (fin) return message.toString("UTF-8")
                    }
                    0x0 -> if (inText) {
                        message.write(payload)
                        if (fin) return message.toString("UTF-8")
                    }
                    else -> if (fin && inText) return message.toString("UTF-8")
                }
            }
        }

        override fun close() {
            runCatching { sendControl(0x8, ByteArray(0)) }
            runCatching { socket.close() }
        }

        companion object {
            fun connect(port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): LocalWebSocket? {
                val sock = Socket()
                return try {
                    sock.connect(InetSocketAddress("127.0.0.1", port), connectTimeoutMs)
                    sock.soTimeout = readTimeoutMs
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = sock.getOutputStream()

                    val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
                    val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
                    val req = buildString {
                        append("GET / HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Upgrade: websocket\r\n")
                        append("Connection: Upgrade\r\n")
                        append("Sec-WebSocket-Key: $key\r\n")
                        append("Sec-WebSocket-Version: 13\r\n\r\n")
                    }
                    output.write(req.toByteArray(Charsets.US_ASCII))
                    output.flush()

                    val headerBytes = ByteArrayOutputStream()
                    var matched = 0
                    while (matched < 4) {
                        val b = input.read()
                        if (b < 0) throw EOFException("Handshake EOF")
                        headerBytes.write(b)
                        if (headerBytes.size() > 16 * 1024) return null
                        matched = when {
                            (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                            (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                            b == '\r'.code -> 1
                            else -> 0
                        }
                    }
                    val resp = headerBytes.toString("US-ASCII")
                    val statusLine = resp.lineSequence().firstOrNull().orEmpty()
                    if (!statusLine.contains(" 101 ")) {
                        sock.close()
                        return null
                    }
                    val expectedAccept = Base64.encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
                        Base64.NO_WRAP
                    )
                    val acceptOk = resp.lineSequence().any { line ->
                        line.startsWith("Sec-WebSocket-Accept:", ignoreCase = true) &&
                            line.substringAfter(':').trim() == expectedAccept
                    }
                    if (!acceptOk) {
                        sock.close()
                        return null
                    }
                    LocalWebSocket(port, sock, input, output)
                } catch (_: Exception) {
                    runCatching { sock.close() }
                    null
                }
            }

            private fun readExact(input: InputStream, count: Int): ByteArray {
                val buf = ByteArray(count)
                var off = 0
                while (off < count) {
                    val n = input.read(buf, off, count - off)
                    if (n < 0) throw EOFException("Unexpected EOF")
                    off += n
                }
                return buf
            }
        }
    }
}
