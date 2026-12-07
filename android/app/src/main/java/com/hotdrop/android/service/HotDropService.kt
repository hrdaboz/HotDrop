package com.hotdrop.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import com.hotdrop.android.HotDropApplication
import com.hotdrop.android.MainActivity
import com.hotdrop.android.R
import com.hotdrop.android.core.BackgroundControlQueue
import com.hotdrop.android.core.HostTransferCoordinator
import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.WebSocketCodec
import com.hotdrop.android.net.ConnectivityMonitor
import com.hotdrop.android.net.InternetSignalingClient
import com.hotdrop.android.provider.HotDropFileProvider
import com.hotdrop.android.server.HotDropLocalServer
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.CRC32

/**
 * `connectedDevice` Foreground Service keeping HotDrop's embedded HTTP/WS server,
 * optional Internet Signaling WS bridge, transfer coordinator, WakeLock, and WifiLock alive.
 */
class HotDropService : Service() {

    companion object {
        const val CHANNEL_ID = "hotdrop_session_channel"
        const val NOTIFICATION_ID = 5821
        const val ACTION_START = "com.hotdrop.android.ACTION_START"
        const val ACTION_REFRESH = "com.hotdrop.android.ACTION_REFRESH"
        const val ACTION_STOP = "com.hotdrop.android.ACTION_STOP"
    }

    data class PickedFile(
        val uri: Uri,
        val name: String,
        val size: Long,
        val mimeType: String
    )

    data class RelayStatus(
        val connecting: Boolean = false,
        val connected: Boolean = false,
        val serverUrl: String = "",
        val sessionId: String? = null,
        val token: String? = null,
        val joinUrl: String? = null,
        val myPeerId: String? = null,
        val error: String? = null
    )

    data class UiSnapshot(
        val sessionId: String,
        val token: String,
        val expiresAt: Long,
        val port: Int,
        val joinUrl: String,
        val serverRunning: Boolean,
        val network: ConnectivityMonitor.NetworkState,
        val relay: RelayStatus,
        val peers: List<HotDropSessionEngine.PeerInfo>,
        val transfers: List<HostTransferCoordinator.TransferState>
    )

    interface StateObserver {
        fun onUiStateChanged(state: UiSnapshot)
    }

    inner class LocalBinder : Binder() {
        fun getService(): HotDropService = this@HotDropService
    }

    private val binder = LocalBinder()
    private val observers = CopyOnWriteArrayList<StateObserver>()
    private val rng = SecureRandom()
    private val controlQueue = BackgroundControlQueue("HotDropControlThread")
    private val exportExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val relaySendExecutor: ExecutorService = Executors.newCachedThreadPool()

    @Volatile
    private var lastNotifyMs = 0L

    @Volatile
    private var lastStateSignature = ""

    private lateinit var engine: HotDropSessionEngine
    private lateinit var transferCoordinator: HostTransferCoordinator
    private lateinit var localServer: HotDropLocalServer
    private lateinit var connectivityMonitor: ConnectivityMonitor
    private lateinit var relayClient: InternetSignalingClient

    @Volatile
    private var relayStatus = RelayStatus()

    @Volatile
    private var relayPeers: List<HotDropSessionEngine.PeerInfo> = emptyList()

    private val relayPeerIds = java.util.Collections.synchronizedSet(HashSet<String>())
    private val activeRelayPumps = java.util.Collections.synchronizedSet(HashSet<String>())
    private val sharedUrisByFileId = java.util.concurrent.ConcurrentHashMap<String, PickedFile>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var serverStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()
        engine = HotDropSessionEngine(initialDeviceName = deviceName)
        connectivityMonitor = ConnectivityMonitor(this)
        relayClient = InternetSignalingClient(deviceNameProvider = { deviceName })

        val stagingDir = File(filesDir, "incoming")
        val receivedDir = File(filesDir, "received")
        stagingDir.mkdirs()
        receivedDir.mkdirs()

        transferCoordinator = HostTransferCoordinator(
            stagingDir = stagingDir,
            receivedDir = receivedDir,
            sendTargetedMessage = { targetPeerId, msg ->
                if (relayStatus.connected && relayPeerIds.contains(targetPeerId)) {
                    relayClient.sendMap(msg)
                } else {
                    engine.sendToPeer(targetPeerId, msg)
                }
            },
            isRelayPeer = { peerId ->
                relayStatus.connected && relayPeerIds.contains(peerId)
            }
        )

