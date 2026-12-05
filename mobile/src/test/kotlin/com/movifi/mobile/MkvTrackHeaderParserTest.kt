package com.movifi.mobile

import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.TrackType
import com.movifi.mobile.library.AndroidMediaMetadataProber
import com.movifi.mobile.library.MkvTrackHeaderParser
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(RobolectricTestRunner::class)
class MkvTrackHeaderParserTest {

    @Test
    fun `parses HEVC AC3 EAC3 ATMOS AAC 5_1 and embedded SubRip tracks from EBML header`() {
        val header = buildSyntheticMkvHeader()
        val parsed = assertNotNull(MkvTrackHeaderParser.parseBytes(header, "vid_test"))

        assertEquals(8_703_349L, parsed.durationMs)
        assertEquals(5, parsed.tracks.size)

        val video = parsed.tracks[0]
        assertEquals(TrackType.VIDEO, video.trackType)
        assertEquals("HEVC", video.codec)
        assertEquals(3832, video.width)
        assertEquals(1600, video.height)
        assertEquals(HdrFormat.HDR10, video.hdrFormat)
        assertEquals(10, video.bitDepth)

        val ac3 = parsed.tracks[1]
        assertEquals(TrackType.AUDIO, ac3.trackType)
        assertEquals("AC3", ac3.codec)
        assertEquals("audio/ac3", ac3.mimeType)
        assertEquals("tam", ac3.language)
        assertEquals(6, ac3.channelCount)
        assertEquals(48000, ac3.sampleRateHz)

        val aac = parsed.tracks[2]
        assertEquals(TrackType.AUDIO, aac.trackType)
        assertEquals("AAC", aac.codec)
        assertEquals("mal", aac.language)
        assertEquals(6, aac.channelCount)

        val atmos = parsed.tracks[3]
        assertEquals(TrackType.AUDIO, atmos.trackType)
        assertEquals("EAC3-ATMOS", atmos.codec)
        assertEquals("audio/eac3-joc", atmos.mimeType)
        assertEquals("eng", atmos.language)
        assertEquals(6, atmos.channelCount)

        val sub = parsed.tracks[4]
        assertEquals(TrackType.SUBTITLE, sub.trackType)
        assertEquals("SRT", sub.codec)
        assertEquals("application/x-subrip", sub.mimeType)
        assertEquals("eng", sub.language)
    }

    @Test
    fun `merge restores tracks dropped by MediaExtractor while keeping HDR10 and profile details`() {
        val mkvTracks = MkvTrackHeaderParser.parseBytes(
            buildSyntheticMkvHeader(includeVideoColourHdr = false),
            "vid_test"
        )!!.tracks

        val format = MediaFormat.createVideoFormat("video/hevc", 3832, 1600).apply {
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)
        }
        val detectedHdr = AndroidMediaMetadataProber.detectHdrFormat(
            format = format,
            trackMime = "video/hevc",
            profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
        )
        assertEquals(HdrFormat.HDR10, detectedHdr)
        assertEquals(10, AndroidMediaMetadataProber.inferVideoBitDepth("video/hevc", 4096, detectedHdr))

        // Simulate Android 10/15 MediaExtractor seeing only HEVC + AAC and dropping AC3, EAC3-ATMOS, SRT
        val extractorOnly = listOf(
            MediaTrackInfo(
                trackId = "vid_test:VIDEO:0",
                mediaId = "vid_test",
                trackIndex = 0,
                trackType = TrackType.VIDEO,
                codec = "HEVC",
                mimeType = "video/hevc",
                width = 3832,
                height = 1600,
                profile = 4096,
                level = 32768,
                bitDepth = 10,
                hdrFormat = detectedHdr,
                isDefault = true
            ),
            MediaTrackInfo(
                trackId = "vid_test:AUDIO:1",
                mediaId = "vid_test",
                trackIndex = 1,
                trackType = TrackType.AUDIO,
                codec = "AAC",
                mimeType = "audio/mp4a-latm",
                language = "mal",
                channelCount = 6,
                sampleRateHz = 48000,
                bitrateBps = 64_000L
            )
        )

