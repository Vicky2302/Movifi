package com.movifi.core.compatibility

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import com.movifi.core.model.HdrFormat

/**
 * Inspects actual runtime TV/mobile decoder and audio sink capabilities via Android 10+ (API 29)
 * [MediaCodecList] and [AudioTrack.isDirectPlaybackSupported] APIs. Never infers codecs from OS version.
 */
class AndroidDeviceCapabilityInspector(
    context: Context
) {
    private val appContext = context.applicationContext

    fun inspect(display: Display? = null): DeviceMediaCapabilities {
        val videoDecoders = ArrayList<VideoDecoderCapability>()
        val audioDecoderMimes = LinkedHashSet<String>()

        val codecInfos = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        }.getOrDefault(emptyArray())

        for (info in codecInfos) {
            if (info.isEncoder) continue
            val isHw = runCatching { info.isHardwareAccelerated }.getOrDefault(false) &&
                !isKnownSoftwareCodec(info.name)

            for (mime in info.supportedTypes) {
                val lowerMime = mime.lowercase()
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                if (lowerMime.startsWith("video/")) {
                    val vc = caps.videoCapabilities ?: continue
                    val maxW = runCatching { vc.supportedWidths.upper }.getOrDefault(1920)
                    val maxH = runCatching { vc.supportedHeights.upper }.getOrDefault(1080)
                    val maxFps = runCatching {
                        vc.getSupportedFrameRatesFor(
                            minOf(1920, maxW),
                            minOf(1080, maxH)
                        ).upper.toFloat()
                    }.getOrDefault(30f)

                    val profiles = caps.profileLevels.orEmpty()
                    val supports10Bit = profiles.any { is10BitProfile(lowerMime, it.profile) }
                    val supportsHdr10 = profiles.any { isHdr10Profile(lowerMime, it.profile) }
                    val supportsHlg = supports10Bit && (lowerMime == "video/hevc" || lowerMime == "video/av01")
                    val supportsDv = lowerMime == "video/dolby-vision"

                    videoDecoders += VideoDecoderCapability(
                        codecName = info.name,
                        mimeType = lowerMime,
                        isHardwareAccelerated = isHw,
                        maxWidth = maxW,
                        maxHeight = maxH,
                        maxFrameRate = maxFps,
                        supportsHdr10 = supportsHdr10,
                        supportsHlg = supportsHlg,
                        supportsDolbyVision = supportsDv,
                        supports10Bit = supports10Bit
                    )
                } else if (lowerMime.startsWith("audio/")) {
                    audioDecoderMimes += lowerMime
                }
            }
        }

        val audioCaps = inspectAudioCapabilities(audioDecoderMimes)
        val displayHdr = inspectDisplayHdr(display)

        return DeviceMediaCapabilities(
            videoDecoders = videoDecoders,
            audioCapabilities = audioCaps,
            displayHdrTypes = displayHdr
        )
    }

    private fun inspectAudioCapabilities(decoderMimes: Set<String>): AudioOutputCapabilities {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isFixedVol = runCatching { am?.isVolumeFixed ?: false }.getOrDefault(false)
        val outputs = runCatching { am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty() }
            .getOrDefault(emptyArray())

        val directEncodings = LinkedHashSet<Int>()
        var maxChannels = 2
        var hasHdmiOrSpdif = false

        for (device in outputs) {
            if (device.type in HDMI_OR_DIGITAL_TYPES) {
                hasHdmiOrSpdif = true
            }
            device.encodings.forEach { enc ->
                directEncodings += enc
            }
            val ch = device.channelCounts.maxOrNull() ?: 2
            if (ch > maxChannels) maxChannels = ch
        }

        // Verify direct AudioTrack passthrough on API 29+ across standard multichannel formats
        val candidateEncodings = listOf(
            AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3,
            AudioFormat.ENCODING_E_AC3_JOC,
            AudioFormat.ENCODING_DTS,
            AudioFormat.ENCODING_DTS_HD,
            AudioFormat.ENCODING_DOLBY_TRUEHD
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        for (enc in candidateEncodings) {
            val channelMask = when (enc) {
                AudioFormat.ENCODING_E_AC3_JOC,
                AudioFormat.ENCODING_E_AC3,
                AudioFormat.ENCODING_DTS_HD,
                AudioFormat.ENCODING_DOLBY_TRUEHD -> AudioFormat.CHANNEL_OUT_5POINT1
                else -> AudioFormat.CHANNEL_OUT_5POINT1
            }
            val format = AudioFormat.Builder()
                .setEncoding(enc)
                .setSampleRate(48_000)
                .setChannelMask(channelMask)
                .build()
            val supported = runCatching { AudioTrack.isDirectPlaybackSupported(format, attrs) }
                .getOrDefault(false)
            if (supported) {
                directEncodings += enc
                maxChannels = maxOf(maxChannels, 6)
            }
        }

        return AudioOutputCapabilities(
            directEncodings = directEncodings,
            decoderMimeTypes = decoderMimes,
            maxChannelCount = maxChannels,
            isVolumeFixed = isFixedVol,
            hasHdmiOrDigitalOut = hasHdmiOrSpdif
        )
    }

    @Suppress("DEPRECATION")
    private fun inspectDisplayHdr(display: Display?): Set<HdrFormat> {
        val result = linkedSetOf(HdrFormat.SDR)
        val caps = runCatching { display?.hdrCapabilities }.getOrNull() ?: return result
        caps.supportedHdrTypes.forEach { type ->
            when (type) {
                Display.HdrCapabilities.HDR_TYPE_HDR10,
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> result += HdrFormat.HDR10
                Display.HdrCapabilities.HDR_TYPE_HLG -> result += HdrFormat.HLG
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> result += HdrFormat.DOLBY_VISION
            }
        }
        return result
    }

    companion object {
        private val HDMI_OR_DIGITAL_TYPES = setOf(
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_USB_DEVICE
        ).let { base ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                base + AudioDeviceInfo.TYPE_HDMI_EARC
            } else {
                base
            }
        }

        internal fun isKnownSoftwareCodec(codecName: String): Boolean {
            val lower = codecName.lowercase()
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.contains(".sw.") ||
                lower.contains("ffmpeg")
        }

        private fun is10BitProfile(mime: String, profile: Int): Boolean = when (mime) {
            "video/hevc" -> profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            "video/av01" -> profile >= 0x1000
            else -> false
        }

        private fun isHdr10Profile(mime: String, profile: Int): Boolean = when (mime) {
            "video/hevc" -> profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            else -> false
        }
    }
}
