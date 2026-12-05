package com.movifi.core.client

import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.buffer.ChunkFetchRequest
import com.movifi.core.buffer.ChunkFetchResult
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.CachePolicy
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import com.movifi.core.protocol.ByteRangeParseResult
import com.movifi.core.protocol.HttpByteRangeParser
import com.movifi.core.protocol.MovifiProtocolConstants
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import java.io.File
import java.nio.file.Files
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class KtorHttpChunkFetcherIntegrationTest {

    private lateinit var tempDir: File
    private val virtualSize = 20L * 1024L * 1024L * 1024L // 20 GiB
    private val mediaId = "movie_4k_20gib"
    private val etag = "etag-demo-20g"
    private val testToken = "test-session-token-123456"

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("movifi-client-integ").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun byteAt(offset: Long): Byte = ((offset * 1_103_515_245L + 12_345L) ushr 16).toByte()

    @Test
    fun `buffer coordinator streams 64-bit offsets over real Ktor CIO HTTP Range endpoint`() = runBlocking {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                head("${MovifiProtocolConstants.API_PREFIX}/media/{mediaId}/stream") {
                    if (call.request.headers[HttpHeaders.Authorization] != "Bearer $testToken") {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@head
                    }
                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    call.response.header(HttpHeaders.ETag, "\"$etag\"")
                    call.response.header(HttpHeaders.ContentLength, virtualSize.toString())
                    call.respond(HttpStatusCode.OK, "")
                }

                get("${MovifiProtocolConstants.API_PREFIX}/media/{mediaId}/stream") {
                    if (call.request.headers[HttpHeaders.Authorization] != "Bearer $testToken") {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                    val rangeHeader = call.request.headers[HttpHeaders.Range]
                    val parsed = rangeHeader?.let { HttpByteRangeParser.parse(it, virtualSize) }
                    if (parsed !is ByteRangeParseResult.Valid) {
                        call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                        return@get
                    }
                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    call.response.header(HttpHeaders.ETag, "\"$etag\"")
                    call.response.header(HttpHeaders.ContentRange, parsed.toContentRangeHeader())
                    call.respondBytesWriter(
                        contentType = ContentType.Application.OctetStream,
                        status = HttpStatusCode.PartialContent,
                        contentLength = parsed.contentLength
                    ) {
                        var pos = parsed.start
                        var remaining = parsed.contentLength
                        val buf = ByteArray(32 * 1024)
                        while (remaining > 0L) {
                            val step = min(buf.size.toLong(), remaining).toInt()
                            for (i in 0 until step) buf[i] = byteAt(pos + i.toLong())
                            writeFully(buf, 0, step)
                            pos += step
                            remaining -= step
                        }
                    }
                }
            }
        }

        server.start(wait = false)
        val boundPort = server.engine.resolvedConnectors().first().port

        val fetcher = KtorHttpChunkFetcher(
            endpointProvider = {
                ServerEndpointConfig(host = "127.0.0.1", port = boundPort, sessionToken = testToken)
            }
        )
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "tv_cache"),
            chunkFetcher = fetcher,
            initialPreferences = TvBufferPreferences(
                strategy = BufferStrategy.CUSTOM,
                httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 2),
                playbackDurations = PlaybackBufferDurations(),
                diskCache = DiskCacheAllocation(
                    maxDiskCacheBytes = 8L * 1024L * 1024L,
                    minFreeSpaceReserveBytes = 512L * 1024L * 1024L,
                    cachePolicy = CachePolicy.HYBRID,
                    cacheMode = CacheMode.PERSISTENT
                ),
                prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 1024 * 1024)
            )
        )

        try {
            assertEquals(virtualSize, fetcher.probeMediaLength(mediaId))
            coordinator.openSession(mediaId, "srv-integ", etag, virtualSize)

            val offsets = listOf(0L, 4_294_967_296L + 777L, virtualSize - 2048L)
            for (pos in offsets) {
                val actual = ByteArray(1024)
                var filled = 0
                while (filled < actual.size) {
                    val n = coordinator.readAt(pos + filled, actual, filled, actual.size - filled)
                    if (n <= 0) break
                    filled += n
                }
                assertEquals(1024, filled)
                val expected = ByteArray(1024) { i -> byteAt(pos + i) }
                assertContentEquals(expected, actual, "HTTP Range mismatch at offset $pos")
            }

            // Verify wrong token is rejected cleanly as non-retryable failure
            fetcher.endpointProvider = {
                ServerEndpointConfig(host = "127.0.0.1", port = boundPort, sessionToken = "wrong-token")
            }
            val unauth = fetcher.fetchRange(ChunkFetchRequest(mediaId, etag, 0L, 1023L)) { _, _ -> }
            assertTrue(unauth is ChunkFetchResult.Failed && !unauth.retryable)
        } finally {
            coordinator.close()
            fetcher.close()
            server.stop(100, 500)
        }
    }
}