        transferCoordinator.listener = object : HostTransferCoordinator.Listener {
            override fun onTransfersChanged(transfers: List<HostTransferCoordinator.TransferState>) {
                val statusSig = transfers.joinToString("|") {
                    "${it.key}:${it.status}:${it.files.count { f -> f.exportUriString != null }}"
                }
                val now = System.currentTimeMillis()
                if (statusSig == lastStateSignature && (now - lastNotifyMs) < 200L) {
                    return
                }
                lastStateSignature = statusSig
                lastNotifyMs = now
                notifyObserversAndNotification()
            }

            override fun onIncomingFileSaved(
                transfer: HostTransferCoordinator.TransferState,
                fileItem: HostTransferCoordinator.TransferFileItem,
                file: File
            ) {
                val providerUri = HotDropFileProvider.getUriForReceivedFile(this@HotDropService, file)
                if (providerUri != null) {
                    transferCoordinator.updateExportedUri(
                        transfer.transferId,
                        fileItem.fileId,
                        providerUri.toString()
                    )
                }
                val cleanMime = fileItem.mime.substringBefore(';').ifBlank { "application/octet-stream" }
                exportExecutor.execute {
                    val exported = exportToDownloads(file, fileItem.name, cleanMime)
                    if (exported != null) {
                        transferCoordinator.updateExportedUri(
                            transfer.transferId,
                            fileItem.fileId,
                            exported.toString()
                        )
                    }
                }
            }
        }

