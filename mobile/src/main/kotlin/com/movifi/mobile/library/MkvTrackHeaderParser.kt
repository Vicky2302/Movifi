package com.movifi.mobile.library

import android.os.ParcelFileDescriptor
import android.system.Os
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.TrackType
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

internal data class ParsedMkvHeader(
    val durationMs: Long,
    val tracks: List<MediaTrackInfo>
)

/**
 * Lightweight, read-only Matroska/EBML header parser that extracts track and HDR metadata
 * directly from EBML [Tracks] and [Info] elements (used alongside Android's MediaExtractor
 * so codecs hidden by platform extractors—such as AC-3, E-AC-3/Atmos, DTS, TrueHD, and
 * embedded SubRip/ASS/PGS subtitles—are still surfaced accurately).
 */
internal object MkvTrackHeaderParser {

    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMECODE_SCALE = 0x2AD7B1L
    private const val ID_DURATION = 0x4489L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_CLUSTER = 0x1F43B675L

    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_FLAG_DEFAULT = 0x88L
    private const val ID_NAME = 0x536EL
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_LANGUAGE_IETF = 0x22B59DL
    private const val ID_CODEC_ID = 0x86L
    private const val ID_VIDEO = 0xE0L
    private const val ID_PIXEL_WIDTH = 0xB0L
    private const val ID_PIXEL_HEIGHT = 0xBAL
    private const val ID_COLOUR = 0x55B0L
    private const val ID_BITS_PER_CHANNEL = 0x55B2L
    private const val ID_TRANSFER_CHARACTERISTICS = 0x55BAL
    private const val ID_HDR_STATIC_MASTERING = 0x55D0L
    private const val ID_MAX_CLL = 0x55C0L
    private const val ID_MAX_FALL = 0x55C1L
    private const val ID_AUDIO = 0xE1L
    private const val ID_SAMPLING_FREQUENCY = 0xB5L
    private const val ID_CHANNELS = 0x9FL
    private const val ID_BIT_DEPTH = 0x6264L
    private const val ID_BLOCK_ADDITION_MAPPING = 0x75A2L
    private const val ID_BLOCK_ADD_ID_NAME = 0x41EDL

    private const val TRACK_TYPE_VIDEO = 1
    private const val TRACK_TYPE_AUDIO = 2
    private const val TRACK_TYPE_SUBTITLE = 17

    private const val INITIAL_PROBE_BYTES = 256 * 1024
    private const val MAX_HEADER_ELEMENT_BYTES = 2 * 1024 * 1024

    fun parse(pfd: ParcelFileDescriptor, mediaId: String): ParsedMkvHeader? {
        val reader = SeekablePfdReader(pfd)
        return parseWithReader(reader::readAt, mediaId)
    }

    fun parseBytes(bytes: ByteArray, mediaId: String): ParsedMkvHeader? {
        return parseWithReader(
            readAt = { offset, length ->
                if (offset < 0L || offset >= bytes.size) {
                    ByteArray(0)
                } else {
                    val end = minOf(bytes.size.toLong(), offset + length).toInt()
                    bytes.copyOfRange(offset.toInt(), end)
                }
            },
            mediaId = mediaId
        )
    }

