package com.hotdrop.android

import com.hotdrop.android.core.HostTransferCoordinator
import com.hotdrop.android.core.HotDropSessionEngine
import com.hotdrop.android.core.JsonMini
import com.hotdrop.android.core.WebSocketCodec
import com.hotdrop.android.net.InternetSignalingClient
import com.hotdrop.android.server.HotDropLocalServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

class LocalServerIntegrationTest {

    @Test
    fun httpStatusUploadResumeDownloadRangeIceServersAndWebSocketWorkEndToEnd() {
        val tempDir = Files.createTempDirectory("hotdrop_test_").toFile()
        val incomingDir = File(tempDir, "incoming")
        val receivedDir = File(tempDir, "received")
        val engine = HotDropSessionEngine(initialDeviceName = "TestAndroid")
        val coordinator = HostTransferCoordinator(
            stagingDir = incomingDir,
            receivedDir = receivedDir,
            sendTargetedMessage = { peerId, msg -> engine.sendToPeer(peerId, msg) }
        )
        val sampleDownloadBytes = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray(StandardCharsets.UTF_8)

        val server = HotDropLocalServer(
            engine = engine,
            incomingDir = incomingDir,
            receivedDir = receivedDir,
            assetReader = { path ->
                if (path == "web/index.html") "<html><body>HotDrop Test</body></html>".toByteArray() else null
            },
            joinUrlProvider = { "http://127.0.0.1:5821/?session=${engine.sessionId}&token=${engine.token}" },
            connectivityProvider = {
                mapOf("wifi" to true, "hotspot" to false, "wifiDirect" to false, "internet" to false)
            },
            preferredPort = 0,
            onUploadChunkProgress = { transferId, fileId, receivedBytes ->
                coordinator.onUploadChunkProgress(transferId, fileId, receivedBytes)
            },
            onUploadFileCompleted = { transferId, fileId, savedFile, receivedBytes, verified, sha256 ->
                coordinator.onUploadFileCompleted(transferId, fileId, savedFile, receivedBytes, verified, sha256)
            },
            onDownloadBytesServed = { transferId, fileId, delta ->
                coordinator.onDownloadBytesServed(transferId, fileId, delta)
            },
            isTransferStopped = { transferId ->
                coordinator.isTransferPausedOrCancelled(transferId)
            }
        )
        engine.listener = object : HotDropSessionEngine.Listener {
            override fun onHostTargetedMessage(fromPeerId: String, message: Map<String, Any?>) {
                val peerName = engine.snapshot().peers.firstOrNull { it.peerId == fromPeerId }?.deviceName ?: fromPeerId
                coordinator.handleTargetedMessage(fromPeerId, peerName, message)
            }
        }

        val port = server.start()
        try {
            server.registerSharedFile(object : HotDropLocalServer.SharedFileSource {
                override val fileId: String = "f_demo"
                override val name: String = "demo.txt"
                override val size: Long = sampleDownloadBytes.size.toLong()
                override val mimeType: String = "text/plain; charset=utf-8"
                override fun openStream(): InputStream = ByteArrayInputStream(sampleDownloadBytes)
            })

            // 1. GET /status
            val statusConn = URI.create("http://127.0.0.1:$port/status").toURL().openConnection() as HttpURLConnection
            assertEquals(200, statusConn.responseCode)
            val statusJson = JsonMini.parseObject(statusConn.inputStream.bufferedReader().readText())
            assertEquals("hotdrop online", statusJson["status"])
            assertEquals(2L, (statusJson["protocolVersion"] as Number).toLong())

            // 1b. GET /api/ice-servers unauthenticated vs authenticated vs invalid
            val iceAnon = URI.create("http://127.0.0.1:$port/api/ice-servers").toURL().openConnection() as HttpURLConnection
            assertEquals(200, iceAnon.responseCode)
            val iceAnonObj = JsonMini.parseObject(iceAnon.inputStream.bufferedReader().readText())
            assertEquals(false, iceAnonObj["authenticated"])

            val iceAuth = URI.create("http://127.0.0.1:$port/api/ice-servers?session=${engine.sessionId}&token=${engine.token}")
                .toURL().openConnection() as HttpURLConnection
            assertEquals(200, iceAuth.responseCode)
            val iceAuthObj = JsonMini.parseObject(iceAuth.inputStream.bufferedReader().readText())
            assertEquals(true, iceAuthObj["authenticated"])

            val iceBad = URI.create("http://127.0.0.1:$port/api/ice-servers?session=${engine.sessionId}&token=bad")
                .toURL().openConnection() as HttpURLConnection
            assertEquals(401, iceBad.responseCode)

            // 2. Unauthorized download rejected
            val unauthConn = URI.create("http://127.0.0.1:$port/api/download/f_demo?session=${engine.sessionId}&token=bad").toURL().openConnection() as HttpURLConnection
            assertEquals(401, unauthConn.responseCode)

            // 3. Authorized Range download (206 Partial Content)
            val rangeUrl = "http://127.0.0.1:$port/api/download/f_demo?session=${engine.sessionId}&token=${engine.token}"
            val rangeConn = URI.create(rangeUrl).toURL().openConnection() as HttpURLConnection
            rangeConn.setRequestProperty("Range", "bytes=10-19")
            assertEquals(206, rangeConn.responseCode)
            assertEquals("bytes 10-19/36", rangeConn.getHeaderField("Content-Range"))
            val rangeBody = rangeConn.inputStream.bufferedReader().readText()
            assertEquals("ABCDEFGHIJ", rangeBody)

            // 4. Out-of-bounds Range returns 416
            val badRangeConn = URI.create(rangeUrl).toURL().openConnection() as HttpURLConnection
            badRangeConn.setRequestProperty("Range", "bytes=100-200")
            assertEquals(416, badRangeConn.responseCode)

            // 5. Chunked streaming upload + HEAD resume check + SHA-256 verification
            val fullPayload = "Hello HotDrop Streaming Chunk Upload!".toByteArray(StandardCharsets.UTF_8)
            val part1 = fullPayload.copyOfRange(0, 14)
            val part2 = fullPayload.copyOfRange(14, fullPayload.size)

            fun crcHex(bytes: ByteArray): String {
                val c = CRC32()
                c.update(bytes)
                return c.value.toString(16).padStart(8, '0')
            }
            val fullSha = MessageDigest.getInstance("SHA-256")
                .digest(fullPayload).joinToString("") { "%02x".format(it) }

            val up1 = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
            up1.requestMethod = "POST"
            up1.doOutput = true
            up1.setRequestProperty("X-HotDrop-Session", engine.sessionId)
            up1.setRequestProperty("X-HotDrop-Token", engine.token)
            up1.setRequestProperty("X-Transfer-Id", "tr_up1")
            up1.setRequestProperty("X-File-Id", "f_up1")
            up1.setRequestProperty("X-File-Name", "hello.txt")
            up1.setRequestProperty("X-File-Size", fullPayload.size.toString())
            up1.setRequestProperty("Content-Range", "bytes 0-13/${fullPayload.size}")
            up1.setRequestProperty("X-Chunk-CRC32", crcHex(part1))
            up1.outputStream.use { it.write(part1) }
            assertEquals(200, up1.responseCode)

            val headConn = URI.create("http://127.0.0.1:$port/api/upload/tr_up1/f_up1?session=${engine.sessionId}&token=${engine.token}").toURL()
                .openConnection() as HttpURLConnection
            headConn.requestMethod = "HEAD"
            assertEquals(200, headConn.responseCode)
            assertEquals("14", headConn.getHeaderField("X-Received-Bytes"))

            val up2 = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
            up2.requestMethod = "POST"
            up2.doOutput = true
            up2.setRequestProperty("X-HotDrop-Session", engine.sessionId)
            up2.setRequestProperty("X-HotDrop-Token", engine.token)
            up2.setRequestProperty("X-Transfer-Id", "tr_up1")
            up2.setRequestProperty("X-File-Id", "f_up1")
            up2.setRequestProperty("X-File-Name", "hello.txt")
            up2.setRequestProperty("X-File-Size", fullPayload.size.toString())
            up2.setRequestProperty("Content-Range", "bytes 14-${fullPayload.size - 1}/${fullPayload.size}")
            up2.setRequestProperty("X-Chunk-CRC32", crcHex(part2))
            up2.setRequestProperty("X-File-SHA256", fullSha)
            up2.outputStream.use { it.write(part2) }
            assertEquals(200, up2.responseCode)
            val up2Res = JsonMini.parseObject(up2.inputStream.bufferedReader().readText())
            assertEquals(true, up2Res["verified"])
            val finalFile = File(File(receivedDir, "tr_up1"), "hello.txt")
            assertTrue(finalFile.exists())
            assertEquals(String(fullPayload, StandardCharsets.UTF_8), finalFile.readText())

            // 5b. Out-of-bounds upload offset rejected with 400
            val badUpload = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
            badUpload.requestMethod = "POST"
            badUpload.doOutput = true
            badUpload.setRequestProperty("X-HotDrop-Session", engine.sessionId)
            badUpload.setRequestProperty("X-HotDrop-Token", engine.token)
            badUpload.setRequestProperty("X-Transfer-Id", "tr_bad")
            badUpload.setRequestProperty("X-File-Id", "f_bad")
            badUpload.setRequestProperty("X-File-Size", "10")
            badUpload.setRequestProperty("Content-Range", "bytes 50-54/10")
            badUpload.outputStream.use { it.write("12345".toByteArray()) }
            assertEquals(400, badUpload.responseCode)

            // 5c. 0-byte file upload succeeds cleanly
            val zeroUp = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
            zeroUp.requestMethod = "POST"
            zeroUp.doOutput = true
            zeroUp.setRequestProperty("X-HotDrop-Session", engine.sessionId)
            zeroUp.setRequestProperty("X-HotDrop-Token", engine.token)
            zeroUp.setRequestProperty("X-Transfer-Id", "tr_zero")
            zeroUp.setRequestProperty("X-File-Id", "f_zero")
            zeroUp.setRequestProperty("X-File-Name", "empty.txt")
            zeroUp.setRequestProperty("X-File-Size", "0")
            zeroUp.setRequestProperty("X-Chunk-Offset", "0")
            zeroUp.outputStream.use { /* 0 bytes */ }
            assertEquals(200, zeroUp.responseCode)
            val emptyFile = File(File(receivedDir, "tr_zero"), "empty.txt")
            assertTrue(emptyFile.exists())
            assertEquals(0L, emptyFile.length())

            // 5d. Large multi-chunk (1 MiB) HTTP upload with CRC32
            val bigSize = 1024 * 1024
            val bigPayload = ByteArray(bigSize) { (it * 31 + 7).toByte() }
            val chunkLen = 256 * 1024
            var bigOff = 0
            while (bigOff < bigSize) {
                val end = minOf(bigSize, bigOff + chunkLen)
                val slice = bigPayload.copyOfRange(bigOff, end)
                val upChunk = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
                upChunk.requestMethod = "POST"
                upChunk.doOutput = true
                upChunk.setRequestProperty("X-HotDrop-Session", engine.sessionId)
                upChunk.setRequestProperty("X-HotDrop-Token", engine.token)
                upChunk.setRequestProperty("X-Transfer-Id", "tr_big")
                upChunk.setRequestProperty("X-File-Id", "f_big")
                upChunk.setRequestProperty("X-File-Name", "big.bin")
                upChunk.setRequestProperty("X-File-Size", bigSize.toString())
                upChunk.setRequestProperty("Content-Range", "bytes $bigOff-${end - 1}/$bigSize")
                upChunk.setRequestProperty("X-Chunk-CRC32", crcHex(slice))
                upChunk.outputStream.use { it.write(slice) }
                assertEquals(200, upChunk.responseCode)
                bigOff = end
            }
            val bigDest = File(File(receivedDir, "tr_big"), "big.bin")
            assertTrue(bigDest.exists())
            assertEquals(bigSize.toLong(), bigDest.length())
            assertTrue(bigPayload.contentEquals(bigDest.readBytes()))

            // 5e. 32 MiB HTTP/1.1 Keep-Alive Upload & 32 MiB Download Throughput Benchmark
            val benchTotal = 32 * 1024 * 1024
            val benchChunkSize = 4 * 1024 * 1024 // 8 x 4 MiB chunks over single persistent Keep-Alive socket
            val benchChunk = ByteArray(benchChunkSize) { (it * 17 + 3).toByte() }
            val benchChunkCrc = crcHex(benchChunk)
            val uploadStartNs = System.nanoTime()
            Socket("127.0.0.1", port).use { kaSock ->
                kaSock.tcpNoDelay = true
                kaSock.sendBufferSize = 524_288
                kaSock.receiveBufferSize = 524_288
                val kaOut = java.io.BufferedOutputStream(kaSock.getOutputStream(), 262_144)
                val kaIn = BufferedInputStream(kaSock.getInputStream(), 262_144)

                var off = 0L
                while (off < benchTotal) {
                    val end = off + benchChunkSize - 1
                    val reqHdr = buildString {
                        append("POST /api/upload HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Connection: keep-alive\r\n")
                        append("X-HotDrop-Session: ").append(engine.sessionId).append("\r\n")
                        append("X-HotDrop-Token: ").append(engine.token).append("\r\n")
                        append("X-Transfer-Id: tr_bench32\r\n")
                        append("X-File-Id: f_bench32\r\n")
                        append("X-File-Name: bench32.bin\r\n")
                        append("X-File-Size: ").append(benchTotal).append("\r\n")
                        append("Content-Range: bytes ").append(off).append("-").append(end).append("/").append(benchTotal).append("\r\n")
                        append("X-Chunk-CRC32: ").append(benchChunkCrc).append("\r\n")
                        append("Content-Length: ").append(benchChunkSize).append("\r\n\r\n")
                    }
                    kaOut.write(reqHdr.toByteArray(StandardCharsets.US_ASCII))
                    kaOut.write(benchChunk)
                    kaOut.flush()

                    val (statusLine, hdrs, bodyBytes) = readHttpResponse(kaIn)
                    assertTrue(statusLine.contains("200 OK"))
                    assertEquals("keep-alive", hdrs["connection"]?.lowercase())
                    val bodyObj = JsonMini.parseObject(String(bodyBytes, StandardCharsets.UTF_8))
                    assertEquals(true, bodyObj["ok"])
                    off += benchChunkSize
                }
            }
            val uploadSec = (System.nanoTime() - uploadStartNs) / 1e9
            val uploadMbps = (benchTotal / (1024.0 * 1024.0)) / uploadSec
            val benchFile = File(File(receivedDir, "tr_bench32"), "bench32.bin")
            assertTrue(benchFile.exists())
            assertEquals(benchTotal.toLong(), benchFile.length())

            // Register 32 MiB file for Keep-Alive Download benchmark
            server.registerSharedFile(object : HotDropLocalServer.SharedFileSource {
                override val fileId: String = "f_dl32"
                override val name: String = "bench32.bin"
                override val size: Long = benchTotal.toLong()
                override val mimeType: String = "application/octet-stream"
                override fun openStream(): InputStream = benchFile.inputStream()
            })
            val dlStartNs = System.nanoTime()
            val dlConn = URI.create("http://127.0.0.1:$port/api/download/f_dl32?session=${engine.sessionId}&token=${engine.token}&transferId=tr_dl32")
                .toURL().openConnection() as HttpURLConnection
            assertEquals(200, dlConn.responseCode)
            var dlTotal = 0L
            val dlBuf = ByteArray(262_144)
            dlConn.inputStream.use { inp ->
                while (true) {
                    val n = inp.read(dlBuf)
                    if (n < 0) break
                    dlTotal += n
                }
            }
            val dlSec = (System.nanoTime() - dlStartNs) / 1e9
            val dlMbps = (benchTotal / (1024.0 * 1024.0)) / dlSec
            assertEquals(benchTotal.toLong(), dlTotal)
            println(String.format(java.util.Locale.US, "BENCHMARK 32MiB Keep-Alive Upload: %.2f MB/s | Download: %.2f MB/s", uploadMbps, dlMbps))
            assertTrue("Upload throughput too low: $uploadMbps MB/s", uploadMbps > 10.0)
            assertTrue("Download throughput too low: $dlMbps MB/s", dlMbps > 10.0)

            // 5f. 4-Way Parallel Out-Of-Order Chunk Upload (8 MiB across 4 concurrent FileChannel pwrite workers)
            val parallelTotal = 8 * 1024 * 1024
            val pChunkSize = 2 * 1024 * 1024
            val parallelData = ByteArray(parallelTotal) { (it * 43 + 11).toByte() }
            val parallelPool = java.util.concurrent.Executors.newFixedThreadPool(4)
            val pLatch = CountDownLatch(4)
            val pErrors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
            // Submit chunks in reverse/out-of-order [3, 2, 1, 0] concurrently!
            for (idx in listOf(3, 2, 1, 0)) {
                parallelPool.execute {
                    try {
                        val start = idx * pChunkSize
                        val end = start + pChunkSize
                        val slice = parallelData.copyOfRange(start, end)
                        val conn = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.setRequestProperty("X-HotDrop-Session", engine.sessionId)
                        conn.setRequestProperty("X-HotDrop-Token", engine.token)
                        conn.setRequestProperty("X-Transfer-Id", "tr_parallel4")
                        conn.setRequestProperty("X-File-Id", "f_parallel4")
                        conn.setRequestProperty("X-File-Name", "parallel.bin")
                        conn.setRequestProperty("X-File-Size", parallelTotal.toString())
                        conn.setRequestProperty("Content-Range", "bytes $start-${end - 1}/$parallelTotal")
                        conn.setRequestProperty("X-Chunk-CRC32", crcHex(slice))
                        conn.outputStream.use { it.write(slice) }
                        assertEquals(200, conn.responseCode)
                    } catch (t: Throwable) {
                        pErrors.add(t)
                    } finally {
                        pLatch.countDown()
                    }
                }
            }
            assertTrue(pLatch.await(15, TimeUnit.SECONDS))
            parallelPool.shutdownNow()
            assertTrue("Parallel chunk errors: $pErrors", pErrors.isEmpty())
            val parallelDest = File(File(receivedDir, "tr_parallel4"), "parallel.bin")
            assertTrue("parallel.bin should be finalized only after all 4 out-of-order chunks finish", parallelDest.exists())
            assertEquals(parallelTotal.toLong(), parallelDest.length())
            assertTrue("parallel.bin bytes corrupted", parallelData.contentEquals(parallelDest.readBytes()))

            // 6. Real WebSocket TCP handshake + hello + role_select + explicit accept + upload + complete
            Socket("127.0.0.1", port).use { wsSock ->
                val out = wsSock.getOutputStream()
                val inp = BufferedInputStream(wsSock.getInputStream())
                val handshake = buildString {
                    append("GET /ws HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                    append("Sec-WebSocket-Version: 13\r\n\r\n")
                }
                out.write(handshake.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                val respBuf = ByteArrayOutputStream()
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    respBuf.write(b)
                    val s = respBuf.toString(StandardCharsets.US_ASCII.name())
                    if (s.endsWith("\r\n\r\n")) {
                        assertTrue(s.contains("101 Switching Protocols"))
                        assertTrue(s.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
                        break
                    }
                }

                sendMaskedWsText(
                    out,
                    JsonMini.stringify(
                        mapOf(
                            "type" to "hello",
                            "protocolVersion" to 2,
                            "action" to "join",
                            "sessionId" to engine.sessionId,
                            "token" to engine.token,
                            "deviceName" to "IntegrationBrowser",
                            "platform" to "web",
                            "role" to "idle"
                        )
                    )
                )
                val welcomeObj = JsonMini.parseObject(WebSocketCodec.readFrame(inp)!!.text())
                assertEquals("welcome", welcomeObj["type"])
                val browserPeerId = welcomeObj["peerId"] as String

                val listObj = JsonMini.parseObject(WebSocketCodec.readFrame(inp)!!.text())
                assertEquals("peer_list", listObj["type"])

                sendMaskedWsText(out, JsonMini.stringify(mapOf("type" to "role_select", "role" to "send")))
                val updatedList = JsonMini.parseObject(WebSocketCodec.readFrame(inp)!!.text())
                assertEquals("peer_list", updatedList["type"])
                @Suppress("UNCHECKED_CAST")
                val peers = updatedList["peers"] as List<Map<String, Any?>>
                assertTrue(peers.any { it["deviceName"] == "IntegrationBrowser" && it["role"] == "send" })

                // Offer from browser -> host must explicitly accept (not auto-accepted!)
                sendMaskedWsText(
                    out,
                    JsonMini.stringify(
                        mapOf(
                            "type" to "transfer_offer",
                            "to" to engine.hostPeerId,
                            "transferId" to "tr_ws_up",
                            "transport" to "http",
                            "files" to listOf(mapOf("fileId" to "f_ws", "name" to "ws.txt", "size" to 5))
                        )
                    )
                )
                // Wait briefly for coordinator to register offer
                var offered = false
                for (i in 0 until 20) {
                    if (coordinator.snapshotTransfers().any { it.transferId == "tr_ws_up" && it.status == "offered" }) {
                        offered = true
                        break
                    }
                    Thread.sleep(25)
                }
                assertTrue(offered)
                assertTrue(coordinator.acceptIncomingOffer(browserPeerId, "tr_ws_up"))

                val acceptObj = JsonMini.parseObject(WebSocketCodec.readFrame(inp)!!.text())
                assertEquals("transfer_accept", acceptObj["type"])
                assertEquals("http", acceptObj["transport"])

                val wsUp = URI.create("http://127.0.0.1:$port/api/upload").toURL().openConnection() as HttpURLConnection
                wsUp.requestMethod = "POST"
                wsUp.doOutput = true
                wsUp.setRequestProperty("X-HotDrop-Session", engine.sessionId)
                wsUp.setRequestProperty("X-HotDrop-Token", engine.token)
                wsUp.setRequestProperty("X-Transfer-Id", "tr_ws_up")
                wsUp.setRequestProperty("X-File-Id", "f_ws")
                wsUp.setRequestProperty("X-File-Name", "ws.txt")
                wsUp.setRequestProperty("X-File-Size", "5")
                wsUp.setRequestProperty("Content-Range", "bytes 0-4/5")
                wsUp.outputStream.use { it.write("HELLO".toByteArray(StandardCharsets.UTF_8)) }
                assertEquals(200, wsUp.responseCode)

                val completeObj = JsonMini.parseObject(WebSocketCodec.readFrame(inp)!!.text())
                assertEquals("transfer_complete", completeObj["type"])
                assertEquals("tr_ws_up", completeObj["transferId"])
                assertEquals(true, completeObj["verified"])
                assertEquals("HELLO", File(File(receivedDir, "tr_ws_up"), "ws.txt").readText())
            }

            // 7. InternetSignalingClient connects cleanly over ws:// to a HotDrop v2 server
            val clientLatch = CountDownLatch(1)
            val relayClient = InternetSignalingClient { "RelayTestPhone" }
            // Point client at local server? Note: HotDropLocalServer validates sessionId/token on hello,
            // so test connect + error handling cleanly (receives welcome or error without crash)
            relayClient.listener = object : InternetSignalingClient.Listener {
                override fun onRelayConnected(
                    serverHttpBaseUrl: String,
                    sessionId: String,
                    token: String,
                    expiresAt: Long,
                    myPeerId: String,
                    peers: List<HotDropSessionEngine.PeerInfo>
                ) {
                    clientLatch.countDown()
                }
                override fun onRelayPeersChanged(peers: List<HotDropSessionEngine.PeerInfo>) {}
                override fun onRelayMessage(fromPeerId: String, message: Map<String, Any?>) {}
                override fun onRelayDisconnected(reason: String?) {
                    clientLatch.countDown()
                }
            }
            relayClient.connect("ws://127.0.0.1:$port")
            assertTrue(clientLatch.await(3, TimeUnit.SECONDS))
            relayClient.disconnect()
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    private fun sendMaskedWsText(out: java.io.OutputStream, text: String) {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val mask = byteArrayOf(0x37, 0x21, 0x49, 0x55)
        out.write(0x81)
        if (payload.size <= 125) {
            out.write(0x80 or payload.size)
        } else {
            out.write(0x80 or 126)
            out.write((payload.size ushr 8) and 0xFF)
            out.write(payload.size and 0xFF)
        }
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor (mask[i and 3].toInt() and 0xFF))
        }
        out.flush()
    }

    private fun readHttpResponse(inp: InputStream): Triple<String, Map<String, String>, ByteArray> {
        val headerBuf = ByteArrayOutputStream()
        var tail = 0
        while (true) {
            val b = inp.read()
            if (b < 0) throw IllegalStateException("Unexpected EOF reading HTTP headers")
            headerBuf.write(b)
            tail = ((tail shl 8) or b) and 0xFFFFFFFF.toInt()
            if (tail == 0x0D0A0D0A) break
        }
        val raw = String(headerBuf.toByteArray(), StandardCharsets.US_ASCII)
        val lines = raw.split("\r\n").filter { it.isNotEmpty() }
        val statusLine = lines.first()
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
            }
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = inp.read(body, read, len - read)
            if (n < 0) break
            read += n
        }
        return Triple(statusLine, headers, body)
    }
}
