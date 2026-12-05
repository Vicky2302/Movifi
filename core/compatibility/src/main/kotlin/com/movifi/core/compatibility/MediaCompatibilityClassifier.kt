package com.movifi.core.compatibility

import com.movifi.core.model.CompatibilityReport
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.PlaybackClassification
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.TrackType

/**
 * Classifies how a [MediaItem] should be played on the target TV device based purely on probed
 * tracks and actual [DeviceMediaCapabilities].
 */
object MediaCompatibilityClassifier {

    private val MEDIA3_FRIENDLY_CONTAINERS = setOf(
        ContainerFormat.MKV,
        ContainerFormat.MP4,
        ContainerFormat.WEBM,
        ContainerFormat.TS
    )

    private val LIBVLC_SOFTWARE_AUDIO_MIMES = setOf(
        "audio/mp4a-latm",
        "audio/aac",
        "audio/mpeg",
        "audio/ac3",
        "audio/eac3",
        "audio/eac3-joc",
        "audio/vnd.dts",
        "audio/dts",
        "audio/vnd.dts.hd",
        "audio/true-hd",
        "audio/truehd",
        "audio/opus",
        "audio/vorbis",
        "audio/flac"
    )

    fun classify(
        item: MediaItem,
        capabilities: DeviceMediaCapabilities
    ): CompatibilityReport {
        val warnings = mutableListOf<String>()
        val videoTracks = item.tracks.filter { it.trackType == TrackType.VIDEO }
        val audioTracks = item.tracks.filter { it.trackType == TrackType.AUDIO }
        val subtitleTracks = item.tracks.filter { it.trackType == TrackType.SUBTITLE }

        if (videoTracks.isEmpty() && audioTracks.isEmpty()) {
            return CompatibilityReport(
                mediaId = item.mediaId,
                classification = PlaybackClassification.UNSUPPORTED,
                recommendedEngine = PlayerEngineType.LIBVLC,
                primaryReason = "No playable video or audio tracks probed in ${item.displayName}",
                hardwareAcceleratedVideo = false,
                warnings = warnings
            )
        }

        // Video decoder check
        val primaryVideo = videoTracks.firstOrNull()
        var hasHwVideo = false
        var hasAnyVideoDecoder = (primaryVideo == null) // audio-only edge case
        var needsLibVlcForVideo = false

        if (primaryVideo != null) {
            val mime = primaryVideo.mimeType.lowercase()
            val reqWidth = primaryVideo.width ?: 1920
            val reqHeight = primaryVideo.height ?: 1080
            val reqFps = primaryVideo.frameRate ?: 24f

            val matchingDecoders = capabilities.videoDecoders.filter { dec ->
                dec.mimeType == mime || (mime == "video/h265" && dec.mimeType == "video/hevc")
            }
            val capableHw = matchingDecoders.firstOrNull { dec ->
                dec.isHardwareAccelerated &&
                    dec.maxWidth >= reqWidth &&
                    dec.maxHeight >= reqHeight
            }
            val capableSw = matchingDecoders.firstOrNull { dec ->
                !dec.isHardwareAccelerated &&
                    dec.maxWidth >= reqWidth &&
                    dec.maxHeight >= reqHeight
            }

            hasHwVideo = capableHw != null
            hasAnyVideoDecoder = hasHwVideo || capableSw != null

            if (!hasHwVideo && capableSw != null) {
                warnings += "No hardware decoder for ${primaryVideo.codec} ${reqWidth}x${reqHeight}; falling back to software decoding (may drop frames at 4K)"
                if (reqWidth >= 3840) {
                    needsLibVlcForVideo = false
                }
            }
            if (!hasAnyVideoDecoder) {
                if (matchingDecoders.isNotEmpty()) {
                    warnings += "${primaryVideo.codec} ${reqWidth}x${reqHeight} exceeds device decoder max resolution"
                } else {
                    warnings += "No Android MediaCodec decoder registered for ${primaryVideo.mimeType}"
                }
                if (mime in setOf("video/hevc", "video/avc", "video/mp4v-es", "video/x-vnd.on2.vp9")) {
                    needsLibVlcForVideo = true
                }
            }

            if (capableHw != null && capableHw.maxFrameRate < reqFps) {
                warnings += "Hardware decoder max FPS (${capableHw.maxFrameRate}) is below stream rate ($reqFps)"
            }

            val hdr = primaryVideo.hdrFormat
            if (hdr != null && hdr != HdrFormat.SDR && hdr != HdrFormat.UNKNOWN) {
                if (hdr !in capabilities.displayHdrTypes) {
                    warnings += "Display/emulator reports no $hdr output; playback depends on tone-mapping or SDR fallback"
                }
                if (capableHw != null && hdr == HdrFormat.HDR10 && !capableHw.supportsHdr10) {
                    warnings += "HEVC decoder lacks HDR10 Main10 profile; colors may wash out or require tone-mapping"
                }
            }
        }

        // Container check
        val containerNeedsAlt = item.containerFormat !in MEDIA3_FRIENDLY_CONTAINERS
        if (containerNeedsAlt) {
            warnings += "Container ${item.containerFormat.name} routes best via LibVLC demuxer"
        }

        // Audio compatibility check
        val supportedAudioIds = mutableListOf<String>()
        var anyAudioRequiresAltEngine = false
        for (audio in audioTracks) {
            val mime = audio.mimeType.lowercase()
            val media3CodecSupported = mime == "audio/mp4a-latm" ||
                mime == "audio/aac" ||
                mime == "audio/mpeg" ||
                mime == "audio/opus" ||
                mime == "audio/vorbis" ||
                mime == "audio/flac" ||
                mime in capabilities.audioCapabilities.decoderMimeTypes ||
                capabilities.hasPassthroughFor(mime)

            val libvlcSupported = mime in LIBVLC_SOFTWARE_AUDIO_MIMES
            if (media3CodecSupported || libvlcSupported) {
                supportedAudioIds += audio.trackId
            }
            if (!media3CodecSupported && libvlcSupported) {
                anyAudioRequiresAltEngine = true
                warnings += "Audio track ${audio.codec} (${audio.language ?: "und"}) requires LibVLC software decode or passthrough"
            }
            if (capabilities.hasPassthroughFor(mime)) {
                // passthrough verified
            } else if ((audio.channelCount ?: 2) > 2) {
                warnings += "Direct passthrough not reported for ${audio.codec} ${audio.channelCount}ch; downmix/PCM decode will apply"
            }
        }

        // Bitmap/styled subtitle formats check
        val hasComplexSubs = subtitleTracks.any {
            val upper = it.codec.uppercase()
            upper in setOf("PGS", "HDMV/PGS", "VOBSUB", "DVDSUB")
        }
        if (hasComplexSubs) {
            warnings += "Bitmap subtitles (PGS/VobSub) detected; LibVLC offers broader renderer support if needed"
        }

        if (audioTracks.isNotEmpty() && supportedAudioIds.isEmpty() && !hasAnyVideoDecoder) {
            return CompatibilityReport(
                mediaId = item.mediaId,
                classification = PlaybackClassification.UNSUPPORTED,
                recommendedEngine = PlayerEngineType.LIBVLC,
                primaryReason = "Neither MediaCodec nor LibVLC supports this stream format",
                hardwareAcceleratedVideo = false,
                supportedAudioTrackIds = emptyList(),
                warnings = warnings
            )
        }

        val requiresTranscoding = primaryVideo != null &&
            !hasAnyVideoDecoder &&
            !needsLibVlcForVideo

        return when {
            requiresTranscoding -> CompatibilityReport(
                mediaId = item.mediaId,
                classification = PlaybackClassification.TRANSCODING_REQUIRED,
                recommendedEngine = PlayerEngineType.LIBVLC,
                primaryReason = "Video format ${primaryVideo?.codec} exceeds local device decoder support",
                hardwareAcceleratedVideo = false,
                supportedAudioTrackIds = supportedAudioIds,
                warnings = warnings
            )

            containerNeedsAlt || anyAudioRequiresAltEngine || needsLibVlcForVideo -> CompatibilityReport(
                mediaId = item.mediaId,
                classification = PlaybackClassification.ALTERNATIVE_ENGINE_REQUIRED,
                recommendedEngine = PlayerEngineType.LIBVLC,
                primaryReason = warnings.firstOrNull() ?: "Alternative playback engine (LibVLC) recommended",
                hardwareAcceleratedVideo = hasHwVideo,
                supportedAudioTrackIds = supportedAudioIds,
                warnings = warnings
            )

            else -> CompatibilityReport(
                mediaId = item.mediaId,
                classification = PlaybackClassification.DIRECT_PLAYBACK,
                recommendedEngine = PlayerEngineType.MEDIA3,
                primaryReason = if (hasHwVideo) {
                    "Hardware-accelerated Media3 direct playback ready"
                } else {
                    "Media3 software playback ready (hardware video decoder unavailable on this device)"
                },
                hardwareAcceleratedVideo = hasHwVideo,
                supportedAudioTrackIds = supportedAudioIds,
                warnings = warnings
            )
        }
    }
}
