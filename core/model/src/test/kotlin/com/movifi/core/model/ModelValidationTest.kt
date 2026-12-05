package com.movifi.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModelValidationTest {

    @Test
    fun `default BufferConfig stays under 2_5 GiB disk and small RAM window`() {
        val config = BufferConfig()
        assertEquals(2_684_354_560L, config.maxDiskCacheBytes)
        assertEquals(8_388_608, config.chunkSizeBytes)
        assertEquals(25_165_824, config.ramReadAheadBudgetBytes)
    }

    @Test
    fun `BufferConfig rejects RAM budget exceeding disk budget`() {
        assertFailsWith<IllegalArgumentException> {
            BufferConfig(
                maxDiskCacheBytes = 16_777_216L,
                chunkSizeBytes = 8_388_608,
                ramReadAheadBudgetBytes = 33_554_432
            )
        }
    }

    @Test
    fun `MediaItem accepts 20 GiB file sizes`() {
        val twentyGiB = 20L * 1024L * 1024L * 1024L
        val item = MediaItem(
            mediaId = "movie_4k_hevc_01",
            contentUri = "content://com.android.externalstorage.documents/document/123",
            displayName = "Movie.4K.HEVC.mkv",
            title = "Movie 4K",
            fileSizeBytes = twentyGiB,
            mimeType = "video/x-matroska",
            containerFormat = ContainerFormat.MKV,
            durationMs = 7_200_000L,
            lastModifiedEpochMs = 1_700_000_000_000L,
            etag = "etag-1",
            addedAtEpochMs = 1_700_000_000_000L
        )
        assertEquals(twentyGiB, item.fileSizeBytes)
    }

    @Test
    fun `chunk size playback duration and disk cache remain independent parameters`() {
        val prefs = TvBufferPreferences(
            strategy = BufferStrategy.CUSTOM,
            httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 4 * 1024 * 1024, maxConcurrentDownloads = 3),
            playbackDurations = PlaybackBufferDurations(
                initialBufferMs = 3_000L,
                forwardBufferMs = 45_000L,
                backBufferMs = 20_000L,
                rebufferResumeMs = 5_000L
            ),
            diskCache = DiskCacheAllocation(
                maxDiskCacheBytes = 1024L * 1024L * 1024L,
                minFreeSpaceReserveBytes = 256L * 1024L * 1024L,
                cachePolicy = CachePolicy.PREDICTIVE,
                cacheMode = CacheMode.TEMPORARY,
                cacheLocationId = "external_usb_1"
            )
        )
        assertEquals(4 * 1024 * 1024, prefs.httpChunkConfig.chunkSizeBytes)
        assertEquals(45_000L, prefs.playbackDurations.forwardBufferMs)
        assertEquals(1024L * 1024L * 1024L, prefs.diskCache.maxDiskCacheBytes)
        assertEquals(CacheMode.TEMPORARY, prefs.diskCache.cacheMode)
        assertEquals("external_usb_1", prefs.diskCache.cacheLocationId)
    }

    @Test
    fun `automatic resolver adapts chunk size RAM budget thermal concurrency and free-space floor`() {
        val constrained = BufferRuntimeConditions(
            availableRamBytes = 180L * 1024L * 1024L,
            maxHeapBytes = 128L * 1024L * 1024L,
            freeStorageBytes = 900L * 1024L * 1024L,
            totalStorageBytes = 6L * 1024L * 1024L * 1024L,
            currentDiskUsedBytes = 0L,
            estimatedBandwidthBps = 12_000_000L,
            mediaBitrateBps = 25_000_000L,
            thermalLevel = ThermalLevel.SEVERE
        )
        val profile = AdaptiveBufferPolicyResolver.resolve(TvBufferPreferences(), constrained)
        assertEquals(4 * 1024 * 1024, profile.httpChunkConfig.chunkSizeBytes)
        assertEquals(1, profile.effectiveConcurrency)
        assert(profile.effectiveMaxDiskCacheBytes <= 900L * 1024L * 1024L - 512L * 1024L * 1024L)
        assert(profile.playbackDurations.forwardBufferMs >= 45_000L)
        val legacy = profile.toBufferConfig()
        assert(legacy.ramReadAheadBudgetBytes.toLong() < legacy.maxDiskCacheBytes)
    }

    @Test
    fun `strategy presets configure distinct conservative balanced and aggressive tiers`() {
        val nominal = BufferRuntimeConditions(
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
            maxHeapBytes = 512L * 1024L * 1024L,
            freeStorageBytes = 16L * 1024L * 1024L * 1024L,
            totalStorageBytes = 32L * 1024L * 1024L * 1024L
        )
        val conservative = AdaptiveBufferPolicyResolver.resolve(
            TvBufferPreferences(strategy = BufferStrategy.CONSERVATIVE),
            nominal
        )
        val balanced = AdaptiveBufferPolicyResolver.resolve(
            TvBufferPreferences(strategy = BufferStrategy.BALANCED),
            nominal
        )
        val aggressive = AdaptiveBufferPolicyResolver.resolve(
            TvBufferPreferences(strategy = BufferStrategy.AGGRESSIVE),
            nominal
        )
        assert(conservative.effectiveMaxDiskCacheBytes < balanced.effectiveMaxDiskCacheBytes)
        assert(balanced.effectiveMaxDiskCacheBytes < aggressive.effectiveMaxDiskCacheBytes)
        assert(conservative.playbackDurations.forwardBufferMs < balanced.playbackDurations.forwardBufferMs)
        assert(balanced.playbackDurations.forwardBufferMs < aggressive.playbackDurations.forwardBufferMs)
    }
}
