package com.movifi.core.server

import com.movifi.core.protocol.ByteRangeParseResult
import com.movifi.core.protocol.ErrorResponseDto
import com.movifi.core.protocol.HttpByteRangeParser
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

internal class HeadOnlyContent(
    override val status: HttpStatusCode,
    override val contentType: ContentType,
    override val contentLength: Long?,
    override val headers: Headers
) : OutgoingContent.NoContent()

internal class SeekableRangeContent(
    private val source: RandomAccessMediaSource,
    private val startOffset: Long,
    private val endInclusive: Long,
    override val status: HttpStatusCode,
    override val contentType: ContentType,
    override val headers: Headers,
    private val bufferSizeBytes: Int,
    private val onStreamStarted: () -> Unit,
    private val onStreamFinished: () -> Unit
) : OutgoingContent.WriteChannelContent() {

    private val closed = AtomicBoolean(false)

    override val contentLength: Long = (endInclusive - startOffset) + 1L

    override suspend fun writeTo(channel: ByteWriteChannel) {
        onStreamStarted()
        try {
            var remaining = contentLength
            var position = startOffset
            val bufferSize = minOf(bufferSizeBytes.toLong(), maxOf(1L, remaining)).toInt()
            val buffer = ByteArray(bufferSize)

            while (remaining > 0L) {
                currentCoroutineContext().ensureActive()
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val bytesRead = withContext(Dispatchers.IO) {
                    source.readAt(position, buffer, 0, toRead)
                }
                if (bytesRead <= 0) {
                    throw IOException("Unexpected EOF reading at offset $position with $remaining bytes remaining")
                }
                channel.writeFully(buffer, 0, bytesRead)
                position += bytesRead
                remaining -= bytesRead
            }
            channel.flush()
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                closeSourceOnce()
                onStreamFinished()
            }
        }
    }

    fun closeSourceOnce() {
        if (closed.compareAndSet(false, true)) {
            runCatching { source.close() }
        }
    }
}

internal class SequentialStreamContent(
    private val source: RandomAccessMediaSource,
    override val status: HttpStatusCode,
    override val contentType: ContentType,
    override val contentLength: Long?,
    override val headers: Headers,
    private val bufferSizeBytes: Int,
    private val onStreamStarted: () -> Unit,
    private val onStreamFinished: () -> Unit
) : OutgoingContent.WriteChannelContent() {

    private val closed = AtomicBoolean(false)

    override suspend fun writeTo(channel: ByteWriteChannel) {
        onStreamStarted()
        val inputStream = try {
            withContext(Dispatchers.IO) { source.openSequentialStream() }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                closeSourceOnce()
                onStreamFinished()
            }
            throw e
        }

        try {
            val buffer = ByteArray(bufferSizeBytes)
            while (true) {
                currentCoroutineContext().ensureActive()
                val bytesRead = withContext(Dispatchers.IO) {
                    inputStream.read(buffer)
                }
                if (bytesRead < 0) break
                if (bytesRead > 0) {
                    channel.writeFully(buffer, 0, bytesRead)
                }
            }
            channel.flush()
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                runCatching { inputStream.close() }
                closeSourceOnce()
                onStreamFinished()
            }
        }
    }

    fun closeSourceOnce() {
        if (closed.compareAndSet(false, true)) {
            runCatching { source.close() }
        }
    }
}

