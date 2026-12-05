package com.movifi.core.server

import com.movifi.core.model.DeviceHealthSnapshot
import com.movifi.core.model.DiagnosticCategory
import com.movifi.core.model.DiagnosticSeverity
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.model.ThermalLevel
import com.movifi.core.protocol.MovifiProtocolConstants
import java.io.Closeable
import java.io.InputStream

/**
 * Configuration for the embedded Ktor CIO HTTP streaming server.
 */
data class ServerConfig(
    val host: String = "0.0.0.0",
    val port: Int = MovifiProtocolConstants.DEFAULT_HTTP_PORT,
    val serverId: String,
    val serverName: String,
    val enforceLocalNetworkOnly: Boolean = true,
    val requireAuth: Boolean = true,
    val streamBufferSizeBytes: Int = DEFAULT_STREAM_BUFFER_BYTES
) {
    init {
        require(port in 0..65535) { "Port must be in 0..65535, got $port" }
        require(serverId.isNotBlank()) { "serverId must not be blank" }
        require(serverName.isNotBlank()) { "serverName must not be blank" }
        require(streamBufferSizeBytes in MIN_STREAM_BUFFER_BYTES..MAX_STREAM_BUFFER_BYTES) {
            "streamBufferSizeBytes must be between $MIN_STREAM_BUFFER_BYTES and $MAX_STREAM_BUFFER_BYTES"
        }
    }

    companion object {
        const val MIN_STREAM_BUFFER_BYTES = 8 * 1024
        const val DEFAULT_STREAM_BUFFER_BYTES = 256 * 1024
        const val MAX_STREAM_BUFFER_BYTES = 1024 * 1024
    }
}

sealed interface ServerState {
    data object Stopped : ServerState
    data object Starting : ServerState
    data class Running(val host: String, val port: Int) : ServerState
    data object Stopping : ServerState
    data class Failed(val reason: String, val cause: Throwable? = null) : ServerState
}

data class AuthenticatedSession(
    val deviceId: String,
    val deviceName: String
)

fun interface SessionTokenValidator {
    suspend fun validateToken(presentedToken: String): AuthenticatedSession?
}

interface MediaCatalogProvider {
    suspend fun listAvailableMedia(): List<MediaItem>
    suspend fun getMediaById(mediaId: String): MediaItem?
    suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo?
}

/**
 * Abstraction over seekable or sequential media streams (e.g. SAF ParcelFileDescriptor/FileChannel
 * or synthetic SeekableByteChannel in tests).
 */
interface RandomAccessMediaSource : Closeable {
    /** Total size in bytes, or -1L if the provider did not report a size. */
    val contentLength: Long

    /** Whether stateless positional reads via [readAt] are supported. */
    val isSeekable: Boolean

    /**
     * Reads up to [length] bytes starting at 64-bit byte offset [position] into [buffer] at [offset].
     * Implementations must be safe for concurrent calls and must not load the entire resource into RAM.
     *
     * @return number of bytes read, or -1 if [position] is at or past EOF.
     */
    suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int

    /**
     * Opens a sequential [InputStream] from byte 0. Used when [isSeekable] is false and the client
     * requests the full resource without a Range header.
     */
    suspend fun openSequentialStream(): InputStream
}

sealed interface MediaSourceOpenResult {
    data class Ready(val source: RandomAccessMediaSource) : MediaSourceOpenResult
    data object NotFound : MediaSourceOpenResult
    data object PermissionDenied : MediaSourceOpenResult
    data class Error(val message: String, val cause: Throwable? = null) : MediaSourceOpenResult
}

interface MediaSourceFactory {
    suspend fun openMediaSource(item: MediaItem): MediaSourceOpenResult
    suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo): MediaSourceOpenResult
}

fun interface ServerHealthProvider {
    suspend fun snapshot(): DeviceHealthSnapshot

    companion object {
        val Default = ServerHealthProvider {
            DeviceHealthSnapshot(
                batteryPercent = -1,
                isCharging = false,
                batteryTempCelsius = 0f,
                thermalLevel = ThermalLevel.UNKNOWN
            )
        }
    }
}

fun interface ServerDiagnosticsSink {
    suspend fun record(severity: DiagnosticSeverity, category: DiagnosticCategory, message: String)

    companion object {
        val NoOp = ServerDiagnosticsSink { _, _, _ -> }
    }
}