    internal fun parseWithReader(
        readAt: (offset: Long, length: Int) -> ByteArray,
        mediaId: String
    ): ParsedMkvHeader? {
        val head = readAt(0L, INITIAL_PROBE_BYTES)
        if (head.size < 16) return null

        val ebml = readElementHeader(head, 0, head.size) ?: return null
        if (ebml.id != ID_EBML) return null
        val afterEbml = ebml.dataOffset + ebml.size.toInt().coerceAtMost(head.size - ebml.dataOffset)
        val segHeader = readElementHeader(head, afterEbml, head.size) ?: return null
        if (segHeader.id != ID_SEGMENT) return null

        val segDataOffset = segHeader.dataOffset.toLong()
        var durationMs = 0L
        var tracksBytes: ByteArray? = null
        var seekInfoPos: Long? = null
        var seekTracksPos: Long? = null

        var pos = segHeader.dataOffset
        while (pos < head.size) {
            val child = readElementHeader(head, pos, head.size) ?: break
            val childDataEnd = if (child.unknownSize || child.size > Int.MAX_VALUE) {
                head.size
            } else {
                (child.dataOffset.toLong() + child.size).coerceAtMost(head.size.toLong()).toInt()
            }

            when (child.id) {
                ID_CLUSTER -> break
                ID_SEEK_HEAD -> {
                    val buf = loadElementPayload(head, pos.toLong(), child, readAt)
                    if (buf != null) {
                        val seeks = parseSeekHead(buf)
                        seekInfoPos = seekInfoPos ?: seeks[ID_INFO]
                        seekTracksPos = seekTracksPos ?: seeks[ID_TRACKS]
                    }
                }
                ID_INFO -> {
                    val buf = loadElementPayload(head, pos.toLong(), child, readAt)
                    if (buf != null) {
                        durationMs = maxOf(durationMs, parseSegmentInfoDurationMs(buf))
                    }
                }
                ID_TRACKS -> {
                    tracksBytes = loadElementPayload(head, pos.toLong(), child, readAt)
                }
            }

            if (child.unknownSize) break
            pos = childDataEnd
        }

        if (durationMs <= 0L && seekInfoPos != null) {
            val absOffset = segDataOffset + seekInfoPos
            val elementBytes = readRemoteElement(absOffset, readAt)
            if (elementBytes != null) {
                durationMs = parseSegmentInfoDurationMs(elementBytes)
            }
        }

        if (tracksBytes == null && seekTracksPos != null) {
            val absOffset = segDataOffset + seekTracksPos
            tracksBytes = readRemoteElement(absOffset, readAt)
        }

        val parsedTracks = tracksBytes?.let { parseTracksPayload(it, mediaId) } ?: emptyList()
        if (parsedTracks.isEmpty() && durationMs <= 0L) return null
        return ParsedMkvHeader(durationMs = durationMs, tracks = parsedTracks)
    }

    private fun readRemoteElement(
        elementOffset: Long,
        readAt: (Long, Int) -> ByteArray
    ): ByteArray? {
        val headerProbe = readAt(elementOffset, 32)
        if (headerProbe.size < 4) return null
        val hdr = readElementHeader(headerProbe, 0, headerProbe.size) ?: return null
        if (hdr.unknownSize || hdr.size <= 0L || hdr.size > MAX_HEADER_ELEMENT_BYTES) return null
        val total = hdr.dataOffset + hdr.size.toInt()
        val full = readAt(elementOffset, total)
        if (full.size < total) return null
        return full.copyOfRange(hdr.dataOffset, total)
    }

    private fun loadElementPayload(
        head: ByteArray,
        elementStart: Long,
        hdr: ElementHeader,
        readAt: (Long, Int) -> ByteArray
    ): ByteArray? {
        if (hdr.unknownSize || hdr.size < 0L || hdr.size > MAX_HEADER_ELEMENT_BYTES) return null
        val payloadEnd = hdr.dataOffset.toLong() + hdr.size
        if (payloadEnd <= head.size) {
            return head.copyOfRange(hdr.dataOffset, payloadEnd.toInt())
        }
        return readRemoteElement(elementStart, readAt)
    }

    private fun parseSeekHead(payload: ByteArray): Map<Long, Long> {
        val map = LinkedHashMap<Long, Long>()
        var pos = 0
        while (pos < payload.size) {
            val hdr = readElementHeader(payload, pos, payload.size) ?: break
            val end = payloadEnd(hdr, payload.size) ?: break
            if (hdr.id == ID_SEEK) {
                var targetId: Long? = null
                var targetPos: Long? = null
                var sp = hdr.dataOffset
                while (sp < end) {
                    val sub = readElementHeader(payload, sp, end) ?: break
                    val subEnd = payloadEnd(sub, end) ?: break
                    when (sub.id) {
                        ID_SEEK_ID -> targetId = readUnsignedInt(payload, sub.dataOffset, subEnd)
                        ID_SEEK_POSITION -> targetPos = readUnsignedInt(payload, sub.dataOffset, subEnd)
                    }
                    sp = subEnd
                }
                if (targetId != null && targetPos != null) {
                    map[targetId] = targetPos
                }
            }
            pos = end
        }
        return map
    }

    private fun parseSegmentInfoDurationMs(payload: ByteArray): Long {
        var timecodeScale = 1_000_000L
        var durationUnits = 0.0
        var pos = 0
        while (pos < payload.size) {
            val hdr = readElementHeader(payload, pos, payload.size) ?: break
            val end = payloadEnd(hdr, payload.size) ?: break
            when (hdr.id) {
                ID_TIMECODE_SCALE -> timecodeScale = readUnsignedInt(payload, hdr.dataOffset, end).coerceAtLeast(1L)
                ID_DURATION -> durationUnits = readFloat(payload, hdr.dataOffset, end)
            }
            pos = end
        }
        if (durationUnits <= 0.0) return 0L
        val nanos = durationUnits * timecodeScale.toDouble()
        return (nanos / 1_000_000.0).toLong().coerceAtLeast(0L)
    }

