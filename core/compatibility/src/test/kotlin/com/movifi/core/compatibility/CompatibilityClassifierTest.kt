package com.movifi.core.compatibility

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.PlaybackClassification
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.TrackType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34])
class CompatibilityClassifierTest {

    private fun hevc4kItem(
        container: ContainerFormat = ContainerFormat.MKV,
        audioCodec: String = "EAC3",
        audioMime: String = "audio/eac3",
        channels: Int = 6,
        hdr: HdrFormat = HdrFormat.HDR10
    ): MediaItem = MediaItem(
        mediaId = "m_4k_test",
        contentUri = "content://docs/m_4k_test",
        displayName = "Movie.4K.HEVC.mkv",
        title = "Movie 4K",
        fileSizeBytes = 29_248_730_205L,
        mimeType = "video/x-matroska",
        containerFormat = container,
        durationMs = 7_200_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "etag-1",
        addedAtEpochMs = 1_700_000_000_000L,
        tracks = listOf(
            MediaTrackInfo(
                trackId = "m_4k_test:VIDEO:0",
                mediaId = "m_4k_test",
                trackIndex = 0,
                trackType = TrackType.VIDEO,
                codec = "HEVC",
                mimeType = "video/hevc",
                width = 3840,
                height = 2160,
                frameRate = 24f,
                bitDepth = 10,
                hdrFormat = hdr,
                isDefault = true
            ),
            MediaTrackInfo(
                trackId = "m_4k_test:AUDIO:1",
                mediaId = "m_4k_test",
                trackIndex = 1,
                trackType = TrackType.AUDIO,
                codec = audioCodec,
                mimeType = audioMime,
                language = "eng",
                channelCount = channels,
                sampleRateHz = 48000,
                isDefault = true
            )
        )
    )

    @Test
    fun `hardware HEVC plus E-AC3 passthrough yields DIRECT_PLAYBACK with Media3`() {
        val caps = DeviceMediaCapabilities(
            videoDecoders = listOf(
                VideoDecoderCapability(
                    codecName = "OMX.qcom.video.decoder.hevc",
                    mimeType = "video/hevc",
                    isHardwareAccelerated = true,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFrameRate = 60f,
                    supportsHdr10 = true,
                    supports10Bit = true
                )
            ),
            audioCapabilities = AudioOutputCapabilities(
                directEncodings = setOf(DeviceMediaCapabilities.ENCODING_E_AC3, DeviceMediaCapabilities.ENCODING_E_AC3_JOC),
                decoderMimeTypes = setOf("audio/eac3", "audio/mp4a-latm"),
                maxChannelCount = 8,
                hasHdmiOrDigitalOut = true
            ),
            displayHdrTypes = setOf(HdrFormat.SDR, HdrFormat.HDR10)
        )

        val report = MediaCompatibilityClassifier.classify(hevc4kItem(), caps)
        assertEquals(PlaybackClassification.DIRECT_PLAYBACK, report.classification)
        assertEquals(PlayerEngineType.MEDIA3, report.recommendedEngine)
        assertTrue(report.hardwareAcceleratedVideo)
        assertTrue(report.supportedAudioTrackIds.contains("m_4k_test:AUDIO:1"))
    }

    @Test
    fun `DTS or TrueHD without passthrough recommends LIBVLC alternative engine`() {
        val caps = DeviceMediaCapabilities(
            videoDecoders = listOf(
                VideoDecoderCapability(
                    codecName = "OMX.amlogic.hevc.decoder",
                    mimeType = "video/hevc",
                    isHardwareAccelerated = true,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFrameRate = 60f
                )
            ),
            audioCapabilities = AudioOutputCapabilities(
                directEncodings = emptySet(),
                decoderMimeTypes = setOf("audio/mp4a-latm"),
                maxChannelCount = 2
            ),
            displayHdrTypes = setOf(HdrFormat.SDR)
        )

        val report = MediaCompatibilityClassifier.classify(
            hevc4kItem(audioCodec = "DTS", audioMime = "audio/vnd.dts"),
            caps
        )
        assertEquals(PlaybackClassification.ALTERNATIVE_ENGINE_REQUIRED, report.classification)
        assertEquals(PlayerEngineType.LIBVLC, report.recommendedEngine)
        assertTrue(report.hardwareAcceleratedVideo)
    }

    @Test
    fun `missing hardware decoder reports hardwareAcceleratedVideo = false honestly`() {
        val caps = DeviceMediaCapabilities(
            videoDecoders = listOf(
                VideoDecoderCapability(
                    codecName = "c2.android.hevc.decoder",
                    mimeType = "video/hevc",
                    isHardwareAccelerated = false,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFrameRate = 30f
                )
            ),
            audioCapabilities = AudioOutputCapabilities(decoderMimeTypes = setOf("audio/eac3"))
        )

        val report = MediaCompatibilityClassifier.classify(hevc4kItem(), caps)
        assertFalse(report.hardwareAcceleratedVideo)
        assertTrue(report.warnings.any { it.contains("No hardware decoder", ignoreCase = true) })
    }

    @Test
    fun `AndroidDeviceCapabilityInspector executes cleanly on API 29 and 34`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inspector = AndroidDeviceCapabilityInspector(context)
        val caps = inspector.inspect(display = null)
        assertTrue(caps.displayHdrTypes.contains(HdrFormat.SDR))
    }
}
