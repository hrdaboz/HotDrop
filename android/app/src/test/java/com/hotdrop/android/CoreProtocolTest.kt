package com.hotdrop.android

import com.hotdrop.android.core.BackgroundControlQueue
import com.hotdrop.android.core.HostTransferCoordinator
import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.HttpProtocolUtils
import com.hotdrop.android.core.JsonMini
import com.hotdrop.android.core.QrCodeEncoder
import com.hotdrop.android.core.WebSocketCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class CoreProtocolTest {

    @Test
    fun qrEncoderGeneratesValidFinderAndTimingPatterns() {
        val url = "http://192.168.43.1:5821/?session=K7M4P9Q2&token=abc123XYZ_0987654321fedcba"
        val qr = QrCodeEncoder.encode(url)
        assertTrue((qr.size - 17) % 4 == 0)
        assertTrue(qr.size >= 21)

        assertTrue(qr.get(3, 3))
        assertFalse(qr.get(1, 3))
        assertTrue(qr.get(0, 0))
        assertTrue(qr.get(qr.size - 4, 3))
        assertTrue(qr.get(3, qr.size - 4))
        assertTrue(qr.get(8, qr.size - 8))
        assertTrue(qr.get(8, 6))
        assertFalse(qr.get(9, 6))
        assertTrue(qr.get(10, 6))
    }

    @Test
    fun webSocketCodecRfc6455HandshakeAndFrames() {
        val accept = WebSocketCodec.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept)

        val rawText = "A".repeat(500)
        val out = ByteArrayOutputStream()
        WebSocketCodec.writeText(out, rawText)
        val frame = WebSocketCodec.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertNotNull(frame)
        assertEquals(WebSocketCodec.OPCODE_TEXT, frame!!.opcode)
        assertEquals(rawText, frame.text())

        val msgBytes = "hello-hotdrop".toByteArray(StandardCharsets.UTF_8)
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val maskedOut = ByteArrayOutputStream()
        maskedOut.write(0x81)
        maskedOut.write(0x80 or msgBytes.size)
        maskedOut.write(mask)
        for (i in msgBytes.indices) {
            maskedOut.write(msgBytes[i].toInt() xor (mask[i and 3].toInt() and 0xFF))
        }
        val decoded = WebSocketCodec.readFrame(ByteArrayInputStream(maskedOut.toByteArray()))
        assertEquals("hello-hotdrop", decoded!!.text())

        // HD2\0 binary frame encode/decode round-trip
        val rawPayload = ByteArray(4096) { (it * 13 + 5).toByte() }
        val hd2Bytes = WebSocketCodec.encodeHd2Frame(
            linkedMapOf(
                "type" to "relay_chunk",
                "to" to "p_target",
                "transferId" to "tr_bin",
                "fileId" to "f_bin",
                "chunkIndex" to 0,
                "offset" to 0L
            ),
            rawPayload
        )
        val hd2Parsed = WebSocketCodec.decodeHd2Frame(hd2Bytes)!!
        assertEquals("tr_bin", hd2Parsed.header["transferId"])
        assertEquals(4096, hd2Parsed.payloadLength)
        assertTrue(rawPayload.contentEquals(hd2Bytes.copyOfRange(hd2Parsed.payloadOffset, hd2Bytes.size)))
    }

    @Test
    fun httpRangeAndAuthParsing() {
        val r1 = HttpProtocolUtils.parseRangeHeader("bytes=10-19", 100L)
        assertTrue(r1 is HttpProtocolUtils.RangeResult.Satisfied)
        val sat1 = r1 as HttpProtocolUtils.RangeResult.Satisfied
        assertEquals(10L, sat1.range.start)
        assertEquals(19L, sat1.range.end)
        assertEquals(10L, sat1.range.length)

        val r2 = HttpProtocolUtils.parseRangeHeader("bytes=90-", 100L) as HttpProtocolUtils.RangeResult.Satisfied
        assertEquals(90L, r2.range.start)
        assertEquals(99L, r2.range.end)

        val r3 = HttpProtocolUtils.parseRangeHeader("bytes=-15", 100L) as HttpProtocolUtils.RangeResult.Satisfied
        assertEquals(85L, r3.range.start)
        assertEquals(99L, r3.range.end)

        val r4 = HttpProtocolUtils.parseRangeHeader("bytes=120-150", 100L)
        assertTrue(r4 is HttpProtocolUtils.RangeResult.Unsatisfiable)

        assertEquals("safe.bin", HttpProtocolUtils.sanitizeFilename("../../etc/safe.bin"))

        val head = HttpProtocolUtils.parseRequestHead(
            listOf(
                "GET /api/download/f_01?session=k7m4p9q2&token=tok123 HTTP/1.1",
                "Host: 192.168.1.5:5821"
            )
        )!!
        val (sess, tok) = HttpProtocolUtils.extractTokenAndSession(head)
        assertEquals("K7M4P9Q2", sess)
        assertEquals("tok123", tok)
    }

    private class FakeSink : HotDropSessionEngine.ClientSink {
        override val remoteAddress: String = "192.168.1.25"
        val messages = ArrayList<Map<String, Any?>>()
        val binaryFrames = ArrayList<ByteArray>()
        override fun sendJson(json: String) {
            messages.add(JsonMini.parseObject(json))
        }
        override fun sendBinary(data: ByteArray) {
            binaryFrames.add(data)
        }
        override fun closeConnection() {}
    }

    @Test
    fun sessionEngineAuthRolesAndTargetedRouting() {
        var now = 1_000_000L
        val engine = HotDropSessionEngine(
            initialDeviceName = "Galaxy S20",
            ttlMs = 60_000L,
            clockMs = { now }
        )
        assertEquals(8, engine.sessionId.length)
        assertTrue(engine.token.length >= 24)

        val badSink = FakeSink()
        val rejected = engine.handleHello(
            badSink,
            JsonMini.stringify(
                mapOf(
                    "type" to "hello",
                    "action" to "join",
                    "sessionId" to engine.sessionId,
                    "token" to "wrong-token"
                )
            )
        )
        assertNull(rejected)
        assertEquals("INVALID_TOKEN", badSink.messages.last()["code"])

        val peerA = FakeSink()
        val peerAId = engine.handleHello(
            peerA,
            JsonMini.stringify(
                mapOf(
                    "type" to "hello",
                    "action" to "join",
                    "sessionId" to engine.sessionId,
                    "token" to engine.token,
                    "deviceName" to "Browser A",
                    "platform" to "web",
                    "role" to "idle",
                    "connectionMethod" to "wifi-lan"
                )
            )
        )!!
        assertEquals("welcome", peerA.messages.first()["type"])

        val peerB = FakeSink()
        val peerBId = engine.handleHello(
            peerB,
            JsonMini.stringify(
                mapOf(
                    "type" to "hello",
                    "action" to "join",
                    "sessionId" to engine.sessionId,
                    "token" to engine.token,
                    "deviceName" to "Browser B",
                    "platform" to "web",
                    "role" to "receive"
                )
            )
        )!!

        // Role switch + in-session deviceName + connectionMethod update triggers peer_list
        engine.handleClientMessage(
            peerAId,
            JsonMini.stringify(
                mapOf(
                    "type" to "role_select",
                    "role" to "send",
                    "deviceName" to "Browser A Renamed",
                    "connectionMethod" to "hotspot"
                )
            )
        )
        val lastPeerList = peerB.messages.last()
        assertEquals("peer_list", lastPeerList["type"])
        @Suppress("UNCHECKED_CAST")
        val updatedPeers = lastPeerList["peers"] as List<Map<String, Any?>>
        assertTrue(
            updatedPeers.any {
                it["peerId"] == peerAId &&
                    it["deviceName"] == "Browser A Renamed" &&
                    it["role"] == "send" &&
                    it["connectionMethod"] == "hotspot"
            }
        )

        // Targeted transfer_offer overwrites spoofed 'from'
        engine.handleClientMessage(
            peerAId,
            JsonMini.stringify(
                mapOf(
                    "type" to "transfer_offer",
                    "from" to "spoofed_peer",
                    "to" to peerBId,
                    "transferId" to "tr_001",
                    "files" to listOf(mapOf("fileId" to "f1", "name" to "doc.pdf", "size" to 123))
                )
            )
        )
        val offerMsg = peerB.messages.last()
        assertEquals("transfer_offer", offerMsg["type"])
        assertEquals(peerAId, offerMsg["from"])
        assertEquals("tr_001", offerMsg["transferId"])

        // Self-targeting rejected
        engine.handleClientMessage(
            peerAId,
            JsonMini.stringify(
                mapOf(
                    "type" to "transfer_offer",
                    "to" to peerAId,
                    "transferId" to "tr_self"
                )
            )
        )
        assertEquals("BAD_REQUEST", peerA.messages.last()["code"])

        // Invalid relay_chunk negative offset rejected
        engine.handleClientMessage(
            peerAId,
            JsonMini.stringify(
                mapOf(
                    "type" to "relay_chunk",
                    "to" to peerBId,
                    "transferId" to "tr_001",
                    "fileId" to "f1",
                    "chunkIndex" to 0,
                    "offset" to -5,
                    "dataB64" to "AAAA"
                )
            )
        )
        assertEquals("BAD_REQUEST", peerA.messages.last()["code"])

        val oldToken = engine.token
        val refreshed = engine.refreshSession(rotateSessionId = false)
        assertTrue(refreshed.token != oldToken)
        assertEquals(HotDropSessionEngine.AuthResult.InvalidToken, engine.authenticate(engine.sessionId, oldToken))

        now += 120_000L
        assertEquals(HotDropSessionEngine.AuthResult.TokenExpired, engine.authenticate(engine.sessionId, engine.token))
    }

    @Test
    fun hostTransferCoordinatorRequiresExplicitConfirmIsolatesPeersAndHandlesLifecycle() {
        val tempDir = Files.createTempDirectory("hotdrop_coord_").toFile()
        val staging = File(tempDir, "staging").apply { mkdirs() }
        val received = File(tempDir, "received").apply { mkdirs() }
        var now = 10_000L

        try {
            val engine = HotDropSessionEngine(initialDeviceName = "AndroidHost")
            val coordinator = HostTransferCoordinator(
                stagingDir = staging,
                receivedDir = received,
                sendTargetedMessage = { peerId, msg -> engine.sendToPeer(peerId, msg) },
                clockMs = { now }
            )
            engine.listener = object : HotDropSessionEngine.Listener {
                override fun onHostTargetedMessage(fromPeerId: String, message: Map<String, Any?>) {
                    val name = engine.snapshot().peers.firstOrNull { it.peerId == fromPeerId }?.deviceName ?: fromPeerId
                    coordinator.handleTargetedMessage(fromPeerId, name, message)
                }
            }

            // Pre-create partial file to verify resume offset detection
            val partDir = File(staging, "tr_shared")
            partDir.mkdirs()
            File(partDir, "f_1.part").writeBytes(ByteArray(512))

            val browserA = FakeSink()
            val browserAId = engine.handleHello(
                browserA,
                JsonMini.stringify(
                    mapOf(
                        "type" to "hello",
                        "action" to "join",
                        "sessionId" to engine.sessionId,
                        "token" to engine.token,
                        "deviceName" to "Browser A",
                        "platform" to "web",
                        "role" to "send"
                    )
                )
            )!!

            val browserB = FakeSink()
            val browserBId = engine.handleHello(
                browserB,
                JsonMini.stringify(
                    mapOf(
                        "type" to "hello",
                        "action" to "join",
                        "sessionId" to engine.sessionId,
                        "token" to engine.token,
                        "deviceName" to "Browser B",
                        "platform" to "web",
                        "role" to "send"
                    )
                )
            )!!

            // Both peers send offers using the same transferId ("tr_shared")
            engine.handleClientMessage(
                browserAId,
                JsonMini.stringify(
                    mapOf(
                        "type" to "transfer_offer",
                        "to" to engine.hostPeerId,
                        "transferId" to "tr_shared",
                        "transport" to "http",
                        "files" to listOf(mapOf("fileId" to "f_1", "name" to "video.mp4", "size" to 1024))
                    )
                )
            )
            engine.handleClientMessage(
                browserBId,
                JsonMini.stringify(
                    mapOf(
                        "type" to "transfer_offer",
                        "to" to engine.hostPeerId,
                        "transferId" to "tr_shared",
                        "transport" to "http",
                        "files" to listOf(mapOf("fileId" to "f_b", "name" to "photo.jpg", "size" to 2048))
                    )
                )
            )

            // Neither should be auto-accepted!
            assertFalse(browserA.messages.any { it["type"] == "transfer_accept" })
            assertFalse(browserB.messages.any { it["type"] == "transfer_accept" })
            assertEquals(2, coordinator.snapshotTransfers().size)

            // Reject Browser B, Accept Browser A
            assertTrue(coordinator.rejectIncomingOffer(browserBId, "tr_shared"))
            assertEquals("transfer_reject", browserB.messages.last()["type"])

            // Progress & Completion (simulate 15s wait before accept -> must not drag down rolling speed!)
            now += 15_000L
            assertTrue(coordinator.acceptIncomingOffer(browserAId, "tr_shared"))
            val accept = browserA.messages.last()
            assertEquals("transfer_accept", accept["type"])
            assertEquals("http", accept["transport"])
            @Suppress("UNCHECKED_CAST")
            val offsets = accept["resumeOffsets"] as Map<String, Any?>
            assertEquals(512L, (offsets["f_1"] as Number).toLong())

            // Pause & Resume
            coordinator.pauseTransfer(browserAId, "tr_shared")
            assertEquals("transfer_pause", browserA.messages.last()["type"])
            coordinator.resumeTransfer(browserAId, "tr_shared")
            assertEquals("transfer_resume", browserA.messages.last()["type"])

            now += 500L
            coordinator.onUploadChunkProgress("tr_shared", "f_1", 1024L)
            val activeSpeed = coordinator.snapshotTransfers()
                .first { it.transferId == "tr_shared" && it.peerId == browserAId }.bytesPerSec
            assertTrue("Expected rolling window speed >= 900 B/s, got $activeSpeed", activeSpeed >= 900L)
            val destFile = File(received, "video.mp4").apply { writeBytes(ByteArray(1024)) }
            coordinator.onUploadFileCompleted("tr_shared", "f_1", destFile, 1024L, true, "abc")
            val complete = browserA.messages.last()
            assertEquals("transfer_complete", complete["type"])
            assertEquals("tr_shared", complete["transferId"])
            assertEquals(true, complete["verified"])

            // Relay peer offering "webrtc" must still receive transport="relay" (never "http")
            val relayCoord = HostTransferCoordinator(
                stagingDir = staging,
                receivedDir = received,
                sendTargetedMessage = { peerId, msg -> engine.sendToPeer(peerId, msg) },
                isRelayPeer = { peerId -> peerId == browserAId }
            )
            relayCoord.handleTargetedMessage(
                browserAId,
                "Browser A",
                mapOf(
                    "type" to "transfer_offer",
                    "transferId" to "tr_rel_legacy",
                    "transport" to "webrtc",
                    "files" to listOf(mapOf("fileId" to "f_r1", "name" to "r.bin", "size" to 128))
                )
            )
            assertTrue(relayCoord.acceptIncomingOffer(browserAId, "tr_rel_legacy"))
            assertEquals("relay", browserA.messages.last()["transport"])

            // Binary HD2\0 chunk assembly directly into HostTransferCoordinator (no Base64)
            val binPayload = "BinaryHD2RelayPayload!".toByteArray(StandardCharsets.UTF_8)
            val binCrc = java.util.zip.CRC32().apply { update(binPayload) }.value.toString(16).padStart(8, '0')
            coordinator.handleTargetedMessage(
                browserAId,
                "Browser A",
                mapOf(
                    "type" to "transfer_offer",
                    "transferId" to "tr_hd2_in",
                    "transport" to "relay",
                    "files" to listOf(mapOf("fileId" to "f_hd2", "name" to "hd2.txt", "size" to binPayload.size))
                )
            )
            assertTrue(coordinator.acceptIncomingOffer(browserAId, "tr_hd2_in"))
            val hd2Frame = WebSocketCodec.encodeHd2Frame(
                linkedMapOf(
                    "type" to "relay_chunk",
                    "to" to engine.hostPeerId,
                    "transferId" to "tr_hd2_in",
                    "fileId" to "f_hd2",
                    "chunkIndex" to 0,
                    "offset" to 0L,
                    "crc32" to binCrc
                ),
                binPayload
            )
            val decoded = WebSocketCodec.decodeHd2Frame(hd2Frame)!!
            coordinator.handleIncomingBinaryRelayChunk(
                browserAId,
                decoded.header,
                hd2Frame,
                decoded.payloadOffset,
                decoded.payloadLength
            )
            val hd2Saved = File(File(received, "tr_hd2_in"), "hd2.txt")
            assertTrue(hd2Saved.exists())
            assertEquals("BinaryHD2RelayPayload!", hd2Saved.readText())

            // Outgoing transfer remote pause + resume with resumeOffsets
            val outItem = HostTransferCoordinator.TransferFileItem("f_out", "clip.mp4", 4096L, "video/mp4")
            coordinator.createOutgoingOffer(browserBId, "Browser B", "tr_out1", "relay", listOf(outItem)) { null }
            coordinator.handleTargetedMessage(
                browserBId,
                "Browser B",
                mapOf("type" to "transfer_accept", "transferId" to "tr_out1")
            )
            coordinator.handleTargetedMessage(
                browserBId,
                "Browser B",
                mapOf("type" to "transfer_pause", "transferId" to "tr_out1")
            )
            assertEquals(
                "paused",
                coordinator.snapshotTransfers().first { it.transferId == "tr_out1" }.status
            )
            coordinator.handleTargetedMessage(
                browserBId,
                "Browser B",
                mapOf(
                    "type" to "transfer_resume",
                    "transferId" to "tr_out1",
                    "resumeOffsets" to mapOf("f_out" to 2048L)
                )
            )
            val resumedOut = coordinator.snapshotTransfers().first { it.transferId == "tr_out1" }
            assertEquals("transferring", resumedOut.status)
            assertEquals(2048L, resumedOut.files.first().transferredBytes)

            // Broken socket sink must not throw uncaught exception from sendToPeer
            val flakeyEngine = HotDropSessionEngine(initialDeviceName = "Host")
            var calls = 0
            val flakyId = flakeyEngine.handleHello(
                object : HotDropSessionEngine.ClientSink {
                    override val remoteAddress: String = "10.0.0.9"
                    override fun sendJson(json: String) {
                        calls++
                        if (calls > 1) throw java.io.IOException("Simulated broken pipe")
                    }
                    override fun closeConnection() {}
                },
                JsonMini.stringify(
                    mapOf(
                        "type" to "hello",
                        "action" to "join",
                        "sessionId" to flakeyEngine.sessionId,
                        "token" to flakeyEngine.token,
                        "deviceName" to "Flaky",
                        "platform" to "web"
                    )
                )
            )!!
            assertFalse(flakeyEngine.sendToPeer(flakyId, mapOf("type" to "transfer_accept", "to" to flakyId, "transferId" to "tr_x")))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun backgroundControlQueueRunsOffCallerThreadAndSurvivesExceptions() {
        val callerThread = Thread.currentThread()
        val queue = BackgroundControlQueue("TestControlQueue")
        val latch = java.util.concurrent.CountDownLatch(2)
        val executedThreads = java.util.Collections.synchronizedList(ArrayList<Thread>())
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        try {
            queue.submit {
                executedThreads.add(Thread.currentThread())
                order.add("first")
                latch.countDown()
                throw IllegalStateException("Simulated transient socket error")
            }
            queue.submit {
                executedThreads.add(Thread.currentThread())
                order.add("second")
                latch.countDown()
            }
            assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf("first", "second"), order)
            assertTrue(executedThreads.all { it !== callerThread && it.name == "TestControlQueue" })
        } finally {
            queue.shutdownNow()
        }
    }
}
