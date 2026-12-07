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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/**
 * High-throughput embedded HTTP/1.1 (Keep-Alive + parallel FileChannel pwrite)
 * + RFC 6455 WebSocket (Text + Binary `HD2\0`) server.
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
        private const val IO_BUFFER_SIZE = 524_288        // 512 KiB disk & stream copy buffer
        private const val SOCKET_BUFFER_SIZE = 1_048_576  // 1 MiB SO_RCVBUF/SO_SNDBUF for TCP Window Scaling
    }

    interface SharedFileSource {
        val fileId: String
        val name: String
        val size: Long
        val mimeType: String
        fun openStream(): InputStream
    }

    /**
     * Thread-safe tracker for parallel out-of-order HTTP chunk uploads using lock-free FileChannel pwrite.
     */
    private class UploadTracker(val partFile: File) {
        var channel: FileChannel? = null
        var activeWriters: Int = 0
        var completed: Boolean = false
        private val ranges = ArrayList<LongRange>()

        @Synchronized
        fun acquireChannel(): FileChannel {
            activeWriters++
            val existing = channel
            if (existing != null && existing.isOpen) return existing
            partFile.parentFile?.mkdirs()
            val ch = FileChannel.open(
                partFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
            )
            channel = ch
            return ch
        }

        @Synchronized
        fun recordChunkAndRelease(
            startOffset: Long,
            written: Long,
            totalSize: Long,
            succeeded: Boolean
        ): Triple<Long, Long, Boolean> {
            activeWriters = maxOf(0, activeWriters - 1)
            if (succeeded && written > 0L) {
                addRangeLocked(startOffset, startOffset + written - 1L)
            }
            val totalCovered = totalCoveredLocked()
            val contiguous = contiguousOffsetLocked()
            val readyToFinalize = succeeded &&
                !completed &&
                activeWriters == 0 &&
                totalSize >= 0L &&
                (totalSize == 0L || isFullyCoveredLocked(totalSize))
            if (readyToFinalize) {
                completed = true
                closeChannelLocked()
            }
            return Triple(totalCovered, contiguous, readyToFinalize)
        }

        @Synchronized
        fun contiguousOffset(): Long = contiguousOffsetLocked()

        @Synchronized
        fun closeChannel() = closeChannelLocked()

        private fun closeChannelLocked() {
            try {
                channel?.close()
            } catch (_: Exception) {
            }
            channel = null
        }

        private fun addRangeLocked(start: Long, end: Long) {
            ranges.add(start..end)
            ranges.sortBy { it.first }
            val merged = ArrayList<LongRange>(ranges.size)
            for (r in ranges) {
                if (merged.isEmpty()) {
                    merged.add(r)
                } else {
                    val last = merged[merged.lastIndex]
                    if (r.first <= last.last + 1L) {
                        merged[merged.lastIndex] = last.first..maxOf(last.last, r.last)
                    } else {
                        merged.add(r)
                    }
                }
            }
            ranges.clear()
            ranges.addAll(merged)
        }

        private fun totalCoveredLocked(): Long {
            var sum = 0L
            for (r in ranges) {
                sum += (r.last - r.first) + 1L
            }
            return sum
        }

        private fun contiguousOffsetLocked(): Long {
            val first = ranges.firstOrNull() ?: return 0L
            return if (first.first == 0L) first.last + 1L else 0L
        }

        private fun isFullyCoveredLocked(totalSize: Long): Boolean {
            if (totalSize == 0L) return true
            val first = ranges.firstOrNull() ?: return false
            return first.first == 0L && first.last >= totalSize - 1L
        }
    }

    private val running = AtomicBoolean(false)
    private val startedAtMs = System.currentTimeMillis()
    private val sharedFiles = ConcurrentHashMap<String, SharedFileSource>()
    private val uploadTrackers = ConcurrentHashMap<String, UploadTracker>()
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
            ServerSocket().apply {
                reuseAddress = true
                // Must set SO_RCVBUF BEFORE bind() so Linux/Android negotiates full TCP Window Scaling
                receiveBufferSize = SOCKET_BUFFER_SIZE
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), preferredPort), 64)
            }
        } catch (_: Exception) {
            ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = SOCKET_BUFFER_SIZE
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0), 64)
            }
        }
        serverSocket = ss
        boundPort = ss.localPort
        val pool = Executors.newCachedThreadPool()
        workers = pool

        acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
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
        for (t in uploadTrackers.values) {
            t.closeChannel()
        }
        uploadTrackers.clear()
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
                sock.tcpNoDelay = true
                try {
                    sock.receiveBufferSize = SOCKET_BUFFER_SIZE
                    sock.sendBufferSize = SOCKET_BUFFER_SIZE
                } catch (_: Exception) {
                }
                sock.soTimeout = 30_000

                val input = BufferedInputStream(sock.getInputStream(), SOCKET_BUFFER_SIZE)
                val output = BufferedOutputStream(sock.getOutputStream(), IO_BUFFER_SIZE)
                val lineBuf = ByteArray(8192)

                while (running.get() && !sock.isClosed) {
                    val lines = readHeaderLines(input, lineBuf) ?: break
                    val req = HttpProtocolUtils.parseRequestHead(lines) ?: break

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

                    val isHttp10 = lines[0].contains("HTTP/1.0", ignoreCase = true)
                    val connHdr = req.header("connection")?.lowercase()
                    val wantsKeepAlive = if (isHttp10) {
                        connHdr?.contains("keep-alive") == true
                    } else {
                        connHdr?.contains("close") != true
                    }

                    val canReuse = handleHttp(sock, req, input, output, wantsKeepAlive)
                    if (!wantsKeepAlive || !canReuse) {
                        break
                    }
                }
            } catch (_: Exception) {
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

            override fun sendBinary(data: ByteArray) {
                synchronized(writeLock) {
                    WebSocketCodec.writeFrame(output, WebSocketCodec.OPCODE_BINARY, data)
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
        val fragBuffer = ByteArrayOutputStream()
        var fragOpcode = WebSocketCodec.OPCODE_TEXT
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
                            fragOpcode = WebSocketCodec.OPCODE_TEXT
                            fragBuffer.reset()
                            fragBuffer.write(frame.payload)
                        }
                    }
                    WebSocketCodec.OPCODE_BINARY -> {
                        if (frame.fin) {
                            val peer = assignedPeerId ?: break
                            engine.handleClientBinaryMessage(peer, frame.payload)
                        } else {
                            fragOpcode = WebSocketCodec.OPCODE_BINARY
                            fragBuffer.reset()
                            fragBuffer.write(frame.payload)
                        }
                    }
                    WebSocketCodec.OPCODE_CONTINUATION -> {
                        fragBuffer.write(frame.payload)
                        if (frame.fin) {
                            val bytes = fragBuffer.toByteArray()
                            fragBuffer.reset()
                            if (fragOpcode == WebSocketCodec.OPCODE_BINARY) {
                                val peer = assignedPeerId ?: break
                                engine.handleClientBinaryMessage(peer, bytes)
                            } else {
                                val text = String(bytes, StandardCharsets.UTF_8)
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
        output: OutputStream,
        keepAlive: Boolean
    ): Boolean {
        when {
            req.method == "OPTIONS" -> {
                writeStatusAndHeaders(
                    output,
                    "204 No Content",
                    mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Access-Control-Allow-Methods" to "GET, POST, HEAD, OPTIONS",
                        "Access-Control-Allow-Headers" to "Authorization, Content-Type, Content-Range, X-HotDrop-Session, X-HotDrop-Token, X-Transfer-Id, X-File-Id, X-File-Name, X-File-Size, X-Chunk-Offset, X-Chunk-CRC32, X-File-SHA256"
                    ),
                    0,
                    keepAlive
                )
                output.flush()
                return keepAlive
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
                sendJsonResponse(output, "200 OK", body, keepAlive)
                return keepAlive
            }

            req.method == "GET" && req.path == "/api/ice-servers" -> {
                val (session, token) = HttpProtocolUtils.extractTokenAndSession(req)
                val hasAuthAttempt = !session.isNullOrBlank() || !token.isNullOrBlank()
                if (hasAuthAttempt && !isAuthorized(req, output, keepAlive)) return false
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
                sendJsonResponse(output, "200 OK", body, keepAlive)
                return keepAlive
            }

            req.method == "GET" && req.path == "/api/session" -> {
                val isLoopback = socket.inetAddress?.isLoopbackAddress == true
                if (!isLoopback && !isAuthorized(req, output, keepAlive)) return false
                val body = JsonMini.stringify(
                    engine.buildSessionApiMap(joinUrlProvider(), connectivityProvider())
                )
                sendJsonResponse(output, "200 OK", body, keepAlive)
                return keepAlive
            }

            req.method == "HEAD" && req.path.startsWith("/api/upload/") -> {
                if (!isAuthorized(req, output, keepAlive)) return false
                val segments = req.path.removePrefix("/api/upload/").split('/').filter { it.isNotEmpty() }
                if (segments.size < 2) {
                    sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Missing transferId/fileId"}""", keepAlive)
                    return keepAlive
                }
                val tid = sanitizeId(segments[0])
                val fid = sanitizeId(segments[1])
                val activeTracker = uploadTrackers["$tid:$fid"]
                val received = activeTracker?.contiguousOffset() ?: run {
                    val partFile = resolvePartFile(tid, fid)
                    if (partFile.exists()) partFile.length() else 0L
                }
                writeStatusAndHeaders(
                    output,
                    "200 OK",
                    mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "X-Received-Bytes" to received.toString(),
                        "Access-Control-Allow-Origin" to "*"
                    ),
                    0L,
                    keepAlive
                )
                output.flush()
                return keepAlive
            }

            req.method == "POST" && req.path == "/api/upload" -> {
                if (!isAuthorized(req, output, keepAlive = false)) return false
                return handleUploadPost(req, input, output, keepAlive)
            }

            req.method == "GET" && req.path.startsWith("/api/download/") -> {
                if (!isAuthorized(req, output, keepAlive)) return false
                val fileId = req.path.removePrefix("/api/download/").substringBefore('/')
                return handleDownloadGet(req, fileId, output, keepAlive)
            }

            req.method == "GET" || req.method == "HEAD" -> {
                serveStaticAsset(req.path, req.method == "HEAD", output, keepAlive)
                return keepAlive
            }

            else -> {
                sendJsonResponse(output, "405 Method Not Allowed", """{"ok":false,"error":"Method not allowed"}""", keepAlive = false)
                return false
            }
        }
    }

    private fun isAuthorized(req: HttpProtocolUtils.HttpRequestHead, output: OutputStream, keepAlive: Boolean): Boolean {
        val (session, token) = HttpProtocolUtils.extractTokenAndSession(req)
        return when (engine.authenticate(session, token)) {
            HotDropSessionEngine.AuthResult.Ok -> true
            HotDropSessionEngine.AuthResult.SessionNotFound -> {
                sendJsonResponse(output, "404 Not Found", """{"ok":false,"code":"SESSION_NOT_FOUND"}""", keepAlive)
                false
            }
            HotDropSessionEngine.AuthResult.TokenExpired -> {
                sendJsonResponse(output, "401 Unauthorized", """{"ok":false,"code":"TOKEN_EXPIRED"}""", keepAlive)
                false
            }
            HotDropSessionEngine.AuthResult.InvalidToken -> {
                sendJsonResponse(output, "401 Unauthorized", """{"ok":false,"code":"INVALID_TOKEN"}""", keepAlive)
                false
            }
        }
    }

    private fun handleUploadPost(
        req: HttpProtocolUtils.HttpRequestHead,
        input: InputStream,
        output: OutputStream,
        keepAlive: Boolean
    ): Boolean {
        val transferId = sanitizeId(req.header("x-transfer-id") ?: "default_transfer")
        val fileId = sanitizeId(req.header("x-file-id") ?: "file_0")
        val fileName = HttpProtocolUtils.sanitizeFilename(req.header("x-file-name") ?: "hotdrop-file.bin")
        val totalSize = req.header("x-file-size")?.toLongOrNull() ?: -1L
        val contentLength = req.header("content-length")?.toLongOrNull() ?: -1L
        if (contentLength < 0L) {
            sendJsonResponse(output, "411 Length Required", """{"ok":false,"error":"Content-Length required"}""", keepAlive = false)
            return false
        }
        if (contentLength > MAX_UPLOAD_CHUNK_BYTES) {
            sendJsonResponse(output, "413 Payload Too Large", """{"ok":false,"error":"Chunk exceeds 16 MiB limit"}""", keepAlive = false)
            return false
        }

        val startOffset = HttpProtocolUtils.parseContentRangeStart(
            req.header("content-range"),
            req.header("x-chunk-offset")
        )
        if (startOffset < 0L || (totalSize >= 0L && (startOffset > totalSize || startOffset + contentLength > totalSize))) {
            sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Invalid upload byte offset or size"}""", keepAlive = false)
            return false
        }
        val expectedCrcHex = req.header("x-chunk-crc32")?.trim()?.lowercase()
        val expectedSha256 = req.header("x-file-sha256")?.trim()?.lowercase()

        val partFile = resolvePartFile(transferId, fileId)
        val trackerKey = "$transferId:$fileId"
        val tracker = uploadTrackers.computeIfAbsent(trackerKey) { UploadTracker(partFile) }
        val channel = tracker.acquireChannel()

        val crc32 = CRC32()
        val buf = ByteArray(IO_BUFFER_SIZE)
        var remaining = contentLength
        var written = 0L
        var writePos = startOffset
        var chunkOk = false

        try {
            while (remaining > 0L) {
                val target = minOf(buf.size.toLong(), remaining).toInt()
                var filled = 0
                while (filled < target) {
                    val n = input.read(buf, filled, target - filled)
                    if (n < 0) break
                    filled += n
                }
                if (filled == 0) break

                val bb = ByteBuffer.wrap(buf, 0, filled)
                while (bb.hasRemaining()) {
                    val w = channel.write(bb, writePos)
                    writePos += w
                }
                if (!expectedCrcHex.isNullOrEmpty()) {
                    crc32.update(buf, 0, filled)
                }
                remaining -= filled
                written += filled
            }

            if (remaining > 0L) {
                tracker.recordChunkAndRelease(startOffset, written, totalSize, succeeded = false)
                sendJsonResponse(output, "400 Bad Request", """{"ok":false,"error":"Incomplete upload body"}""", keepAlive = false)
                return false
            }

            if (!expectedCrcHex.isNullOrEmpty()) {
                val actualCrcHex = crc32.value.toString(16).padStart(8, '0').lowercase()
                if (actualCrcHex != expectedCrcHex) {
                    tracker.recordChunkAndRelease(startOffset, written, totalSize, succeeded = false)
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
                        ),
                        keepAlive
                    )
                    return keepAlive
                }
            }

            chunkOk = true
            val (totalCovered, contiguousOffset, shouldFinalize) =
                tracker.recordChunkAndRelease(startOffset, written, totalSize, succeeded = true)
            val effectiveProgress = if (totalSize >= 0L) totalCovered else maxOf(partFile.length(), startOffset + written)
            onUploadChunkProgress?.invoke(transferId, fileId, effectiveProgress)

            var verified = true
            var computedSha: String? = null
            if (shouldFinalize) {
                uploadTrackers.remove(trackerKey, tracker)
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
                onUploadFileCompleted?.invoke(transferId, fileId, savedDest, totalSize, verified, computedSha)
            } else if (totalSize < 0L) {
                // Unknown total size single-shot fallback
                onUploadFileCompleted?.invoke(transferId, fileId, null, effectiveProgress, true, null)
            }

            val nextOff = if (totalSize >= 0L) contiguousOffset else effectiveProgress
            sendJsonResponse(
                output,
                "200 OK",
                JsonMini.stringify(
                    linkedMapOf(
                        "ok" to verified,
                        "transferId" to transferId,
                        "fileId" to fileId,
                        "receivedBytes" to effectiveProgress,
                        "nextOffset" to nextOff,
                        "verified" to verified
                    )
                ),
                keepAlive
            )
            return keepAlive
        } catch (e: Exception) {
            if (!chunkOk) {
                tracker.recordChunkAndRelease(startOffset, written, totalSize, succeeded = false)
            }
            throw e
        }
    }

    private fun handleDownloadGet(
        req: HttpProtocolUtils.HttpRequestHead,
        fileId: String,
        output: OutputStream,
        keepAlive: Boolean
    ): Boolean {
        val source = sharedFiles[fileId]
        if (source == null) {
            sendJsonResponse(output, "404 Not Found", """{"ok":false,"error":"File not found"}""", keepAlive)
            return keepAlive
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
                    0L,
                    keepAlive
                )
                output.flush()
                return keepAlive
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
                    r.length,
                    keepAlive
                )
                return streamFileRange(source, transferId, r.start, r.length, output) && keepAlive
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
                    totalSize,
                    keepAlive
                )
                return streamFileRange(source, transferId, 0L, totalSize, output) && keepAlive
            }
        }
    }

    private fun streamFileRange(
        source: SharedFileSource,
        transferId: String,
        offset: Long,
        length: Long,
        output: OutputStream
    ): Boolean {
        var completed = true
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
            val buf = ByteArray(IO_BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                if (transferId.isNotEmpty() && isTransferStopped?.invoke(transferId) == true) {
                    completed = false
                    break
                }
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) {
                    completed = false
                    break
                }
                output.write(buf, 0, n)
                remaining -= n
                if (transferId.isNotEmpty()) {
                    onDownloadBytesServed?.invoke(transferId, source.fileId, n.toLong())
                }
            }
            output.flush()
        }
        return completed
    }

    private fun serveStaticAsset(rawPath: String, headOnly: Boolean, output: OutputStream, keepAlive: Boolean) {
        val cleanPath = rawPath.trimStart('/').ifEmpty { "index.html" }
        if (cleanPath.contains("..")) {
            sendJsonResponse(output, "403 Forbidden", """{"ok":false}""", keepAlive)
            return
        }
        val requestedBytes = assetReader("web/$cleanPath")
        val (effectiveName, bytes) = if (requestedBytes != null) {
            cleanPath to requestedBytes
        } else {
            val fallback = assetReader("web/index.html")
            if (fallback == null) {
                sendJsonResponse(output, "404 Not Found", """{"ok":false,"error":"Asset missing"}""", keepAlive)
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
            bytes.size.toLong(),
            keepAlive
        )
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun sendJsonResponse(output: OutputStream, status: String, jsonBody: String, keepAlive: Boolean) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        writeStatusAndHeaders(
            output,
            status,
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Cache-Control" to "no-store",
                "Access-Control-Allow-Origin" to "*"
            ),
            bytes.size.toLong(),
            keepAlive
        )
        output.write(bytes)
        output.flush()
    }

    private fun writeStatusAndHeaders(
        output: OutputStream,
        status: String,
        headers: Map<String, String>,
        contentLength: Long,
        keepAlive: Boolean
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\n")
            sb.append("Keep-Alive: timeout=30, max=1000\r\n")
        } else {
            sb.append("Connection: close\r\n")
        }
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun readHeaderLines(input: InputStream, lineBuf: ByteArray): List<String>? {
        val lines = ArrayList<String>(16)
        var linePos = 0
        var totalBytes = 0
        while (totalBytes < 32768) {
            val b = input.read()
            if (b < 0) return if (lines.isEmpty()) null else lines
            totalBytes++
            if (b == '\n'.code) {
                val len = if (linePos > 0 && lineBuf[linePos - 1] == '\r'.code.toByte()) linePos - 1 else linePos
                val line = String(lineBuf, 0, len, StandardCharsets.US_ASCII)
                linePos = 0
                if (line.isEmpty()) {
                    return lines
                }
                lines.add(line)
            } else if (linePos < lineBuf.size) {
                lineBuf[linePos++] = b.toByte()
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
        val buf = ByteArray(IO_BUFFER_SIZE)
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
