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
}
