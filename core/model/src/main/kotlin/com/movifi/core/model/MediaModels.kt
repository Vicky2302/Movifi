package com.movifi.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ContainerFormat {
    MKV,
    MP4,
    TS,
    WEBM,
    AVI,
    FLV,
    UNKNOWN
}

@Serializable
enum class TrackType {
    VIDEO,
    AUDIO,
    SUBTITLE
}

@Serializable
enum class HdrFormat {
    SDR,
    HDR10,
    HLG,
    DOLBY_VISION,
    UNKNOWN
}

@Serializable
enum class SubtitleFormat {
    SRT,
    VTT,
    ASS,
    SSA,
    PGS,
    VOBSUB,
    TX3G,
    CEA608,
    UNKNOWN
}

@Serializable
enum class PlaybackClassification {
    DIRECT_PLAYBACK,
    ALTERNATIVE_ENGINE_REQUIRED,
    TRANSCODING_REQUIRED,
    UNSUPPORTED
}

@Serializable
enum class PlayerEngineType {
    AUTO,
    MEDIA3,
    LIBVLC
}

@Serializable
enum class AspectRatioMode {
    FIT,
    FILL,
    ZOOM,
    ORIGINAL
}

@Serializable
data class MediaTrackInfo(
    val trackId: String,
    val mediaId: String,
    val trackIndex: Int,
    val trackType: TrackType,
    val codec: String,
    val mimeType: String,
    val language: String? = null,
    val label: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val profile: Int? = null,
    val level: Int? = null,
    val bitDepth: Int? = null,
    val hdrFormat: HdrFormat? = null,
    val channelCount: Int? = null,
    val sampleRateHz: Int? = null,
    val bitrateBps: Long? = null,
    val isDefault: Boolean = false
)

@Serializable
data class ExternalSubtitleInfo(
    val subtitleId: String,
    val mediaId: String,
    val contentUri: String,
    val fileName: String,
    val format: SubtitleFormat,
    val language: String? = null,
    val fileSizeBytes: Long
)

@Serializable
data class MediaItem(
    val mediaId: String,
    val contentUri: String,
    val displayName: String,
    val title: String,
    val fileSizeBytes: Long,
    val mimeType: String,
    val containerFormat: ContainerFormat,
    val durationMs: Long,
    val lastModifiedEpochMs: Long,
    val etag: String,
    val addedAtEpochMs: Long,
    val isAvailable: Boolean = true,
    val tracks: List<MediaTrackInfo> = emptyList(),
    val externalSubtitles: List<ExternalSubtitleInfo> = emptyList()
) {
    init {
        require(fileSizeBytes >= 0L) { "fileSizeBytes must be non-negative, got $fileSizeBytes" }
        require(durationMs >= 0L) { "durationMs must be non-negative, got $durationMs" }
    }
}

@Serializable
data class CompatibilityReport(
    val mediaId: String,
    val classification: PlaybackClassification,
    val recommendedEngine: PlayerEngineType,
    val primaryReason: String,
    val hardwareAcceleratedVideo: Boolean,
    val supportedAudioTrackIds: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
)
