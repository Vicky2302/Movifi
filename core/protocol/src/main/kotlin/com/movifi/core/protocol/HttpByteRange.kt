package com.movifi.core.protocol

/**
 * 64-bit byte-range parser and formatter supporting multi-gigabyte media files (20 GB+).
 */
sealed interface ByteRangeParseResult {
    data class Valid(val start: Long, val endInclusive: Long, val totalLength: Long) : ByteRangeParseResult {
        val contentLength: Long get() = (endInclusive - start) + 1L

        fun toContentRangeHeader(): String = "bytes $start-$endInclusive/$totalLength"
    }

    data class Unsatisfiable(val totalLength: Long, val reason: String) : ByteRangeParseResult {
        fun toContentRangeHeader(): String = "bytes */$totalLength"
    }

    data class Malformed(val reason: String) : ByteRangeParseResult
}

object HttpByteRangeParser {

    /**
     * Parses an HTTP `Range` header value against [totalLength].
     * Supports single byte-range forms per RFC 9110:
     * - `bytes=start-end`
     * - `bytes=start-`
     * - `bytes=-suffixLength`
     */
    fun parse(rangeHeader: String, totalLength: Long): ByteRangeParseResult {
        if (totalLength <= 0L) {
            return ByteRangeParseResult.Unsatisfiable(totalLength, "Resource is empty")
        }

        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return ByteRangeParseResult.Malformed("Unsupported range unit")
        }

        val spec = trimmed.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) {
            return ByteRangeParseResult.Malformed("Empty or multi-range specification is not supported")
        }

        val dashIndex = spec.indexOf('-')
        if (dashIndex < 0) {
            return ByteRangeParseResult.Malformed("Missing '-' in byte range")
        }

        val startPart = spec.substring(0, dashIndex).trim()
        val endPart = spec.substring(dashIndex + 1).trim()

        return when {
            startPart.isEmpty() && endPart.isEmpty() -> {
                ByteRangeParseResult.Malformed("Both start and end are empty")
            }

            // Suffix range: bytes=-<suffixLength>
            startPart.isEmpty() -> {
                val suffixLength = endPart.toLongOrNull()
                    ?: return ByteRangeParseResult.Malformed("Invalid suffix length")
                if (suffixLength <= 0L) {
                    return ByteRangeParseResult.Unsatisfiable(totalLength, "Zero or negative suffix length")
                }
                val start = (totalLength - suffixLength).coerceAtLeast(0L)
                ByteRangeParseResult.Valid(start = start, endInclusive = totalLength - 1L, totalLength = totalLength)
            }

            // Open-ended range: bytes=<start>-
            endPart.isEmpty() -> {
                val start = startPart.toLongOrNull()
                    ?: return ByteRangeParseResult.Malformed("Invalid range start")
                if (start < 0L || start >= totalLength) {
                    return ByteRangeParseResult.Unsatisfiable(totalLength, "Range start out of bounds")
                }
                ByteRangeParseResult.Valid(start = start, endInclusive = totalLength - 1L, totalLength = totalLength)
            }

            // Closed range: bytes=<start>-<end>
            else -> {
                val start = startPart.toLongOrNull()
                    ?: return ByteRangeParseResult.Malformed("Invalid range start")
                val requestedEnd = endPart.toLongOrNull()
                    ?: return ByteRangeParseResult.Malformed("Invalid range end")
                if (start < 0L || requestedEnd < start) {
                    return ByteRangeParseResult.Malformed("Range start exceeds end")
                }
                if (start >= totalLength) {
                    return ByteRangeParseResult.Unsatisfiable(totalLength, "Range start >= totalLength")
                }
                val clampedEnd = requestedEnd.coerceAtMost(totalLength - 1L)
                ByteRangeParseResult.Valid(start = start, endInclusive = clampedEnd, totalLength = totalLength)
            }
        }
    }
}
