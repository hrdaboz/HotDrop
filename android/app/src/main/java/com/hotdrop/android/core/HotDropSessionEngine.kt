package com.hotdrop.android.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin HotDrop Protocol v2 (`hotdrop/2`) session & role coordination engine.
 * Thread-safe and Android-free so it can run both inside HotDropService and JVM unit tests.
 */
class HotDropSessionEngine(
    initialDeviceName: String = "Android Host",
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    companion object {
        const val PROTOCOL_VERSION = 2
        const val DEFAULT_TTL_MS = 15L * 60L * 1000L
        const val MAX_RELAY_CHUNK_B64_CHARS = 393_216
        private const val SESSION_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        private val VALID_ROLES = setOf("idle", "send", "receive")
        private val VALID_CONNECTION_METHODS = setOf(
            "wifi-lan",
            "hotspot",
            "wifi-direct",
            "internet-p2p",
            "internet-relay"
        )
        private val TARGETED_TYPES = setOf(
            "transfer_offer",
            "transfer_accept",
            "transfer_reject",
            "transfer_pause",
            "transfer_resume",
            "transfer_cancel",
            "transfer_complete",
            "webrtc_signal",
            "relay_chunk",
            "relay_ack"
        )
        private val TRANSFER_ID_REQUIRED_TYPES = setOf(
            "transfer_offer",
            "transfer_accept",
            "transfer_reject",
            "transfer_pause",
            "transfer_resume",
            "transfer_cancel",
            "transfer_complete",
            "relay_chunk",
            "relay_ack"
        )
    }

    data class PeerInfo(
        val peerId: String,
        @Volatile var deviceName: String,
        val platform: String,
        @Volatile var role: String,
        val isHost: Boolean,
        val connectedAt: Long,
        val capabilities: Map<String, Any?>,
        @Volatile var connectionMethod: String? = null
    ) {
        fun toMap(): Map<String, Any?> {
            val map = linkedMapOf<String, Any?>(
                "peerId" to peerId,
                "deviceName" to deviceName,
                "platform" to platform,
                "role" to role,
                "isHost" to isHost,
                "connectedAt" to connectedAt,
                "capabilities" to capabilities
            )
            if (!connectionMethod.isNullOrBlank()) {
                map["connectionMethod"] = connectionMethod
            }
            return map
        }
    }

    interface ClientSink {
        val remoteAddress: String
        fun sendJson(json: String)
        fun sendBinary(data: ByteArray) {}
        fun closeConnection()
    }

    interface Listener {
        fun onPeersChanged(peers: List<PeerInfo>) {}
        fun onSessionChanged(snapshot: SessionSnapshot) {}
        fun onHostTargetedMessage(fromPeerId: String, message: Map<String, Any?>) {}
        fun onHostBinaryRelayChunk(
            fromPeerId: String,
            header: Map<String, Any?>,
            frameData: ByteArray,
            payloadOffset: Int,
            payloadLength: Int
        ) {}
    }

    data class SessionSnapshot(
        val sessionId: String,
        val token: String,
        val expiresAt: Long,
        val hostPeerId: String,
        val peers: List<PeerInfo>
    )

    private val rng = SecureRandom()
    private val lock = Any()
    private val clientSinks = ConcurrentHashMap<String, ClientSink>()
    private val peers = LinkedHashMap<String, PeerInfo>()

    @Volatile
    var sessionId: String = generateSessionId()
        private set

    @Volatile
    var token: String = generateToken()
        private set

    @Volatile
    var expiresAt: Long = clockMs() + ttlMs
        private set

    val hostPeerId: String = generatePeerId()

    @Volatile
    var listener: Listener? = null

    init {
        val hostCapabilities = linkedMapOf<String, Any?>(
            "webrtc" to true,
            "httpTransfer" to true,
            "relay" to true,
            "maxChunkSize" to 262144
        )
        peers[hostPeerId] = PeerInfo(
            peerId = hostPeerId,
            deviceName = initialDeviceName.ifBlank { "Android Host" },
            platform = "android",
            role = "idle",
            isHost = true,
            connectedAt = clockMs(),
            capabilities = hostCapabilities,
            connectionMethod = "wifi-lan"
        )
    }

    fun snapshot(): SessionSnapshot {
        synchronized(lock) {
            return SessionSnapshot(
                sessionId = sessionId,
                token = token,
                expiresAt = expiresAt,
                hostPeerId = hostPeerId,
                peers = peers.values.map { it.copy() }
            )
        }
    }

    fun updateHostPresence(deviceName: String? = null, role: String? = null, connectionMethod: String? = null) {
        var changed = false
        synchronized(lock) {
            val current = peers[hostPeerId] ?: return
            val cleanedName = deviceName?.trim()?.take(64)
            if (!cleanedName.isNullOrBlank() && current.deviceName != cleanedName) {
                current.deviceName = cleanedName
                changed = true
            }
            val normRole = role?.lowercase()
            if (normRole != null && normRole in VALID_ROLES && current.role != normRole) {
                current.role = normRole
                changed = true
            }
            val normMethod = connectionMethod?.lowercase()
            if (normMethod != null && normMethod in VALID_CONNECTION_METHODS && current.connectionMethod != normMethod) {
                current.connectionMethod = normMethod
                changed = true
            }
        }
        if (changed) {
            broadcastPeerList()
        }
    }

    fun updateHostDeviceName(name: String) {
        updateHostPresence(deviceName = name)
    }

    fun refreshSession(rotateSessionId: Boolean = false): SessionSnapshot {
        val snap: SessionSnapshot
        val payload: String
        synchronized(lock) {
            if (rotateSessionId) {
                sessionId = generateSessionId()
            }
            token = generateToken()
            expiresAt = clockMs() + ttlMs
            snap = snapshot()
            payload = JsonMini.stringify(
                linkedMapOf(
                    "type" to "session_refresh",
                    "sessionId" to sessionId,
                    "token" to token,
                    "expiresAt" to expiresAt
                )
            )
        }
        broadcastRaw(payload)
        listener?.onSessionChanged(snap)
        return snap
    }

    fun authenticate(candidateSession: String?, candidateToken: String?): AuthResult {
        val now = clockMs()
        synchronized(lock) {
            val normSession = candidateSession?.trim()?.uppercase().orEmpty()
            if (normSession.isEmpty() || normSession != sessionId) {
                return AuthResult.SessionNotFound
            }
            if (now >= expiresAt) {
                return AuthResult.TokenExpired
            }
            val provided = candidateToken?.trim().orEmpty()
            val expectedBytes = token.toByteArray(StandardCharsets.UTF_8)
            val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
            if (provided.isEmpty() || !MessageDigest.isEqual(expectedBytes, providedBytes)) {
                return AuthResult.InvalidToken
            }
            expiresAt = maxOf(expiresAt, now + ttlMs)
            return AuthResult.Ok
        }
    }

    enum class AuthResult {
        Ok,
        SessionNotFound,
        TokenExpired,
        InvalidToken
    }

    /**
     * Handles an incoming `hello` JSON message from a newly connected WebSocket client.
     * Returns the assigned `peerId` on success, or `null` after sending an `error` frame.
     */
    fun handleHello(sink: ClientSink, rawJson: String): String? {
        val msg = try {
            JsonMini.parseObject(rawJson)
        } catch (_: Exception) {
            sendError(sink, "BAD_REQUEST", "Malformed JSON")
            return null
        }

        val type = msg["type"] as? String
        if (type != "hello") {
            sendError(sink, "BAD_REQUEST", "First message must be hello")
            return null
        }

        val action = (msg["action"] as? String)?.lowercase() ?: "join"
        if (action != "join" && action != "create") {
            sendError(sink, "BAD_REQUEST", "Unsupported action: $action")
            return null
        }

        val requestedSession = msg["sessionId"] as? String
        val requestedToken = msg["token"] as? String
        when (authenticate(requestedSession, requestedToken)) {
            AuthResult.SessionNotFound -> {
                sendError(sink, "SESSION_NOT_FOUND", "Session not found")
                return null
            }
            AuthResult.TokenExpired -> {
                sendError(sink, "TOKEN_EXPIRED", "Session token expired")
                return null
            }
            AuthResult.InvalidToken -> {
                sendError(sink, "INVALID_TOKEN", "Invalid session token")
                return null
            }
            AuthResult.Ok -> Unit
        }

        val rawRole = (msg["role"] as? String)?.lowercase() ?: "idle"
        val role = if (rawRole in VALID_ROLES) rawRole else "idle"
        val deviceName = ((msg["deviceName"] as? String)?.trim().orEmpty())
            .take(64)
            .ifBlank { "Browser Device" }
        val rawPlatform = (msg["platform"] as? String)?.lowercase() ?: "web"
        val platform = if (rawPlatform in setOf("android", "web", "cli")) rawPlatform else "web"
        val rawConnMethod = (msg["connectionMethod"] as? String)?.lowercase()
        val connMethod = if (rawConnMethod != null && rawConnMethod in VALID_CONNECTION_METHODS) rawConnMethod else null

        @Suppress("UNCHECKED_CAST")
        val rawCaps = (msg["capabilities"] as? Map<String, Any?>) ?: emptyMap()
        val caps = linkedMapOf<String, Any?>(
            "webrtc" to (rawCaps["webrtc"] as? Boolean ?: true),
            "httpTransfer" to (rawCaps["httpTransfer"] as? Boolean ?: true),
            "relay" to (rawCaps["relay"] as? Boolean ?: true),
            "maxChunkSize" to ((rawCaps["maxChunkSize"] as? Number)?.toInt() ?: 65536)
        )

        val peerId: String
        val welcomeJson: String
        synchronized(lock) {
            peerId = generatePeerId()
            val peerInfo = PeerInfo(
                peerId = peerId,
                deviceName = deviceName,
                platform = platform,
                role = role,
                isHost = false,
                connectedAt = clockMs(),
                capabilities = caps,
                connectionMethod = connMethod
            )
            peers[peerId] = peerInfo
            clientSinks[peerId] = sink

            welcomeJson = JsonMini.stringify(
                linkedMapOf(
                    "type" to "welcome",
                    "protocolVersion" to PROTOCOL_VERSION,
                    "sessionId" to sessionId,
                    "token" to token,
                    "expiresAt" to expiresAt,
                    "peerId" to peerId,
                    "role" to role,
                    "hostPeerId" to hostPeerId,
                    "mode" to "lan",
                    "peers" to peers.values.map { it.toMap() }
                )
            )
        }

        sink.sendJson(welcomeJson)
        broadcastPeerList()
        return peerId
    }

    fun handleClientMessage(senderPeerId: String, rawJson: String) {
        val sink = clientSinks[senderPeerId] ?: return
        val msg = try {
            JsonMini.parseObject(rawJson)
        } catch (_: Exception) {
            sendError(sink, "BAD_REQUEST", "Malformed JSON")
            return
        }

        val type = msg["type"] as? String ?: run {
            sendError(sink, "BAD_REQUEST", "Missing message type")
            return
        }

        synchronized(lock) {
            expiresAt = maxOf(expiresAt, clockMs() + ttlMs)
        }

        when (type) {
            "ping" -> {
                sink.sendJson(
                    JsonMini.stringify(
                        linkedMapOf(
                            "type" to "pong",
                            "ts" to (msg["ts"] ?: clockMs())
                        )
                    )
                )
            }

            "role_select" -> {
                val role = (msg["role"] as? String)?.lowercase()
                if (role == null || role !in VALID_ROLES) {
                    sendError(sink, "BAD_REQUEST", "Invalid role")
                    return
                }
                val newName = (msg["deviceName"] as? String)?.trim()?.take(64)
                val newMethod = (msg["connectionMethod"] as? String)?.lowercase()
                synchronized(lock) {
                    val peer = peers[senderPeerId] ?: return
                    peer.role = role
                    if (!newName.isNullOrBlank()) {
                        peer.deviceName = newName
                    }
                    if (newMethod != null && newMethod in VALID_CONNECTION_METHODS) {
                        peer.connectionMethod = newMethod
                    }
                }
                broadcastPeerList()
            }

            in TARGETED_TYPES -> {
                val toPeerId = (msg["to"] as? String)?.trim()
                if (toPeerId.isNullOrEmpty()) {
                    sendError(sink, "BAD_REQUEST", "Missing target peerId 'to'")
                    return
                }
                if (toPeerId == senderPeerId) {
                    sendError(sink, "BAD_REQUEST", "Cannot target self")
                    return
                }
                if (type in TRANSFER_ID_REQUIRED_TYPES) {
                    val transferId = (msg["transferId"] as? String)?.trim()
                    if (transferId.isNullOrEmpty()) {
                        sendError(sink, "BAD_REQUEST", "Missing transferId")
                        return
                    }
                }
                if (type == "relay_chunk") {
                    val fileId = (msg["fileId"] as? String)?.trim()
                    val chunkIndex = (msg["chunkIndex"] as? Number)?.toLong() ?: -1L
                    val offset = (msg["offset"] as? Number)?.toLong() ?: -1L
                    if (fileId.isNullOrEmpty() || chunkIndex < 0L || offset < 0L) {
                        sendError(sink, "BAD_REQUEST", "Invalid relay_chunk metadata")
                        return
                    }
                    val dataB64 = msg["dataB64"] as? String
                    if (dataB64 != null && dataB64.length > MAX_RELAY_CHUNK_B64_CHARS) {
                        sendError(sink, "PAYLOAD_TOO_LARGE", "relay_chunk exceeds 384 KiB limit")
                        return
                    }
                }

                val targetExists = synchronized(lock) { peers.containsKey(toPeerId) }
                if (!targetExists) {
                    sendError(sink, "PEER_NOT_FOUND", "Target peer not found")
                    return
                }

                val forwarded = LinkedHashMap<String, Any?>(msg)
                forwarded["from"] = senderPeerId

                if (toPeerId == hostPeerId) {
                    listener?.onHostTargetedMessage(senderPeerId, forwarded)
                } else {
                    val targetSink = clientSinks[toPeerId]
                    if (targetSink == null) {
                        sendError(sink, "PEER_NOT_FOUND", "Target peer disconnected")
                        return
                    }
                    targetSink.sendJson(JsonMini.stringify(forwarded))
                }
            }

            else -> {
                sendError(sink, "BAD_REQUEST", "Unknown message type: $type")
            }
        }
    }

    fun handleClientBinaryMessage(senderPeerId: String, frameData: ByteArray) {
        val sink = clientSinks[senderPeerId] ?: return
        val hd2 = WebSocketCodec.decodeHd2Frame(frameData) ?: run {
            sendError(sink, "BAD_REQUEST", "Invalid binary HD2 frame")
            return
        }
        val header = hd2.header
        val toPeerId = (header["to"] as? String)?.trim()
        val transferId = (header["transferId"] as? String)?.trim()
        val fileId = (header["fileId"] as? String)?.trim()
        val chunkIndex = (header["chunkIndex"] as? Number)?.toLong() ?: -1L
        val offset = (header["offset"] as? Number)?.toLong() ?: -1L

        if (toPeerId.isNullOrEmpty() || toPeerId == senderPeerId ||
            transferId.isNullOrEmpty() || fileId.isNullOrEmpty() ||
            chunkIndex < 0L || offset < 0L
        ) {
            sendError(sink, "BAD_REQUEST", "Invalid binary relay_chunk metadata")
            return
        }

        val targetExists = synchronized(lock) {
            expiresAt = maxOf(expiresAt, clockMs() + ttlMs)
            peers.containsKey(toPeerId)
        }
        if (!targetExists) {
            sendError(sink, "PEER_NOT_FOUND", "Target peer not found")
            return
        }

        val forwardedHeader = LinkedHashMap<String, Any?>(header)
        forwardedHeader["from"] = senderPeerId
        if (!forwardedHeader.containsKey("type")) {
            forwardedHeader["type"] = "relay_chunk"
        }

        if (toPeerId == hostPeerId) {
            listener?.onHostBinaryRelayChunk(
                senderPeerId,
                forwardedHeader,
                frameData,
                hd2.payloadOffset,
                hd2.payloadLength
            )
        } else {
            val targetSink = clientSinks[toPeerId]
            if (targetSink == null) {
                sendError(sink, "PEER_NOT_FOUND", "Target peer disconnected")
                return
            }
            val fastPath = header["from"] == senderPeerId && header["type"] == "relay_chunk"
            val outBytes = if (fastPath) {
                frameData
            } else {
                WebSocketCodec.encodeHd2Frame(
                    forwardedHeader,
                    frameData,
                    hd2.payloadOffset,
                    hd2.payloadLength
                )
            }
            try {
                targetSink.sendBinary(outBytes)
            } catch (_: Exception) {
            }
        }
    }

    fun sendBinaryToPeer(targetPeerId: String, frameBytes: ByteArray): Boolean {
        val sink = clientSinks[targetPeerId] ?: return false
        return try {
            sink.sendBinary(frameBytes)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun removePeer(peerId: String) {
        val removed: Boolean
        synchronized(lock) {
            clientSinks.remove(peerId)
            removed = peers.remove(peerId) != null
        }
        if (removed) {
            broadcastPeerList()
        }
    }

    fun sendToPeer(targetPeerId: String, message: Map<String, Any?>): Boolean {
        val payload = LinkedHashMap(message)
        if (!payload.containsKey("from")) {
            payload["from"] = hostPeerId
        }
        val sink = clientSinks[targetPeerId] ?: return false
        return try {
            sink.sendJson(JsonMini.stringify(payload))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun buildSessionApiMap(joinUrl: String, connectivity: Map<String, Boolean>): Map<String, Any?> {
        synchronized(lock) {
            return linkedMapOf(
                "protocolVersion" to PROTOCOL_VERSION,
                "sessionId" to sessionId,
                "token" to token,
                "expiresAt" to expiresAt,
                "mode" to "lan",
                "hostPeerId" to hostPeerId,
                "joinUrl" to joinUrl,
                "connectivity" to connectivity,
                "peers" to peers.values.map { it.toMap() }
            )
        }
    }

    private fun broadcastPeerList() {
        val listCopy: List<PeerInfo>
        val json: String
        synchronized(lock) {
            listCopy = peers.values.map { it.copy() }
            json = JsonMini.stringify(
                linkedMapOf(
                    "type" to "peer_list",
                    "sessionId" to sessionId,
                    "hostPeerId" to hostPeerId,
                    "peers" to peers.values.map { it.toMap() }
                )
            )
        }
        broadcastRaw(json)
        listener?.onPeersChanged(listCopy)
    }

    private fun broadcastRaw(json: String) {
        for (sink in clientSinks.values) {
            try {
                sink.sendJson(json)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendError(sink: ClientSink, code: String, message: String) {
        try {
            sink.sendJson(
                JsonMini.stringify(
                    linkedMapOf(
                        "type" to "error",
                        "code" to code,
                        "message" to message
                    )
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun generateSessionId(): String {
        val chars = CharArray(8)
        for (i in chars.indices) {
            chars[i] = SESSION_ALPHABET[rng.nextInt(SESSION_ALPHABET.length)]
        }
        return String(chars)
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        rng.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun generatePeerId(): String {
        val bytes = ByteArray(6)
        rng.nextBytes(bytes)
        val sb = StringBuilder("p_")
        for (b in bytes) {
            sb.append(((b.toInt() ushr 4) and 0xF).toString(16))
            sb.append((b.toInt() and 0xF).toString(16))
        }
        return sb.toString()
    }
}
