package com.movifi.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class BufferStrategy {
    AUTOMATIC,
    CONSERVATIVE,
    BALANCED,
    AGGRESSIVE,
    CUSTOM
}

@Serializable
enum class CachePolicy {
    LRU,
    PREDICTIVE,
    HYBRID
}

@Serializable
enum class CacheMode {
    TEMPORARY,
    PERSISTENT
}

/**
 * HTTP Range transfer configuration. Intentionally separate from [PlaybackBufferDurations]
 * and [DiskCacheAllocation].
 */
@Serializable
data class HttpChunkConfig(
    val chunkSizeBytes: Int = BufferConfig.DEFAULT_CHUNK_SIZE_BYTES,
    val maxConcurrentDownloads: Int = BufferConfig.DEFAULT_MAX_CONCURRENT_DOWNLOADS,
    val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val retryMaxAttempts: Int = DEFAULT_RETRY_MAX_ATTEMPTS,
    val retryBaseDelayMs: Long = DEFAULT_RETRY_BASE_DELAY_MS
) {
    init {
        require(chunkSizeBytes in MIN_CHUNK_SIZE_BYTES..MAX_CHUNK_SIZE_BYTES) {
            "chunkSizeBytes must be in $MIN_CHUNK_SIZE_BYTES..$MAX_CHUNK_SIZE_BYTES, got $chunkSizeBytes"
        }
        require(maxConcurrentDownloads in 1..6) {
            "maxConcurrentDownloads must be in 1..6, got $maxConcurrentDownloads"
        }
        require(requestTimeoutMs in 1_000L..120_000L) {
            "requestTimeoutMs must be in 1000..120000"
        }
        require(retryMaxAttempts in 0..10) { "retryMaxAttempts must be in 0..10" }
        require(retryBaseDelayMs in 50L..10_000L) { "retryBaseDelayMs must be in 50..10000" }
    }

    companion object {
        const val MIN_CHUNK_SIZE_BYTES: Int = 512 * 1024 // 512 KiB
        const val MAX_CHUNK_SIZE_BYTES: Int = 32 * 1024 * 1024 // 32 MiB
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 15_000L
        const val DEFAULT_RETRY_MAX_ATTEMPTS: Int = 3
        const val DEFAULT_RETRY_BASE_DELAY_MS: Long = 250L
    }
}

/**
 * Player sample-timeline buffering durations in milliseconds.
 * Intentionally separate from [HttpChunkConfig] and [DiskCacheAllocation].
 */
@Serializable
data class PlaybackBufferDurations(
    val initialBufferMs: Long = DEFAULT_INITIAL_BUFFER_MS,
    val forwardBufferMs: Long = DEFAULT_FORWARD_BUFFER_MS,
    val backBufferMs: Long = DEFAULT_BACK_BUFFER_MS,
    val rebufferResumeMs: Long = DEFAULT_REBUFFER_RESUME_MS
) {
    init {
        require(initialBufferMs in MIN_INITIAL_BUFFER_MS..MAX_BUFFER_DURATION_MS) {
            "initialBufferMs out of safe range: $initialBufferMs"
        }
        require(forwardBufferMs in MIN_FORWARD_BUFFER_MS..MAX_FORWARD_BUFFER_DURATION_MS) {
            "forwardBufferMs out of safe range: $forwardBufferMs"
        }
        require(backBufferMs in 0L..MAX_BACK_BUFFER_DURATION_MS) {
            "backBufferMs out of safe range: $backBufferMs"
        }
        require(rebufferResumeMs in MIN_INITIAL_BUFFER_MS..MAX_BUFFER_DURATION_MS) {
            "rebufferResumeMs out of safe range: $rebufferResumeMs"
        }
        require(initialBufferMs <= forwardBufferMs) {
            "initialBufferMs ($initialBufferMs) cannot exceed forwardBufferMs ($forwardBufferMs)"
        }
        require(rebufferResumeMs <= forwardBufferMs) {
            "rebufferResumeMs ($rebufferResumeMs) cannot exceed forwardBufferMs ($forwardBufferMs)"
        }
    }

    companion object {
        const val MIN_INITIAL_BUFFER_MS: Long = 250L
        const val MIN_FORWARD_BUFFER_MS: Long = 2_000L
        const val MAX_BUFFER_DURATION_MS: Long = 30_000L
        const val MAX_FORWARD_BUFFER_DURATION_MS: Long = 180_000L
        const val MAX_BACK_BUFFER_DURATION_MS: Long = 120_000L

        const val DEFAULT_INITIAL_BUFFER_MS: Long = 2_000L
        const val DEFAULT_FORWARD_BUFFER_MS: Long = 30_000L
        const val DEFAULT_BACK_BUFFER_MS: Long = 15_000L
        const val DEFAULT_REBUFFER_RESUME_MS: Long = 4_000L
    }
}

