package com.movifi.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import com.movifi.core.buffer.BufferCoordinator
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Custom Media3 [DataSource] reading directly from [BufferCoordinator] via 64-bit offsets.
 * Never instantiates Media3's SimpleCache so Movifi keeps strict single-cache ownership.
 */
@UnstableApi
class BufferCoordinatorDataSource(
    private val coordinator: BufferCoordinator,
    private val totalFileBytes: Long
) : BaseDataSource(/* isNetwork = */ true) {

    private var currentUri: Uri? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        currentUri = dataSpec.uri
        transferInitializing(dataSpec)
        val start = dataSpec.position.coerceAtLeast(0L)
        if (start > totalFileBytes) {
            throw IOException("Requested offset $start exceeds media length $totalFileBytes")
        }
        readPosition = start
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, (totalFileBytes - start).coerceAtLeast(0L))
        } else {
            (totalFileBytes - start).coerceAtLeast(0L)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val n = try {
            runBlocking {
                coordinator.readAt(readPosition, buffer, offset, toRead)
            }
        } catch (ce: CancellationException) {
            throw InterruptedIOException("Buffer read cancelled").apply { initCause(ce) }
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Buffer read interrupted").apply { initCause(ie) }
        } catch (t: Throwable) {
            throw (t as? IOException ?: IOException("Buffer read failed at $readPosition: ${t.message}", t))
        }

        if (n < 0) return C.RESULT_END_OF_INPUT
        readPosition += n.toLong()
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= n.toLong()
        }
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        const val MOVIFI_SCHEME = "movifi"

        fun mediaUri(mediaId: String): Uri = Uri.parse("$MOVIFI_SCHEME://buffer/$mediaId")
    }
}

/**
 * Routes `movifi://buffer/<mediaId>` media requests to [BufferCoordinatorDataSource] while
 * allowing authenticated `http(s)://` sidecar subtitle fetches through [DefaultHttpDataSource].
 */
@UnstableApi
class MovifiMediaDataSourceFactory(
    private val coordinator: BufferCoordinator,
    private val totalFileBytes: Long,
    private val bearerTokenProvider: () -> String?
) : DataSource.Factory {

    override fun createDataSource(): DataSource {
        return SchemeDispatchDataSource(
            bufferDataSource = BufferCoordinatorDataSource(coordinator, totalFileBytes),
            httpFactory = DefaultHttpDataSource.Factory().apply {
                setConnectTimeoutMs(5_000)
                setReadTimeoutMs(15_000)
                bearerTokenProvider()?.takeIf { it.isNotBlank() }?.let { tok ->
                    setDefaultRequestProperties(mapOf("Authorization" to "Bearer $tok"))
                }
            }
        )
    }

    private class SchemeDispatchDataSource(
        private val bufferDataSource: BufferCoordinatorDataSource,
        private val httpFactory: DefaultHttpDataSource.Factory
    ) : DataSource {
        private var active: DataSource? = null
        private val listeners = ArrayList<androidx.media3.datasource.TransferListener>()

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            listeners += transferListener
            bufferDataSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target: DataSource = if (dataSpec.uri.scheme == BufferCoordinatorDataSource.MOVIFI_SCHEME) {
                bufferDataSource
            } else {
                httpFactory.createDataSource().also { ds ->
                    listeners.forEach { ds.addTransferListener(it) }
                }
            }
            active = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri(): Uri? = active?.uri

        override fun close() {
            try {
                active?.close()
            } finally {
                active = null
            }
        }
    }
}
