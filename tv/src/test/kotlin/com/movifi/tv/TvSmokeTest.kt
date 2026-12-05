package com.movifi.tv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.buffer.ChunkFetchRequest
import com.movifi.core.buffer.ChunkFetchResult
import com.movifi.core.buffer.ChunkFetcher
import com.movifi.core.database.TvBufferPreferencesStore
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.model.BufferConfig
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.CachePolicy
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import com.movifi.tv.buffer.RoomCacheIndexStore
import com.movifi.tv.buffer.TvBufferManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34])
class TvSmokeTest {

    @Test
    fun `tv database initializes cleanly and default cache config is 2_5 GiB`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TvDatabase.create(context)
        assertNotNull(db.cacheDao())
        assertEquals(2_684_354_560L, BufferConfig().maxDiskCacheBytes)
        db.close()
    }

    @Test
    fun `tv buffer manager persists custom preferences Room chunk index and manual clear across Android 10`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = TvDatabase.create(context)
        val fakeFetcher = object : ChunkFetcher {
            override suspend fun fetchRange(
                request: ChunkFetchRequest,
                onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
            ): ChunkFetchResult {
                val len = request.expectedLength.toInt()
                val buf = ByteArray(len) { i -> ((request.startOffset + i) and 0xFF).toByte() }
                onBytes(buf, len)
                return ChunkFetchResult.Completed(len.toLong())
            }
        }
        val manager = TvBufferManager(
            context = context,
            database = db,
            preferencesStore = TvBufferPreferencesStore(context),
            customChunkFetcher = fakeFetcher
        )
        try {
            manager.updatePreferences {
                TvBufferPreferences(
                    strategy = BufferStrategy.CUSTOM,
                    httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 1),
                    playbackDurations = PlaybackBufferDurations(
                        initialBufferMs = 2_000L,
                        forwardBufferMs = 25_000L,
                        backBufferMs = 10_000L,
                        rebufferResumeMs = 4_000L
                    ),
                    diskCache = DiskCacheAllocation(
                        maxDiskCacheBytes = 8L * 1024L * 1024L,
                        minFreeSpaceReserveBytes = 64L * 1024L * 1024L,
                        cachePolicy = CachePolicy.HYBRID,
                        cacheMode = CacheMode.PERSISTENT
                    ),
                    prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 1024 * 1024)
                )
            }

            val chunkSize = 512 * 1024
            manager.openMediaSession("srv-tv", "127.0.0.1", 8765, "tok", "m-tv", "etag-tv", chunkSize * 2L)
            val readBuf = ByteArray(chunkSize)
            var got = 0
            while (got < chunkSize) {
                val n = manager.coordinator.readAt(got.toLong(), readBuf, got, chunkSize - got)
                if (n <= 0) break
                got += n
            }
            assertEquals(chunkSize, got)
            withTimeout(3_000L) {
                manager.bufferSnapshot.first { it.cachedChunkCount >= 1 }
            }
            assertTrue(db.cacheDao().totalCachedBytes() >= chunkSize.toLong())

            val freed = manager.clearCache()
            assertTrue(freed >= chunkSize.toLong())
            assertEquals(0L, db.cacheDao().totalCachedBytes())
        } finally {
            manager.close()
            db.close()
        }
    }

    @Test
    fun `qr bitmap generator renders valid matrix on API 29 and 34`() {
        val bmp = com.movifi.tv.ui.generateQrBitmap("movifi://pair?tvIp=192.168.43.10&tvPort=49000&challenge=abc&tvId=tv_12345678&tvName=TV", 200)
        assertNotNull(bmp)
        assertEquals(200, bmp.width)
        assertEquals(200, bmp.height)
    }
}