        val merged = AndroidMediaMetadataProber.mergeMkvAndExtractorTracks(
            mediaId = "vid_test",
            mkvTracks = mkvTracks,
            extractorTracks = extractorOnly
        )
        assertEquals(5, merged.size)
        assertEquals(HdrFormat.HDR10, merged[0].hdrFormat)
        assertEquals(10, merged[0].bitDepth)
        assertEquals(4096, merged[0].profile)
        assertEquals("AC3", merged[1].codec)
        assertEquals(64_000L, merged[2].bitrateBps)
        assertEquals("EAC3-ATMOS", merged[3].codec)
        assertEquals("SRT", merged[4].codec)
        assertEquals(TrackType.SUBTITLE, merged[4].trackType)
    }

    private fun buildSyntheticMkvHeader(includeVideoColourHdr: Boolean = true): ByteArray {
        val info = ebmlElement(
            byteArrayOf(0x15, 0x49, 0xA9.toByte(), 0x66),
            ebmlElement(byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte()), uIntBytes(1_000_000, 3)) +
                ebmlElement(byteArrayOf(0x44, 0x89.toByte()), float64Bytes(8_703_349.0))
        )

        val colour = if (includeVideoColourHdr) {
            ebmlElement(
                byteArrayOf(0x55, 0xB0.toByte()),
                ebmlElement(byteArrayOf(0x55, 0xB2.toByte()), uIntBytes(10, 1)) +
                    ebmlElement(byteArrayOf(0x55, 0xBA.toByte()), uIntBytes(16, 1))
            )
        } else {
            ByteArray(0)
        }

        val videoEntry = trackEntry(
            trackNo = 1,
            trackType = 1,
            codecId = "V_MPEGH/ISO/HEVC",
            lang = "eng",
            name = "HEVC HDR",
            extra = ebmlElement(
                byteArrayOf(0xE0.toByte()),
                ebmlElement(byteArrayOf(0xB0.toByte()), uIntBytes(3832, 2)) +
                    ebmlElement(byteArrayOf(0xBA.toByte()), uIntBytes(1600, 2)) +
                    colour
            )
        )
        val ac3Entry = trackEntry(
            trackNo = 2,
            trackType = 2,
            codecId = "A_AC3",
            lang = "tam",
            name = "Tamil DD 5.1",
            extra = audioBlock(channels = 6, sampleRate = 48000.0)
        )
        val aacEntry = trackEntry(
            trackNo = 3,
            trackType = 2,
            codecId = "A_AAC",
            lang = "mal",
            name = "Malayalam AAC 5.1",
            extra = audioBlock(channels = 6, sampleRate = 48000.0)
        )
        val atmosEntry = trackEntry(
            trackNo = 4,
            trackType = 2,
            codecId = "A_EAC3",
            lang = "eng",
            name = "English DD+ 5.1 ATMOS 768Kbps",
            extra = audioBlock(channels = 6, sampleRate = 48000.0)
        )
        val subEntry = trackEntry(
            trackNo = 5,
            trackType = 17,
            codecId = "S_TEXT/UTF8",
            lang = "eng",
            name = "English SRT",
            extra = ByteArray(0)
        )

        val tracks = ebmlElement(
            byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B),
            videoEntry + ac3Entry + aacEntry + atmosEntry + subEntry
        )
        val segment = ebmlElement(byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67), info + tracks)
        val ebmlHdr = ebmlElement(
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()),
            ebmlElement(byteArrayOf(0x42, 0x82.toByte()), "matroska".toByteArray())
        )
        return ebmlHdr + segment
    }

    private fun trackEntry(
        trackNo: Int,
        trackType: Int,
        codecId: String,
        lang: String,
        name: String,
        extra: ByteArray
    ): ByteArray = ebmlElement(
        byteArrayOf(0xAE.toByte()),
        ebmlElement(byteArrayOf(0xD7.toByte()), uIntBytes(trackNo.toLong(), 1)) +
            ebmlElement(byteArrayOf(0x83.toByte()), uIntBytes(trackType.toLong(), 1)) +
            ebmlElement(byteArrayOf(0x86.toByte()), codecId.toByteArray()) +
            ebmlElement(byteArrayOf(0x22, 0xB5.toByte(), 0x9C.toByte()), lang.toByteArray()) +
            ebmlElement(byteArrayOf(0x53, 0x6E), name.toByteArray()) +
            extra
    )

    private fun audioBlock(channels: Int, sampleRate: Double): ByteArray = ebmlElement(
        byteArrayOf(0xE1.toByte()),
        ebmlElement(byteArrayOf(0xB5.toByte()), float64Bytes(sampleRate)) +
            ebmlElement(byteArrayOf(0x9F.toByte()), uIntBytes(channels.toLong(), 1))
    )

    private fun ebmlElement(id: ByteArray, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id)
        out.write(encodeSizeVint(payload.size))
        out.write(payload)
        return out.toByteArray()
    }

    private fun encodeSizeVint(size: Int): ByteArray = when {
        size < 126 -> byteArrayOf((0x80 or size).toByte())
        size < 16382 -> byteArrayOf((0x40 or (size shr 8)).toByte(), (size and 0xFF).toByte())
        else -> byteArrayOf(
            (0x20 or (size shr 16)).toByte(),
            ((size shr 8) and 0xFF).toByte(),
            (size and 0xFF).toByte()
        )
    }

    private fun uIntBytes(value: Long, byteCount: Int): ByteArray =
        ByteArray(byteCount) { idx -> ((value shr ((byteCount - 1 - idx) * 8)) and 0xFF).toByte() }

    private fun float64Bytes(value: Double): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putDouble(value).array()
}
