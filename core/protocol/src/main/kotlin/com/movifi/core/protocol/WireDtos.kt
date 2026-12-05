package com.movifi.core.protocol

import com.movifi.core.model.DeviceHealthSnapshot
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.TvTelemetrySnapshot
import kotlinx.serialization.Serializable

object MovifiProtocolConstants {
    const val API_PREFIX = "/api/v1"
    const val WS_CONTROL_PATH = "/ws/control"
    const val NSD_SERVICE_TYPE = "_movifi._tcp."
    const val UDP_DISCOVERY_PORT = 47890
    const val DEFAULT_HTTP_PORT = 8765
    const val PROTOCOL_VERSION = 1
}

@Serializable
data class DiscoveryQueryDto(
    val magic: String = "MOVIFI_DISCOVER_V1",
    val tvDeviceId: String,
    val tvName: String,
    val nonce: String
)

@Serializable
data class DiscoveryAnnounceDto(
    val magic: String = "MOVIFI_ANNOUNCE_V1",
    val protocolVersion: Int = MovifiProtocolConstants.PROTOCOL_VERSION,
    val serverId: String,
    val serverName: String,
    val hostIp: String,
    val httpPort: Int,
    val pairingRequired: Boolean = true,
    val nonce: String
)

@Serializable
data class PairRequestDto(
    val deviceId: String,
    val deviceName: String,
    val pin: String
)

@Serializable
data class PairResponseDto(
    val serverId: String,
    val serverName: String,
    val sessionToken: String,
    val wsPath: String = MovifiProtocolConstants.WS_CONTROL_PATH
)

@Serializable
data class ServerHealthDto(
    val serverId: String,
    val serverName: String,
    val uptimeMs: Long,
    val activeStreamCount: Int,
    val deviceHealth: DeviceHealthSnapshot
)

@Serializable
data class LibraryResponseDto(
    val items: List<MediaItem>
)

@Serializable
data class MediaMetadataResponseDto(
    val item: MediaItem,
    val tracks: List<MediaTrackInfo>,
    val externalSubtitles: List<ExternalSubtitleInfo>
)

@Serializable
data class ErrorResponseDto(
    val status: Int,
    val errorCode: String,
    val message: String
)

@Serializable
enum class WsMessageType {
    COMMAND,
    TELEMETRY,
    SERVER_HEALTH,
    ACK,
    ERROR
}

@Serializable
data class WsEnvelope(
    val type: WsMessageType,
    val messageId: String,
    val timestampMs: Long,
    val command: RemoteCommand? = null,
    val telemetry: TvTelemetrySnapshot? = null,
    val serverHealth: ServerHealthDto? = null,
    val ackForMessageId: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)
