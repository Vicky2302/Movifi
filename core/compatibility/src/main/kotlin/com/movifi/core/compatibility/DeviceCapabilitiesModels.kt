package com.movifi.core.compatibility

import com.movifi.core.model.HdrFormat

data class VideoDecoderCapability(
    val codecName: String,
    val mimeType: String,
    val isHardwareAccelerated: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Float,
    val supportsHdr10: Boolean = false,
    val supportsHlg: Boolean = false,
    val supportsDolbyVision: Boolean = false,
    val supports10Bit: Boolean = false
)

data class AudioOutputCapabilities(
    val directEncodings: Set<Int> = emptySet(),
    val decoderMimeTypes: Set<String> = emptySet(),
    val maxChannelCount: Int = 2,
    val isVolumeFixed: Boolean = false,
    val hasHdmiOrDigitalOut: Boolean = false
)

data class DeviceMediaCapabilities(
    val videoDecoders: List<VideoDecoderCapability> = emptyList(),
    val audioCapabilities: AudioOutputCapabilities = AudioOutputCapabilities(),
    val displayHdrTypes: Set<HdrFormat> = setOf(HdrFormat.SDR)
) {
    fun hasPassthroughFor(mimeType: String): Boolean {
        val encoding = mimeToAudioEncoding(mimeType) ?: return false
        return encoding in audioCapabilities.directEncodings
    }

    companion object {
        // Constants match android.media.AudioFormat.ENCODING_* integers for pure unit testability
        const val ENCODING_AC3 = 5
        const val ENCODING_E_AC3 = 6
        const val ENCODING_DTS = 7
        const val ENCODING_DTS_HD = 8
        const val ENCODING_DOLBY_TRUEHD = 14
        const val ENCODING_E_AC3_JOC = 18

        fun mimeToAudioEncoding(mimeType: String): Int? = when (mimeType.lowercase()) {
            "audio/ac3" -> ENCODING_AC3
            "audio/eac3" -> ENCODING_E_AC3
            "audio/eac3-joc" -> ENCODING_E_AC3_JOC
            "audio/vnd.dts", "audio/dts" -> ENCODING_DTS
            "audio/vnd.dts.hd" -> ENCODING_DTS_HD
            "audio/true-hd", "audio/truehd" -> ENCODING_DOLBY_TRUEHD
            else -> null
        }
    }
}
