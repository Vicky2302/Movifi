package com.movifi.tv.buffer

import com.movifi.core.buffer.CacheChunkRecord
import com.movifi.core.buffer.CacheIndexStore
import com.movifi.core.buffer.CacheSessionRecord
import com.movifi.core.database.tv.CacheChunkEntity
import com.movifi.core.database.tv.CacheSessionEntity
import com.movifi.core.database.tv.TvCacheDao
import com.movifi.core.model.CacheMode
import com.movifi.core.model.ChunkState

/**
 * Room-backed implementation of [CacheIndexStore] bridging `:core:buffer` to [TvCacheDao].
 */
class RoomCacheIndexStore(
    private val cacheDao: TvCacheDao
) : CacheIndexStore {

    override suspend fun getSession(cacheKey: String): CacheSessionRecord? {
        return cacheDao.getSession(cacheKey)?.toRecord()
    }

    override suspend fun getAllSessionsOldestFirst(): List<CacheSessionRecord> {
        return cacheDao.getAllSessionsOldestFirst().map { it.toRecord() }
    }

    override suspend fun getSessionsByMode(mode: CacheMode): List<CacheSessionRecord> {
        return cacheDao.getSessionsByMode(mode.name).map { it.toRecord() }
    }

    override suspend fun upsertSession(session: CacheSessionRecord) {
        cacheDao.upsertSession(session.toEntity())
    }

    override suspend fun touchSession(cacheKey: String, lastAccessedEpochMs: Long) {
        cacheDao.touchSession(cacheKey, lastAccessedEpochMs)
    }

    override suspend fun deleteSession(cacheKey: String) {
        cacheDao.deleteSession(cacheKey)
    }

    override suspend fun getChunksForSession(cacheKey: String): List<CacheChunkRecord> {
        return cacheDao.getChunksForSession(cacheKey).map { it.toRecord() }
    }

    override suspend fun getAllChunks(): List<CacheChunkRecord> {
        return cacheDao.getAllChunks().map { it.toRecord() }
    }

    override suspend fun upsertChunk(chunk: CacheChunkRecord) {
        cacheDao.upsertChunk(chunk.toEntity())
    }

    override suspend fun deleteChunk(cacheKey: String, chunkIndex: Int) {
        cacheDao.deleteChunkByKey(cacheKey, chunkIndex)
    }

    override suspend fun deleteChunksForSession(cacheKey: String) {
        cacheDao.deleteChunksForSession(cacheKey)
    }

    override suspend fun clearAll() {
        cacheDao.clearAllChunks()
        cacheDao.clearAllSessions()
    }

    private fun CacheSessionEntity.toRecord(): CacheSessionRecord = CacheSessionRecord(
        cacheKey = cacheKey,
        serverId = serverId,
        mediaId = mediaId,
        etag = etag,
        totalFileBytes = totalFileBytes,
        chunkSizeBytes = chunkSizeBytes,
        totalChunks = totalChunks,
        lastAccessedEpochMs = lastAccessedEpochMs,
        cacheMode = runCatching { CacheMode.valueOf(cacheMode) }.getOrDefault(CacheMode.PERSISTENT),
        locationId = locationId
    )

    private fun CacheSessionRecord.toEntity(): CacheSessionEntity = CacheSessionEntity(
        cacheKey = cacheKey,
        serverId = serverId,
        mediaId = mediaId,
        etag = etag,
        totalFileBytes = totalFileBytes,
        chunkSizeBytes = chunkSizeBytes,
        totalChunks = totalChunks,
        lastAccessedEpochMs = lastAccessedEpochMs,
        cacheMode = cacheMode.name,
        locationId = locationId
    )

    private fun CacheChunkEntity.toRecord(): CacheChunkRecord = CacheChunkRecord(
        chunkPk = chunkPk,
        cacheKey = cacheKey,
        chunkIndex = chunkIndex,
        byteOffset = byteOffset,
        expectedBytes = expectedBytes,
        downloadedBytes = downloadedBytes,
        state = runCatching { ChunkState.valueOf(state) }.getOrDefault(ChunkState.ABSENT),
        crc32 = crc32,
        lastReadEpochMs = lastReadEpochMs,
        consumedAtEpochMs = consumedAtEpochMs
    )

    private fun CacheChunkRecord.toEntity(): CacheChunkEntity = CacheChunkEntity(
        chunkPk = chunkPk,
        cacheKey = cacheKey,
        chunkIndex = chunkIndex,
        byteOffset = byteOffset,
        expectedBytes = expectedBytes,
        downloadedBytes = downloadedBytes,
        state = state.name,
        crc32 = crc32,
        lastReadEpochMs = lastReadEpochMs,
        consumedAtEpochMs = consumedAtEpochMs
    )
}