    private fun parseTracksPayload(payload: ByteArray, mediaId: String): List<MediaTrackInfo> {
        val tracks = mutableListOf<MediaTrackInfo>()
        var pos = 0
        var trackIndex = 0
        while (pos < payload.size) {
            val hdr = readElementHeader(payload, pos, payload.size) ?: break
            val end = payloadEnd(hdr, payload.size) ?: break
            if (hdr.id == ID_TRACK_ENTRY) {
                parseTrackEntry(payload, hdr.dataOffset, end, mediaId, trackIndex)?.let {
                    tracks += it
                    trackIndex++
                }
            }
            pos = end
        }
        return tracks
    }

    private fun parseTrackEntry(
        data: ByteArray,
        start: Int,
        end: Int,
        mediaId: String,
        fallbackIndex: Int
    ): MediaTrackInfo? {
        var rawType = 0L
        var codecId = ""
        var name: String? = null
        var languageLegacy: String? = null
        var languageIetf: String? = null
        var flagDefault = true

        var width: Int? = null
        var height: Int? = null
        var bitsPerChannel: Int? = null
        var transferCharacteristics: Int? = null
        var hasMastering = false
        var hasDolbyVisionMapping = false

        var channelCount: Int? = null
        var sampleRateHz: Int? = null
        var audioBitDepth: Int? = null

        var pos = start
        while (pos < end) {
            val hdr = readElementHeader(data, pos, end) ?: break
            val elEnd = payloadEnd(hdr, end) ?: break
            when (hdr.id) {
                ID_TRACK_NUMBER -> Unit
                ID_TRACK_TYPE -> rawType = readUnsignedInt(data, hdr.dataOffset, elEnd)
                ID_FLAG_DEFAULT -> flagDefault = readUnsignedInt(data, hdr.dataOffset, elEnd) != 0L
                ID_NAME -> name = readUtf8(data, hdr.dataOffset, elEnd).ifBlank { null }
                ID_LANGUAGE -> languageLegacy = readUtf8(data, hdr.dataOffset, elEnd).ifBlank { null }
                ID_LANGUAGE_IETF -> languageIetf = readUtf8(data, hdr.dataOffset, elEnd).ifBlank { null }
                ID_CODEC_ID -> codecId = readUtf8(data, hdr.dataOffset, elEnd).trim()
                ID_VIDEO -> {
                    var vp = hdr.dataOffset
                    while (vp < elEnd) {
                        val vh = readElementHeader(data, vp, elEnd) ?: break
                        val vEnd = payloadEnd(vh, elEnd) ?: break
                        when (vh.id) {
                            ID_PIXEL_WIDTH -> width = readUnsignedInt(data, vh.dataOffset, vEnd).toInt()
                            ID_PIXEL_HEIGHT -> height = readUnsignedInt(data, vh.dataOffset, vEnd).toInt()
                            ID_COLOUR -> {
                                var cp = vh.dataOffset
                                while (cp < vEnd) {
                                    val ch = readElementHeader(data, cp, vEnd) ?: break
                                    val cEnd = payloadEnd(ch, vEnd) ?: break
                                    when (ch.id) {
                                        ID_BITS_PER_CHANNEL -> bitsPerChannel = readUnsignedInt(data, ch.dataOffset, cEnd).toInt()
                                        ID_TRANSFER_CHARACTERISTICS -> transferCharacteristics = readUnsignedInt(data, ch.dataOffset, cEnd).toInt()
                                        ID_HDR_STATIC_MASTERING, ID_MAX_CLL, ID_MAX_FALL -> hasMastering = true
                                    }
                                    cp = cEnd
                                }
                            }
                        }
                        vp = vEnd
                    }
                }
                ID_AUDIO -> {
                    var ap = hdr.dataOffset
                    while (ap < elEnd) {
                        val ah = readElementHeader(data, ap, elEnd) ?: break
                        val aEnd = payloadEnd(ah, elEnd) ?: break
                        when (ah.id) {
                            ID_SAMPLING_FREQUENCY -> sampleRateHz = readFloat(data, ah.dataOffset, aEnd).toInt().takeIf { it > 0 }
                            ID_CHANNELS -> channelCount = readUnsignedInt(data, ah.dataOffset, aEnd).toInt()
                            ID_BIT_DEPTH -> audioBitDepth = readUnsignedInt(data, ah.dataOffset, aEnd).toInt()
                        }
                        ap = aEnd
                    }
                }
                ID_BLOCK_ADDITION_MAPPING -> {
                    var bp = hdr.dataOffset
                    while (bp < elEnd) {
                        val bh = readElementHeader(data, bp, elEnd) ?: break
                        val bEnd = payloadEnd(bh, elEnd) ?: break
                        if (bh.id == ID_BLOCK_ADD_ID_NAME) {
                            val mapName = readUtf8(data, bh.dataOffset, bEnd)
                            if (mapName.contains("Dolby Vision", ignoreCase = true) || mapName.startsWith("dvc", ignoreCase = true)) {
                                hasDolbyVisionMapping = true
                            }
                        }
                        bp = bEnd
                    }
                }
            }
            pos = elEnd
        }

        val trackType = when (rawType.toInt()) {
            TRACK_TYPE_VIDEO -> TrackType.VIDEO
            TRACK_TYPE_AUDIO -> TrackType.AUDIO
            TRACK_TYPE_SUBTITLE -> TrackType.SUBTITLE
            else -> return null
        }

        val resolvedLang = (languageLegacy ?: languageIetf)
            ?.takeIf { it.isNotBlank() && it != "und" }
        val (codec, mimeType) = mapCodecId(codecId, name, trackType)

        val hdrFormat = if (trackType == TrackType.VIDEO) {
            when {
                hasDolbyVisionMapping || codecId.contains("DV", ignoreCase = true) -> HdrFormat.DOLBY_VISION
                transferCharacteristics == 16 || hasMastering -> HdrFormat.HDR10
                transferCharacteristics == 18 -> HdrFormat.HLG
                else -> HdrFormat.SDR
            }
        } else {
            null
        }

        val bitDepth = when (trackType) {
            TrackType.VIDEO -> bitsPerChannel?.takeIf { it > 0 }
                ?: if (hdrFormat != null && hdrFormat != HdrFormat.SDR) 10 else null
            TrackType.AUDIO -> audioBitDepth
            TrackType.SUBTITLE -> null
        }

        return MediaTrackInfo(
            trackId = "$mediaId:${trackType.name}:$fallbackIndex",
            mediaId = mediaId,
            trackIndex = fallbackIndex,
            trackType = trackType,
            codec = codec,
            mimeType = mimeType,
            language = resolvedLang,
            label = name,
            width = if (trackType == TrackType.VIDEO) width else null,
            height = if (trackType == TrackType.VIDEO) height else null,
            bitDepth = bitDepth,
            hdrFormat = hdrFormat,
            channelCount = if (trackType == TrackType.AUDIO) channelCount else null,
            sampleRateHz = if (trackType == TrackType.AUDIO) sampleRateHz else null,
            isDefault = flagDefault
        )
    }