/**
 * Persistent/temporary disk cache budget, reserve, retention, and eviction policy.
 * Intentionally separate from [HttpChunkConfig] and [PlaybackBufferDurations].
 */
@Serializable
data class DiskCacheAllocation(
    val maxDiskCacheBytes: Long = BufferConfig.DEFAULT_MAX_DISK_CACHE_BYTES,
    val minFreeSpaceReserveBytes: Long = BufferConfig.DEFAULT_MIN_SYSTEM_FREE_SPACE_BYTES,
    val backwardRetentionBytes: Long = BufferConfig.DEFAULT_BACKWARD_RETENTION_BYTES,
    val cachePolicy: CachePolicy = CachePolicy.HYBRID,
    val cacheMode: CacheMode = CacheMode.PERSISTENT,
    val autoCleanupOnExit: Boolean = false,
    val cacheLocationId: String = DEFAULT_CACHE_LOCATION_ID,
    val verifyChecksumOnRead: Boolean = true
) {
    init {
        require(maxDiskCacheBytes in MIN_DISK_CACHE_BYTES..MAX_DISK_CACHE_BYTES) {
            "maxDiskCacheBytes must be in $MIN_DISK_CACHE_BYTES..$MAX_DISK_CACHE_BYTES, got $maxDiskCacheBytes"
        }
        require(minFreeSpaceReserveBytes in 0L..MAX_FREE_SPACE_RESERVE_BYTES) {
            "minFreeSpaceReserveBytes must be in 0..$MAX_FREE_SPACE_RESERVE_BYTES"
        }
        require(backwardRetentionBytes >= 0L) {
            "backwardRetentionBytes must be non-negative"
        }
        require(cacheLocationId.isNotBlank()) { "cacheLocationId must not be blank" }
    }

    companion object {
        const val DEFAULT_CACHE_LOCATION_ID: String = "internal"
        const val MIN_DISK_CACHE_BYTES: Long = 2L * 1024L * 1024L // 2 MiB (fits 4 x 512 KiB min chunks cleanly)
        const val MAX_DISK_CACHE_BYTES: Long = 16L * 1024L * 1024L * 1024L // 16 GiB
        const val MAX_FREE_SPACE_RESERVE_BYTES: Long = 8L * 1024L * 1024L * 1024L
    }
}

@Serializable
data class PrefetchConfig(
    val enabled: Boolean = true,
    val ramReadAheadBudgetBytes: Int = BufferConfig.DEFAULT_RAM_READ_AHEAD_BYTES,
    val adaptiveNetworkOptimization: Boolean = true,
    val customForwardPrefetchBytes: Long? = null
) {
    init {
        require(ramReadAheadBudgetBytes in MIN_RAM_BUDGET_BYTES..MAX_RAM_BUDGET_BYTES) {
            "ramReadAheadBudgetBytes must be in $MIN_RAM_BUDGET_BYTES..$MAX_RAM_BUDGET_BYTES"
        }
        if (customForwardPrefetchBytes != null) {
            require(customForwardPrefetchBytes >= 0L) {
                "customForwardPrefetchBytes must be non-negative"
            }
        }
    }

    companion object {
        const val MIN_RAM_BUDGET_BYTES: Int = 512 * 1024 // 512 KiB
        const val MAX_RAM_BUDGET_BYTES: Int = 128 * 1024 * 1024 // 128 MiB
    }
}

