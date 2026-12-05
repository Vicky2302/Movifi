package com.movifi.core.buffer

import com.movifi.core.model.CachePolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class EvictionPlannerTest {

    private fun chunk(
        cacheKey: String = "srv:m1",
        index: Int,
        bytes: Long = 512L * 1024L,
        lastRead: Long = index.toLong() * 100L,
        consumedAt: Long? = null,
        downloading: Boolean = false,
        readers: Int = 0
    ) = EvictableChunkDescriptor(
        cacheKey = cacheKey,
        chunkIndex = index,
        diskBytes = bytes,
        lastReadEpochMs = lastRead,
        consumedAtEpochMs = consumedAt,
        isDownloading = downloading,
        activeReaders = readers
    )

    @Test
    fun `pinned downloading and cursor window chunks are never selected for eviction`() {
        val candidates = EvictionPlanner.selectCandidates(
            policy = CachePolicy.HYBRID,
            chunks = listOf(
                chunk(index = 0, readers = 1, lastRead = 1L, consumedAt = 1L), // PINNED
                chunk(index = 1, downloading = true, lastRead = 2L),          // DOWNLOADING
                chunk(index = 5, lastRead = 3L),                              // CURSOR
                chunk(index = 6, lastRead = 4L),                              // CURSOR+1
                chunk(index = 7, lastRead = 5L),                              // CURSOR+2
                chunk(index = 12, lastRead = 6L)                              // ELIGIBLE
            ),
            activeCacheKey = "srv:m1",
            cursorChunk = 5,
            backwardRetentionChunks = 1,
            forwardHorizonChunks = 4,
            bytesNeeded = 10L * 1024L * 1024L,
            allowTrimmingImmediateAhead = false
        )
        assertEquals(listOf(12), candidates.map { it.chunkIndex })
        assertFalse(candidates.any { it.chunkIndex in listOf(0, 1, 5, 6, 7) })
    }

    @Test
    fun `LRU selects oldest lastRead while HYBRID prioritizes consumed expired chunks first`() {
        val items = listOf(
            chunk(cacheKey = "srv:other", index = 0, lastRead = 50L),
            chunk(cacheKey = "srv:m1", index = 0, lastRead = 200L, consumedAt = 100L), // behind retention
            chunk(cacheKey = "srv:m1", index = 9, lastRead = 300L), // inside backward retention (cursor=10, retention=2 -> 8..9)
            chunk(cacheKey = "srv:m1", index = 14, lastRead = 400L) // within forward horizon
        )

        val lruFirst = EvictionPlanner.selectCandidates(
            policy = CachePolicy.LRU,
            chunks = items,
            activeCacheKey = "srv:m1",
            cursorChunk = 10,
            backwardRetentionChunks = 2,
            forwardHorizonChunks = 6,
            bytesNeeded = 512L * 1024L
        )
        assertEquals("srv:other", lruFirst.first().cacheKey)

        val hybridFirst = EvictionPlanner.selectCandidates(
            policy = CachePolicy.HYBRID,
            chunks = items,
            activeCacheKey = "srv:m1",
            cursorChunk = 10,
            backwardRetentionChunks = 2,
            forwardHorizonChunks = 6,
            bytesNeeded = 512L * 1024L
        )
        assertEquals("srv:m1", hybridFirst.first().cacheKey)
        assertEquals(0, hybridFirst.first().chunkIndex)

        val predictiveFirst = EvictionPlanner.selectCandidates(
            policy = CachePolicy.PREDICTIVE,
            chunks = items,
            activeCacheKey = "srv:m1",
            cursorChunk = 10,
            backwardRetentionChunks = 2,
            forwardHorizonChunks = 6,
            bytesNeeded = 512L * 1024L
        )
        assertEquals("srv:other", predictiveFirst.first().cacheKey)
    }
}