    private fun mapCodecId(
        codecId: String,
        trackName: String?,
        trackType: TrackType
    ): Pair<String, String> {
        val upper = codecId.uppercase(Locale.ROOT)
        return when {
            upper == "V_MPEGH/ISO/HEVC" -> "HEVC" to "video/hevc"
            upper == "V_MPEG4/ISO/AVC" -> "AVC" to "video/avc"
            upper == "V_VP9" -> "VP9" to "video/x-vnd.on2.vp9"
            upper == "V_VP8" -> "VP8" to "video/x-vnd.on2.vp8"
            upper == "V_AV1" -> "AV1" to "video/av01"
            upper == "V_MPEG2" -> "MPEG2" to "video/mpeg2"
            upper == "A_AC3" -> "AC3" to "audio/ac3"
            upper == "A_EAC3" -> {
                val isAtmos = trackName?.contains("ATMOS", ignoreCase = true) == true
                if (isAtmos) "EAC3-ATMOS" to "audio/eac3-joc" else "EAC3" to "audio/eac3"
            }
            upper.startsWith("A_AAC") -> "AAC" to "audio/mp4a-latm"
            upper == "A_TRUEHD" -> "TRUEHD" to "audio/true-hd"
            upper.startsWith("A_DTS") -> "DTS" to "audio/vnd.dts"
            upper == "A_OPUS" -> "OPUS" to "audio/opus"
            upper == "A_VORBIS" -> "VORBIS" to "audio/vorbis"
            upper == "A_FLAC" -> "FLAC" to "audio/flac"
            upper == "A_MPEG/L3" -> "MP3" to "audio/mpeg"
            upper == "S_TEXT/UTF8" -> "SRT" to "application/x-subrip"
            upper == "S_TEXT/ASS" -> "ASS" to "text/x-ssa"
            upper == "S_TEXT/SSA" -> "SSA" to "text/x-ssa"
            upper == "S_TEXT/WEBVTT" || upper == "D_WEBVTT/SUBTITLES" -> "VTT" to "text/vtt"
            upper == "S_HDMV/PGS" -> "PGS" to "application/pgs"
            upper == "S_VOBSUB" -> "VOBSUB" to "application/vobsub"
            else -> {
                val clean = upper.removePrefix("V_").removePrefix("A_").removePrefix("S_").ifBlank { "UNKNOWN" }
                val mimePrefix = when (trackType) {
                    TrackType.VIDEO -> "video/"
                    TrackType.AUDIO -> "audio/"
                    TrackType.SUBTITLE -> "application/"
                }
                clean to "$mimePrefix${clean.lowercase(Locale.ROOT)}"
            }
        }
    }

