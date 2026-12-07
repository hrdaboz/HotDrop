package com.hotdrop.android.core

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-Kotlin RFC 6455 WebSocket handshake & frame codec.
 */
object WebSocketCodec {

    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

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

    fun computeAcceptKey(secWebSocketKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun readFrame(input: InputStream, maxPayloadBytes: Int = 2 * 1024 * 1024): Frame? {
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
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)).toByte()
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
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)).toByte()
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
