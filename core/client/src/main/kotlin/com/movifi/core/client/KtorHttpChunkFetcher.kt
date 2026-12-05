package com.movifi.core.client

import com.movifi.core.buffer.ChunkFetchRequest
import com.movifi.core.buffer.ChunkFetchResult
import com.movifi.core.buffer.ChunkFetcher
import com.movifi.core.protocol.MovifiProtocolConstants
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.head
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import java.io.Closeable
import kotlinx.coroutines.CancellationException

/**
 * Reusable HTTP Byte-Range [ChunkFetcher] backed by Ktor CIO.
 * Used directly by Phase 3 [com.movifi.core.buffer.BufferCoordinator] and reused in Phase 5+
 * with dynamic pairing session endpoints and authentication tokens.
 */
data class ServerEndpointConfig(
    val host: String,
    val port: Int,
    val sessionToken: String? = null,
    val scheme: String = "http"
) {
    val baseUrl: String get() = "$scheme://$host:$port"
}

class KtorHttpChunkFetcher private constructor(
    @Volatile var endpointProvider: () -> ServerEndpointConfig,
    private val ownsHttpClient: Boolean,
    private val httpClient: HttpClient
) : ChunkFetcher, Closeable {

    constructor(
        endpointProvider: () -> ServerEndpointConfig,
        requestTimeoutMs: Long = 20_000L
    ) : this(
        endpointProvider = endpointProvider,
        ownsHttpClient = true,
        httpClient = HttpClient(CIO) {
            install(HttpTimeout) {
                connectTimeoutMillis = 5_000L
                socketTimeoutMillis = requestTimeoutMs
                requestTimeoutMillis = requestTimeoutMs
            }
        }
    )

    override suspend fun probeMediaLength(mediaId: String): Long? {
        val ep = endpointProvider()
        val url = "${ep.baseUrl}${MovifiProtocolConstants.API_PREFIX}/media/$mediaId/stream"
        val response = httpClient.head(url) {
            ep.sessionToken?.takeIf { it.isNotBlank() }?.let { token ->
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
        if (response.status != HttpStatusCode.OK && response.status != HttpStatusCode.PartialContent) {
            return null
        }
        return response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    }

    override suspend fun fetchRange(
        request: ChunkFetchRequest,
        onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
    ): ChunkFetchResult {
        val ep = endpointProvider()
        val url = "${ep.baseUrl}${MovifiProtocolConstants.API_PREFIX}/media/${request.mediaId}/stream"
        var receivedBytes = 0L

        return try {
            httpClient.prepareGet(url) {
                header(HttpHeaders.Range, "bytes=${request.startOffset}-${request.endInclusive}")
                ep.sessionToken?.takeIf { it.isNotBlank() }?.let { token ->
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            }.execute { response ->
                val rawEtag = response.headers[HttpHeaders.ETag]?.let(::normalizeEtag)
                val expectedEtag = request.etag?.let(::normalizeEtag)
                if (expectedEtag != null && rawEtag != null && rawEtag != expectedEtag) {
                    return@execute ChunkFetchResult.Failed(
                        reason = "Media ETag changed on server (expected=$expectedEtag, actual=$rawEtag)",
                        retryable = false
                    )
                }

                when (response.status) {
                    HttpStatusCode.PartialContent,
                    HttpStatusCode.OK -> {
                        val contentRangeHeader = response.headers[HttpHeaders.ContentRange]
                        val serverTotalLength = parseTotalLength(contentRangeHeader)
                            ?: if (response.status == HttpStatusCode.OK) {
                                response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                            } else {
                                null
                            }

                        if (response.status == HttpStatusCode.OK && request.startOffset > 0L) {
                            return@execute ChunkFetchResult.Failed(
                                reason = "Server ignored Range request for non-zero offset ${request.startOffset}",
                                retryable = false
                            )
                        }

                        val channel = response.bodyAsChannel()
                        val transferBuf = ByteArray(TRANSFER_BUFFER_SIZE)
                        while (!channel.isClosedForRead) {
                            val read = channel.readAvailable(transferBuf, 0, transferBuf.size)
                            if (read < 0) break
                            if (read > 0) {
                                onBytes(transferBuf, read)
                                receivedBytes += read.toLong()
                            }
                        }

                        if (receivedBytes < request.expectedLength && serverTotalLength != null &&
                            request.startOffset + receivedBytes < serverTotalLength
                        ) {
                            ChunkFetchResult.Interrupted(
                                bytesReceived = receivedBytes,
                                reason = "Stream closed prematurely ($receivedBytes / ${request.expectedLength})"
                            )
                        } else {
                            ChunkFetchResult.Completed(
                                bytesReceived = receivedBytes,
                                responseEtag = rawEtag,
                                serverTotalLength = serverTotalLength
                            )
                        }
                    }

                    HttpStatusCode.Unauthorized,
                    HttpStatusCode.Forbidden,
                    HttpStatusCode.NotFound,
                    HttpStatusCode.RequestedRangeNotSatisfiable -> {
                        ChunkFetchResult.Failed(
                            reason = "HTTP ${response.status.value} for ${request.mediaId}",
                            retryable = false
                        )
                    }

                    else -> {
                        ChunkFetchResult.Failed(
                            reason = "Unexpected HTTP ${response.status.value} from media server",
                            retryable = response.status.value >= 500
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (receivedBytes > 0L) {
                ChunkFetchResult.Interrupted(
                    bytesReceived = receivedBytes,
                    reason = t.message ?: "Network transfer interrupted",
                    cause = t
                )
            } else {
                ChunkFetchResult.Failed(
                    reason = t.message ?: "Network request failed",
                    retryable = true,
                    cause = t
                )
            }
        }
    }

    override fun close() {
        if (ownsHttpClient) {
            httpClient.close()
        }
    }

    companion object {
        private const val TRANSFER_BUFFER_SIZE = 64 * 1024

        internal fun normalizeEtag(raw: String): String =
            raw.trim().removePrefix("W/").trim().removePrefix("\"").removeSuffix("\"")

        internal fun parseTotalLength(contentRange: String?): Long? {
            if (contentRange.isNullOrBlank()) return null
            val slash = contentRange.indexOf('/')
            if (slash < 0 || slash == contentRange.lastIndex) return null
            return contentRange.substring(slash + 1).trim().toLongOrNull()
        }
    }
}