    private data class ElementHeader(
        val id: Long,
        val size: Long,
        val dataOffset: Int,
        val unknownSize: Boolean
    )

    private fun payloadEnd(hdr: ElementHeader, limit: Int): Int? {
        if (hdr.unknownSize || hdr.size < 0L || hdr.size > Int.MAX_VALUE) return null
        val end = hdr.dataOffset.toLong() + hdr.size
        return if (end <= limit) end.toInt() else limit
    }

    private fun readElementHeader(buf: ByteArray, pos: Int, limit: Int): ElementHeader? {
        if (pos >= limit) return null
        val idVint = readVint(buf, pos, limit, maskLengthBit = false) ?: return null
        val sizeVint = readVint(buf, idVint.nextPos, limit, maskLengthBit = true) ?: return null
        val allOnes = (1L shl (7 * (sizeVint.nextPos - idVint.nextPos))) - 1L
        return ElementHeader(
            id = idVint.value,
            size = sizeVint.value,
            dataOffset = sizeVint.nextPos,
            unknownSize = sizeVint.value == allOnes
        )
    }

    private data class VintResult(val value: Long, val nextPos: Int)

    private fun readVint(buf: ByteArray, pos: Int, limit: Int, maskLengthBit: Boolean): VintResult? {
        if (pos >= limit) return null
        val first = buf[pos].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var length = 1
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || pos + length > limit) return null
        var value = if (maskLengthBit) (first and mask.inv()).toLong() else first.toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (buf[pos + i].toInt() and 0xFF).toLong()
        }
        return VintResult(value = value, nextPos = pos + length)
    }

    private fun readUnsignedInt(buf: ByteArray, start: Int, end: Int): Long {
        var v = 0L
        for (i in start until end) {
            v = (v shl 8) or (buf[i].toInt() and 0xFF).toLong()
        }
        return v
    }

    private fun readFloat(buf: ByteArray, start: Int, end: Int): Double {
        return when (end - start) {
            4 -> ByteBuffer.wrap(buf, start, 4).order(ByteOrder.BIG_ENDIAN).float.toDouble()
            8 -> ByteBuffer.wrap(buf, start, 8).order(ByteOrder.BIG_ENDIAN).double
            else -> 0.0
        }
    }

    private fun readUtf8(buf: ByteArray, start: Int, end: Int): String {
        if (end <= start) return ""
        return String(buf, start, end - start, Charsets.UTF_8).trimEnd('\u0000')
    }

    private class SeekablePfdReader(private val pfd: ParcelFileDescriptor) {
        fun readAt(offset: Long, length: Int): ByteArray {
            if (length <= 0 || offset < 0L) return ByteArray(0)
            val buffer = ByteArray(length)
            try {
                var total = 0
                val bb = ByteBuffer.wrap(buffer)
                while (total < length) {
                    val n = Os.pread(pfd.fileDescriptor, bb.array(), total, length - total, offset + total)
                    if (n <= 0) break
                    total += n
                }
                return if (total == length) buffer else buffer.copyOf(total)
            } catch (_: Throwable) {
                if (offset != 0L) return ByteArray(0)
                val fis = FileInputStream(pfd.fileDescriptor)
                var total = 0
                while (total < length) {
                    val n = fis.read(buffer, total, length - total)
                    if (n <= 0) break
                    total += n
                }
                return if (total == length) buffer else buffer.copyOf(total)
            }
        }
    }
}
