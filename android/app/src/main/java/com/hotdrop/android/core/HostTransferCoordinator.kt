package com.hotdrop.android.core

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * Coordinates both incoming (Browser -> Android) and outgoing (Android -> Browser) transfers
 * with strict `(peerId, transferId)` isolation, explicit host confirmation, live throughput/ETA,
 * HTTP streaming progress, and optional WebSocket `relay_chunk` fallback for Internet mode.
 */
class HostTransferCoordinator(
    private val stagingDir: File,
    private val receivedDir: File,
    private val sendTargetedMessage: (targetPeerId: String, message: Map<String, Any?>) -> Boolean,
    private val isRelayPeer: (peerId: String) -> Boolean = { false },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    enum class Direction {
        INCOMING,
        OUTGOING
    }

    data class TransferFileItem(
        val fileId: String,
        val name: String,
        val size: Long,
        val mime: String,
        val sha256: String? = null,
        @Volatile var transferredBytes: Long = 0L,
        @Volatile var completed: Boolean = false,
        @Volatile var savedFile: File? = null,
        @Volatile var exportUriString: String? = null
    )

    data class TransferState(
        val key: String,
        val peerId: String,
        val peerName: String,
        val transferId: String,
        val direction: Direction,
        val transport: String,
        val files: List<TransferFileItem>,
        val totalBytes: Long,
        @Volatile var transferredBytes: Long = 0L,
        @Volatile var status: String = "offered", // offered, transferring, paused, completed, rejected, cancelled, error
        @Volatile var bytesPerSec: Long = 0L,
        @Volatile var etaSeconds: Long = -1L,
        @Volatile var verified: Boolean = true,
        val createdAtMs: Long,
        @Volatile var activeStartedMs: Long = 0L,
        @Volatile var lastSampleMs: Long = createdAtMs,
        @Volatile var lastSampleBytes: Long = 0L,
        val speedSamples: ArrayDeque<Pair<Long, Long>> = ArrayDeque()
    ) {
        val progressPercent: Int
            get() = when {
                status == "completed" -> 100
                totalBytes <= 0L -> 0
                else -> ((transferredBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            }
    }

    interface Listener {
        fun onTransfersChanged(transfers: List<TransferState>) {}
        fun onIncomingFileSaved(transfer: TransferState, fileItem: TransferFileItem, file: File) {}
    }

    private val transfersByKey = ConcurrentHashMap<String, TransferState>()

    @Volatile
    private var lastProgressNotifyMs = 0L

    @Volatile
    var listener: Listener? = null

    fun snapshotTransfers(): List<TransferState> {
        return transfersByKey.values.sortedByDescending { it.createdAtMs }.map { tr ->
            synchronized(tr) {
                tr.copy(
                    files = tr.files.map { f -> f.copy() },
                    speedSamples = ArrayDeque()
                )
            }
        }
    }

    private fun findActiveTransfer(transferId: String, fileId: String? = null): TransferState? {
        val safeTid = sanitizeId(transferId)
        val safeFid = fileId?.let { sanitizeId(it) }
        val candidates = transfersByKey.values.filter {
            (it.transferId == transferId || sanitizeId(it.transferId) == safeTid) &&
                it.status != "rejected"
        }
        if (candidates.isEmpty()) return null
        if (!fileId.isNullOrBlank()) {
            val exact = candidates.firstOrNull { tr ->
                tr.files.any { f -> f.fileId == fileId || sanitizeId(f.fileId) == safeFid }
            }
            if (exact != null) return exact
        }
        return candidates.firstOrNull { it.status == "transferring" || it.status == "paused" }
            ?: candidates.firstOrNull()
    }

    fun isTransferPausedOrCancelled(transferId: String): Boolean {
        val tr = findActiveTransfer(transferId) ?: return false
        return tr.status == "paused" || tr.status == "cancelled" || tr.status == "rejected"
    }

    fun handleTargetedMessage(
        fromPeerId: String,
        fromPeerName: String,
        message: Map<String, Any?>
    ) {
        val type = message["type"] as? String ?: return
        val rawTransferId = (message["transferId"] as? String)?.trim() ?: return
        val safeTransferId = sanitizeId(rawTransferId)
        val key = transferKey(fromPeerId, rawTransferId)

        when (type) {
            "transfer_offer" -> {
                @Suppress("UNCHECKED_CAST")
                val rawFiles = (message["files"] as? List<Map<String, Any?>>) ?: emptyList()
                val items = ArrayList<TransferFileItem>(rawFiles.size)
                var total = (message["totalBytes"] as? Number)?.toLong() ?: 0L
                var computedSum = 0L

                for (f in rawFiles) {
                    val fileId = (f["fileId"] as? String)?.trim()
                    if (fileId.isNullOrEmpty()) continue
                    val name = HttpProtocolUtils.sanitizeFilename((f["name"] as? String) ?: "file.bin")
                    val size = ((f["size"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                    val mime = (f["mime"] as? String)?.takeIf { it.isNotBlank() }
                        ?: HttpProtocolUtils.guessMimeType(name).substringBefore(';')
                    val sha = f["sha256"] as? String
                    items.add(TransferFileItem(fileId = fileId, name = name, size = size, mime = mime, sha256 = sha))
                    computedSum += size
                }
                if (total <= 0L) total = computedSum

                val now = clockMs()
                val transport = ((message["transport"] as? String)?.lowercase()) ?: "http"
                val tr = TransferState(
                    key = key,
                    peerId = fromPeerId,
                    peerName = fromPeerName.ifBlank { fromPeerId },
                    transferId = rawTransferId,
                    direction = Direction.INCOMING,
                    transport = transport,
                    files = items,
                    totalBytes = total,
                    status = "offered",
                    createdAtMs = now
                )
                transfersByKey[key] = tr
                notifyChanged()
            }

            "transfer_accept" -> {
                val tr = transfersByKey[key] ?: return
                @Suppress("UNCHECKED_CAST")
                val offsets = message["resumeOffsets"] as? Map<String, Any?>
                synchronized(tr) {
                    if (tr.status == "cancelled") return
                    if (offsets != null) {
                        for (item in tr.files) {
                            val off = (offsets[item.fileId] as? Number)?.toLong()
                            if (off != null) {
                                item.transferredBytes = off.coerceIn(0L, item.size)
                                item.completed = item.size > 0L && item.transferredBytes >= item.size
                            }
                        }
                        tr.transferredBytes = tr.files.sumOf { it.transferredBytes }
                    }
                    tr.status = "transferring"
                    resetSpeedWindowLocked(tr, tr.transferredBytes)
                }
                notifyChanged()
            }

            "transfer_reject" -> {
                val tr = transfersByKey[key] ?: return
                synchronized(tr) {
                    tr.status = "rejected"
                }
                notifyChanged()
            }

            "transfer_pause" -> {
                val tr = transfersByKey[key] ?: return
                synchronized(tr) {
                    if (tr.status == "transferring" || tr.status == "offered") {
                        tr.status = "paused"
                        tr.bytesPerSec = 0L
                    }
                }
                notifyChanged()
            }

            "transfer_resume" -> {
                val tr = transfersByKey[key] ?: return
                @Suppress("UNCHECKED_CAST")
                val offsets = message["resumeOffsets"] as? Map<String, Any?>
                synchronized(tr) {
                    if (tr.status == "cancelled" || tr.status == "rejected") return
                    if (offsets != null) {
                        for (item in tr.files) {
                            val off = (offsets[item.fileId] as? Number)?.toLong()
                            if (off != null) {
                                item.transferredBytes = off.coerceIn(0L, item.size)
                                item.completed = item.size > 0L && item.transferredBytes >= item.size
                            }
                        }
                        tr.transferredBytes = tr.files.sumOf { it.transferredBytes }
                    }
                    tr.status = "transferring"
                    resetSpeedWindowLocked(tr, tr.transferredBytes)
                }
                notifyChanged()
            }

            "transfer_cancel" -> {
                val tr = transfersByKey[key] ?: return
                synchronized(tr) {
                    tr.status = "cancelled"
                    tr.bytesPerSec = 0L
                }
                if (tr.direction == Direction.INCOMING) {
                    cleanupStagingParts(safeTransferId)
                }
                notifyChanged()
            }

            "transfer_complete" -> {
                val tr = transfersByKey[key] ?: return
                val fileId = (message["fileId"] as? String)?.trim()
                val received = (message["receivedBytes"] as? Number)?.toLong()
                synchronized(tr) {
                    if (!fileId.isNullOrEmpty()) {
                        val item = tr.files.firstOrNull { it.fileId == fileId }
                        if (item != null) {
                            item.completed = true
                            if (received != null) item.transferredBytes = maxOf(item.transferredBytes, received)
                            else item.transferredBytes = item.size
                        }
                    }
                    recomputeProgressLocked(tr, forceAllDone = tr.files.all { it.completed } || fileId == null)
                }
                notifyChanged()
            }

            "relay_chunk" -> {
                handleIncomingRelayChunk(fromPeerId, rawTransferId, safeTransferId, message)
            }
        }
    }

    fun acceptIncomingOffer(peerId: String, transferId: String): Boolean {
        val key = transferKey(peerId, transferId)
        val tr = transfersByKey[key] ?: return false
        val safeTransferId = sanitizeId(transferId)
        val acceptedFileIds = ArrayList<String>(tr.files.size)
        val resumeOffsets = LinkedHashMap<String, Long>(tr.files.size)

        var existingSum = 0L
        synchronized(tr) {
            if (tr.direction != Direction.INCOMING || tr.status == "cancelled" || tr.status == "rejected") {
                return false
            }
            for (f in tr.files) {
                val partFile = File(File(stagingDir, safeTransferId), "${sanitizeId(f.fileId)}.part")
                val existing = if (partFile.exists()) partFile.length().coerceAtMost(f.size) else 0L
                f.transferredBytes = existing
                existingSum += existing
                acceptedFileIds.add(f.fileId)
                resumeOffsets[f.fileId] = existing
            }
            tr.transferredBytes = existingSum
            tr.status = "transferring"
            resetSpeedWindowLocked(tr, existingSum)
        }

        val replyTransport = if (tr.transport == "relay" || isRelayPeer(peerId)) "relay" else "http"
        sendTargetedMessage(
            peerId,
            linkedMapOf(
                "type" to "transfer_accept",
                "to" to peerId,
                "transferId" to transferId,
                "transport" to replyTransport,
                "acceptedFileIds" to acceptedFileIds,
                "resumeOffsets" to resumeOffsets
            )
        )
        notifyChanged()
        return true
    }

    fun rejectIncomingOffer(peerId: String, transferId: String): Boolean {
        val key = transferKey(peerId, transferId)
        val tr = transfersByKey[key] ?: return false
        synchronized(tr) {
            tr.status = "rejected"
            tr.bytesPerSec = 0L
        }
        sendTargetedMessage(
            peerId,
            linkedMapOf(
                "type" to "transfer_reject",
                "to" to peerId,
                "transferId" to transferId,
                "reason" to "user_declined"
            )
        )
        notifyChanged()
        return true
    }

    fun createOutgoingOffer(
        targetPeerId: String,
        targetPeerName: String,
        transferId: String,
        transport: String,
        files: List<TransferFileItem>,
        downloadUrlBuilder: (TransferFileItem) -> String?
    ): TransferState {
        val key = transferKey(targetPeerId, transferId)
        val safeTransferId = sanitizeId(transferId)
        val totalBytes = files.sumOf { it.size }
        val tr = TransferState(
            key = key,
            peerId = targetPeerId,
            peerName = targetPeerName.ifBlank { targetPeerId },
            transferId = transferId,
            direction = Direction.OUTGOING,
            transport = transport,
            files = files,
            totalBytes = totalBytes,
            status = "offered",
            createdAtMs = clockMs()
        )
        transfersByKey[key] = tr

        val wireFiles = files.map { f ->
            val m = linkedMapOf<String, Any?>(
                "fileId" to f.fileId,
                "name" to f.name,
                "size" to f.size,
                "mime" to f.mime,
                "chunkSize" to 65536,
                "totalChunks" to maxOf(1L, (f.size + 65535L) / 65536L)
            )
            val url = downloadUrlBuilder(f)
            if (!url.isNullOrBlank()) m["downloadUrl"] = url
            m
        }

        sendTargetedMessage(
            targetPeerId,
            linkedMapOf(
                "type" to "transfer_offer",
                "to" to targetPeerId,
                "transferId" to transferId,
                "transport" to transport,
                "totalBytes" to totalBytes,
                "files" to wireFiles
            )
        )
        notifyChanged()
        return tr
    }

    fun pauseTransfer(peerId: String, transferId: String) {
        val tr = transfersByKey[transferKey(peerId, transferId)] ?: return
        synchronized(tr) {
            if (tr.status != "transferring" && tr.status != "offered") return
            tr.status = "paused"
            tr.bytesPerSec = 0L
        }
        sendTargetedMessage(
            peerId,
            linkedMapOf(
                "type" to "transfer_pause",
                "to" to peerId,
                "transferId" to transferId
            )
        )
        notifyChanged()
    }

    fun resumeTransfer(peerId: String, transferId: String) {
        val tr = transfersByKey[transferKey(peerId, transferId)] ?: return
        val safeTransferId = sanitizeId(transferId)
        val resumeOffsets = LinkedHashMap<String, Long>()
        synchronized(tr) {
            if (tr.status != "paused") return
            tr.status = "transferring"
            resetSpeedWindowLocked(tr, tr.transferredBytes)
            if (tr.direction == Direction.INCOMING) {
                for (f in tr.files) {
                    val partFile = File(File(stagingDir, safeTransferId), "${sanitizeId(f.fileId)}.part")
                    val off = if (partFile.exists()) partFile.length().coerceAtMost(f.size) else f.transferredBytes
                    resumeOffsets[f.fileId] = off
                }
            }
        }
        val msg = linkedMapOf<String, Any?>(
            "type" to "transfer_resume",
            "to" to peerId,
            "transferId" to transferId
        )
        if (resumeOffsets.isNotEmpty()) {
            msg["resumeOffsets"] = resumeOffsets
        }
        sendTargetedMessage(peerId, msg)
        notifyChanged()
    }

    fun cancelTransfer(peerId: String, transferId: String) {
        val tr = transfersByKey[transferKey(peerId, transferId)] ?: return
        synchronized(tr) {
            tr.status = "cancelled"
            tr.bytesPerSec = 0L
        }
        if (tr.direction == Direction.INCOMING) {
            cleanupStagingParts(sanitizeId(transferId))
        }
        sendTargetedMessage(
            peerId,
            linkedMapOf(
                "type" to "transfer_cancel",
                "to" to peerId,
                "transferId" to transferId,
                "reason" to "cancelled_by_user"
            )
        )
        notifyChanged()
    }

    fun onUploadChunkProgress(transferId: String, fileId: String, receivedBytes: Long) {
        val tr = findActiveTransfer(transferId, fileId) ?: return
        synchronized(tr) {
            if (tr.status == "cancelled" || tr.status == "rejected") return
            val item = tr.files.firstOrNull { it.fileId == fileId || sanitizeId(it.fileId) == sanitizeId(fileId) }
            if (item != null) {
                item.transferredBytes = maxOf(item.transferredBytes, receivedBytes.coerceAtMost(item.size))
            }
            recomputeProgressLocked(tr, forceAllDone = false)
        }
        notifyProgressThrottled()
    }

    fun onUploadFileCompleted(
        transferId: String,
        fileId: String,
        savedFile: File?,
        receivedBytes: Long,
        verified: Boolean,
        sha256: String?
    ) {
        val tr = findActiveTransfer(transferId, fileId) ?: return
        var completedItem: TransferFileItem? = null
        var shouldSendComplete = false
        synchronized(tr) {
            if (tr.status == "cancelled" || tr.status == "rejected") return
            val item = tr.files.firstOrNull { it.fileId == fileId || sanitizeId(it.fileId) == sanitizeId(fileId) }
            if (item != null) {
                item.transferredBytes = receivedBytes
                item.completed = true
                item.savedFile = savedFile
                completedItem = item
            }
            if (!verified) tr.verified = false
            val allDone = tr.files.isEmpty() || tr.files.all { it.completed }
            recomputeProgressLocked(tr, forceAllDone = allDone)
            if (allDone) {
                tr.status = if (tr.verified) "completed" else "error"
                shouldSendComplete = true
            }
        }
        if (completedItem != null && savedFile != null && verified) {
            listener?.onIncomingFileSaved(tr, completedItem!!, savedFile)
        }
        if (shouldSendComplete) {
            val payload = linkedMapOf<String, Any?>(
                "type" to "transfer_complete",
                "to" to tr.peerId,
                "transferId" to tr.transferId,
                "fileId" to fileId,
                "receivedBytes" to receivedBytes,
                "verified" to tr.verified
            )
            if (!sha256.isNullOrEmpty()) payload["sha256"] = sha256
            sendTargetedMessage(tr.peerId, payload)
        }
        notifyChanged()
    }

    fun onDownloadBytesServed(transferId: String, fileId: String, bytesDelta: Long) {
        if (transferId.isBlank() || bytesDelta <= 0L) return
        val tr = findActiveTransfer(transferId, fileId) ?: return
        synchronized(tr) {
            if (tr.status == "cancelled" || tr.status == "rejected") return
            if (tr.status == "offered") tr.status = "transferring"
            val item = tr.files.firstOrNull { it.fileId == fileId }
            if (item != null) {
                item.transferredBytes = (item.transferredBytes + bytesDelta).coerceAtMost(item.size)
                if (item.transferredBytes >= item.size && item.size > 0L) {
                    item.completed = true
                }
            }
            recomputeProgressLocked(tr, forceAllDone = false)
        }
        notifyProgressThrottled()
    }

    fun updateExportedUri(transferId: String, fileId: String, uriString: String) {
        val tr = findActiveTransfer(transferId, fileId) ?: return
        synchronized(tr) {
            tr.files.firstOrNull { it.fileId == fileId }?.exportUriString = uriString
        }
        notifyChanged()
    }

    fun clearFinishedTransfers() {
        val toRemove = transfersByKey.entries
            .filter { it.value.status in setOf("completed", "rejected", "cancelled", "error") }
            .map { it.key }
        for (k in toRemove) {
            transfersByKey.remove(k)
        }
        notifyChanged()
    }

    fun handleIncomingBinaryRelayChunk(
        fromPeerId: String,
        header: Map<String, Any?>,
        frameData: ByteArray,
        payloadOffset: Int,
        payloadLength: Int
    ) {
        val rawTransferId = (header["transferId"] as? String)?.trim() ?: return
        val safeTransferId = sanitizeId(rawTransferId)
        writeRelayChunkBytes(
            fromPeerId = fromPeerId,
            rawTransferId = rawTransferId,
            safeTransferId = safeTransferId,
            header = header,
            bytes = frameData,
            offsetInBuf = payloadOffset,
            length = payloadLength
        )
    }

    private fun handleIncomingRelayChunk(
        fromPeerId: String,
        rawTransferId: String,
        safeTransferId: String,
        message: Map<String, Any?>
    ) {
        val dataB64 = message["dataB64"] as? String ?: return
        val chunkBytes = try {
            Base64.getDecoder().decode(dataB64)
        } catch (_: Exception) {
            return
        }
        writeRelayChunkBytes(
            fromPeerId = fromPeerId,
            rawTransferId = rawTransferId,
            safeTransferId = safeTransferId,
            header = message,
            bytes = chunkBytes,
            offsetInBuf = 0,
            length = chunkBytes.size
        )
    }

    private fun writeRelayChunkBytes(
        fromPeerId: String,
        rawTransferId: String,
        safeTransferId: String,
        header: Map<String, Any?>,
        bytes: ByteArray,
        offsetInBuf: Int,
        length: Int
    ) {
        val tr = transfersByKey[transferKey(fromPeerId, rawTransferId)] ?: return
        val fileId = (header["fileId"] as? String)?.trim() ?: return
        val offset = (header["offset"] as? Number)?.toLong() ?: return
        val expectedCrc = (header["crc32"] as? String)?.lowercase()
        if (!expectedCrc.isNullOrBlank()) {
            val crc = CRC32()
            crc.update(bytes, offsetInBuf, length)
            val actual = crc.value.toString(16).padStart(8, '0')
            if (actual != expectedCrc) return
        }

        val item = tr.files.firstOrNull { it.fileId == fileId } ?: return
        if (offset < 0L || offset + length > item.size) return

        val partFile = File(File(stagingDir, safeTransferId), "${sanitizeId(fileId)}.part")
        partFile.parentFile?.mkdirs()
        if (length > 0 || !partFile.exists()) {
            RandomAccessFile(partFile, "rw").use { raf ->
                if (length > 0) {
                    raf.seek(offset)
                    raf.write(bytes, offsetInBuf, length)
                }
            }
        }

        val nextOffset = maxOf(partFile.length(), offset + length)
        onUploadChunkProgress(rawTransferId, fileId, nextOffset)
        sendTargetedMessage(
            fromPeerId,
            linkedMapOf(
                "type" to "relay_ack",
                "to" to fromPeerId,
                "transferId" to rawTransferId,
                "fileId" to fileId,
                "ackedOffset" to nextOffset
            )
        )

        if (nextOffset >= item.size) {
            val finalDir = File(receivedDir, safeTransferId)
            finalDir.mkdirs()
            val dest = resolveUniqueDest(finalDir, item.name)
            partFile.renameTo(dest)
            val sha = computeSha256(dest)
            val ok = item.sha256.isNullOrBlank() || sha.equals(item.sha256, ignoreCase = true)
            onUploadFileCompleted(rawTransferId, fileId, dest, nextOffset, ok, sha)
        }
    }

    private fun resetSpeedWindowLocked(tr: TransferState, baseBytes: Long) {
        val now = clockMs()
        tr.activeStartedMs = now
        tr.lastSampleMs = now
        tr.lastSampleBytes = baseBytes
        tr.bytesPerSec = 0L
        tr.speedSamples.clear()
        tr.speedSamples.addLast(now to baseBytes)
    }

    private fun recomputeProgressLocked(tr: TransferState, forceAllDone: Boolean) {
        val sum = tr.files.sumOf { it.transferredBytes }
        tr.transferredBytes = if (tr.totalBytes > 0L) sum.coerceAtMost(tr.totalBytes) else sum
        val now = clockMs()
        if (tr.activeStartedMs == 0L) {
            tr.activeStartedMs = now
            tr.speedSamples.clear()
            tr.speedSamples.addLast(now to 0L)
        }
        val lastEntry = tr.speedSamples.lastOrNull()
        if (lastEntry == null || (now - lastEntry.first) >= 80L || forceAllDone) {
            tr.speedSamples.addLast(now to tr.transferredBytes)
        }
        while (tr.speedSamples.size > 2 && (now - tr.speedSamples.first().first) > 1500L) {
            tr.speedSamples.removeFirst()
        }
        val oldest = tr.speedSamples.firstOrNull()
        if (oldest != null) {
            val dt = now - oldest.first
            if (dt >= 150L) {
                val dBytes = (tr.transferredBytes - oldest.second).coerceAtLeast(0L)
                tr.bytesPerSec = (dBytes * 1000L) / dt
            }
        }
        tr.lastSampleMs = now
        tr.lastSampleBytes = tr.transferredBytes

        val remaining = (tr.totalBytes - tr.transferredBytes).coerceAtLeast(0L)
        tr.etaSeconds = when {
            forceAllDone || (tr.totalBytes > 0L && remaining == 0L) -> 0L
            tr.bytesPerSec > 0L -> maxOf(1L, remaining / tr.bytesPerSec)
            else -> -1L
        }
        if (forceAllDone) {
            tr.status = if (tr.verified) "completed" else "error"
            tr.bytesPerSec = 0L
        }
    }

    private fun cleanupStagingParts(safeTransferId: String) {
        val dir = File(stagingDir, safeTransferId)
        if (dir.exists()) {
            dir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part")) f.delete()
            }
        }
    }

    private fun resolveUniqueDest(dir: File, filename: String): File {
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

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun transferKey(peerId: String, transferId: String): String = "$peerId:$transferId"

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return cleaned.ifBlank { "item" }.take(64)
    }

    private fun notifyProgressThrottled() {
        val now = clockMs()
        if (now - lastProgressNotifyMs < 250L) return
        lastProgressNotifyMs = now
        notifyChanged()
    }

    private fun notifyChanged() {
        lastProgressNotifyMs = clockMs()
        listener?.onTransfersChanged(snapshotTransfers())
    }
}
