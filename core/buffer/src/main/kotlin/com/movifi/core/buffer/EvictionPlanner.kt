package com.movifi.core.buffer

import com.movifi.core.model.CachePolicy
import kotlin.math.abs

internal data class EvictableChunkDescriptor(
    val cacheKey: String,
    val chunkIndex: Int,
    val diskBytes: Long,
    val lastReadEpochMs: Long,
    val consumedAtEpochMs: Long?,
    val isDownloading: Boolean,
    val activeReaders: Int
)

/**
 * Selects cached chunks to evict under disk budget or free-space pressure while strictly
 * protecting actively read, downloading, and immediate playback-window chunks.
 */
internal object EvictionPlanner {

    fun selectCandidates(
        policy: CachePolicy,
        chunks: Collection<EvictableChunkDescriptor>,
        activeCacheKey: String?,
        cursorChunk: Int,
        backwardRetentionChunks: Int,
        forwardHorizonChunks: Int,
        bytesNeeded: Long,
        allowTrimmingImmediateAhead: Boolean = false
    ): List<EvictableChunkDescriptor> {
        if (bytesNeeded <= 0L) return emptyList()

        val eligible = chunks.filter { chunk ->
            if (chunk.activeReaders > 0 || chunk.isDownloading || chunk.diskBytes <= 0L) {
                return@filter false
            }
            if (activeCacheKey != null && chunk.cacheKey == activeCacheKey) {
                if (chunk.chunkIndex == cursorChunk) return@filter false
                val protectedEnd = if (allowTrimmingImmediateAhead) cursorChunk else cursorChunk + 2
                if (chunk.chunkIndex in cursorChunk..protectedEnd) return@filter false
            }
            true
        }

        val ordered = when (policy) {
            CachePolicy.LRU -> orderByLru(eligible, activeCacheKey)
            CachePolicy.PREDICTIVE -> orderPredictive(
                eligible = eligible,
                activeCacheKey = activeCacheKey,
                cursorChunk = cursorChunk,
                backwardRetentionChunks = backwardRetentionChunks,
                forwardHorizonChunks = forwardHorizonChunks
            )
            CachePolicy.HYBRID -> orderHybrid(
                eligible = eligible,
                activeCacheKey = activeCacheKey,
                cursorChunk = cursorChunk,
                backwardRetentionChunks = backwardRetentionChunks,
                forwardHorizonChunks = forwardHorizonChunks
            )
        }

        val selected = ArrayList<EvictableChunkDescriptor>()
        var accumulated = 0L
        for (candidate in ordered) {
            selected.add(candidate)
            accumulated += candidate.diskBytes
            if (accumulated >= bytesNeeded) break
        }
        return selected
    }

    private fun orderByLru(
        eligible: List<EvictableChunkDescriptor>,
        activeCacheKey: String?
    ): List<EvictableChunkDescriptor> {
        return eligible.sortedWith(
            compareBy<EvictableChunkDescriptor>(
                { it.cacheKey == activeCacheKey },
                { it.lastReadEpochMs },
                { it.chunkIndex }
            )
        )
    }

    private fun orderPredictive(
        eligible: List<EvictableChunkDescriptor>,
        activeCacheKey: String?,
        cursorChunk: Int,
        backwardRetentionChunks: Int,
        forwardHorizonChunks: Int
    ): List<EvictableChunkDescriptor> {
        val retentionStart = (cursorChunk - backwardRetentionChunks).coerceAtLeast(0)
        val horizonEnd = cursorChunk + forwardHorizonChunks

        fun tierOf(chunk: EvictableChunkDescriptor): Int {
            if (activeCacheKey == null || chunk.cacheKey != activeCacheKey) return 0
            return when {
                chunk.chunkIndex > horizonEnd || chunk.chunkIndex < retentionStart -> 1
                chunk.chunkIndex < cursorChunk -> 2
                else -> 3
            }
        }

        return eligible.sortedWith { a, b ->
            val ta = tierOf(a)
            val tb = tierOf(b)
            if (ta != tb) return@sortedWith ta.compareTo(tb)
            when (ta) {
                0 -> a.lastReadEpochMs.compareTo(b.lastReadEpochMs)
                1 -> abs(b.chunkIndex - cursorChunk).compareTo(abs(a.chunkIndex - cursorChunk))
                2 -> a.chunkIndex.compareTo(b.chunkIndex) // furthest behind cursor first
                else -> b.chunkIndex.compareTo(a.chunkIndex) // farthest ahead trimmed last
            }
        }
    }

    private fun orderHybrid(
        eligible: List<EvictableChunkDescriptor>,
        activeCacheKey: String?,
        cursorChunk: Int,
        backwardRetentionChunks: Int,
        forwardHorizonChunks: Int
    ): List<EvictableChunkDescriptor> {
        val retentionStart = (cursorChunk - backwardRetentionChunks).coerceAtLeast(0)
        val horizonEnd = cursorChunk + forwardHorizonChunks

        fun tierOf(chunk: EvictableChunkDescriptor): Int {
            if (activeCacheKey == null || chunk.cacheKey != activeCacheKey) return 1
            return when {
                // Tier 0: expired consumed chunks behind backward-seek retention window
                chunk.chunkIndex < retentionStart -> 0
                // Tier 1: distant orphaned seeks far past forward prefetch horizon
                chunk.chunkIndex > horizonEnd -> 1
                // Tier 2: backward-retention window under storage pressure
                chunk.chunkIndex < cursorChunk -> 2
                // Tier 3: farthest-ahead prefetch window (only under critical space shrink)
                else -> 3
            }
        }

        return eligible.sortedWith { a, b ->
            val ta = tierOf(a)
            val tb = tierOf(b)
            if (ta != tb) return@sortedWith ta.compareTo(tb)
            when (ta) {
                0 -> compareValuesBy(a, b, { it.consumedAtEpochMs ?: it.lastReadEpochMs }, { it.chunkIndex })
                1 -> compareValuesBy(a, b, { it.cacheKey == activeCacheKey }, { it.lastReadEpochMs })
                2 -> a.chunkIndex.compareTo(b.chunkIndex) // furthest behind first
                else -> b.chunkIndex.compareTo(a.chunkIndex) // farthest ahead first
            }
        }
    }
}
