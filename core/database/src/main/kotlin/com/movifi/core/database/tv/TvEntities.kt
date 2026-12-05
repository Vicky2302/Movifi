package com.movifi.core.database.tv

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "paired_servers")
data class PairedServerEntity(
    @PrimaryKey @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "server_name") val serverName: String,
    @ColumnInfo(name = "last_host_ip") val lastHostIp: String,
    @ColumnInfo(name = "last_port") val lastPort: Int,
    @ColumnInfo(name = "session_token") val sessionToken: String,
    @ColumnInfo(name = "paired_at_epoch_ms") val pairedAtEpochMs: Long,
    @ColumnInfo(name = "last_connected_epoch_ms") val lastConnectedEpochMs: Long
)

@Entity(tableName = "cache_sessions")
data class CacheSessionEntity(
    @PrimaryKey @ColumnInfo(name = "cache_key") val cacheKey: String,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "etag") val etag: String,
    @ColumnInfo(name = "total_file_bytes") val totalFileBytes: Long,
    @ColumnInfo(name = "chunk_size_bytes") val chunkSizeBytes: Int,
    @ColumnInfo(name = "total_chunks") val totalChunks: Int,
    @ColumnInfo(name = "last_accessed_epoch_ms") val lastAccessedEpochMs: Long,
    @ColumnInfo(name = "cache_mode", defaultValue = "PERSISTENT") val cacheMode: String = "PERSISTENT",
    @ColumnInfo(name = "location_id", defaultValue = "internal") val locationId: String = "internal"
)

@Entity(
    tableName = "cache_chunks",
    foreignKeys = [
        ForeignKey(
            entity = CacheSessionEntity::class,
            parentColumns = ["cache_key"],
            childColumns = ["cache_key"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["cache_key", "chunk_index"], unique = true),
        Index(value = ["state", "consumed_at_epoch_ms", "last_read_epoch_ms"])
    ]
)
data class CacheChunkEntity(
    @PrimaryKey @ColumnInfo(name = "chunk_pk") val chunkPk: String,
    @ColumnInfo(name = "cache_key") val cacheKey: String,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int,
    @ColumnInfo(name = "byte_offset") val byteOffset: Long,
    @ColumnInfo(name = "expected_bytes") val expectedBytes: Int,
    @ColumnInfo(name = "downloaded_bytes") val downloadedBytes: Int,
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "crc32") val crc32: Long?,
    @ColumnInfo(name = "last_read_epoch_ms") val lastReadEpochMs: Long,
    @ColumnInfo(name = "consumed_at_epoch_ms") val consumedAtEpochMs: Long?
)

@Entity(tableName = "resume_states")
data class ResumeStateEntity(
    @PrimaryKey @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "position_ms") val positionMs: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "playback_speed") val playbackSpeed: Float,
    @ColumnInfo(name = "preferred_audio_track_id") val preferredAudioTrackId: String?,
    @ColumnInfo(name = "preferred_subtitle_track_id") val preferredSubtitleTrackId: String?,
    @ColumnInfo(name = "audio_delay_ms") val audioDelayMs: Long,
    @ColumnInfo(name = "subtitle_delay_ms") val subtitleDelayMs: Long,
    @ColumnInfo(name = "aspect_ratio_mode") val aspectRatioMode: String,
    @ColumnInfo(name = "preferred_engine") val preferredEngine: String,
    @ColumnInfo(name = "updated_at_epoch_ms") val updatedAtEpochMs: Long
)
