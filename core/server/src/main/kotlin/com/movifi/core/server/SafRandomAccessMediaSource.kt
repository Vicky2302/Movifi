package com.movifi.core.server

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Probes whether an open [FileDescriptor] supports random-access `lseek` / positional `pread` reads.
 */
fun interface FdSeekabilityProber {
    fun isSeekable(fd: FileDescriptor): Boolean

    companion object {
        val System = FdSeekabilityProber { fd ->
            try {
                Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
                true
            } catch (_: ErrnoException) {
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}

/**
 * [MediaSourceFactory] backed by Android's Storage Access Framework (`ContentResolver` + `ParcelFileDescriptor`).
 *
 * Uses seekable `FileChannel` positional reads (`pread`) whenever the document provider exposes a
 * seekable file descriptor, and falls back to [SequentialStreamMediaSource] (disabling HTTP byte
 * ranges via `Accept-Ranges: none`) for pipe-backed / non-seekable providers without buffering
 * whole files into RAM.
 */
class SafMediaSourceFactory(
    private val contentResolver: ContentResolver,
    private val seekabilityProber: FdSeekabilityProber = FdSeekabilityProber.System,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : MediaSourceFactory {

    override suspend fun openMediaSource(item: MediaItem): MediaSourceOpenResult {
        return openUri(item.contentUri, item.fileSizeBytes)
    }

    override suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo): MediaSourceOpenResult {
        return openUri(subtitle.contentUri, subtitle.fileSizeBytes)
    }

    suspend fun openUri(contentUri: String, knownSizeBytes: Long = -1L): MediaSourceOpenResult =
        withContext(ioDispatcher) {
            val uri = runCatching { Uri.parse(contentUri) }.getOrNull()
                ?: return@withContext MediaSourceOpenResult.Error("Invalid content URI")
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
                return@withContext MediaSourceOpenResult.Error("Unsupported URI scheme: ${uri.scheme}")
            }

            val pfd: ParcelFileDescriptor? = try {
                contentResolver.openFileDescriptor(uri, "r")
            } catch (_: SecurityException) {
                return@withContext MediaSourceOpenResult.PermissionDenied
            } catch (_: FileNotFoundException) {
                return@withContext MediaSourceOpenResult.NotFound
            } catch (_: UnsupportedOperationException) {
                null
            } catch (e: IOException) {
                return@withContext MediaSourceOpenResult.Error("I/O error opening descriptor: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                return@withContext MediaSourceOpenResult.Error("Invalid URI: ${e.message}", e)
            }

            if (pfd == null) {
                return@withContext openSequentialFallback(uri, knownSizeBytes)
            }

            val isSeekable = seekabilityProber.isSeekable(pfd.fileDescriptor)
            if (!isSeekable) {
                val statSize = runCatching { pfd.statSize }.getOrDefault(-1L)
                runCatching { pfd.close() }
                val resolvedLength = if (statSize >= 0L) statSize else knownSizeBytes.takeIf { it > 0L } ?: -1L
                return@withContext MediaSourceOpenResult.Ready(
                    SequentialStreamMediaSource(resolvedLength) {
                        contentResolver.openInputStream(uri)
                            ?: throw FileNotFoundException("ContentProvider returned null InputStream for $uri")
                    }
                )
            }

            try {
                val fis = FileInputStream(pfd.fileDescriptor)
                val channel = fis.channel
                val channelSize = runCatching { channel.size() }.getOrDefault(-1L)
                val statSize = runCatching { pfd.statSize }.getOrDefault(-1L)
                val resolvedLength = resolveLength(channelSize, statSize, knownSizeBytes)
                if (resolvedLength < 0L) {
                    runCatching { channel.close() }
                    runCatching { fis.close() }
                    runCatching { pfd.close() }
                    return@withContext MediaSourceOpenResult.Error("Unable to determine content length for $uri")
                }
                MediaSourceOpenResult.Ready(
                    SeekableByteChannelMediaSource(
                        channel = channel,
                        contentLength = resolvedLength,
                        extraCloseAction = {
                            runCatching { fis.close() }
                            runCatching { pfd.close() }
                        }
                    )
                )
            } catch (e: SecurityException) {
                runCatching { pfd.close() }
                MediaSourceOpenResult.PermissionDenied
            } catch (e: IOException) {
                runCatching { pfd.close() }
                MediaSourceOpenResult.Error("Failed to create FileChannel: ${e.message}", e)
            }
        }

    private fun openSequentialFallback(uri: Uri, knownSizeBytes: Long): MediaSourceOpenResult {
        // Verify stream can be opened without leaking an open descriptor before returning Ready.
        return try {
            val probe = contentResolver.openInputStream(uri) ?: return MediaSourceOpenResult.NotFound
            probe.close()
            MediaSourceOpenResult.Ready(
                SequentialStreamMediaSource(knownSizeBytes.takeIf { it >= 0L } ?: -1L) {
                    contentResolver.openInputStream(uri)
                        ?: throw FileNotFoundException("ContentProvider returned null InputStream for $uri")
                }
            )
        } catch (_: SecurityException) {
            MediaSourceOpenResult.PermissionDenied
        } catch (_: FileNotFoundException) {
            MediaSourceOpenResult.NotFound
        } catch (e: IOException) {
            MediaSourceOpenResult.Error("Failed to open input stream: ${e.message}", e)
        }
    }

    private fun resolveLength(vararg candidates: Long): Long {
        for (candidate in candidates) {
            if (candidate >= 0L) return candidate
        }
        return -1L
    }
}
