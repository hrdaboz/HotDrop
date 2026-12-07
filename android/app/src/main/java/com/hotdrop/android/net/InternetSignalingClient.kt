package com.hotdrop.android.net

import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.JsonMini
import com.hotdrop.android.core.WebSocketCodec
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin/Java RFC 6455 WebSocket client (`ws://` and `wss://`) bridging Android
 * into a public HotDrop v2 signaling server for cross-network Internet Relay sessions.
 */
class InternetSignalingClient(
    private val deviceNameProvider: () -> String
) {

    interface Listener {
        fun onRelayConnected(
            serverHttpBaseUrl: String,
            sessionId: String,
            token: String,
            expiresAt: Long,
            myPeerId: String,
            peers: List<HotDropSessionEngine.PeerInfo>
        )
        fun onRelayPeersChanged(peers: List<HotDropSessionEngine.PeerInfo>)
        fun onRelayMessage(fromPeerId: String, message: Map<String, Any?>)
        fun onRelayBinaryChunk(
            fromPeerId: String,
            header: Map<String, Any?>,
            frameData: ByteArray,
            payloadOffset: Int,
            payloadLength: Int
        ) {}
        fun onRelayDisconnected(reason: String?)
    }

    private val rng = SecureRandom()
    private val running = AtomicBoolean(false)
    private val writeLock = Any()

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readerThread: Thread? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var relayBaseHttpUrl: String? = null
        private set

    @Volatile
    var relaySessionId: String? = null
        private set

    @Volatile
    var relayToken: String? = null
        private set

    @Volatile
    var relayExpiresAt: Long = 0L
        private set

    @Volatile
    var relayPeerId: String? = null
        private set

    @Volatile
    var listener: Listener? = null

    fun connect(rawServerUrl: String) {
        disconnect()
        val normalized = normalizeWsUri(rawServerUrl)
        if (normalized == null) {
            listener?.onRelayDisconnected("Invalid signaling URL")
            return
        }
        val (wsUri, httpBase) = normalized
        relayBaseHttpUrl = httpBase
        running.set(true)

        readerThread = Thread({
            try {
                val host = wsUri.host
                val isTls = wsUri.scheme.equals("wss", ignoreCase = true)
                val port = if (wsUri.port > 0) wsUri.port else if (isTls) 443 else 80
                val path = (wsUri.rawPath?.takeIf { it.isNotBlank() } ?: "/") +
                    (wsUri.rawQuery?.let { "?$it" } ?: "")

                val sock = if (isTls) {
                    SSLSocketFactory.getDefault().createSocket()
                } else {
                    Socket()
                }
                sock.connect(InetSocketAddress(host, port), 10_000)
                sock.tcpNoDelay = true
                try {
                    sock.receiveBufferSize = 524_288
                    sock.sendBufferSize = 524_288
                } catch (_: Exception) {
                }
                socket = sock

                val inp = BufferedInputStream(sock.getInputStream(), 524_288)
                val out = BufferedOutputStream(sock.getOutputStream(), 262_144)
                output = out

                val keyBytes = ByteArray(16)
                rng.nextBytes(keyBytes)
                val secKey = Base64.getEncoder().encodeToString(keyBytes)

                val req = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(host)
                    if ((isTls && port != 443) || (!isTls && port != 80)) {
                        append(':').append(port)
                    }
                    append("\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                    append("Sec-WebSocket-Version: 13\r\n\r\n")
                }
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                val statusLine = readHttpHandshake(inp)
                if (!statusLine.contains("101")) {
                    throw IllegalStateException("WebSocket upgrade failed: $statusLine")
                }

                // Send hello (action = create)
                sendJson(
                    JsonMini.stringify(
                        linkedMapOf(
                            "type" to "hello",
                            "protocolVersion" to HotDropSessionEngine.PROTOCOL_VERSION,
                            "action" to "create",
                            "deviceName" to deviceNameProvider(),
                            "platform" to "android",
                            "role" to "idle",
                            "connectionMethod" to "internet-relay",
                            "capabilities" to linkedMapOf(
                                "webrtc" to false,
                                "httpTransfer" to false,
                                "relay" to true,
                                "binaryRelay" to true,
                                "maxChunkSize" to 262144
                            )
                        )
                    )
                )

                val fragBuf = ByteArrayOutputStream()
                var fragOpcode = WebSocketCodec.OPCODE_TEXT
                while (running.get() && !sock.isClosed) {
                    val frame = WebSocketCodec.readFrame(inp) ?: break
                    when (frame.opcode) {
                        WebSocketCodec.OPCODE_CLOSE -> break
                        WebSocketCodec.OPCODE_PING -> {
                            sendFrame(WebSocketCodec.OPCODE_PONG, frame.payload)
                        }
                        WebSocketCodec.OPCODE_TEXT -> {
                            if (frame.fin) {
                                handleServerJson(frame.text())
                            } else {
                                fragOpcode = WebSocketCodec.OPCODE_TEXT
                                fragBuf.reset()
                                fragBuf.write(frame.payload)
                            }
                        }
                        WebSocketCodec.OPCODE_BINARY -> {
                            if (frame.fin) {
                                handleServerBinary(frame.payload)
                            } else {
                                fragOpcode = WebSocketCodec.OPCODE_BINARY
                                fragBuf.reset()
                                fragBuf.write(frame.payload)
                            }
                        }
                        WebSocketCodec.OPCODE_CONTINUATION -> {
                            fragBuf.write(frame.payload)
                            if (frame.fin) {
                                val bytes = fragBuf.toByteArray()
                                fragBuf.reset()
                                if (fragOpcode == WebSocketCodec.OPCODE_BINARY) {
                                    handleServerBinary(bytes)
                                } else {
                                    handleServerJson(String(bytes, StandardCharsets.UTF_8))
                                }
                            }
                        }
                    }
                }
                if (running.get()) {
                    cleanupConnection("Disconnected")
                }
            } catch (e: Exception) {
                if (running.get()) {
                    cleanupConnection(e.message ?: "Connection failed")
                }
            }
        }, "HotDropRelayThread").apply {
            isDaemon = true
            start()
        }
    }

    fun disconnect() {
        running.set(false)
        cleanupConnection(null)
    }

    fun sendMap(message: Map<String, Any?>): Boolean {
        return sendJson(JsonMini.stringify(message))
    }

    fun sendJson(json: String): Boolean {
        return sendFrame(WebSocketCodec.OPCODE_TEXT, json.toByteArray(StandardCharsets.UTF_8))
    }

    fun sendBinary(frameBytes: ByteArray): Boolean {
        return sendFrame(WebSocketCodec.OPCODE_BINARY, frameBytes)
    }

    private fun handleServerBinary(frameData: ByteArray) {
        val hd2 = WebSocketCodec.decodeHd2Frame(frameData) ?: return
        val from = (hd2.header["from"] as? String) ?: return
        listener?.onRelayBinaryChunk(from, hd2.header, frameData, hd2.payloadOffset, hd2.payloadLength)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        val out = output ?: return false
        return try {
            val mask = ByteArray(4)
            rng.nextBytes(mask)
            synchronized(writeLock) {
                WebSocketCodec.writeMaskedFrame(out, opcode, payload, mask)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun handleServerJson(raw: String) {
        val msg = try {
            JsonMini.parseObject(raw)
        } catch (_: Exception) {
            return
        }
        when (msg["type"] as? String) {
            "welcome" -> {
                isConnected = true
                relaySessionId = msg["sessionId"] as? String
                relayToken = msg["token"] as? String
                relayExpiresAt = (msg["expiresAt"] as? Number)?.toLong() ?: 0L
                relayPeerId = msg["peerId"] as? String
                val peers = parsePeers(msg["peers"])
                listener?.onRelayConnected(
                    serverHttpBaseUrl = relayBaseHttpUrl.orEmpty(),
                    sessionId = relaySessionId.orEmpty(),
                    token = relayToken.orEmpty(),
                    expiresAt = relayExpiresAt,
                    myPeerId = relayPeerId.orEmpty(),
                    peers = peers
                )
            }

            "peer_list" -> {
                listener?.onRelayPeersChanged(parsePeers(msg["peers"]))
            }

            "error" -> {
                val m = (msg["message"] as? String) ?: (msg["code"] as? String) ?: "Relay error"
                if (!isConnected) {
                    cleanupConnection(m)
                }
            }

            else -> {
                val from = (msg["from"] as? String) ?: return
                listener?.onRelayMessage(from, msg)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parsePeers(raw: Any?): List<HotDropSessionEngine.PeerInfo> {
        val list = raw as? List<Map<String, Any?>> ?: return emptyList()
        return list.mapNotNull { m ->
            val id = m["peerId"] as? String ?: return@mapNotNull null
            HotDropSessionEngine.PeerInfo(
                peerId = id,
                deviceName = (m["deviceName"] as? String) ?: id,
                platform = (m["platform"] as? String) ?: "web",
                role = (m["role"] as? String) ?: "idle",
                isHost = (m["isHost"] as? Boolean) ?: (id == relayPeerId),
                connectedAt = (m["connectedAt"] as? Number)?.toLong() ?: 0L,
                capabilities = (m["capabilities"] as? Map<String, Any?>) ?: emptyMap(),
                connectionMethod = m["connectionMethod"] as? String
            )
        }
    }

    private fun cleanupConnection(reason: String?) {
        val wasConnected = isConnected
        isConnected = false
        relaySessionId = null
        relayToken = null
        relayPeerId = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        output = null
        if (reason != null || wasConnected) {
            listener?.onRelayDisconnected(reason)
        }
    }

    private fun readHttpHandshake(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var tail = 0
        while (buf.size() < 16384) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            tail = ((tail shl 8) or b) and 0xFFFFFFFF.toInt()
            if (tail == 0x0D0A0D0A) break
        }
        val text = String(buf.toByteArray(), StandardCharsets.US_ASCII)
        return text.lineSequence().firstOrNull().orEmpty()
    }

    private fun normalizeWsUri(raw: String): Pair<URI, String>? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = when {
            trimmed.startsWith("ws://", ignoreCase = true) ||
                trimmed.startsWith("wss://", ignoreCase = true) -> trimmed
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            else -> "wss://$trimmed"
        }
        return try {
            val uri = URI(withScheme)
            if (uri.host.isNullOrBlank()) return null
            val httpScheme = if (uri.scheme.equals("wss", ignoreCase = true)) "https" else "http"
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            val httpBase = "$httpScheme://${uri.host}$portPart"
            Pair(uri, httpBase)
        } catch (_: Exception) {
            null
        }
    }
}
