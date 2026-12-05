package com.movifi.core.database.tv

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TvPairingDao {

    @Query("SELECT * FROM paired_servers ORDER BY last_connected_epoch_ms DESC")
    fun observeServers(): Flow<List<PairedServerEntity>>

    @Query("SELECT * FROM paired_servers WHERE server_id = :serverId LIMIT 1")
    suspend fun getServer(serverId: String): PairedServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertServer(server: PairedServerEntity)

    @Query("DELETE FROM paired_servers WHERE server_id = :serverId")
    suspend fun deleteServer(serverId: String)
}

@Dao
interface TvCacheDao {

    @Query("SELECT * FROM cache_sessions WHERE cache_key = :cacheKey LIMIT 1")
    suspend fun getSession(cacheKey: String): CacheSessionEntity?

    @Query("SELECT * FROM cache_sessions ORDER BY last_accessed_epoch_ms ASC")
    suspend fun getAllSessionsOldestFirst(): List<CacheSessionEntity>

    @Query("SELECT * FROM cache_sessions WHERE cache_mode = :cacheMode ORDER BY last_accessed_epoch_ms ASC")
    suspend fun getSessionsByMode(cacheMode: String): List<CacheSessionEntity>

    @Query("UPDATE cache_sessions SET last_accessed_epoch_ms = :lastAccessedEpochMs WHERE cache_key = :cacheKey")
    suspend fun touchSession(cacheKey: String, lastAccessedEpochMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: CacheSessionEntity)

    @Query("DELETE FROM cache_sessions WHERE cache_key = :cacheKey")
    suspend fun deleteSession(cacheKey: String)

    @Query("DELETE FROM cache_sessions")
    suspend fun clearAllSessions()

    @Query("SELECT * FROM cache_chunks WHERE cache_key = :cacheKey ORDER BY chunk_index ASC")
    suspend fun getChunksForSession(cacheKey: String): List<CacheChunkEntity>

    @Query("SELECT * FROM cache_chunks")
    suspend fun getAllChunks(): List<CacheChunkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChunk(chunk: CacheChunkEntity)

    @Query("DELETE FROM cache_chunks WHERE chunk_pk = :chunkPk")
    suspend fun deleteChunk(chunkPk: String)

    @Query("DELETE FROM cache_chunks WHERE cache_key = :cacheKey AND chunk_index = :chunkIndex")
    suspend fun deleteChunkByKey(cacheKey: String, chunkIndex: Int)

    @Query("DELETE FROM cache_chunks WHERE cache_key = :cacheKey")
    suspend fun deleteChunksForSession(cacheKey: String)

    @Query("DELETE FROM cache_chunks")
    suspend fun clearAllChunks()

    @Query("SELECT COALESCE(SUM(downloaded_bytes), 0) FROM cache_chunks WHERE state IN ('COMPLETE', 'PARTIAL')")
    suspend fun totalCachedBytes(): Long
}

@Dao
interface TvResumeDao {

    @Query("SELECT * FROM resume_states WHERE media_id = :mediaId LIMIT 1")
    suspend fun getResumeState(mediaId: String): ResumeStateEntity?

    @Query("SELECT * FROM resume_states WHERE media_id = :mediaId LIMIT 1")
    fun observeResumeState(mediaId: String): Flow<ResumeStateEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertResumeState(state: ResumeStateEntity)
}
