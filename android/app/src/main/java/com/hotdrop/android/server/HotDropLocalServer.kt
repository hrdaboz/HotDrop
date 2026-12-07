package com.hotdrop.android.server

import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.HttpProtocolUtils
import com.hotdrop.android.core.JsonMini
import com.hotdrop.android.core.WebSocketCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/**
 * Embedded HTTP/1.1 + RFC 6455 WebSocket server running inside HotDropService.
 * Streams uploads and downloads with fixed 64 KiB buffers so multi-GB files never exhaust RAM.
 */
class HotDropLocalServer(
    private val engine: HotDropSessionEngine,
    private val incomingDir: File,
    private val assetReader: (String) -> ByteArray?,
    private val joinUrlProvider: () -> String,
    private val connectivityProvider: () -> Map<String, Boolean>,
    private val preferredPort: Int = DEFAULT_PORT,
    private val receivedDir: File = incomingDir,
    private val onUploadChunkProgress: ((transferId: String, fileId: String, receivedBytes: Long) -> Unit)? = null,
    private val onUploadFileCompleted: ((transferId: String, fileId: String, savedFile: File?, receivedBytes: Long, verified: Boolean, sha256: String?) -> Unit)? = null,
    private val onDownloadBytesServed: ((transferId: String, fileId: String, bytesDelta: Long) -> Unit)? = null,
    private val isTransferStopped: ((transferId: String) -> Boolean)? = null
) {

    companion object {
        const val DEFAULT_PORT = 5821
        const val MAX_UPLOAD_CHUNK_BYTES = 16L * 1024L * 1024L
        private const val BUFFER_SIZE = 65536
    }

    interface SharedFileSource {
        val fileId: String
        val name: String
        val size: Long
        val mimeType: String
        fun openStream(): InputStream
    }

    private val running = AtomicBoolean(false)
    private val startedAtMs = System.currentTimeMillis()
    private val sharedFiles = ConcurrentHashMap<String, SharedFileSource>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null

    @Volatile
    var boundPort: Int = preferredPort
        private set

    fun start(): Int {
        if (running.getAndSet(true)) return boundPort
        if (!incomingDir.exists()) incomingDir.mkdirs()
        if (!receivedDir.exists()) receivedDir.mkdirs()

        val ss = try {
            ServerSocket(preferredPort, 64, InetAddress.getByName("0.0.0.0"))
        } catch (_: Exception) {
            ServerSocket(0, 64, InetAddress.getByName("0.0.0.0"))
        }
        serverSocket = ss
        boundPort = ss.localPort
        val pool = Executors.newCachedThreadPool()
        workers = pool

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    pool.execute { handleConnection(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "HotDropAcceptThread").apply {
            isDaemon = true
            start()
        }
        return boundPort
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
        acceptThread = null
    }

    fun registerSharedFile(source: SharedFileSource) {
        sharedFiles[source.fileId] = source
    }

    fun unregisterSharedFile(fileId: String) {
        sharedFiles.remove(fileId)
    }

    private fun handleConnection(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                val input = BufferedInputStream(sock.getInputStream(), BUFFER_SIZE)
                val output = BufferedOutputStream(sock.getOutputStream(), BUFFER_SIZE)
                val lines = readHeaderLines(input) ?: return
                val req = HttpProtocolUtils.parseRequestHead(lines) ?: return

                val upgrade = req.header("upgrade")
                val wsKey = req.header("sec-websocket-key")
                if (upgrade != null && upgrade.equals("websocket", ignoreCase = true) && !wsKey.isNullOrBlank()) {
                    sock.soTimeout = 0
                    handleWebSocket(sock, input, output, wsKey)
                    return
                }

                val expect = req.header("expect")
                if (expect != null && expect.equals("100-continue", ignoreCase = true)) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.flush()
                }

                handleHttp(sock, req, input, output)
            } catch (_: Exception) {
                // Client disconnected or timed out; socket closes cleanly in use{}
            }
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        wsKey: String
    ) {
        val accept = WebSocketCodec.computeAcceptKey(wsKey)
        val resp = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
        }
        output.write(resp.toByteArray(StandardCharsets.US_ASCII))
        output.flush()

        val writeLock = Any()
        val sink = object : HotDropSessionEngine.ClientSink {
            override val remoteAddress: String
                get() = socket.inetAddress?.hostAddress ?: "unknown"

            override fun sendJson(json: String) {
                synchronized(writeLock) {
                    WebSocketCodec.writeText(output, json)
                }
            }

            override fun closeConnection() {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }

        var assignedPeerId: String? = null
        val textBuffer = ByteArrayOutputStream()
        try {
            while (running.get() && !socket.isClosed) {
                val frame = WebSocketCodec.readFrame(input) ?: break
                when (frame.opcode) {
                    WebSocketCodec.OPCODE_CLOSE -> {
                        synchronized(writeLock) {
                            WebSocketCodec.writeFrame(output, WebSocketCodec.OPCODE_CLOSE, ByteArray(0))
                        }
                        break
                    }
                    WebSocketCodec.OPCODE_PING -> {
                        synchronized(writeLock) {
                            WebSocketCodec.writeFrame(output, WebSocketCodec.OPCODE_PONG, frame.payload)
                        }
                    }
                    WebSocketCodec.OPCODE_TEXT -> {
                        if (frame.fin) {
                            val text = frame.text()
                            if (assignedPeerId == null) {
                                assignedPeerId = engine.handleHello(sink, text)
                                if (assignedPeerId == null) break
                            } else {
                                engine.handleClientMessage(assignedPeerId!!, text)
                            }
                        } else {
                            textBuffer.reset()
                            textBuffer.write(frame.payload)
                        }
                    }
                    WebSocketCodec.OPCODE_CONTINUATION -> {
                        textBuffer.write(frame.payload)
                        if (frame.fin) {
                            val text = String(textBuffer.toByteArray(), StandardCharsets.UTF_8)
                            textBuffer.reset()
                            if (assignedPeerId == null) {
                                assignedPeerId = engine.handleHello(sink, text)
                                if (assignedPeerId == null) break
                            } else {
                                engine.handleClientMessage(assignedPeerId!!, text)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (assignedPeerId != null) {
                engine.removePeer(assignedPeerId!!)
            }
        }
    }

    private fun handleHttp(
        socket: Socket,
        req: HttpProtocolUtils.HttpRequestHead,
        input: InputStream,
        output: OutputStream
    ) {
        when {
            req.method == "OPTIONS" -> {
                writeStatusAndHeaders(output, "204 No Content", mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Methods" to "GET, POST, HEAD, OPTIONS",
                    "Access-Control-Allow-Headers" to "Authorization, Content-Type, Content-Range, X-HotDrop-Session, X-HotDrop-Token, X-Transfer-Id, X-File-Id, X-File-Name, X-File-Size, X-Chunk-Offset, X-Chunk-CRC32, X-File-SHA256"
                ), 0)
                output.flush()
            }

            req.method == "GET" && req.path == "/status" -> {
                val uptime = maxOf(0L, (System.currentTimeMillis() - startedAtMs) / 1000L)
                val body = JsonMini.stringify(
                    linkedMapOf(
                        "status" to "hotdrop online",
                        "protocolVersion" to HotDropSessionEngine.PROTOCOL_VERSION,
                        "mode" to "lan",
                        "sessions" to 1,
                        "uptimeSec" to uptime
                    )
                )
                sendJsonResponse(output, "200 OK", body)
            }

            req.method == "GET" && req.path == "/api/ice-servers" -> {
                val (session, token) = HttpProtocolUtils.extractTokenAndSession(req)
                val hasAuthAttempt = !session.isNullOrBlank() || !token.isNullOrBlank()
                if (hasAuthAttempt && !isAuthorized(req, output)) return
                val body = JsonMini.stringify(
                    linkedMapOf(
                        "iceServers" to listOf(
                            linkedMapOf("urls" to "stun:stun.l.google.com:19302")
                        ),
                        "authenticated" to hasAuthAttempt,
                        "relayAvailable" to true,
                        "ttlSec" to 3600
                    )
                )
                sendJsonResponse(output, "200 OK", body)
            }

            req.method == "GET" && req.path == "/api/session" -> {
                val isLoopback = socket.inetAddress?.isLoopbackAddress == true
                if (!isLoopback && !isAuthorized(req, output)) return
                val body = JsonMini.stringify(
                    engine.buildSessionApiMap(joinUrlProvider(), connectivityProvider())
                )
                sendJsonResponse(output, "200 OK", body)
            }

            req.method == "HEAD" && req.path.startsWith("/api/upload/") -> {
                if (!isAuthorized(req, output)) return
                val segments = req.path.removePrefix("/api/upload/").split('/').filter { it.isNotEmpty() }
                if (segments.size < 2) {
                    sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Missing transferId/fileId"}""")
                    return
                }
                val partFile = resolvePartFile(segments[0], segments[1])
                val received = if (partFile.exists()) partFile.length() else 0L
                writeStatusAndHeaders(
                    output,
                    "200 OK",
                    mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "X-Received-Bytes" to received.toString(),
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    0L
                )
                output.flush()
            }

            req.method == "POST" && req.path == "/api/upload" -> {
                if (!isAuthorized(req, output)) return
                handleUploadPost(req, input, output)
            }

            req.method == "GET" && req.path.startsWith("/api/download/") -> {
                if (!isAuthorized(req, output)) return
                val fileId = req.path.removePrefix("/api/download/").substringBefore('/')
                handleDownloadGet(req, fileId, output)
            }

            req.method == "GET" || req.method == "HEAD" -> {
                serveStaticAsset(req.path, req.method == "HEAD", output)
            }

            else -> {
                sendJsonResponse(output, "405 Method Not Allowed", """{"ok":false,"error":"Method not allowed"}""")
            }
        }
    }

    private fun isAuthorized(req: HttpProtocolUtils.HttpRequestHead, output: OutputStream): Boolean {
        val (session, token) = HttpProtocolUtils.extractTokenAndSession(req)
        return when (engine.authenticate(session, token)) {
            HotDropSessionEngine.AuthResult.Ok -> true
            HotDropSessionEngine.AuthResult.SessionNotFound -> {
                sendJsonResponse(output, "404 Not Found", """{"ok":false,"code":"SESSION_NOT_FOUND"}""")
                false
            }
            HotDropSessionEngine.AuthResult.TokenExpired -> {
                sendJsonResponse(output, "401 Unauthorized", """{"ok":false,"code":"TOKEN_EXPIRED"}""")
                false
            }
            HotDropSessionEngine.AuthResult.InvalidToken -> {
                sendJsonResponse(output, "401 Unauthorized", """{"ok":false,"code":"INVALID_TOKEN"}""")
                false
            }
        }
    }

    private fun handleUploadPost(
        req: HttpProtocolUtils.HttpRequestHead,
        input: InputStream,
        output: OutputStream
    ) {
        val transferId = sanitizeId(req.header("x-transfer-id") ?: "default_transfer")
        val fileId = sanitizeId(req.header("x-file-id") ?: "file_0")
        val fileName = HttpProtocolUtils.sanitizeFilename(req.header("x-file-name") ?: "hotdrop-file.bin")
        val totalSize = req.header("x-file-size")?.toLongOrNull() ?: -1L
        val contentLength = req.header("content-length")?.toLongOrNull() ?: -1L
        if (contentLength < 0L) {
            sendJsonResponse(output, "411 Length Required", """{"ok":false,"error":"Content-Length required"}""")
            return
        }
        if (contentLength > MAX_UPLOAD_CHUNK_BYTES) {
            sendJsonResponse(output, "413 Payload Too Large", """{"ok":false,"error":"Chunk exceeds 16 MiB limit"}""")
            return
        }

        val startOffset = HttpProtocolUtils.parseContentRangeStart(
            req.header("content-range"),
            req.header("x-chunk-offset")
        )
        if (startOffset < 0L || (totalSize >= 0L && (startOffset > totalSize || startOffset + contentLength > totalSize))) {
            sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Invalid upload byte offset or size"}""")
            return
        }
        val expectedCrcHex = req.header("x-chunk-crc32")?.trim()?.lowercase()
        val expectedSha256 = req.header("x-file-sha256")?.trim()?.lowercase()

        val partFile = resolvePartFile(transferId, fileId)
        partFile.parentFile?.mkdirs()

        val crc32 = CRC32()
        val buf = ByteArray(BUFFER_SIZE)
        var remaining = contentLength
        var written = 0L

        RandomAccessFile(partFile, "rw").use { raf ->
            raf.seek(startOffset)
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) break
                raf.write(buf, 0, n)
                crc32.update(buf, 0, n)
                remaining -= n
                written += n
            }
        }

        if (remaining > 0L) {
            sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Incomplete upload body"}""")
            return
        }

        if (!expectedCrcHex.isNullOrEmpty()) {
            val actualCrcHex = crc32.value.toString(16).padStart(8, '0').lowercase()
            if (actualCrcHex != expectedCrcHex) {
                sendJsonResponse(
                    output,
                    "400 Bad Request",
                    JsonMini.stringify(
                        linkedMapOf(
                            "ok" to false,
                            "error" to "CRC32 mismatch",
                            "expected" to expectedCrcHex,
                            "actual" to actualCrcHex
                        )
                    )
                )
                return
            }
        }

        val receivedBytes = maxOf(partFile.length(), startOffset + written)
        onUploadChunkProgress?.invoke(transferId, fileId, receivedBytes)
        var verified = true
        var computedSha: String? = null
        if (totalSize in 0L..receivedBytes) {
            if (!expectedSha256.isNullOrEmpty()) {
                computedSha = computeFileSha256(partFile)
                verified = computedSha.equals(expectedSha256, ignoreCase = true)
            }
            var savedDest: File? = null
            if (verified) {
                val destDir = File(receivedDir, sanitizeId(transferId))
                destDir.mkdirs()
                val destFile = resolveFinalFile(destDir, fileName)
                if (destFile.exists()) destFile.delete()
                if (partFile.renameTo(destFile)) {
                    savedDest = destFile
                } else {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                    savedDest = destFile
                }
            }
            onUploadFileCompleted?.invoke(transferId, fileId, savedDest, receivedBytes, verified, computedSha)
        }

        sendJsonResponse(
            output,
            "200 OK",
            JsonMini.stringify(
                linkedMapOf(
                    "ok" to verified,
                    "transferId" to transferId,
                    "fileId" to fileId,
                    "receivedBytes" to receivedBytes,
                    "nextOffset" to receivedBytes,
                    "verified" to verified
                )
            )
        )
    }

    private fun handleDownloadGet(
        req: HttpProtocolUtils.HttpRequestHead,
        fileId: String,
        output: OutputStream
    ) {
        val source = sharedFiles[fileId]
        if (source == null) {
            sendJsonResponse(output, "404 Not Found", """{"ok":false,"error":"File not found"}""")
            return
        }

        val totalSize = source.size
        val transferId = req.query["transferId"]?.trim().orEmpty()
        val rangeResult = HttpProtocolUtils.parseRangeHeader(req.header("range"), totalSize)
        val encodedName = URLEncoder.encode(source.name, StandardCharsets.UTF_8.name()).replace("+", "%20")

        when (rangeResult) {
            is HttpProtocolUtils.RangeResult.Unsatisfiable -> {
                writeStatusAndHeaders(
                    output,
                    "416 Range Not Satisfiable",
                    mapOf(
                        "Content-Range" to "bytes */$totalSize",
                        "Accept-Ranges" to "bytes",
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    0L
                )
                output.flush()
                return
            }
            is HttpProtocolUtils.RangeResult.Satisfied -> {
                val r = rangeResult.range
                writeStatusAndHeaders(
                    output,
                    "206 Partial Content",
                    mapOf(
                        "Content-Type" to source.mimeType,
                        "Accept-Ranges" to "bytes",
                        "Content-Range" to "bytes ${r.start}-${r.end}/$totalSize",
                        "Content-Disposition" to "attachment; filename*=UTF-8''$encodedName",
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    r.length
                )
                streamFileRange(source, transferId, r.start, r.length, output)
            }
            HttpProtocolUtils.RangeResult.None -> {
                writeStatusAndHeaders(
                    output,
                    "200 OK",
                    mapOf(
                        "Content-Type" to source.mimeType,
                        "Accept-Ranges" to "bytes",
                        "Content-Disposition" to "attachment; filename*=UTF-8''$encodedName",
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    totalSize
                )
                streamFileRange(source, transferId, 0L, totalSize, output)
            }
        }
    }

    private fun streamFileRange(
        source: SharedFileSource,
        transferId: String,
        offset: Long,
        length: Long,
        output: OutputStream
    ) {
        source.openStream().use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val s = input.skip(offset - skipped)
                if (s <= 0) {
                    if (input.read() < 0) break
                    skipped++
                } else {
                    skipped += s
                }
            }
            val buf = ByteArray(BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                if (transferId.isNotEmpty() && isTransferStopped?.invoke(transferId) == true) {
                    break
                }
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) break
                output.write(buf, 0, n)
                remaining -= n
                if (transferId.isNotEmpty()) {
                    onDownloadBytesServed?.invoke(transferId, source.fileId, n.toLong())
                }
            }
            output.flush()
        }
    }

    private fun serveStaticAsset(rawPath: String, headOnly: Boolean, output: OutputStream) {
        val cleanPath = rawPath.trimStart('/').ifEmpty { "index.html" }
        if (cleanPath.contains("..")) {
            sendJsonResponse(output, "403 Forbidden", """{"ok":false}""")
            return
        }
        val requestedBytes = assetReader("web/$cleanPath")
        val (effectiveName, bytes) = if (requestedBytes != null) {
            cleanPath to requestedBytes
        } else {
            val fallback = assetReader("web/index.html")
            if (fallback == null) {
                sendJsonResponse(output, "404 Not Found", """{"ok":false,"error":"Asset missing"}""")
                return
            }
            "index.html" to fallback
        }
        writeStatusAndHeaders(
            output,
            "200 OK",
            mapOf(
                "Content-Type" to HttpProtocolUtils.guessMimeType(effectiveName),
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*"
            ),
            bytes.size.toLong()
        )
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun sendJsonResponse(output: OutputStream, status: String, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        writeStatusAndHeaders(
            output,
            status,
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*"
            ),
            bytes.size.toLong()
        )
        output.write(bytes)
        output.flush()
    }

    private fun writeStatusAndHeaders(
        output: OutputStream,
        status: String,
        headers: Map<String, String>,
        contentLength: Long
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun readHeaderLines(input: InputStream): List<String>? {
        val lines = ArrayList<String>()
        val lineBuf = ByteArrayOutputStream()
        var totalBytes = 0
        while (totalBytes < 32768) {
            val b = input.read()
            if (b < 0) return if (lines.isEmpty()) null else lines
            totalBytes++
            if (b == '\n'.code) {
                val raw = lineBuf.toByteArray()
                val len = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
                val line = String(raw, 0, len, StandardCharsets.US_ASCII)
                lineBuf.reset()
                if (line.isEmpty()) {
                    return lines
                }
                lines.add(line)
            } else {
                lineBuf.write(b)
            }
        }
        return null
    }

    private fun resolvePartFile(transferId: String, fileId: String): File {
        val dir = File(incomingDir, sanitizeId(transferId))
        return File(dir, "${sanitizeId(fileId)}.part")
    }

    private fun resolveFinalFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val base = filename.substringBeforeLast('.', filename)
        val ext = if (filename.contains('.')) "." + filename.substringAfterLast('.') else ""
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($idx)$ext")
            idx++
        }
        return candidate
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return cleaned.ifBlank { "item" }.take(64)
    }

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