internal suspend fun respondWithMediaSource(
    call: ApplicationCall,
    source: RandomAccessMediaSource,
    mimeType: String,
    etag: String,
    isHead: Boolean,
    bufferSizeBytes: Int,
    onStreamStarted: () -> Unit,
    onStreamFinished: () -> Unit
) {
    val parsedContentType = runCatching { ContentType.parse(mimeType) }
        .getOrDefault(ContentType.Application.OctetStream)
    val quotedEtag = if (etag.startsWith("\"") && etag.endsWith("\"")) etag else "\"$etag\""
    val acceptRangesValue = if (source.isSeekable) "bytes" else "none"
    val rangeHeader = call.request.headers[HttpHeaders.Range]

    fun baseHeaders(contentRange: String? = null): Headers = Headers.build {
        append(HttpHeaders.AcceptRanges, acceptRangesValue)
        append(HttpHeaders.ETag, quotedEtag)
        append(HttpHeaders.CacheControl, "no-store")
        if (contentRange != null) {
            append(HttpHeaders.ContentRange, contentRange)
        }
    }

    if (rangeHeader == null) {
        val length = source.contentLength.takeIf { it >= 0L }
        if (isHead || length == 0L) {
            runCatching { source.close() }
            call.respond(
                HeadOnlyContent(
                    status = HttpStatusCode.OK,
                    contentType = parsedContentType,
                    contentLength = length,
                    headers = baseHeaders()
                )
            )
            return
        }

        if (source.isSeekable && length != null) {
            val content = SeekableRangeContent(
                source = source,
                startOffset = 0L,
                endInclusive = length - 1L,
                status = HttpStatusCode.OK,
                contentType = parsedContentType,
                headers = baseHeaders(),
                bufferSizeBytes = bufferSizeBytes,
                onStreamStarted = onStreamStarted,
                onStreamFinished = onStreamFinished
            )
            try {
                call.respond(content)
            } catch (e: Throwable) {
                content.closeSourceOnce()
                throw e
            }
        } else {
            val content = SequentialStreamContent(
                source = source,
                status = HttpStatusCode.OK,
                contentType = parsedContentType,
                contentLength = length,
                headers = baseHeaders(),
                bufferSizeBytes = bufferSizeBytes,
                onStreamStarted = onStreamStarted,
                onStreamFinished = onStreamFinished
            )
            try {
                call.respond(content)
            } catch (e: Throwable) {
                content.closeSourceOnce()
                throw e
            }
        }
        return
    }

    // Range header is present
    if (!source.isSeekable) {
        runCatching { source.close() }
        val unsupportedHeaders = Headers.build {
            append(HttpHeaders.AcceptRanges, "none")
            append(HttpHeaders.CacheControl, "no-store")
        }
        if (isHead) {
            call.respond(
                HeadOnlyContent(
                    status = HttpStatusCode.NotImplemented,
                    contentType = ContentType.Application.Json,
                    contentLength = 0L,
                    headers = unsupportedHeaders
                )
            )
            return
        }
        call.response.header(HttpHeaders.AcceptRanges, "none")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(
            HttpStatusCode.NotImplemented,
            ErrorResponseDto(
                status = HttpStatusCode.NotImplemented.value,
                errorCode = "RANDOM_ACCESS_UNSUPPORTED",
                message = "The underlying SAF document provider does not support random-access byte ranges"
            )
        )
        return
    }

    val totalLength = source.contentLength
    when (val parseResult = HttpByteRangeParser.parse(rangeHeader, totalLength)) {
        is ByteRangeParseResult.Malformed -> {
            runCatching { source.close() }
            if (isHead) {
                call.respond(
                    HeadOnlyContent(
                        status = HttpStatusCode.BadRequest,
                        contentType = ContentType.Application.Json,
                        contentLength = 0L,
                        headers = baseHeaders()
                    )
                )
                return
            }
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponseDto(
                    status = HttpStatusCode.BadRequest.value,
                    errorCode = "INVALID_RANGE",
                    message = parseResult.reason
                )
            )
        }

        is ByteRangeParseResult.Unsatisfiable -> {
            runCatching { source.close() }
            if (isHead) {
                call.respond(
                    HeadOnlyContent(
                        status = HttpStatusCode.RequestedRangeNotSatisfiable,
                        contentType = ContentType.Application.Json,
                        contentLength = 0L,
                        headers = baseHeaders(contentRange = parseResult.toContentRangeHeader())
                    )
                )
                return
            }
            call.response.header(HttpHeaders.ContentRange, parseResult.toContentRangeHeader())
            call.response.header(HttpHeaders.AcceptRanges, acceptRangesValue)
            call.response.header(HttpHeaders.ETag, quotedEtag)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(
                HttpStatusCode.RequestedRangeNotSatisfiable,
                ErrorResponseDto(
                    status = HttpStatusCode.RequestedRangeNotSatisfiable.value,
                    errorCode = "RANGE_NOT_SATISFIABLE",
                    message = parseResult.reason
                )
            )
        }

        is ByteRangeParseResult.Valid -> {
            val headers = baseHeaders(contentRange = parseResult.toContentRangeHeader())
            if (isHead) {
                runCatching { source.close() }
                call.respond(
                    HeadOnlyContent(
                        status = HttpStatusCode.PartialContent,
                        contentType = parsedContentType,
                        contentLength = parseResult.contentLength,
                        headers = headers
                    )
                )
                return
            }

            val content = SeekableRangeContent(
                source = source,
                startOffset = parseResult.start,
                endInclusive = parseResult.endInclusive,
                status = HttpStatusCode.PartialContent,
                contentType = parsedContentType,
                headers = headers,
                bufferSizeBytes = bufferSizeBytes,
                onStreamStarted = onStreamStarted,
                onStreamFinished = onStreamFinished
            )
            try {
                call.respond(content)
            } catch (e: Throwable) {
                content.closeSourceOnce()
                throw e
            }
        }
    }
}
