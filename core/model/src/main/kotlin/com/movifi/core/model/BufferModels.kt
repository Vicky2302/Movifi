package com.movifi.core.model

import kotlinx.serialization.Serializable

@Serializable
data class BufferConfig(
    val maxDiskCacheBytes: Long = DEFAULT_MAX_DISK_CACHE_BYTES,
    val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    val ramReadAheadBudgetBytes: Int = DEFAULT_RAM_READ_AHEAD_BYTES,
    val backwardRetentionBytes: Long = DEFAULT_BACKWARD_RETENTION_BYTES,
    val minSystemFreeSpaceBytes: Long = DEFAULT_MIN_SYSTEM_FREE_SPACE_BYTES,
    val maxConcurrentDownloads: Int = DEFAULT_MAX_CONCURRENT_DOWNLOADS
) {
    init {
        require(chunkSizeBytes > 0) { "chunkSizeBytes must be positive" }
        require(maxDiskCacheBytes >= chunkSizeBytes.toLong() * 2L) {
            "maxDiskCacheBytes must fit at least 2 chunks"
        }
        require(ramReadAheadBudgetBytes in chunkSizeBytes..128 * 1024 * 1024) {
            "ramReadAheadBudgetBytes must be between 1 chunk and 128 MiB"
        }
        require(ramReadAheadBudgetBytes.toLong() < maxDiskCacheBytes) {
            "RAM budget must stay strictly smaller than disk cache budget"
        }
        require(backwardRetentionBytes >= 0L) { "backwardRetentionBytes must be non-negative" }
        require(minSystemFreeSpaceBytes >= 0L) { "minSystemFreeSpaceBytes must be non-negative" }
        require(maxConcurrentDownloads in 1..6) { "maxConcurrentDownloads must be in 1..6" }
    }

    companion object {
        const val DEFAULT_MAX_DISK_CACHE_BYTES: Long = 2_684_354_560L // 2.5 GiB
        const val DEFAULT_CHUNK_SIZE_BYTES: Int = 8_388_608 // 8 MiB
        const val DEFAULT_RAM_READ_AHEAD_BYTES: Int = 25_165_824 // 24 MiB (3 x 8 MiB)
        const val DEFAULT_BACKWARD_RETENTION_BYTES: Long = 134_217_728L // 128 MiB (16 chunks)
        const val DEFAULT_MIN_SYSTEM_FREE_SPACE_BYTES: Long = 536_870_912L // 512 MiB safety floor
        const val DEFAULT_MAX_CONCURRENT_DOWNLOADS: Int = 2
    }
}

@Serializable
enum class ChunkState {
    ABSENT,
    PARTIAL,
    COMPLETE,
    CORRUPT
}

@Serializable
enum class BufferHealthState {
    IDLE,
    BUFFERING,
    HEALTHY,
    DEGRADED_NETWORK,
    STORAGE_LOW,
    STORAGE_EXHAUSTED,
    ERROR
}

@Serializable
data class BufferSnapshot(
    val mediaId: String,
    val totalFileBytes: Long,
    val chunkSizeBytes: Int,
    val totalChunks: Int,
    val diskUsedBytes: Long,
    val effectiveDiskBudgetBytes: Long,
    val ramUsedBytes: Int,
    val ramBudgetBytes: Int,
    val bufferedAheadMs: Long,
    val downloadSpeedBps: Long,
    val activeChunkIndex: Int,
    val cachedChunkCount: Int,
    val pinnedChunkCount: Int,
    val corruptChunksRecovered: Int,
    val state: BufferHealthState
)
