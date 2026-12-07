package com.hotdrop.android.core

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-Kotlin RFC 6455 WebSocket handshake, frame codec, and `HD2\0` binary relay envelope codec.
 */
object WebSocketCodec {

    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private val HD2_MAGIC = byteArrayOf(0x48, 0x44, 0x32, 0x00) // "HD2\0"

    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    data class Frame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray
    ) {
        fun text(): String = String(payload, StandardCharsets.UTF_8)
    }

    data class Hd2Frame(
        val header: Map<String, Any?>,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    fun isHd2Frame(data: ByteArray): Boolean {
        return data.size >= 6 &&
            data[0] == HD2_MAGIC[0] &&
            data[1] == HD2_MAGIC[1] &&
            data[2] == HD2_MAGIC[2] &&
            data[3] == HD2_MAGIC[3]
    }

    fun encodeHd2Frame(
        header: Map<String, Any?>,
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size
    ): ByteArray {
        val headerBytes = JsonMini.stringify(header).toByteArray(StandardCharsets.UTF_8)
        val hLen = headerBytes.size
        require(hLen <= 65535) { "HD2 header too large: $hLen" }
        val out = ByteArray(6 + hLen + length)
        out[0] = HD2_MAGIC[0]
        out[1] = HD2_MAGIC[1]
        out[2] = HD2_MAGIC[2]
        out[3] = HD2_MAGIC[3]
        out[4] = ((hLen ushr 8) and 0xFF).toByte()
        out[5] = (hLen and 0xFF).toByte()
        System.arraycopy(headerBytes, 0, out, 6, hLen)
        if (length > 0) {
            System.arraycopy(payload, offset, out, 6 + hLen, length)
        }
        return out
    }

    fun decodeHd2Frame(data: ByteArray): Hd2Frame? {
        if (!isHd2Frame(data)) return null
        val hLen = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        if (6 + hLen > data.size) return null
        val headerStr = String(data, 6, hLen, StandardCharsets.UTF_8)
        val header = try {
            JsonMini.parseObject(headerStr)
        } catch (_: Exception) {
            return null
        }
        return Hd2Frame(header, 6 + hLen, data.size - (6 + hLen))
    }

    fun computeAcceptKey(secWebSocketKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun readFrame(input: InputStream, maxPayloadBytes: Int = 8 * 1024 * 1024): Frame? {
        val b1 = input.read()
        if (b1 < 0) return null
        val b2 = input.read()
        if (b2 < 0) throw EOFException("Unexpected EOF in WebSocket header")

        val fin = (b1 and 0x80) != 0
        val opcode = b1 and 0x0F
        val masked = (b2 and 0x80) != 0
        var length = (b2 and 0x7F).toLong()

        if (length == 126L) {
            val hi = readByteOrThrow(input)
            val lo = readByteOrThrow(input)
            length = ((hi shl 8) or lo).toLong()
        } else if (length == 127L) {
            var l = 0L
            for (i in 0 until 8) {
                l = (l shl 8) or readByteOrThrow(input).toLong()
            }
            length = l
        }

        if (length < 0 || length > maxPayloadBytes) {
            throw IllegalStateException("WebSocket frame too large: $length")
        }

        val maskKey = if (masked) {
            ByteArray(4) { readByteOrThrow(input).toByte() }
        } else {
            null
        }

        val payload = ByteArray(length.toInt())
        var readTotal = 0
        while (readTotal < payload.size) {
            val n = input.read(payload, readTotal, payload.size - readTotal)
            if (n < 0) throw EOFException("Unexpected EOF in WebSocket payload")
            readTotal += n
        }

        if (maskKey != null) {
            val m0 = maskKey[0].toInt() and 0xFF
            val m1 = maskKey[1].toInt() and 0xFF
            val m2 = maskKey[2].toInt() and 0xFF
            val m3 = maskKey[3].toInt() and 0xFF
            val masks = intArrayOf(m0, m1, m2, m3)
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor masks[i and 3]).toByte()
            }
        }
        return Frame(fin, opcode, payload)
    }

    fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray, fin: Boolean = true) {
        val len = payload.size
        val firstByte = (if (fin) 0x80 else 0) or (opcode and 0x0F)
        output.write(firstByte)
        when {
            len <= 125 -> output.write(len)
            len <= 65535 -> {
                output.write(126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((l ushr shift) and 0xFF).toInt())
                }
            }
        }
        if (len > 0) output.write(payload)
        output.flush()
    }

    fun writeText(output: OutputStream, text: String) {
        writeFrame(output, OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun writeMaskedFrame(
        output: OutputStream,
        opcode: Int,
        payload: ByteArray,
        maskKey: ByteArray,
        fin: Boolean = true
    ) {
        val len = payload.size
        val firstByte = (if (fin) 0x80 else 0) or (opcode and 0x0F)
        output.write(firstByte)
        when {
            len <= 125 -> output.write(0x80 or len)
            len <= 65535 -> {
                output.write(0x80 or 126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(0x80 or 127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((l ushr shift) and 0xFF).toInt())
                }
            }
        }
        output.write(maskKey, 0, 4)
        if (len > 0) {
            val m0 = maskKey[0].toInt() and 0xFF
            val m1 = maskKey[1].toInt() and 0xFF
            val m2 = maskKey[2].toInt() and 0xFF
            val m3 = maskKey[3].toInt() and 0xFF
            val masks = intArrayOf(m0, m1, m2, m3)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor masks[i and 3]).toByte()
            }
            output.write(masked)
        }
        output.flush()
    }

    fun writeMaskedText(output: OutputStream, text: String, maskKey: ByteArray) {
        writeMaskedFrame(output, OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8), maskKey)
    }

    private fun readByteOrThrow(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF")
        return b
    }
}
