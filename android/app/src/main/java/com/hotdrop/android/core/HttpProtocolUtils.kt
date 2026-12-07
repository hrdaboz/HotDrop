package com.hotdrop.android.core

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin HTTP/1.1 request, query string, Content-Range, and Range header helpers.
 */
object HttpProtocolUtils {

    data class HttpRequestHead(
        val method: String,
        val rawTarget: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    data class ByteRange(val start: Long, val end: Long) {
        val length: Long get() = (end - start) + 1L
    }

    sealed class RangeResult {
        data class Satisfied(val range: ByteRange) : RangeResult()
        data class Unsatisfiable(val totalSize: Long) : RangeResult()
        object None : RangeResult()
    }

    fun parseRequestHead(lines: List<String>): HttpRequestHead? {
        if (lines.isEmpty()) return null
        val parts = lines[0].trim().split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val query = parseQuery(queryStr)
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }
        return HttpRequestHead(method, rawTarget, path, query, headers)
    }

    fun parseQuery(queryStr: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (queryStr.isBlank()) return map
        for (pair in queryStr.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair)
            val value = if (eq >= 0) decodeUrl(pair.substring(eq + 1)) else ""
            map[key] = value
        }
        return map
    }

    fun decodeUrl(value: String): String {
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
    }

    fun parseRangeHeader(rangeHeader: String?, totalSize: Long): RangeResult {
        if (rangeHeader.isNullOrBlank()) return RangeResult.None
        if (totalSize <= 0L) return RangeResult.Unsatisfiable(0L)
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return RangeResult.Unsatisfiable(totalSize)
        }
        val spec = trimmed.substring(6).trim().substringBefore(',')
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeResult.Unsatisfiable(totalSize)
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        return try {
            if (left.isEmpty()) {
                val suffix = right.toLong()
                if (suffix <= 0) return RangeResult.Unsatisfiable(totalSize)
                val start = maxOf(0L, totalSize - suffix)
                RangeResult.Satisfied(ByteRange(start, totalSize - 1L))
            } else {
                val start = left.toLong()
                val end = if (right.isEmpty()) totalSize - 1L else minOf(right.toLong(), totalSize - 1L)
                if (start < 0L || start >= totalSize || end < start) {
                    RangeResult.Unsatisfiable(totalSize)
                } else {
                    RangeResult.Satisfied(ByteRange(start, end))
                }
            }
        } catch (_: NumberFormatException) {
            RangeResult.Unsatisfiable(totalSize)
        }
    }

    fun parseContentRangeStart(contentRange: String?, fallbackOffsetHeader: String?): Long {
        if (!contentRange.isNullOrBlank()) {
            val match = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)
                .find(contentRange.trim())
            if (match != null) {
                return match.groupValues[1].toLongOrNull() ?: 0L
            }
        }
        return fallbackOffsetHeader?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    fun extractTokenAndSession(req: HttpRequestHead): Pair<String?, String?> {
        val auth = req.header("authorization")
        val bearerToken = if (auth != null && auth.startsWith("Bearer ", ignoreCase = true)) {
            auth.substring(7).trim()
        } else null
        val token = bearerToken ?: req.header("x-hotdrop-token") ?: req.query["token"]
        val session = req.header("x-hotdrop-session") ?: req.query["session"]
        return Pair(session?.trim()?.uppercase(), token?.trim())
    }

    fun sanitizeFilename(raw: String): String {
        val decoded = decodeUrl(raw)
        val leaf = decoded.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = leaf.replace(Regex("[\\u0000-\\u001F]"), "_")
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "hotdrop-file.bin" else cleaned
    }

    fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain; charset=utf-8"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}
