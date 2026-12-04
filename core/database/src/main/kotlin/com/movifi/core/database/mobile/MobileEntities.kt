package com.movifi.core.database.mobile

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "media_items",
    indices = [Index(value = ["content_uri"], unique = true)]
)
data class MediaItemEntity(
    @PrimaryKey @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "content_uri") val contentUri: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "file_size_bytes") val fileSizeBytes: Long,
    @ColumnInfo(name = "mime_type") val mimeType: String,
    @ColumnInfo(name = "container_format") val containerFormat: String,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "last_modified_epoch_ms") val lastModifiedEpochMs: Long,
    @ColumnInfo(name = "etag") val etag: String,
    @ColumnInfo(name = "added_at_epoch_ms") val addedAtEpochMs: Long,
    @ColumnInfo(name = "is_available") val isAvailable: Boolean
)

@Entity(
    tableName = "media_tracks",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["media_id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["media_id"])]
)
data class MediaTrackEntity(
    @PrimaryKey @ColumnInfo(name = "track_id") val trackId: String,
    @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "track_index") val trackIndex: Int,
    @ColumnInfo(name = "track_type") val trackType: String,
    @ColumnInfo(name = "codec") val codec: String,
    @ColumnInfo(name = "mime_type") val mimeType: String,
    @ColumnInfo(name = "language") val language: String?,
    @ColumnInfo(name = "label") val label: String?,
    @ColumnInfo(name = "width") val width: Int?,
    @ColumnInfo(name = "height") val height: Int?,
    @ColumnInfo(name = "frame_rate") val frameRate: Float?,
    @ColumnInfo(name = "profile") val profile: Int?,
    @ColumnInfo(name = "level") val level: Int?,
    @ColumnInfo(name = "bit_depth") val bitDepth: Int?,
    @ColumnInfo(name = "hdr_format") val hdrFormat: String?,
    @ColumnInfo(name = "channel_count") val channelCount: Int?,
    @ColumnInfo(name = "sample_rate_hz") val sampleRateHz: Int?,
    @ColumnInfo(name = "bitrate_bps") val bitrateBps: Long?,
    @ColumnInfo(name = "is_default") val isDefault: Boolean
)

@Entity(
    tableName = "external_subtitles",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["media_id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["media_id"])]
)
data class ExternalSubtitleEntity(
    @PrimaryKey @ColumnInfo(name = "subtitle_id") val subtitleId: String,
    @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "content_uri") val contentUri: String,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "format") val format: String,
    @ColumnInfo(name = "language") val language: String?,
    @ColumnInfo(name = "file_size_bytes") val fileSizeBytes: Long
)

@Entity(
    tableName = "playback_history",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["media_id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class PlaybackHistoryEntity(
    @PrimaryKey @ColumnInfo(name = "media_id") val mediaId: String,
    @ColumnInfo(name = "last_position_ms") val lastPositionMs: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "completed") val completed: Boolean,
    @ColumnInfo(name = "last_watched_epoch_ms") val lastWatchedEpochMs: Long,
    @ColumnInfo(name = "last_device_id") val lastDeviceId: String?
)

@Entity(tableName = "paired_devices")
data class PairedDeviceEntity(
    @PrimaryKey @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "device_name") val deviceName: String,
    @ColumnInfo(name = "session_token_hash") val sessionTokenHash: String,
    @ColumnInfo(name = "paired_at_epoch_ms") val pairedAtEpochMs: Long,
    @ColumnInfo(name = "last_seen_epoch_ms") val lastSeenEpochMs: Long,
    @ColumnInfo(name = "is_revoked") val isRevoked: Boolean
)

@Entity(
    tableName = "diagnostic_events",
    indices = [Index(value = ["timestamp_epoch_ms"])]
)
data class DiagnosticEventEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "event_id") val eventId: Long = 0L,
    @ColumnInfo(name = "timestamp_epoch_ms") val timestampEpochMs: Long,
    @ColumnInfo(name = "severity") val severity: String,
    @ColumnInfo(name = "category") val category: String,
    @ColumnInfo(name = "message") val message: String
)
