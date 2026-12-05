package com.movifi.core.buffer

import com.movifi.core.model.CacheMode
import com.movifi.core.model.ChunkState
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ChunkFetchRequest(
    val mediaId: String,
    val etag: String?,
    val startOffset: Long,
    val endInclusive: Long
) {
    init {
        require(startOffset >= 0L) { "startOffset must be non-negative" }
        require(endInclusive >= startOffset) { "endInclusive ($endInclusive) < startOffset ($startOffset)" }
    }

    val expectedLength: Long get() = (endInclusive - startOffset) + 1L
}

sealed interface ChunkFetchResult {
    data class Completed(
        val bytesReceived: Long,
        val responseEtag: String? = null,
        val serverTotalLength: Long? = null
    ) : ChunkFetchResult

    data class Interrupted(
        val bytesReceived: Long,
        val reason: String,
        val cause: Throwable? = null
    ) : ChunkFetchResult

    data class Failed(
        val reason: String,
        val retryable: Boolean = true,
        val cause: Throwable? = null
    ) : ChunkFetchResult
}

/**
 * Network range transport abstraction used by [BufferCoordinator].
 * Keeps `:core:buffer` independent of Ktor/OkHttp/Android.
 */
interface ChunkFetcher {
    suspend fun probeMediaLength(mediaId: String): Long? = null

    suspend fun fetchRange(
        request: ChunkFetchRequest,
        onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
    ): ChunkFetchResult
}

data class StorageStats(
    val totalBytes: Long,
    val availableBytes: Long,
    val isWritable: Boolean = true
)

fun interface StorageMonitor {
    fun queryStorage(directoryPath: String): StorageStats
}

object JvmStorageMonitor : StorageMonitor {
    override fun queryStorage(directoryPath: String): StorageStats {
        val dir = File(directoryPath).apply { mkdirs() }
        val total = dir.totalSpace.coerceAtLeast(0L)
        val usable = dir.usableSpace.coerceAtLeast(0L)
        return StorageStats(
            totalBytes = total,
            availableBytes = usable,
            isWritable = dir.exists() && dir.canWrite()
        )
    }
}

data class MemoryStats(
    val availableSystemBytes: Long,
    val maxJvmHeapBytes: Long
)

fun interface MemoryMonitor {
    fun queryMemory(): MemoryStats
}

object JvmMemoryMonitor : MemoryMonitor {
    override fun queryMemory(): MemoryStats {
        val rt = Runtime.getRuntime()
        val maxHeap = rt.maxMemory().coerceAtLeast(64L * 1024L * 1024L)
        val usedHeap = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val freeHeap = (maxHeap - usedHeap).coerceAtLeast(16L * 1024L * 1024L)
        return MemoryStats(
            availableSystemBytes = freeHeap * 4L,
            maxJvmHeapBytes = maxHeap
        )
    }
}

data class CacheSessionRecord(
    val cacheKey: String,
    val serverId: String,
    val mediaId: String,
    val etag: String,
    val totalFileBytes: Long,
    val chunkSizeBytes: Int,
    val totalChunks: Int,
    val lastAccessedEpochMs: Long,
    val cacheMode: CacheMode = CacheMode.PERSISTENT,
    val locationId: String = "internal"
)

data class CacheChunkRecord(
    val chunkPk: String,
    val cacheKey: String,
    val chunkIndex: Int,
    val byteOffset: Long,
    val expectedBytes: Int,
    val downloadedBytes: Int,
    val state: ChunkState,
    val crc32: Long?,
    val lastReadEpochMs: Long,
    val consumedAtEpochMs: Long?
)

/**
 * Persistence abstraction for chunk metadata (backed by Room on Android TV or memory in tests).
 */
interface CacheIndexStore {
    suspend fun getSession(cacheKey: String): CacheSessionRecord?
    suspend fun getAllSessionsOldestFirst(): List<CacheSessionRecord>
    suspend fun getSessionsByMode(mode: CacheMode): List<CacheSessionRecord>
    suspend fun upsertSession(session: CacheSessionRecord)
    suspend fun touchSession(cacheKey: String, lastAccessedEpochMs: Long)
    suspend fun deleteSession(cacheKey: String)

    suspend fun getChunksForSession(cacheKey: String): List<CacheChunkRecord>
    suspend fun getAllChunks(): List<CacheChunkRecord>
    suspend fun upsertChunk(chunk: CacheChunkRecord)
    suspend fun deleteChunk(cacheKey: String, chunkIndex: Int)
    suspend fun deleteChunksForSession(cacheKey: String)
    suspend fun clearAll()
}

class InMemoryCacheIndexStore : CacheIndexStore {
    private val mutex = Mutex()
    private val sessions = LinkedHashMap<String, CacheSessionRecord>()
    private val chunks = ConcurrentHashMap<String, MutableMap<Int, CacheChunkRecord>>()

    override suspend fun getSession(cacheKey: String): CacheSessionRecord? = mutex.withLock {
        sessions[cacheKey]
    }

    override suspend fun getAllSessionsOldestFirst(): List<CacheSessionRecord> = mutex.withLock {
        sessions.values.sortedBy { it.lastAccessedEpochMs }
    }

    override suspend fun getSessionsByMode(mode: CacheMode): List<CacheSessionRecord> = mutex.withLock {
        sessions.values.filter { it.cacheMode == mode }.sortedBy { it.lastAccessedEpochMs }
    }

    override suspend fun upsertSession(session: CacheSessionRecord) = mutex.withLock {
        sessions[session.cacheKey] = session
        chunks.putIfAbsent(session.cacheKey, LinkedHashMap())
        Unit
    }

    override suspend fun touchSession(cacheKey: String, lastAccessedEpochMs: Long) = mutex.withLock {
        val current = sessions[cacheKey] ?: return@withLock
        sessions[cacheKey] = current.copy(lastAccessedEpochMs = lastAccessedEpochMs)
    }

    override suspend fun deleteSession(cacheKey: String) = mutex.withLock {
        sessions.remove(cacheKey)
        chunks.remove(cacheKey)
        Unit
    }

    override suspend fun getChunksForSession(cacheKey: String): List<CacheChunkRecord> = mutex.withLock {
        chunks[cacheKey]?.values?.sortedBy { it.chunkIndex } ?: emptyList()
    }

    override suspend fun getAllChunks(): List<CacheChunkRecord> = mutex.withLock {
        chunks.values.flatMap { it.values }
    }

    override suspend fun upsertChunk(chunk: CacheChunkRecord) = mutex.withLock {
        val sessionMap = chunks.getOrPut(chunk.cacheKey) { LinkedHashMap() }
        sessionMap[chunk.chunkIndex] = chunk
    }

    override suspend fun deleteChunk(cacheKey: String, chunkIndex: Int) = mutex.withLock {
        chunks[cacheKey]?.remove(chunkIndex)
        Unit
    }

    override suspend fun deleteChunksForSession(cacheKey: String) = mutex.withLock {
        chunks[cacheKey]?.clear()
        Unit
    }

    override suspend fun clearAll() = mutex.withLock {
        sessions.clear()
        chunks.clear()
    }
}
