package com.hotdrop.android.core

import java.nio.charset.StandardCharsets
import kotlin.math.abs

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, Error Correction Level M, Versions 1..10).
 * Zero external dependencies so it compiles identically in Gradle CI and local Termux builds.
 */
object QrCodeEncoder {

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    private data class VersionSpec(
        val version: Int,
        val totalBytes: Int,
        val ecBytesPerBlock: Int,
        val group1Blocks: Int,
        val group1DataBytes: Int,
        val group2Blocks: Int,
        val group2DataBytes: Int,
        val alignmentCoords: IntArray
    ) {
        val totalDataBytes: Int
            get() = group1Blocks * group1DataBytes + group2Blocks * group2DataBytes
    }

    // Error Correction Level M specs for Versions 1..10
    private val VERSION_SPECS = arrayOf(
        VersionSpec(1, 26, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 44, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 70, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 100, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 134, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 172, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 196, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 242, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42)),
        VersionSpec(9, 292, 22, 3, 36, 2, 37, intArrayOf(6, 26, 46)),
        VersionSpec(10, 346, 26, 4, 43, 1, 44, intArrayOf(6, 28, 50))
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor 0x11D
            }
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsComputeRemainder(data: ByteArray, ecCount: Int): ByteArray {
        val gen = rsGeneratorPoly(ecCount)
        val rem = IntArray(ecCount)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecCount) {
                    rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
                }
            }
        }
        return ByteArray(ecCount) { rem[it].toByte() }
    }

    fun encode(text: String): QrMatrix {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val spec = VERSION_SPECS.firstOrNull { vs ->
            val countBits = if (vs.version >= 10) 16 else 8
            val totalBitsNeeded = 4 + countBits + payload.size * 8
            totalBitsNeeded <= vs.totalDataBytes * 8
        } ?: throw IllegalArgumentException("Payload too large for QR v1..v10 (${payload.size} bytes)")

        val dataCodewords = encodeDataCodewords(payload, spec)
        val finalCodewords = interleaveWithEc(dataCodewords, spec)

        val size = spec.version * 4 + 17
        val modules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        drawFunctionPatterns(spec, size, modules, isFunction)
        drawCodewords(finalCodewords, size, modules, isFunction)

        var bestMask = 0
        var minPenalty = Int.MAX_VALUE
        for (mask in 0 until 8) {
            applyMask(mask, size, modules, isFunction)
            drawFormatBits(mask, size, modules)
            val penalty = computePenalty(size, modules)
            if (penalty < minPenalty) {
                minPenalty = penalty
                bestMask = mask
            }
            applyMask(mask, size, modules, isFunction)
        }

        applyMask(bestMask, size, modules, isFunction)
        drawFormatBits(bestMask, size, modules)
        return QrMatrix(size, modules)
    }

    private fun encodeDataCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
        val bits = BitBuffer()
        bits.append(0b0100, 4) // Byte mode
        val countBits = if (spec.version >= 10) 16 else 8
        bits.append(payload.size, countBits)
        for (b in payload) {
            bits.append(b.toInt() and 0xFF, 8)
        }
        val capacityBits = spec.totalDataBytes * 8
        val terminatorLen = minOf(4, capacityBits - bits.length)
        bits.append(0, terminatorLen)
        while (bits.length % 8 != 0) {
            bits.append(0, 1)
        }
        val padBytes = intArrayOf(0xEC, 0x11)
        var padIdx = 0
        while (bits.length < capacityBits) {
            bits.append(padBytes[padIdx % 2], 8)
            padIdx++
        }
        return bits.toByteArray()
    }

    private fun interleaveWithEc(data: ByteArray, spec: VersionSpec): ByteArray {
        val totalBlocks = spec.group1Blocks + spec.group2Blocks
        val dataBlocks = ArrayList<ByteArray>(totalBlocks)
        val ecBlocks = ArrayList<ByteArray>(totalBlocks)

        var offset = 0
        for (i in 0 until spec.group1Blocks) {
            val block = data.copyOfRange(offset, offset + spec.group1DataBytes)
            offset += spec.group1DataBytes
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, spec.ecBytesPerBlock))
        }
        for (i in 0 until spec.group2Blocks) {
            val block = data.copyOfRange(offset, offset + spec.group2DataBytes)
            offset += spec.group2DataBytes
            dataBlocks.add(block)
            ecBlocks.add(rsComputeRemainder(block, spec.ecBytesPerBlock))
        }

        val out = ByteArray(spec.totalBytes)
        var outIdx = 0
        val maxDataLen = maxOf(spec.group1DataBytes, spec.group2DataBytes)
        for (col in 0 until maxDataLen) {
            for (block in dataBlocks) {
                if (col < block.size) {
                    out[outIdx++] = block[col]
                }
            }
        }
        for (col in 0 until spec.ecBytesPerBlock) {
            for (ec in ecBlocks) {
                out[outIdx++] = ec[col]
            }
        }
        return out
    }

    private fun setFunctionModule(
        x: Int,
        y: Int,
        dark: Boolean,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        val idx = y * size + x
        modules[idx] = dark
        isFunction[idx] = true
    }

    private fun drawFunctionPatterns(
        spec: VersionSpec,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        // Timing patterns
        for (i in 0 until size) {
            val dark = (i % 2 == 0)
            setFunctionModule(6, i, dark, size, modules, isFunction)
            setFunctionModule(i, 6, dark, size, modules, isFunction)
        }

        // Finder patterns + separators
        drawFinderPattern(3, 3, size, modules, isFunction)
        drawFinderPattern(size - 4, 3, size, modules, isFunction)
        drawFinderPattern(3, size - 4, size, modules, isFunction)

        // Alignment patterns
        val coords = spec.alignmentCoords
        for (i in coords.indices) {
            for (j in coords.indices) {
                if ((i == 0 && j == 0) ||
                    (i == 0 && j == coords.lastIndex) ||
                    (i == coords.lastIndex && j == 0)
                ) {
                    continue
                }
                drawAlignmentPattern(coords[i], coords[j], size, modules, isFunction)
            }
        }

        // Reserve format info strips + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunctionModule(8, i, false, size, modules, isFunction)
                setFunctionModule(i, 8, false, size, modules, isFunction)
            }
        }
        for (i in 0..7) {
            setFunctionModule(size - 1 - i, 8, false, size, modules, isFunction)
            if (i < 7) {
                setFunctionModule(8, size - 1 - i, false, size, modules, isFunction)
            }
        }
        setFunctionModule(8, size - 8, true, size, modules, isFunction)

        // Version info (v7..v10)
        if (spec.version >= 7) {
            var rem = spec.version
            for (i in 0 until 12) {
                rem = (rem shl 1) xor (((rem ushr 11) and 1) * 0x1F25)
            }
            val bits = (spec.version shl 12) or rem
            for (i in 0 until 18) {
                val bit = ((bits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFunctionModule(a, b, bit, size, modules, isFunction)
                setFunctionModule(b, a, bit, size, modules, isFunction)
            }
        }
    }

    private fun drawFinderPattern(
        cx: Int,
        cy: Int,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val xx = cx + dx
                val yy = cy + dy
                if (xx !in 0 until size || yy !in 0 until size) continue
                val dist = maxOf(abs(dx), abs(dy))
                val dark = dist != 2 && dist != 4
                setFunctionModule(xx, yy, dark, size, modules, isFunction)
            }
        }
    }

    private fun drawAlignmentPattern(
        cx: Int,
        cy: Int,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                val dist = maxOf(abs(dx), abs(dy))
                setFunctionModule(cx + dx, cy + dy, dist != 1, size, modules, isFunction)
            }
        }
    }

    private fun drawCodewords(
        data: ByteArray,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        var bitIndex = 0
        val totalBits = data.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0 until 2) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    val idx = y * size + x
                    if (!isFunction[idx] && bitIndex < totalBits) {
                        val byteVal = data[bitIndex ushr 3].toInt() and 0xFF
                        val dark = ((byteVal ushr (7 - (bitIndex and 7))) and 1) != 0
                        modules[idx] = dark
                        bitIndex++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(
        mask: Int,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunction[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    else -> false
                }
                if (invert) {
                    modules[idx] = !modules[idx]
                }
            }
        }
    }

    private fun drawFormatBits(mask: Int, size: Int, modules: BooleanArray) {
        // Level M = 00
        val data = (0b00 shl 3) or mask
        var rem = data
        for (i in 0 until 10) {
            rem = (rem shl 1) xor (((rem ushr 9) and 1) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) modules[8 * size + i] = ((bits ushr i) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 6) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[7 * size + 8] = ((bits ushr 8) and 1) != 0
        for (i in 9..14) modules[(14 - i) * size + 8] = ((bits ushr i) and 1) != 0

        for (i in 0..7) modules[(size - 1 - i) * size + 8] = ((bits ushr i) and 1) != 0
        for (i in 8..14) modules[8 * size + (size - 15 + i)] = ((bits ushr i) and 1) != 0
        modules[(size - 8) * size + 8] = true
    }

    private fun computePenalty(size: Int, modules: BooleanArray): Int {
        var result = 0
        // Rule 1: adjacent modules in row/column
        for (y in 0 until size) {
            var runColor = modules[y * size]
            var runLen = 1
            for (x in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) result += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) result += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) result += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) result += 3 + (runLen - 5)
        }

        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    result += 3
                }
            }
        }

        // Rule 4: dark ratio
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = modules.size
        val k = (abs(darkCount * 20 - total * 10) + total - 1) / total - 1
        result += maxOf(0, k) * 10
        return result
    }

    private class BitBuffer {
        private var bytes = ByteArray(64)
        var length: Int = 0
            private set

        fun append(value: Int, bitCount: Int) {
            for (i in bitCount - 1 downTo 0) {
                val byteIdx = length ushr 3
                if (byteIdx >= bytes.size) {
                    bytes = bytes.copyOf(bytes.size * 2)
                }
                if (((value ushr i) and 1) != 0) {
                    bytes[byteIdx] = (bytes[byteIdx].toInt() or (1 shl (7 - (length and 7)))).toByte()
                }
                length++
            }
        }

        fun toByteArray(): ByteArray = bytes.copyOf((length + 7) / 8)
    }
}
