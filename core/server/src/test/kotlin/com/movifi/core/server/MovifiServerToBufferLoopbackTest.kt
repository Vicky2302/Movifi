package com.movifi.core.server

import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.client.KtorHttpChunkFetcher
import com.movifi.core.client.ServerEndpointConfig
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.CachePolicy
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class MovifiServerToBufferLoopbackTest {

    private lateinit var tempDir: File
    private lateinit var server: MovifiHttpServer

    private val virtualSize = 20L * 1024L * 1024L * 1024L // 20 GiB
    private val token = "loopback-auth-token-987654"
    private val item = MediaItem(
        mediaId = "movie_4k_loopback",
        contentUri = "content://synthetic/movie_4k_loopback",
        displayName = "Loopback.4K.HEVC.mkv",
        title = "Loopback 4K",
        fileSizeBytes = virtualSize,
        mimeType = "video/x-matroska",
        containerFormat = ContainerFormat.MKV,
        durationMs = 7_200_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "etag-loopback-20g",
        addedAtEpochMs = 1_700_000_000_000L
    )

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("movifi-srv-buf").toFile()
    }

    @AfterTest
    fun tearDown() = runBlocking {
        if (::server.isInitialized) server.stop()
        tempDir.deleteRecursively()
        Unit
    }

    private fun expectedByte(offset: Long): Byte = ((offset * 1_103_515_245L + 12_345L) ushr 16).toByte()

    @Test
    fun `BufferCoordinator reads exact 64-bit byte slices from Phase 2 MovifiHttpServer`() = runBlocking {
        val catalog = object : MediaCatalogProvider {
            override suspend fun listAvailableMedia() = listOf(item)
            override suspend fun getMediaById(mediaId: String) = if (mediaId == item.mediaId) item else null
            override suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo? = null
        }
        val factory = object : MediaSourceFactory {
            override suspend fun openMediaSource(item: MediaItem) = MediaSourceOpenResult.Ready(
                object : RandomAccessMediaSource {
                    override val contentLength: Long = virtualSize
                    override val isSeekable: Boolean = true
                    override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                        if (position >= virtualSize) return -1
                        val n = min(length.toLong(), virtualSize - position).toInt()
                        for (i in 0 until n) buffer[offset + i] = expectedByte(position + i)
                        return n
                    }
                    override suspend fun openSequentialStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun close() {}
                }
            )
            override suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo) = MediaSourceOpenResult.NotFound
        }

        server = MovifiHttpServer(
            config = ServerConfig(
                host = "127.0.0.1",
                port = 0,
                serverId = "mob-srv-1",
                serverName = "Mobile Test",
                enforceLocalNetworkOnly = true,
                requireAuth = true
            ),
            catalogProvider = catalog,
            mediaSourceFactory = factory,
            tokenValidator = SessionTokenValidator { presented ->
                if (presented == token) AuthenticatedSession("tv-1", "TV Test") else null
            }
        )
        val running = server.start()

        val fetcher = KtorHttpChunkFetcher(
            endpointProvider = { ServerEndpointConfig("127.0.0.1", running.port, token) }
        )
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "cache"),
            chunkFetcher = fetcher,
            initialPreferences = TvBufferPreferences(
                strategy = BufferStrategy.CUSTOM,
                httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 2),
                playbackDurations = PlaybackBufferDurations(),
                diskCache = DiskCacheAllocation(
                    maxDiskCacheBytes = 8L * 1024L * 1024L,
                    cachePolicy = CachePolicy.HYBRID,
                    cacheMode = CacheMode.PERSISTENT
                ),
                prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 1024 * 1024)
            )
        )

        try {
            coordinator.openSession(item.mediaId, "mob-srv-1", item.etag, virtualSize)
            val offsets = listOf(0L, 2_147_483_648L + 5L, 4_294_967_296L + 123L, virtualSize - 2048L)
            for (pos in offsets) {
                val out = ByteArray(1024)
                var got = 0
                while (got < out.size) {
                    val n = coordinator.readAt(pos + got, out, got, out.size - got)
                    if (n <= 0) break
                    got += n
                }
                assertEquals(1024, got)
                assertContentEquals(ByteArray(1024) { i -> expectedByte(pos + i) }, out)
            }
        } finally {
            coordinator.close()
            fetcher.close()
        }
    }
}
