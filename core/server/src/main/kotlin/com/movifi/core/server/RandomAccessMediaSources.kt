package com.movifi.core.server

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [RandomAccessMediaSource] backed by a NIO [SeekableByteChannel].
 *
 * When the underlying channel is a [FileChannel], positional reads use `FileChannel.read(ByteBuffer, position)`,
 * which maps to OS `pread` and allows lock-free concurrent range requests. For other [SeekableByteChannel]
 * implementations (such as sparse synthetic channels in unit tests), reads are serialized cleanly with a [Mutex].
 */
class SeekableByteChannelMediaSource(
    private val channel: SeekableByteChannel,
    override val contentLength: Long,
    private val extraCloseAction: (() -> Unit)? = null
) : RandomAccessMediaSource {

    private val closed = AtomicBoolean(false)
    private val nonFileChannelMutex = Mutex()

    override val isSeekable: Boolean = true

    override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position >= 0L) { "position must be non-negative, got $position" }
        require(offset >= 0 && length >= 0 && offset + length <= buffer.size) {
            "Invalid buffer slice: offset=$offset length=$length size=${buffer.size}"
        }
        if (closed.get()) throw IllegalStateException("Media source is already closed")
        if (length == 0) return 0
        if (position >= contentLength) return -1

        val cappedLength = minOf(length.toLong(), contentLength - position).toInt()
        val byteBuffer = ByteBuffer.wrap(buffer, offset, cappedLength)

        return if (channel is FileChannel) {
            var totalRead = 0
            while (byteBuffer.hasRemaining()) {
                val read = channel.read(byteBuffer, position + totalRead)
                if (read <= 0) break
                totalRead += read
            }
            if (totalRead == 0 && position >= contentLength) -1 else totalRead
        } else {
            nonFileChannelMutex.withLock {
                if (closed.get()) throw IllegalStateException("Media source is already closed")
                channel.position(position)
                var totalRead = 0
                while (byteBuffer.hasRemaining()) {
                    val read = channel.read(byteBuffer)
                    if (read <= 0) break
                    totalRead += read
                }
                if (totalRead == 0 && position >= contentLength) -1 else totalRead
            }
        }
    }

    override suspend fun openSequentialStream(): InputStream {
        if (closed.get()) throw IllegalStateException("Media source is already closed")
        if (channel is FileChannel) {
            channel.position(0L)
        } else {
            nonFileChannelMutex.withLock {
                channel.position(0L)
            }
        }
        return Channels.newInputStream(channel)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { channel.close() }
            extraCloseAction?.let { runCatching(it) }
        }
    }
}

/**
 * Fallback [RandomAccessMediaSource] for providers that do not support random-access seeking
 * (e.g., cloud/pipe-backed SAF providers). Supports sequential full-stream reads from byte 0
 * and rejects range seeks explicitly.
 */
class SequentialStreamMediaSource(
    override val contentLength: Long,
    private val streamOpener: () -> InputStream
) : RandomAccessMediaSource {

    override val isSeekable: Boolean = false

    override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        throw UnsupportedOperationException("Random-access seeking is not supported by this provider")
    }

    override suspend fun openSequentialStream(): InputStream = streamOpener()

    override fun close() {
        // Streams opened via openSequentialStream() are owned and closed by the caller.
    }
}