@Serializable
data class TvBufferPreferences(
    val strategy: BufferStrategy = BufferStrategy.AUTOMATIC,
    val httpChunkConfig: HttpChunkConfig = HttpChunkConfig(),
    val playbackDurations: PlaybackBufferDurations = PlaybackBufferDurations(),
    val diskCache: DiskCacheAllocation = DiskCacheAllocation(),
    val prefetch: PrefetchConfig = PrefetchConfig()
) {
    fun applyingPreset(targetStrategy: BufferStrategy): TvBufferPreferences = when (targetStrategy) {
        BufferStrategy.CONSERVATIVE -> copy(
            strategy = BufferStrategy.CONSERVATIVE,
            httpChunkConfig = httpChunkConfig.copy(
                chunkSizeBytes = 4 * 1024 * 1024,
                maxConcurrentDownloads = 1
            ),
            playbackDurations = PlaybackBufferDurations(
                initialBufferMs = 2_500L,
                forwardBufferMs = 15_000L,
                backBufferMs = 5_000L,
                rebufferResumeMs = 4_000L
            ),
            diskCache = diskCache.copy(
                maxDiskCacheBytes = 512L * 1024L * 1024L,
                backwardRetentionBytes = 64L * 1024L * 1024L,
                cachePolicy = CachePolicy.LRU
            ),
            prefetch = prefetch.copy(
                enabled = true,
                ramReadAheadBudgetBytes = 16 * 1024 * 1024,
                adaptiveNetworkOptimization = true
            )
        )

        BufferStrategy.BALANCED -> copy(
            strategy = BufferStrategy.BALANCED,
            httpChunkConfig = HttpChunkConfig(),
            playbackDurations = PlaybackBufferDurations(),
            diskCache = diskCache.copy(
                maxDiskCacheBytes = BufferConfig.DEFAULT_MAX_DISK_CACHE_BYTES,
                backwardRetentionBytes = BufferConfig.DEFAULT_BACKWARD_RETENTION_BYTES,
                cachePolicy = CachePolicy.HYBRID
            ),
            prefetch = PrefetchConfig()
        )

        BufferStrategy.AGGRESSIVE -> copy(
            strategy = BufferStrategy.AGGRESSIVE,
            httpChunkConfig = httpChunkConfig.copy(
                chunkSizeBytes = 8 * 1024 * 1024,
                maxConcurrentDownloads = 3
            ),
            playbackDurations = PlaybackBufferDurations(
                initialBufferMs = 1_500L,
                forwardBufferMs = 60_000L,
                backBufferMs = 30_000L,
                rebufferResumeMs = 2_500L
            ),
            diskCache = diskCache.copy(
                maxDiskCacheBytes = 4L * 1024L * 1024L * 1024L,
                backwardRetentionBytes = 256L * 1024L * 1024L,
                cachePolicy = CachePolicy.HYBRID
            ),
            prefetch = prefetch.copy(
                enabled = true,
                ramReadAheadBudgetBytes = 48 * 1024 * 1024,
                adaptiveNetworkOptimization = true
            )
        )

        BufferStrategy.AUTOMATIC -> copy(
            strategy = BufferStrategy.AUTOMATIC,
            httpChunkConfig = HttpChunkConfig(),
            playbackDurations = PlaybackBufferDurations(),
            diskCache = diskCache.copy(
                maxDiskCacheBytes = BufferConfig.DEFAULT_MAX_DISK_CACHE_BYTES,
                backwardRetentionBytes = BufferConfig.DEFAULT_BACKWARD_RETENTION_BYTES,
                cachePolicy = CachePolicy.HYBRID
            ),
            prefetch = PrefetchConfig()
        )

        BufferStrategy.CUSTOM -> copy(strategy = BufferStrategy.CUSTOM)
    }
}

@Serializable
data class MobileStreamingPreferences(
    val streamReadBufferBytes: Int = DEFAULT_STREAM_READ_BUFFER_BYTES,
    val readAheadHintBytes: Int = DEFAULT_READ_AHEAD_HINT_BYTES,
    val maxConcurrentClients: Int = 4,
    val throttleOnSevereThermal: Boolean = true,
    val pauseNewStreamsOnLowBattery: Boolean = false,
    val lowBatteryThresholdPercent: Int = 15,
    val preferHotspotBinding: Boolean = true
) {
    init {
        require(streamReadBufferBytes in MIN_STREAM_READ_BUFFER_BYTES..MAX_STREAM_READ_BUFFER_BYTES) {
            "streamReadBufferBytes out of range: $streamReadBufferBytes"
        }
        require(readAheadHintBytes in 0..4 * 1024 * 1024) {
            "readAheadHintBytes out of range: $readAheadHintBytes"
        }
        require(maxConcurrentClients in 1..8) {
            "maxConcurrentClients must be in 1..8"
        }
        require(lowBatteryThresholdPercent in 5..50) {
            "lowBatteryThresholdPercent must be in 5..50"
        }
    }

    companion object {
        const val MIN_STREAM_READ_BUFFER_BYTES: Int = 8 * 1024
        const val DEFAULT_STREAM_READ_BUFFER_BYTES: Int = 256 * 1024
        const val MAX_STREAM_READ_BUFFER_BYTES: Int = 1024 * 1024
        const val DEFAULT_READ_AHEAD_HINT_BYTES: Int = 1024 * 1024
    }
}

