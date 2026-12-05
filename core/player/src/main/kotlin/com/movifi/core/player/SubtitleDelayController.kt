package com.movifi.core.player

import kotlin.math.max

data class TimedSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/**
 * Pure subtitle delay math and lightweight SRT/VTT parser enabling synchronized
 * custom Compose overlay rendering and engine-independent delay adjustment.
 */
object SubtitleDelayController {

    fun effectiveLookupPositionMs(
        playbackPositionMs: Long,
        subtitleDelayMs: Long
    ): Long {
        // Positive subtitleDelayMs means subtitles should appear later -> compare against earlier media timestamp
        return (playbackPositionMs - subtitleDelayMs).coerceAtLeast(0L)
    }

    fun activeCuesAt(
        cues: List<TimedSubtitleCue>,
        playbackPositionMs: Long,
        subtitleDelayMs: Long
    ): List<TimedSubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val targetMs = effectiveLookupPositionMs(playbackPositionMs, subtitleDelayMs)
        return cues.filter { targetMs in it.startMs..it.endMs }
    }

    fun parseSrtOrVtt(rawText: String): List<TimedSubtitleCue> {
        val lines = rawText.replace("\r\n", "\n").split('\n')
        val out = ArrayList<TimedSubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.contains("-->")) {
                val parts = line.split("-->")
                if (parts.size == 2) {
                    val startMs = parseTimestampMs(parts[0].trim())
                    val endMs = parseTimestampMs(parts[1].trim().substringBefore(' '))
                    if (startMs != null && endMs != null && endMs >= startMs) {
                        i++
                        val textLines = ArrayList<String>()
                        while (i < lines.size && lines[i].isNotBlank()) {
                            textLines += lines[i].trim().replace(HTML_TAG_REGEX, "")
                            i++
                        }
                        val joined = textLines.joinToString("\n").trim()
                        if (joined.isNotEmpty()) {
                            out += TimedSubtitleCue(startMs = startMs, endMs = endMs, text = joined)
                        }
                    }
                }
            }
            i++
        }
        return out.sortedBy { it.startMs }
    }

    internal fun parseTimestampMs(token: String): Long? {
        val cleaned = token.replace(',', '.').trim()
        val segments = cleaned.split(':')
        if (segments.size !in 2..3) return null
        return runCatching {
            val hours = if (segments.size == 3) segments[0].toLong() else 0L
            val mins = segments[segments.size - 2].toLong()
            val secParts = segments.last().split('.')
            val secs = secParts[0].toLong()
            val ms = if (secParts.size > 1) secParts[1].padEnd(3, '0').take(3).toLong() else 0L
            max(0L, ((hours * 3600L + mins * 60L + secs) * 1000L) + ms)
        }.getOrNull()
    }

    private val HTML_TAG_REGEX = Regex("<[^>]+>")
}
