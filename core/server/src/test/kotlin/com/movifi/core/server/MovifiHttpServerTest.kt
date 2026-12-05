package com.movifi.core.server

import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.model.SubtitleFormat
import com.movifi.core.protocol.ErrorResponseDto
import com.movifi.core.protocol.LibraryResponseDto
import com.movifi.core.protocol.MediaMetadataResponseDto
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.SecurityTokens
import com.movifi.core.protocol.ServerHealthDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.head
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MovifiHttpServerTest {

    private val validToken = "test-session-token-256bit-secret-value"
    private val json = Json { ignoreUnknownKeys = true }

    private lateinit var server: MovifiHttpServer
    private lateinit var client: HttpClient
    private var baseUrl: String = ""

    private val smallPayload = ByteArray(128 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
    private val twentyGiB = 20L * 1024L * 1024L * 1024L // 21,474,836,480 bytes (>4 GiB)

    private lateinit var sparse20GiBTracker: SparsePatternStats
    private val activeOpenSources = AtomicInteger(0)
    private var simulateSlowStream = false
    private var simulateNonSeekable = false
    private var simulatePermissionDenied = false

    private val smallItem = MediaItem(
        mediaId = "movie_small_01",
        contentUri = "content://test/small",
        displayName = "Small.Clip.mp4",
        title = "Small Clip",
        fileSizeBytes = smallPayload.size.toLong(),
        mimeType = "video/mp4",
        containerFormat = ContainerFormat.MP4,
        durationMs = 12_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "small-etag-1",
        addedAtEpochMs = 1_700_000_000_000L,
        isAvailable = true
    )

    private val largeItem = MediaItem(
        mediaId = "movie_20gib_01",
        contentUri = "content://test/20gib",
        displayName = "Reference.4K.HEVC.mkv",
        title = "Reference 4K",
        fileSizeBytes = twentyGiB,
        mimeType = "video/x-matroska",
        containerFormat = ContainerFormat.MKV,
        durationMs = 7_200_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "large-etag-20g",
        addedAtEpochMs = 1_700_000_000_000L,
        isAvailable = true
    )

    private val emptyItem = MediaItem(
        mediaId = "movie_empty_01",
        contentUri = "content://test/empty",
        displayName = "Empty.mkv",
        title = "Empty",
        fileSizeBytes = 0L,
        mimeType = "video/x-matroska",
        containerFormat = ContainerFormat.MKV,
        durationMs = 0L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "empty-etag",
        addedAtEpochMs = 1_700_000_000_000L,
        isAvailable = true
    )

    private val unavailableItem = MediaItem(
        mediaId = "movie_unavail_01",
        contentUri = "content://test/unavail",
        displayName = "Unavailable.mkv",
        title = "Unavailable",
        fileSizeBytes = 1024L,
        mimeType = "video/x-matroska",
        containerFormat = ContainerFormat.MKV,
        durationMs = 1_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "unavail-etag",
        addedAtEpochMs = 1_700_000_000_000L,
        isAvailable = false
    )

    private val subtitleItem = ExternalSubtitleInfo(
        subtitleId = "sub_eng_001",
        mediaId = smallItem.mediaId,
        contentUri = "content://test/small.srt",
        fileName = "Small.Clip.eng.srt",
        format = SubtitleFormat.SRT,
        language = "eng",
        fileSizeBytes = 38L
    )

    private val unavailableSubtitleItem = ExternalSubtitleInfo(
        subtitleId = "sub_unavail_001",
        mediaId = unavailableItem.mediaId,
        contentUri = "content://test/unavail.srt",
        fileName = "Unavailable.eng.srt",
        format = SubtitleFormat.SRT,
        language = "eng",
        fileSizeBytes = 38L
    )

    @Before
    fun setUp() = runBlocking {
        sparse20GiBTracker = SparsePatternStats()
        activeOpenSources.set(0)
        simulateSlowStream = false
        simulateNonSeekable = false
        simulatePermissionDenied = false

        val catalog = object : MediaCatalogProvider {
            private val items = listOf(smallItem, largeItem, emptyItem, unavailableItem).associateBy { it.mediaId }

            override suspend fun listAvailableMedia(): List<MediaItem> = items.values.filter { it.isAvailable }

            override suspend fun getMediaById(mediaId: String): MediaItem? = items[mediaId]

            override suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo? {
                return when {
                    mediaId == smallItem.mediaId && subtitleId == subtitleItem.subtitleId -> subtitleItem
                    mediaId == unavailableItem.mediaId && subtitleId == unavailableSubtitleItem.subtitleId -> unavailableSubtitleItem
                    else -> null
                }
            }
        }

        val sourceFactory = object : MediaSourceFactory {
            override suspend fun openMediaSource(item: MediaItem): MediaSourceOpenResult {
                if (simulatePermissionDenied) {
                    return MediaSourceOpenResult.PermissionDenied
                }
                if (simulateNonSeekable && item.mediaId == smallItem.mediaId) {
                    return MediaSourceOpenResult.Ready(
                        SequentialStreamMediaSource(smallPayload.size.toLong()) {
                            ByteArrayInputStream(smallPayload)
                        }
                    )
                }

                return when (item.mediaId) {
                    smallItem.mediaId -> {
                        activeOpenSources.incrementAndGet()
                        val channel = SparseDeterministicChannel(
                            totalSize = smallPayload.size.toLong(),
                            explicitBytes = smallPayload,
                            slowReadDelayMs = if (simulateSlowStream) 25L else 0L
                        )
                        MediaSourceOpenResult.Ready(
                            SeekableByteChannelMediaSource(
                                channel = channel,
                                contentLength = smallPayload.size.toLong(),
                                extraCloseAction = { activeOpenSources.decrementAndGet() }
                            )
                        )
                    }

                    largeItem.mediaId -> {
                        activeOpenSources.incrementAndGet()
                        val channel = SparseDeterministicChannel(
                            totalSize = twentyGiB,
                            stats = sparse20GiBTracker
                        )
                        MediaSourceOpenResult.Ready(
                            SeekableByteChannelMediaSource(
                                channel = channel,
                                contentLength = twentyGiB,
                                extraCloseAction = { activeOpenSources.decrementAndGet() }
                            )
                        )
                    }

                    emptyItem.mediaId -> {
                        val channel = SparseDeterministicChannel(totalSize = 0L)
                        MediaSourceOpenResult.Ready(
                            SeekableByteChannelMediaSource(channel, 0L)
                        )
                    }

                    else -> MediaSourceOpenResult.NotFound
                }
            }

            override suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo): MediaSourceOpenResult {
                val bytes = "1\n00:00:01,000 --> 00:00:02,000\nHello\n".toByteArray()
                return MediaSourceOpenResult.Ready(
                    SeekableByteChannelMediaSource(
                        channel = SparseDeterministicChannel(bytes.size.toLong(), explicitBytes = bytes),
                        contentLength = bytes.size.toLong()
                    )
                )
            }
        }

        val tokenValidator = SessionTokenValidator { token ->
            if (SecurityTokens.constantTimeEquals(token, validToken)) {
                AuthenticatedSession("tv-device-1", "Test Android TV")
            } else {
                null
            }
        }

        server = MovifiHttpServer(
            config = ServerConfig(
                host = "127.0.0.1",
                port = 0,
                serverId = "srv-test-01",
                serverName = "Test Mobile Server",
                enforceLocalNetworkOnly = true,
                requireAuth = true,
                streamBufferSizeBytes = 32 * 1024
            ),
            catalogProvider = catalog,
            mediaSourceFactory = sourceFactory,
            tokenValidator = tokenValidator
        )
        val running = server.start()
        baseUrl = "http://127.0.0.1:${running.port}${MovifiProtocolConstants.API_PREFIX}"
        client = HttpClient(ClientCIO)
    }

    @After
    fun tearDown() = runBlocking {
        client.close()
        server.stop()
        assertEquals(ServerState.Stopped, server.state.value)
    }

    @Test
    fun `rejects missing or invalid bearer tokens and malformed ids`() = runBlocking {
        val unauth = client.get("$baseUrl/library")
        assertEquals(HttpStatusCode.Unauthorized, unauth.status)

        val wrongToken = client.get("$baseUrl/library") {
            header(HttpHeaders.Authorization, "Bearer wrong-token")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrongToken.status)

        val badId = client.get("$baseUrl/media/bad/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.BadRequest, badId.status)
    }

    @Test
    fun `serves health library metadata and subtitles`() = runBlocking {
        val healthResp = client.get("$baseUrl/health") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, healthResp.status)
        val health = json.decodeFromString<ServerHealthDto>(healthResp.bodyAsText())
        assertEquals("srv-test-01", health.serverId)

        val libResp = client.get("$baseUrl/library") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, libResp.status)
        val library = json.decodeFromString<LibraryResponseDto>(libResp.bodyAsText())
        assertEquals(3, library.items.size)

        val metaResp = client.get("$baseUrl/media/${smallItem.mediaId}/metadata") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, metaResp.status)
        val meta = json.decodeFromString<MediaMetadataResponseDto>(metaResp.bodyAsText())
        assertEquals(smallItem.mediaId, meta.item.mediaId)

        val subResp = client.get("$baseUrl/media/${smallItem.mediaId}/subtitles/${subtitleItem.subtitleId}") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, subResp.status)
        assertTrue(subResp.bodyAsText().contains("Hello"))
    }

    @Test
    fun `HEAD returns content headers and empty body`() = runBlocking {
        val resp = client.head("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("bytes", resp.headers[HttpHeaders.AcceptRanges])
        assertEquals(smallPayload.size.toString(), resp.headers[HttpHeaders.ContentLength])
        assertEquals("\"${smallItem.etag}\"", resp.headers[HttpHeaders.ETag])
        assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
        assertEquals(0, resp.bodyAsBytes().size)
        assertEquals(0, activeOpenSources.get())
    }

    @Test
    fun `GET full stream returns bit-exact payload`() = runBlocking {
        val resp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals("bytes", resp.headers[HttpHeaders.AcceptRanges])
        assertEquals(smallPayload.size.toString(), resp.headers[HttpHeaders.ContentLength])
        assertContentEquals(smallPayload, resp.bodyAsBytes())
        assertEquals(0, activeOpenSources.get())
    }

    @Test
    fun `partial byte ranges and concurrent seeks return exact slices`() = runBlocking {
        val ranges = listOf(
            0L to 1023L,
            16_384L to 65_535L,
            90_000L to (smallPayload.size - 1).toLong()
        )
        val results = ranges.map { (start, end) ->
            async {
                val resp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
                    header(HttpHeaders.Authorization, "Bearer $validToken")
                    header(HttpHeaders.Range, "bytes=$start-$end")
                }
                assertEquals(HttpStatusCode.PartialContent, resp.status)
                assertEquals("bytes $start-$end/${smallPayload.size}", resp.headers[HttpHeaders.ContentRange])
                assertEquals((end - start + 1).toString(), resp.headers[HttpHeaders.ContentLength])
                val expected = smallPayload.copyOfRange(start.toInt(), end.toInt() + 1)
                assertContentEquals(expected, resp.bodyAsBytes())
            }
        }
        results.awaitAll()

        // Suffix range bytes=-512
        val suffixResp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=-512")
        }
        assertEquals(HttpStatusCode.PartialContent, suffixResp.status)
        val suffixStart = smallPayload.size - 512
        assertEquals("bytes $suffixStart-${smallPayload.size - 1}/${smallPayload.size}", suffixResp.headers[HttpHeaders.ContentRange])
        assertContentEquals(smallPayload.copyOfRange(suffixStart, smallPayload.size), suffixResp.bodyAsBytes())
        assertEquals(0, activeOpenSources.get())
    }

    @Test
    fun `invalid ranges return 416 or 400 with proper Content-Range`() = runBlocking {
        val outOfBounds = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=${smallPayload.size}-")
        }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, outOfBounds.status)
        assertEquals("bytes */${smallPayload.size}", outOfBounds.headers[HttpHeaders.ContentRange])

        val outOfBoundsHead = client.head("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=${smallPayload.size}-")
        }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, outOfBoundsHead.status)
        assertEquals("bytes */${smallPayload.size}", outOfBoundsHead.headers[HttpHeaders.ContentRange])
        assertEquals(0, outOfBoundsHead.bodyAsBytes().size)

        val malformed = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=0-10,20-30")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        val err = json.decodeFromString<ErrorResponseDto>(malformed.bodyAsText())
        assertEquals("INVALID_RANGE", err.errorCode)
    }

    @Test
    fun `empty file handles GET HEAD and Range 416 cleanly`() = runBlocking {
        val headResp = client.head("$baseUrl/media/${emptyItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, headResp.status)
        assertEquals("0", headResp.headers[HttpHeaders.ContentLength])

        val getResp = client.get("$baseUrl/media/${emptyItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, getResp.status)
        assertEquals(0, getResp.bodyAsBytes().size)

        val rangeResp = client.get("$baseUrl/media/${emptyItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=0-0")
        }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, rangeResp.status)
        assertEquals("bytes */0", rangeResp.headers[HttpHeaders.ContentRange])
    }

    @Test
    fun `streams 20 GiB 64-bit offsets without loading full file into RAM`() = runBlocking {
        val headResp = client.head("$baseUrl/media/${largeItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, headResp.status)
        assertEquals(twentyGiB.toString(), headResp.headers[HttpHeaders.ContentLength])

        // Seek past 4 GiB and near 20 GiB
        val offsets = listOf(
            4_294_967_296L + 1024L, // > 4 GiB
            twentyGiB - 65_536L     // tail 64 KiB of 20 GiB
        )
        for (start in offsets) {
            val length = 65_536L
            val end = start + length - 1L
            val resp = client.get("$baseUrl/media/${largeItem.mediaId}/stream") {
                header(HttpHeaders.Authorization, "Bearer $validToken")
                header(HttpHeaders.Range, "bytes=$start-$end")
            }
            assertEquals(HttpStatusCode.PartialContent, resp.status)
            assertEquals("bytes $start-$end/$twentyGiB", resp.headers[HttpHeaders.ContentRange])
            val body = resp.bodyAsBytes()
            assertEquals(length.toInt(), body.size)
            for (i in body.indices) {
                assertEquals(expectedByteAt(start + i), body[i])
            }
        }

        // Verify streaming used bounded buffer chunks and never buffered whole 20 GiB
        assertTrue(sparse20GiBTracker.maxSingleReadBytes.get() <= 32 * 1024L)
        assertEquals(2L * 65_536L, sparse20GiBTracker.totalBytesRead.get())
        assertEquals(0, activeOpenSources.get())
    }

    @Test
    fun `non-seekable provider serves sequential GET and rejects Range seeks explicitly`() = runBlocking {
        simulateNonSeekable = true

        val headResp = client.head("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, headResp.status)
        assertEquals("none", headResp.headers[HttpHeaders.AcceptRanges])

        val fullResp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.OK, fullResp.status)
        assertContentEquals(smallPayload, fullResp.bodyAsBytes())

        val rangeResp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
            header(HttpHeaders.Range, "bytes=100-200")
        }
        assertEquals(HttpStatusCode.NotImplemented, rangeResp.status)
        val err = json.decodeFromString<ErrorResponseDto>(rangeResp.bodyAsText())
        assertEquals("RANDOM_ACCESS_UNSUPPORTED", err.errorCode)
    }

    @Test
    fun `permission denied returns 403 Forbidden`() = runBlocking {
        simulatePermissionDenied = true
        val resp = client.get("$baseUrl/media/${smallItem.mediaId}/stream") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.Forbidden, resp.status)
        val err = json.decodeFromString<ErrorResponseDto>(resp.bodyAsText())
        assertEquals("SAF_PERMISSION_REVOKED", err.errorCode)
    }

    @Test
    fun `unavailable parent media blocks external subtitle download with 404`() = runBlocking {
        val resp = client.get("$baseUrl/media/${unavailableItem.mediaId}/subtitles/${unavailableSubtitleItem.subtitleId}") {
            header(HttpHeaders.Authorization, "Bearer $validToken")
        }
        assertEquals(HttpStatusCode.NotFound, resp.status)
        val err = json.decodeFromString<ErrorResponseDto>(resp.bodyAsText())
        assertEquals("SUBTITLE_NOT_FOUND", err.errorCode)
    }

    @Test
    fun `client disconnection cancels stream and closes media source cleanly`() = runBlocking {
        simulateSlowStream = true
        val port = server.boundPort!!

        Socket("127.0.0.1", port).use { socket ->
            val out = socket.getOutputStream()
            val req = buildString {
                append("GET ${MovifiProtocolConstants.API_PREFIX}/media/${smallItem.mediaId}/stream HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Authorization: Bearer $validToken\r\n")
                append("\r\n")
            }
            out.write(req.toByteArray())
            out.flush()

            // Read initial response headers + small slice, then close socket abruptly
            val buf = ByteArray(1024)
            val read = socket.getInputStream().read(buf)
            assertTrue(read > 0)
        }

        // Wait briefly for Ktor writer coroutine cancellation & cleanup
        var cleanedUp = false
        repeat(40) {
            if (activeOpenSources.get() == 0 && server.activeStreamCount.value == 0) {
                cleanedUp = true
                return@repeat
            }
            delay(50L)
        }
        assertTrue(cleanedUp, "Expected active source and stream count to return to 0 after client disconnect")
    }

    private class SparsePatternStats {
        val totalBytesRead = AtomicLong(0L)
        val maxSingleReadBytes = AtomicLong(0L)
    }

    private class SparseDeterministicChannel(
        private val totalSize: Long,
        private val explicitBytes: ByteArray? = null,
        private val stats: SparsePatternStats? = null,
        private val slowReadDelayMs: Long = 0L
    ) : SeekableByteChannel {
        private var pos: Long = 0L
        private var open: Boolean = true

        override fun isOpen(): Boolean = open

        override fun close() {
            open = false
        }

        override fun position(): Long = pos

        override fun position(newPosition: Long): SeekableByteChannel {
            require(newPosition >= 0L)
            pos = newPosition
            return this
        }

        override fun size(): Long = totalSize

        override fun read(dst: ByteBuffer): Int {
            if (!open) throw IllegalStateException("Channel closed")
            if (pos >= totalSize) return -1
            if (slowReadDelayMs > 0L) {
                Thread.sleep(slowReadDelayMs)
            }
            val toRead = minOf(dst.remaining().toLong(), totalSize - pos).toInt()
            if (toRead <= 0) return 0

            if (explicitBytes != null) {
                dst.put(explicitBytes, pos.toInt(), toRead)
            } else {
                for (i in 0 until toRead) {
                    dst.put(expectedByteAt(pos + i))
                }
            }
            pos += toRead
            stats?.totalBytesRead?.addAndGet(toRead.toLong())
            stats?.maxSingleReadBytes?.updateAndGet { prev -> maxOf(prev, toRead.toLong()) }
            return toRead
        }

        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
    }

    companion object {
        fun expectedByteAt(offset: Long): Byte {
            return ((offset * 31L) xor (offset ushr 17)).toByte()
        }
    }
}
