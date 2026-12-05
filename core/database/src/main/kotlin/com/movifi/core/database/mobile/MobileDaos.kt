package com.movifi.core.database.mobile

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class MediaItemWithDetails(
    @Embedded val item: MediaItemEntity,
    @Relation(parentColumn = "media_id", entityColumn = "media_id")
    val tracks: List<MediaTrackEntity>,
    @Relation(parentColumn = "media_id", entityColumn = "media_id")
    val externalSubtitles: List<ExternalSubtitleEntity>
)

@Dao
interface MobileLibraryDao {

    @Transaction
    @Query("SELECT * FROM media_items ORDER BY added_at_epoch_ms DESC")
    fun observeAllMediaWithDetails(): Flow<List<MediaItemWithDetails>>

    @Transaction
    @Query("SELECT * FROM media_items ORDER BY added_at_epoch_ms DESC")
    suspend fun getAllMediaWithDetails(): List<MediaItemWithDetails>

    @Transaction
    @Query("SELECT * FROM media_items WHERE is_available = 1 ORDER BY added_at_epoch_ms DESC")
    suspend fun getAvailableMediaWithDetails(): List<MediaItemWithDetails>

    @Query("SELECT * FROM media_items WHERE content_uri = :contentUri LIMIT 1")
    suspend fun getMediaByContentUri(contentUri: String): MediaItemEntity?

    @Transaction
    @Query("SELECT * FROM media_items WHERE media_id = :mediaId LIMIT 1")
    suspend fun getMediaWithDetails(mediaId: String): MediaItemWithDetails?

    @Query("SELECT * FROM external_subtitles WHERE media_id = :mediaId AND subtitle_id = :subtitleId LIMIT 1")
    suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleEntity?

    @Query("UPDATE media_items SET is_available = :isAvailable WHERE media_id = :mediaId")
    suspend fun updateAvailability(mediaId: String, isAvailable: Boolean)

    @Query("UPDATE media_items SET is_available = 0 WHERE media_id IN (:mediaIds)")
    suspend fun markMediaUnavailable(mediaIds: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMediaItem(item: MediaItemEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<MediaTrackEntity>)

    @Query("DELETE FROM media_tracks WHERE media_id = :mediaId")
    suspend fun deleteTracksForMedia(mediaId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertExternalSubtitle(subtitle: ExternalSubtitleEntity)

    @Query("DELETE FROM media_items WHERE media_id = :mediaId")
    suspend fun deleteMediaItem(mediaId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlaybackHistory(history: PlaybackHistoryEntity)

    @Query("SELECT * FROM playback_history ORDER BY last_watched_epoch_ms DESC LIMIT :limit")
    fun observeRecentHistory(limit: Int = 20): Flow<List<PlaybackHistoryEntity>>

    @Transaction
    suspend fun replaceMediaAndTracks(item: MediaItemEntity, tracks: List<MediaTrackEntity>) {
        upsertMediaItem(item)
        deleteTracksForMedia(item.mediaId)
        if (tracks.isNotEmpty()) {
            upsertTracks(tracks)
        }
    }
}

@Dao
interface MobilePairingDao {

    @Query("SELECT * FROM paired_devices WHERE is_revoked = 0 ORDER BY last_seen_epoch_ms DESC")
    fun observeActiveDevices(): Flow<List<PairedDeviceEntity>>

    @Query("SELECT * FROM paired_devices WHERE session_token_hash = :tokenHash AND is_revoked = 0 LIMIT 1")
    suspend fun findActiveDeviceByTokenHash(tokenHash: String): PairedDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDevice(device: PairedDeviceEntity)

    @Query("UPDATE paired_devices SET last_seen_epoch_ms = :seenAtMs WHERE device_id = :deviceId")
    suspend fun updateLastSeen(deviceId: String, seenAtMs: Long)

    @Query("UPDATE paired_devices SET is_revoked = 1 WHERE device_id = :deviceId")
    suspend fun revokeDevice(deviceId: String)
}

@Dao
interface MobileDiagnosticsDao {

    @Query("SELECT * FROM diagnostic_events ORDER BY timestamp_epoch_ms DESC, event_id DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 200): Flow<List<DiagnosticEventEntity>>

    @Insert
    suspend fun insertEvent(event: DiagnosticEventEntity)

    @Query(
        """
        DELETE FROM diagnostic_events
        WHERE event_id NOT IN (
            SELECT event_id FROM diagnostic_events ORDER BY timestamp_epoch_ms DESC, event_id DESC LIMIT :maxRows
        )
        """
    )
    suspend fun pruneOldEvents(maxRows: Int = 1000)
}
