package com.movifi.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class PlaybackState {
    IDLE,
    BUFFERING,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR
}

@Serializable
data class SubtitleStyle(
    val sizeSp: Float = 22f,
    val colorArgb: Long = 0xFFFFFFFFL,
    val bottomFraction: Float = 0.08f
)

@Serializable
enum class RemoteScreenRoute {
    HOME,
    LIBRARY,
    CONNECTION,
    PLAYER,
    CACHE_DASHBOARD,
    SETTINGS
}

@Serializable
enum class VolumeDirection {
    UP,
    DOWN
}

@Serializable
sealed interface RemoteCommand {
    @Serializable @SerialName("play")
    data object Play : RemoteCommand

    @Serializable @SerialName("pause")
    data object Pause : RemoteCommand

    @Serializable @SerialName("toggle_play_pause")
    data object TogglePlayPause : RemoteCommand

    @Serializable @SerialName("seek_to")
    data class SeekTo(val positionMs: Long) : RemoteCommand

    @Serializable @SerialName("seek_relative")
    data class SeekRelative(val deltaMs: Long) : RemoteCommand

    @Serializable @SerialName("set_seek_interval")
    data class SetSeekInterval(val intervalMs: Long) : RemoteCommand

    @Serializable @SerialName("set_playback_speed")
    data class SetPlaybackSpeed(val speed: Float) : RemoteCommand

    @Serializable @SerialName("restart")
    data object Restart : RemoteCommand

    @Serializable @SerialName("stop")
    data object Stop : RemoteCommand

    @Serializable @SerialName("load_media")
    data class LoadMedia(
        val mediaId: String,
        val startPositionMs: Long = 0L,
        val preferredEngine: PlayerEngineType = PlayerEngineType.AUTO
    ) : RemoteCommand

    @Serializable @SerialName("set_player_volume")
    data class SetPlayerVolume(val volume: Float) : RemoteCommand

    @Serializable @SerialName("adjust_system_volume")
    data class AdjustSystemVolume(val direction: VolumeDirection) : RemoteCommand

    @Serializable @SerialName("set_muted")
    data class SetMuted(val muted: Boolean) : RemoteCommand

    @Serializable @SerialName("select_audio_track")
    data class SelectAudioTrack(val trackId: String) : RemoteCommand

    @Serializable @SerialName("set_audio_delay")
    data class SetAudioDelay(val delayMs: Long) : RemoteCommand

    @Serializable @SerialName("set_audio_passthrough")
    data class SetAudioPassthrough(val enabled: Boolean) : RemoteCommand

    @Serializable @SerialName("set_subtitles_enabled")
    data class SetSubtitlesEnabled(val enabled: Boolean) : RemoteCommand

    @Serializable @SerialName("select_subtitle_track")
    data class SelectSubtitleTrack(val trackId: String?) : RemoteCommand

    @Serializable @SerialName("set_subtitle_style")
    data class SetSubtitleStyle(val style: SubtitleStyle) : RemoteCommand

    @Serializable @SerialName("set_subtitle_delay")
    data class SetSubtitleDelay(val delayMs: Long) : RemoteCommand

    @Serializable @SerialName("set_aspect_ratio")
    data class SetAspectRatio(val mode: AspectRatioMode) : RemoteCommand

    @Serializable @SerialName("dpad_up")
    data object DpadUp : RemoteCommand

    @Serializable @SerialName("dpad_down")
    data object DpadDown : RemoteCommand

    @Serializable @SerialName("dpad_left")
    data object DpadLeft : RemoteCommand

    @Serializable @SerialName("dpad_right")
    data object DpadRight : RemoteCommand

    @Serializable @SerialName("dpad_select")
    data object DpadSelect : RemoteCommand

    @Serializable @SerialName("navigate_back")
    data object NavigateBack : RemoteCommand

    @Serializable @SerialName("navigate_screen")
    data class NavigateScreen(val route: RemoteScreenRoute) : RemoteCommand

    @Serializable @SerialName("send_text_input")
    data class SendTextInput(val fieldId: String, val text: String) : RemoteCommand

    @Serializable @SerialName("disconnect_session")
    data object DisconnectSession : RemoteCommand
}

@Serializable
data class TvTelemetrySnapshot(
    val mediaId: String? = null,
    val mediaTitle: String? = null,
    val playbackState: PlaybackState = PlaybackState.IDLE,
    val activeEngine: PlayerEngineType = PlayerEngineType.MEDIA3,
    val classification: PlaybackClassification? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val seekIntervalMs: Long = 10_000L,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FIT,
    val playerVolume: Float = 1.0f,
    val isMuted: Boolean = false,
    val systemVolumePercent: Int? = null,
    val isSystemVolumeFixed: Boolean = true,
    val availableAudioTracks: List<MediaTrackInfo> = emptyList(),
    val activeAudioTrackId: String? = null,
    val audioDelayMs: Long = 0L,
    val passthroughEnabled: Boolean = false,
    val passthroughSupported: Boolean = false,
    val availableSubtitleTracks: List<MediaTrackInfo> = emptyList(),
    val externalSubtitles: List<ExternalSubtitleInfo> = emptyList(),
    val activeSubtitleTrackId: String? = null,
    val subtitlesEnabled: Boolean = false,
    val subtitleDelayMs: Long = 0L,
    val subtitleStyle: SubtitleStyle = SubtitleStyle(),
    val bufferSnapshot: BufferSnapshot? = null,
    val errorMessage: String? = null
)

@Serializable
enum class ThermalLevel {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL,
    UNKNOWN
}

@Serializable
data class DeviceHealthSnapshot(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val batteryTempCelsius: Float,
    val thermalLevel: ThermalLevel,
    val hotspotInterfaceName: String? = null,
    val activeIpAddress: String? = null,
    val throughputBps: Long = 0L
)

@Serializable
enum class DiagnosticSeverity {
    INFO,
    WARN,
    ERROR
}

@Serializable
enum class DiagnosticCategory {
    HTTP_RANGE,
    HOTSPOT,
    THERMAL,
    AUTH,
    WS,
    BUFFER,
    PLAYER
}

@Serializable
data class DiagnosticEvent(
    val eventId: Long = 0L,
    val timestampEpochMs: Long,
    val severity: DiagnosticSeverity,
    val category: DiagnosticCategory,
    val message: String
)