        localServer = HotDropLocalServer(
            engine = engine,
            incomingDir = stagingDir,
            receivedDir = receivedDir,
            assetReader = { assetPath ->
                try {
                    assets.open(assetPath).use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
            },
            joinUrlProvider = { buildActiveJoinUrl() },
            connectivityProvider = {
                val map = LinkedHashMap(connectivityMonitor.currentState.toCapabilityMap())
                map["internetRelay"] = relayStatus.connected
                map
            },
            onUploadChunkProgress = { transferId, fileId, receivedBytes ->
                transferCoordinator.onUploadChunkProgress(transferId, fileId, receivedBytes)
            },
            onUploadFileCompleted = { transferId, fileId, savedFile, receivedBytes, verified, sha256 ->
                transferCoordinator.onUploadFileCompleted(
                    transferId, fileId, savedFile, receivedBytes, verified, sha256
                )
            },
            onDownloadBytesServed = { transferId, fileId, bytesDelta ->
                transferCoordinator.onDownloadBytesServed(transferId, fileId, bytesDelta)
            },
            isTransferStopped = { transferId ->
                transferCoordinator.isTransferPausedOrCancelled(transferId)
            }
        )

        engine.listener = object : HotDropSessionEngine.Listener {
            override fun onPeersChanged(peers: List<HotDropSessionEngine.PeerInfo>) {
                notifyObserversAndNotification()
            }

            override fun onSessionChanged(snapshot: HotDropSessionEngine.SessionSnapshot) {
                notifyObserversAndNotification()
            }

            override fun onHostTargetedMessage(fromPeerId: String, message: Map<String, Any?>) {
                val peerName = engine.snapshot().peers.firstOrNull { it.peerId == fromPeerId }?.deviceName
                    ?: fromPeerId
                transferCoordinator.handleTargetedMessage(fromPeerId, peerName, message)
                val msgType = message["type"] as? String
                if (msgType == "transfer_accept" || msgType == "transfer_resume") {
                    val transferId = message["transferId"] as? String
                    val tr = transferCoordinator.snapshotTransfers()
                        .firstOrNull { it.peerId == fromPeerId && it.transferId == transferId }
                    if (tr != null && tr.direction == HostTransferCoordinator.Direction.OUTGOING && tr.transport == "relay") {
                        startRelayOutgoingPump(tr)
                    }
                }
            }

            override fun onHostBinaryRelayChunk(
                fromPeerId: String,
                header: Map<String, Any?>,
                frameData: ByteArray,
                payloadOffset: Int,
                payloadLength: Int
            ) {
                transferCoordinator.handleIncomingBinaryRelayChunk(
                    fromPeerId, header, frameData, payloadOffset, payloadLength
                )
            }
        }

        relayClient.listener = object : InternetSignalingClient.Listener {
            override fun onRelayConnected(
                serverHttpBaseUrl: String,
                sessionId: String,
                token: String,
                expiresAt: Long,
                myPeerId: String,
                peers: List<HotDropSessionEngine.PeerInfo>
            ) {
                syncRelayPeers(myPeerId, peers)
                val joinUrl = "$serverHttpBaseUrl/?session=$sessionId&token=$token"
                relayStatus = RelayStatus(
                    connecting = false,
                    connected = true,
                    serverUrl = serverHttpBaseUrl,
                    sessionId = sessionId,
                    token = token,
                    joinUrl = joinUrl,
                    myPeerId = myPeerId,
                    error = null
                )
                notifyObserversAndNotification()
            }

            override fun onRelayPeersChanged(peers: List<HotDropSessionEngine.PeerInfo>) {
                syncRelayPeers(relayStatus.myPeerId, peers)
                notifyObserversAndNotification()
            }

            override fun onRelayMessage(fromPeerId: String, message: Map<String, Any?>) {
                val peerName = relayPeers.firstOrNull { it.peerId == fromPeerId }?.deviceName ?: fromPeerId
                transferCoordinator.handleTargetedMessage(fromPeerId, peerName, message)
                val msgType = message["type"] as? String
                if (msgType == "transfer_accept" || msgType == "transfer_resume") {
                    val transferId = message["transferId"] as? String
                    val tr = transferCoordinator.snapshotTransfers()
                        .firstOrNull { it.peerId == fromPeerId && it.transferId == transferId }
                    if (tr != null && tr.direction == HostTransferCoordinator.Direction.OUTGOING) {
                        startRelayOutgoingPump(tr)
                    }
                }
            }

            override fun onRelayBinaryChunk(
                fromPeerId: String,
                header: Map<String, Any?>,
                frameData: ByteArray,
                payloadOffset: Int,
                payloadLength: Int
            ) {
                transferCoordinator.handleIncomingBinaryRelayChunk(
                    fromPeerId, header, frameData, payloadOffset, payloadLength
                )
            }

            override fun onRelayDisconnected(reason: String?) {
                relayPeerIds.clear()
                relayPeers = emptyList()
                relayStatus = RelayStatus(
                    connecting = false,
                    connected = false,
                    serverUrl = relayStatus.serverUrl,
                    error = reason
                )
                notifyObserversAndNotification()
            }
        }

        acquireLocks()
        promoteToForeground()

        controlQueue.submit {
            val port = localServer.start()
            serverStarted = port > 0
            notifyObserversAndNotification()
        }

        connectivityMonitor.start(object : ConnectivityMonitor.Listener {
            override fun onNetworkStateChanged(state: ConnectivityMonitor.NetworkState) {
                val methodTag = when (state.method) {
                    ConnectivityMonitor.TransportMethod.HOTSPOT -> "hotspot"
                    ConnectivityMonitor.TransportMethod.WIFI_DIRECT -> "wifi-direct"
                    ConnectivityMonitor.TransportMethod.WIFI_LAN -> "wifi-lan"
                    ConnectivityMonitor.TransportMethod.INTERNET_ONLY -> "internet-relay"
                    ConnectivityMonitor.TransportMethod.OFFLINE -> null
                }
                controlQueue.submit {
                    engine.updateHostPresence(connectionMethod = methodTag)
                    notifyObserversAndNotification()
                }
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                refreshSessionAndNetwork(rotateSessionId = false)
            }
            else -> {
                promoteToForeground()
                notifyObserversAndNotification()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        connectivityMonitor.stop()
        Thread({
            try { relayClient.disconnect() } catch (_: Exception) {}
            try { localServer.stop() } catch (_: Exception) {}
        }, "HotDropStopThread").start()
        controlQueue.shutdownNow()
        exportExecutor.shutdownNow()
        relaySendExecutor.shutdownNow()
        serverStarted = false
        releaseLocks()
        super.onDestroy()
    }

    fun addObserver(observer: StateObserver) {
        observers.addIfAbsent(observer)
        observer.onUiStateChanged(currentSnapshot())
    }

    fun removeObserver(observer: StateObserver) {
        observers.remove(observer)
    }

    fun currentSnapshot(): UiSnapshot {
        val snap = engine.snapshot()
        val combinedPeers = ArrayList<HotDropSessionEngine.PeerInfo>(snap.peers.size + relayPeers.size)
        combinedPeers.addAll(snap.peers)
        for (rp in relayPeers) {
            if (rp.peerId != relayStatus.myPeerId && combinedPeers.none { it.peerId == rp.peerId }) {
                combinedPeers.add(rp)
            }
        }
        val activeSession = if (relayStatus.connected && !relayStatus.sessionId.isNullOrBlank()) {
            relayStatus.sessionId!!
        } else {
            snap.sessionId
        }
        val activeToken = if (relayStatus.connected && !relayStatus.token.isNullOrBlank()) {
            relayStatus.token!!
        } else {
            snap.token
        }
        return UiSnapshot(
            sessionId = activeSession,
            token = activeToken,
            expiresAt = snap.expiresAt,
            port = localServer.boundPort,
            joinUrl = buildActiveJoinUrl(),
            serverRunning = serverStarted,
            network = connectivityMonitor.currentState,
            relay = relayStatus,
            peers = combinedPeers,
            transfers = transferCoordinator.snapshotTransfers()
        )
    }

    fun refreshSessionAndNetwork(rotateSessionId: Boolean = false) {
        controlQueue.submit {
            engine.refreshSession(rotateSessionId = rotateSessionId)
            connectivityMonitor.refresh()
            notifyObserversAndNotification()
        }
    }

    fun switchToLanMode() {
        controlQueue.submit {
            connectivityMonitor.stopLocalHotspot()
            connectivityMonitor.stopWifiDirectGroup()
            connectivityMonitor.refresh()
            notifyObserversAndNotification()
        }
    }

    fun startHotspotMode(onError: (String) -> Unit) {
        connectivityMonitor.startLocalHotspot(onError)
    }

    fun startWifiDirectMode(onError: (String) -> Unit) {
        connectivityMonitor.startWifiDirectGroup(onError)
    }

    fun connectInternetRelay(serverUrl: String) {
        relayStatus = RelayStatus(connecting = true, connected = false, serverUrl = serverUrl.trim(), error = null)
        notifyObserversAndNotification()
        controlQueue.submit {
            relayClient.connect(serverUrl)
        }
    }

    fun disconnectInternetRelay() {
        controlQueue.submit {
            relayClient.disconnect()
            relayPeerIds.clear()
            relayPeers = emptyList()
            relayStatus = RelayStatus(connecting = false, connected = false, serverUrl = relayStatus.serverUrl)
            notifyObserversAndNotification()
        }
    }

    fun acceptIncomingOffer(peerId: String, transferId: String) {
        controlQueue.submit {
            transferCoordinator.acceptIncomingOffer(peerId, transferId)
        }
    }

    fun rejectIncomingOffer(peerId: String, transferId: String) {
        controlQueue.submit {
            transferCoordinator.rejectIncomingOffer(peerId, transferId)
        }
    }

    fun pauseTransfer(peerId: String, transferId: String) {
        controlQueue.submit {
            transferCoordinator.pauseTransfer(peerId, transferId)
        }
    }

    fun resumeTransfer(peerId: String, transferId: String) {
        controlQueue.submit {
            transferCoordinator.resumeTransfer(peerId, transferId)
            val tr = transferCoordinator.snapshotTransfers()
                .firstOrNull { it.peerId == peerId && it.transferId == transferId }
            if (tr != null && tr.direction == HostTransferCoordinator.Direction.OUTGOING && tr.transport == "relay") {
                startRelayOutgoingPump(tr)
            }
        }
    }

    fun cancelTransfer(peerId: String, transferId: String) {
        controlQueue.submit {
            transferCoordinator.cancelTransfer(peerId, transferId)
        }
    }

    fun clearFinishedTransfers() {
        controlQueue.submit {
            transferCoordinator.clearFinishedTransfers()
        }
    }

    fun sendFilesToPeers(targetPeerId: String?, pickedFiles: List<PickedFile>) {
        if (pickedFiles.isEmpty()) return
        controlQueue.submit {
            val snap = currentSnapshot()
            val remotePeers = snap.peers.filter { !it.isHost && it.peerId != relayStatus.myPeerId }
            val targets = when {
                !targetPeerId.isNullOrBlank() -> remotePeers.filter { it.peerId == targetPeerId }
                else -> {
                    val receivers = remotePeers.filter { it.role == "receive" }
                    if (receivers.isNotEmpty()) receivers else remotePeers
                }
            }
            if (targets.isEmpty()) return@submit

            for (target in targets) {
                val transferId = "tr_${randomHex(6)}"
                val isRelayPeer = relayStatus.connected && relayPeerIds.contains(target.peerId)
                val transport = if (isRelayPeer) "relay" else "http"
                val wireItems = ArrayList<HostTransferCoordinator.TransferFileItem>(pickedFiles.size)

                for ((idx, pf) in pickedFiles.withIndex()) {
                    val fileId = "f_${idx}_${randomHex(4)}"
                    sharedUrisByFileId[fileId] = pf
                    if (!isRelayPeer) {
                        localServer.registerSharedFile(object : HotDropLocalServer.SharedFileSource {
                            override val fileId: String = fileId
                            override val name: String = pf.name
                            override val size: Long = pf.size
                            override val mimeType: String = pf.mimeType
                            override fun openStream(): InputStream = openFastUriStream(pf.uri)
                        })
                    }
                    wireItems.add(
                        HostTransferCoordinator.TransferFileItem(
                            fileId = fileId,
                            name = pf.name,
                            size = pf.size,
                            mime = pf.mimeType
                        )
                    )
                }

                val lanSess = engine.snapshot()
                transferCoordinator.createOutgoingOffer(
                    targetPeerId = target.peerId,
                    targetPeerName = target.deviceName,
                    transferId = transferId,
                    transport = transport,
                    files = wireItems,
                    downloadUrlBuilder = { item ->
                        if (isRelayPeer) null
                        else "/api/download/${item.fileId}?session=${lanSess.sessionId}&token=${lanSess.token}&transferId=$transferId"
                    }
                )
            }
        }
    }

    fun hasNearbyWifiPermission(): Boolean = connectivityMonitor.hasNearbyWifiPermission()

    fun refreshLocalization() {
        notifyObserversAndNotification()
    }

    private fun openFastUriStream(uri: Uri): InputStream {
        val pfd = try {
            contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        }
        if (pfd != null) {
            return object : FileInputStream(pfd.fileDescriptor) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        try {
                            pfd.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
        return contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open $uri")
    }

    private fun startRelayOutgoingPump(tr: HostTransferCoordinator.TransferState) {
        if (!activeRelayPumps.add(tr.key)) return
        relaySendExecutor.execute {
            try {
                val isInternetRelay = relayStatus.connected && relayPeerIds.contains(tr.peerId)
                val chunkSize = 262_144
                val buf = ByteArray(chunkSize)
                for (item in tr.files) {
                    if (transferCoordinator.isTransferPausedOrCancelled(tr.transferId)) return@execute
                    if (item.completed) continue
                    if (item.size == 0L) {
                        val header = linkedMapOf<String, Any?>(
                            "type" to "relay_chunk",
                            "to" to tr.peerId,
                            "from" to (if (isInternetRelay) relayStatus.myPeerId else engine.hostPeerId),
                            "transferId" to tr.transferId,
                            "fileId" to item.fileId,
                            "chunkIndex" to 0,
                            "offset" to 0L,
                            "totalChunks" to 1L,
                            "crc32" to "00000000"
                        )
                        val frame = WebSocketCodec.encodeHd2Frame(header, ByteArray(0))
                        if (isInternetRelay) relayClient.sendBinary(frame) else engine.sendBinaryToPeer(tr.peerId, frame)
                        continue
                    }
                    val pf = sharedUrisByFileId[item.fileId] ?: continue
                    var offset = item.transferredBytes
                    if (offset >= item.size) continue
                    var chunkIdx = (offset / chunkSize).toInt()
                    try {
                        openFastUriStream(pf.uri).use { inp ->
                            var skipped = 0L
                            while (skipped < offset) {
                                val s = inp.skip(offset - skipped)
                                if (s <= 0) {
                                    if (inp.read() < 0) break
                                    skipped++
                                } else skipped += s
                            }
                            while (true) {
                                if (transferCoordinator.isTransferPausedOrCancelled(tr.transferId)) return@execute
                                var filled = 0
                                while (filled < chunkSize) {
                                    val n = inp.read(buf, filled, chunkSize - filled)
                                    if (n < 0) break
                                    filled += n
                                }
                                if (filled == 0) break
                                val crc = CRC32()
                                crc.update(buf, 0, filled)
                                val crcHex = crc.value.toString(16).padStart(8, '0')
                                val header = linkedMapOf<String, Any?>(
                                    "type" to "relay_chunk",
                                    "to" to tr.peerId,
                                    "from" to (if (isInternetRelay) relayStatus.myPeerId else engine.hostPeerId),
                                    "transferId" to tr.transferId,
                                    "fileId" to item.fileId,
                                    "chunkIndex" to chunkIdx,
                                    "offset" to offset,
                                    "totalChunks" to maxOf(1L, (item.size + chunkSize - 1) / chunkSize),
                                    "crc32" to crcHex
                                )
                                val frame = WebSocketCodec.encodeHd2Frame(header, buf, 0, filled)
                                val ok = if (isInternetRelay) {
                                    relayClient.sendBinary(frame)
                                } else {
                                    engine.sendBinaryToPeer(tr.peerId, frame)
                                }
                                if (!ok) return@execute
                                offset += filled
                                chunkIdx++
                                transferCoordinator.onDownloadBytesServed(tr.transferId, item.fileId, filled.toLong())
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } finally {
                activeRelayPumps.remove(tr.key)
            }
        }
    }

    private fun syncRelayPeers(myId: String?, peers: List<HotDropSessionEngine.PeerInfo>) {
        relayPeerIds.clear()
        for (p in peers) {
            if (p.peerId != myId) relayPeerIds.add(p.peerId)
        }
        relayPeers = peers
    }

    private fun exportToDownloads(srcFile: File, displayName: String, mimeType: String): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/HotDrop")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            contentResolver.openOutputStream(uri)?.use { out ->
                srcFile.inputStream().use { inp -> inp.copyTo(out, 65536) }
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun buildActiveJoinUrl(): String {
        if (relayStatus.connected && !relayStatus.joinUrl.isNullOrBlank()) {
            return relayStatus.joinUrl!!
        }
        val net = connectivityMonitor.currentState
        val hostIp = net.activeIp ?: "127.0.0.1"
        val snap = engine.snapshot()
        return "http://$hostIp:${localServer.boundPort}/?session=${snap.sessionId}&token=${snap.token}"
    }

    private fun notifyObserversAndNotification() {
        val state = currentSnapshot()
        updateNotification(state)
        for (observer in observers) {
            observer.onUiStateChanged(state)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HotDrop::SessionWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "HotDrop::SessionWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val localized = HotDropApplication.wrapLocaleContext(this)
        val channel = NotificationChannel(
            CHANNEL_ID,
            localized.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = localized.getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun promoteToForeground() {
        val notif = buildNotification(currentSnapshot())
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotification(state: UiSnapshot) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(state))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(state: UiSnapshot): Notification {
        val localized = HotDropApplication.wrapLocaleContext(this)
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val refreshIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, HotDropService::class.java).apply { action = ACTION_REFRESH },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, HotDropService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val remoteCount = state.peers.count { !it.isHost && it.peerId != state.relay.myPeerId }
        val hostLabel = if (state.relay.connected || state.network.activeIp != null) state.joinUrl
        else localized.getString(R.string.status_offline)
        val body = localized.getString(R.string.notif_body, hostLabel, remoteCount)

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hotdrop_logo)
            .setContentTitle(localized.getString(R.string.notif_title))
            .setContentText(body)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    localized.getString(R.string.notif_action_refresh),
                    refreshIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    localized.getString(R.string.notif_action_stop),
                    stopIntent
                ).build()
            )
            .build()
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