@Serializable
data class BufferRuntimeConditions(
    val availableRamBytes: Long = 512L * 1024L * 1024L,
    val maxHeapBytes: Long = 256L * 1024L * 1024L,
    val freeStorageBytes: Long = 4L * 1024L * 1024L * 1024L,
    val totalStorageBytes: Long = 8L * 1024L * 1024L * 1024L,
    val currentDiskUsedBytes: Long = 0L,
    val estimatedBandwidthBps: Long = 80_000_000L, // 80 Mbps default LAN/hotspot baseline
    val mediaBitrateBps: Long = 25_000_000L, // 25 Mbps 4K HEVC baseline
    val playbackSpeed: Float = 1.0f,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE
)

@Serializable
data class EffectiveBufferProfile(
    val strategy: BufferStrategy,
    val httpChunkConfig: HttpChunkConfig,
    val playbackDurations: PlaybackBufferDurations,
    val diskCache: DiskCacheAllocation,
    val prefetch: PrefetchConfig,
    val effectiveMaxDiskCacheBytes: Long,
    val effectiveRamBudgetBytes: Int,
    val effectiveConcurrency: Int,
    val forwardPrefetchHorizonBytes: Long,
    val storagePressurePaused: Boolean,
    val adaptationSummary: String
) {
    fun toBufferConfig(): BufferConfig {
        val safeChunk = httpChunkConfig.chunkSizeBytes
        val safeDisk = effectiveMaxDiskCacheBytes.coerceAtLeast(safeChunk.toLong() * 2L)
        val safeRam = effectiveRamBudgetBytes
            .coerceAtMost((safeDisk - 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .coerceAtLeast(safeChunk.coerceAtMost((safeDisk / 2L).toInt()))
        val normalizedChunk = safeChunk.coerceAtMost((safeDisk / 2L).toInt().coerceAtLeast(1))
        val clampedRam = safeRam.coerceIn(normalizedChunk, (safeDisk - 1L).coerceAtMost(128L * 1024L * 1024L).toInt())
        return BufferConfig(
            maxDiskCacheBytes = safeDisk,
            chunkSizeBytes = normalizedChunk,
            ramReadAheadBudgetBytes = clampedRam,
            backwardRetentionBytes = diskCache.backwardRetentionBytes.coerceAtMost(safeDisk),
            minSystemFreeSpaceBytes = diskCache.minFreeSpaceReserveBytes,
            maxConcurrentDownloads = effectiveConcurrency.coerceIn(1, 6)
        )
    }
}

@Serializable
data class PlaybackMetrics(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val mediaBitrateBps: Long = 0L,
    val isSeeking: Boolean = false
)

@Serializable
data class CacheLocationInfo(
    val locationId: String,
    val label: String,
    val absolutePath: String,
    val isRemovable: Boolean,
    val totalBytes: Long,
    val availableBytes: Long,
    val isWritable: Boolean
)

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
    val state: BufferHealthState,
    val freeStorageBytes: Long = 0L,
    val minFreeSpaceReserveBytes: Long = BufferConfig.DEFAULT_MIN_SYSTEM_FREE_SPACE_BYTES,
    val activeDownloads: Int = 0,
    val strategy: BufferStrategy = BufferStrategy.AUTOMATIC,
    val cachePolicy: CachePolicy = CachePolicy.HYBRID,
    val cacheMode: CacheMode = CacheMode.PERSISTENT,
    val cacheLocationId: String = DiskCacheAllocation.DEFAULT_CACHE_LOCATION_ID,
    val initialBufferMs: Long = PlaybackBufferDurations.DEFAULT_INITIAL_BUFFER_MS,
    val forwardBufferMs: Long = PlaybackBufferDurations.DEFAULT_FORWARD_BUFFER_MS,
    val backBufferMs: Long = PlaybackBufferDurations.DEFAULT_BACK_BUFFER_MS,
    val totalBytesDownloaded: Long = 0L,
    val cacheHitCount: Long = 0L,
    val cacheMissCount: Long = 0L,
    val evictedChunkCount: Int = 0
)
