package com.movifi.core.model

import kotlin.math.max
import kotlin.math.min

/**
 * Resolves user preferences and live device/network conditions into concrete, safe runtime
 * buffer limits without mutating persisted user preferences or merging HTTP chunk size,
 * playback duration, and disk cache allocation.
 */
object AdaptiveBufferPolicyResolver {

    private const val MIB = 1024L * 1024L

    fun resolve(
        preferences: TvBufferPreferences,
        conditions: BufferRuntimeConditions
    ): EffectiveBufferProfile {
        val base = if (preferences.strategy == BufferStrategy.CUSTOM) {
            preferences
        } else {
            preferences.applyingPreset(preferences.strategy)
        }

        val reasons = mutableListOf<String>()

        // 1. Storage reserve enforcement (always active across ALL strategies, including CUSTOM)
        val rawStorageAllowed = (conditions.currentDiskUsedBytes + conditions.freeStorageBytes - base.diskCache.minFreeSpaceReserveBytes)
            .coerceAtLeast(0L)
        var effectiveDiskCap = min(base.diskCache.maxDiskCacheBytes, rawStorageAllowed)

        if (base.strategy == BufferStrategy.AUTOMATIC && conditions.totalStorageBytes > 0L) {
            // Never claim more than 35% of total device flash on tight Android TV boxes
            val deviceShareCap = (conditions.totalStorageBytes * 0.35).toLong().coerceAtLeast(128L * MIB)
            if (deviceShareCap < effectiveDiskCap) {
                effectiveDiskCap = deviceShareCap
                reasons += "clamped disk budget to 35% of storage"
            }
        }
        if (rawStorageAllowed < base.diskCache.maxDiskCacheBytes) {
            reasons += "clamped disk budget to preserve ${base.diskCache.minFreeSpaceReserveBytes / MIB} MiB free"
        }

        // 2. HTTP chunk size adaptation (AUTOMATIC adjusts chunk size based on RAM/network; others respect configured size)
        var effectiveChunkSize = base.httpChunkConfig.chunkSizeBytes
        if (base.strategy == BufferStrategy.AUTOMATIC) {
            effectiveChunkSize = when {
                conditions.availableRamBytes < 256L * MIB || conditions.maxHeapBytes <= 128L * MIB -> {
                    reasons += "4 MiB chunks for constrained RAM"
                    4 * 1024 * 1024
                }
                conditions.estimatedBandwidthBps in 1L until 18_000_000L -> {
                    reasons += "4 MiB chunks for slower link"
                    4 * 1024 * 1024
                }
                conditions.estimatedBandwidthBps >= 140_000_000L &&
                    conditions.availableRamBytes >= 768L * MIB &&
                    effectiveDiskCap >= 1024L * MIB -> {
                    16 * 1024 * 1024
                }
                else -> 8 * 1024 * 1024
            }
        }
        if (effectiveDiskCap in (2L * 1024L * 1024L) until (effectiveChunkSize * 2L)) {
            val halved = (effectiveDiskCap / 2L).toInt().coerceAtLeast(HttpChunkConfig.MIN_CHUNK_SIZE_BYTES)
            effectiveChunkSize = halved
            reasons += "reduced chunk size to fit tight storage cap"
        }

        val storagePressurePaused = effectiveDiskCap < HttpChunkConfig.MIN_CHUNK_SIZE_BYTES.toLong() * 2L

        // 3. RAM read-ahead budget clamped against system RAM, JVM heap, and disk cap
        val ramHeapCeiling = (conditions.maxHeapBytes * 0.16).toLong().coerceAtLeast(4L * MIB)
        val systemRamCeiling = (conditions.availableRamBytes * 0.10).toLong().coerceAtLeast(4L * MIB)
        val hardRamCeiling = minOf(
            base.prefetch.ramReadAheadBudgetBytes.toLong(),
            ramHeapCeiling,
            systemRamCeiling,
            PrefetchConfig.MAX_RAM_BUDGET_BYTES.toLong()
        )
        val maxRamUnderDisk = (effectiveDiskCap - 1L).coerceAtLeast(effectiveChunkSize.toLong())
        val effectiveRamBudget = if (base.strategy == BufferStrategy.AUTOMATIC) {
            min(hardRamCeiling, maxRamUnderDisk)
                .coerceAtLeast(effectiveChunkSize.toLong().coerceAtMost(maxRamUnderDisk))
                .toInt()
        } else {
            min(base.prefetch.ramReadAheadBudgetBytes.toLong(), ramHeapCeiling.coerceAtLeast(effectiveChunkSize.toLong()))
                .coerceAtMost(maxRamUnderDisk)
                .coerceAtLeast(effectiveChunkSize.toLong().coerceAtMost(maxRamUnderDisk))
                .toInt()
        }
        if (effectiveRamBudget < base.prefetch.ramReadAheadBudgetBytes) {
            reasons += "capped RAM read-ahead to ${effectiveRamBudget / MIB} MiB"
        }

        // 4. Concurrency adaptation (thermal + network + automatic/adaptive optimization)
        var effectiveConcurrency = base.httpChunkConfig.maxConcurrentDownloads
        if (base.strategy == BufferStrategy.AUTOMATIC || base.prefetch.adaptiveNetworkOptimization) {
            effectiveConcurrency = when (conditions.thermalLevel) {
                ThermalLevel.SEVERE, ThermalLevel.CRITICAL -> {
                    reasons += "throttled downloads to 1 for ${conditions.thermalLevel.name} thermal"
                    1
                }
                ThermalLevel.MODERATE -> min(effectiveConcurrency, 2)
                else -> when {
                    base.strategy == BufferStrategy.AUTOMATIC && conditions.estimatedBandwidthBps >= 90_000_000L -> 3
                    base.strategy == BufferStrategy.AUTOMATIC && conditions.estimatedBandwidthBps in 1L until 15_000_000L -> 1
                    else -> effectiveConcurrency
                }
            }
        }

        // 5. Playback buffer duration adaptation (distinct from chunk size & disk size)
        var effectiveDurations = base.playbackDurations
        val consumptionBps = (max(4_000_000L, conditions.mediaBitrateBps) *
            conditions.playbackSpeed.coerceIn(0.25f, 4.0f)).toLong().coerceAtLeast(1L)
        val bandwidthRatio = if (conditions.estimatedBandwidthBps > 0L) {
            conditions.estimatedBandwidthBps.toDouble() / consumptionBps.toDouble()
        } else {
            2.0
        }

        if (base.strategy == BufferStrategy.AUTOMATIC || base.prefetch.adaptiveNetworkOptimization) {
            if (bandwidthRatio < 1.30 && base.strategy != BufferStrategy.CUSTOM) {
                val expandedInitial = max(effectiveDurations.initialBufferMs, 3_500L)
                val expandedForward = max(effectiveDurations.forwardBufferMs, 45_000L)
                val expandedRebuffer = max(effectiveDurations.rebufferResumeMs, 5_000L).coerceAtMost(expandedForward)
                effectiveDurations = effectiveDurations.copy(
                    initialBufferMs = expandedInitial,
                    forwardBufferMs = expandedForward,
                    rebufferResumeMs = expandedRebuffer
                )
                reasons += "expanded playback buffer for narrow bandwidth headroom"
            } else if (base.strategy == BufferStrategy.AUTOMATIC && conditions.availableRamBytes < 256L * MIB) {
                effectiveDurations = effectiveDurations.copy(
                    forwardBufferMs = min(effectiveDurations.forwardBufferMs, 20_000L),
                    backBufferMs = min(effectiveDurations.backBufferMs, 8_000L)
                )
                reasons += "trimmed player sample window for low RAM"
            }
        }

        // 6. Forward prefetch horizon (bytes)
        val effectiveRetention = base.diskCache.backwardRetentionBytes
            .coerceAtMost((effectiveDiskCap * 0.25).toLong())
        val maxForwardDisk = (effectiveDiskCap - effectiveRetention).coerceAtLeast(0L)
        val forwardHorizonBytes = when {
            !base.prefetch.enabled || storagePressurePaused -> 0L
            base.prefetch.customForwardPrefetchBytes != null -> {
                base.prefetch.customForwardPrefetchBytes.coerceAtMost(maxForwardDisk)
            }
            bandwidthRatio >= 1.5 &&
                conditions.thermalLevel != ThermalLevel.SEVERE &&
                conditions.thermalLevel != ThermalLevel.CRITICAL -> {
                // Fast local link: greedily protect against future drops up to available forward cache budget
                maxForwardDisk
            }
            else -> {
                val targetSec = (effectiveDurations.forwardBufferMs / 1000.0).coerceAtLeast(15.0)
                val timeBasedBytes = ((consumptionBps.toDouble() / 8.0) * targetSec).toLong()
                max(effectiveChunkSize.toLong() * 4L, timeBasedBytes).coerceAtMost(maxForwardDisk)
            }
        }

        val resolvedHttpConfig = base.httpChunkConfig.copy(
            chunkSizeBytes = effectiveChunkSize.coerceIn(HttpChunkConfig.MIN_CHUNK_SIZE_BYTES, HttpChunkConfig.MAX_CHUNK_SIZE_BYTES),
            maxConcurrentDownloads = effectiveConcurrency.coerceIn(1, 6)
        )
        val resolvedDiskAllocation = base.diskCache.copy(
            backwardRetentionBytes = effectiveRetention
        )

        return EffectiveBufferProfile(
            strategy = base.strategy,
            httpChunkConfig = resolvedHttpConfig,
            playbackDurations = effectiveDurations,
            diskCache = resolvedDiskAllocation,
            prefetch = base.prefetch,
            effectiveMaxDiskCacheBytes = effectiveDiskCap,
            effectiveRamBudgetBytes = effectiveRamBudget,
            effectiveConcurrency = resolvedHttpConfig.maxConcurrentDownloads,
            forwardPrefetchHorizonBytes = forwardHorizonBytes,
            storagePressurePaused = storagePressurePaused,
            adaptationSummary = if (reasons.isEmpty()) "Nominal profile active" else reasons.joinToString("; ")
        )
    }
}
