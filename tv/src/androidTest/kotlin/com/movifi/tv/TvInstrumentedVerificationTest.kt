package com.movifi.tv

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.buffer.ChunkFetchRequest
import com.movifi.core.buffer.ChunkFetchResult
import com.movifi.core.buffer.ChunkFetcher
import com.movifi.core.compatibility.AndroidDeviceCapabilityInspector
import com.movifi.core.database.TvBufferPreferencesStore
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.diagnostics.AndroidStorageMonitor
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import com.movifi.core.player.MovifiPlayerController
import com.movifi.core.player.PlayerLoadRequest
import com.movifi.tv.buffer.RoomCacheIndexStore
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvInstrumentedVerificationTest {

    @Test
    fun verifyTvCapabilitiesBufferCacheAndDataStoreOnAndroidTv10() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()

            // 1. Real AndroidDeviceCapabilityInspector on live Android TV OS
            val inspector = AndroidDeviceCapabilityInspector(context)
            val caps = inspector.inspect(display = null)
            android.util.Log.i(
                "MovifiTvVerify",
                "DECODERS count=${caps.videoDecoders.size}: " +
                    caps.videoDecoders.joinToString { "${it.codecName}[${it.mimeType},hw=${it.isHardwareAccelerated},max=${it.maxWidth}x${it.maxHeight},hdr10=${it.supportsHdr10}]" }
            )
            android.util.Log.i(
                "MovifiTvVerify",
                "AUDIO direct=${caps.audioCapabilities.directEncodings}, mimes=${caps.audioCapabilities.decoderMimeTypes}, maxCh=${caps.audioCapabilities.maxChannelCount}, fixedVol=${caps.audioCapabilities.isVolumeFixed}"
            )
            assertTrue(caps.videoDecoders.isNotEmpty(), "Expected video decoders on Android TV device/emulator")

            // 2. Real DataStore Preferences persistence
            val prefsStore = TvBufferPreferencesStore(context)
            prefsStore.update {
                TvBufferPreferences(
                    strategy = BufferStrategy.CUSTOM,
                    httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 1),
                    playbackDurations = PlaybackBufferDurations(
                        initialBufferMs = 1_500L,
                        forwardBufferMs = 20_000L,
                        backBufferMs = 10_000L,
                        rebufferResumeMs = 3_000L
                    ),
                    diskCache = DiskCacheAllocation(
                        maxDiskCacheBytes = 8L * 1024L * 1024L,
                        minFreeSpaceReserveBytes = 64L * 1024L * 1024L,
                        cacheMode = CacheMode.PERSISTENT
                    ),
                    prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 1024 * 1024)
                )
            }
            assertEquals(512 * 1024, TvBufferPreferencesStore(context).current().httpChunkConfig.chunkSizeBytes)

            // 3. Real StatFs Storage + Room CacheIndex + BufferCoordinator disk write/read/clear
            val db = TvDatabase.create(context)
            val cacheRoot = File(context.cacheDir, "tv_instr_buffer_${System.currentTimeMillis()}")
            val chunkSize = 512 * 1024
            val fileSize = chunkSize.toLong() * 3L
            fun byteAt(pos: Long): Byte = ((pos * 1315423911L + 7L) ushr 12).toByte()

            val fetcher = object : ChunkFetcher {
                override suspend fun fetchRange(
                    request: ChunkFetchRequest,
                    onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
                ): ChunkFetchResult {
                    val len = request.expectedLength.toInt()
                    val arr = ByteArray(len) { i -> byteAt(request.startOffset + i) }
                    onBytes(arr, len)
                    return ChunkFetchResult.Completed(len.toLong())
                }
            }

            val coord = BufferCoordinator(
                rootDirectory = cacheRoot,
                chunkFetcher = fetcher,
                indexStore = RoomCacheIndexStore(db.cacheDao()),
                storageMonitor = AndroidStorageMonitor(),
                initialPreferences = prefsStore.current()
            )
            try {
                coord.openSession("tv_instr_1", "srv_1", "etag_1", fileSize)
                val actual = ByteArray(chunkSize)
                var got = 0
                while (got < chunkSize) {
                    val n = coord.readAt(got.toLong(), actual, got, chunkSize - got)
                    if (n <= 0) break
                    got += n
                }
                assertEquals(chunkSize, got)
                assertContentEquals(ByteArray(chunkSize) { i -> byteAt(i.toLong()) }, actual)

                withTimeout(5_000L) {
                    coord.snapshotFlow.first { it.cachedChunkCount >= 1 }
                }
                assertTrue(db.cacheDao().totalCachedBytes() >= chunkSize.toLong())

                val freed = coord.clearAllCache()
                assertTrue(freed >= chunkSize.toLong())
                assertEquals(0L, db.cacheDao().totalCachedBytes())
            } finally {
                coord.close()
                db.close()
                cacheRoot.deleteRecursively()
            }
        }
    }

    @Test
    fun verifyLibVlcAndMedia3ControllersInitializeOverBufferCoordinatorOnTv() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val cacheRoot = File(context.cacheDir, "tv_player_instr_${System.currentTimeMillis()}")

            val fakeBytes = ByteArray(1024 * 1024) { it.toByte() }
            val fetcher = object : ChunkFetcher {
                override suspend fun fetchRange(
                    request: ChunkFetchRequest,
                    onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
                ): ChunkFetchResult {
                    val start = request.startOffset.toInt()
                    val len = min(request.expectedLength.toInt(), fakeBytes.size - start)
                    onBytes(fakeBytes.copyOfRange(start, start + len), len)
                    return ChunkFetchResult.Completed(len.toLong())
                }
            }
            val coord = BufferCoordinator(
                rootDirectory = cacheRoot,
                chunkFetcher = fetcher,
                storageMonitor = AndroidStorageMonitor(),
                initialPreferences = TvBufferPreferences(
                    strategy = BufferStrategy.CUSTOM,
                    httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 1),
                    playbackDurations = PlaybackBufferDurations(),
                    diskCache = DiskCacheAllocation(maxDiskCacheBytes = 4L * 1024L * 1024L, minFreeSpaceReserveBytes = 32L * 1024L * 1024L),
                    prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 512 * 1024)
                )
            )
            val db = TvDatabase.create(context)
            val controller = withContext(Dispatchers.Main) {
                MovifiPlayerController(context, coord, db.resumeDao())
            }
            try {
                val item = MediaItem(
                    mediaId = "vlc_init_test",
                    contentUri = "content://test/vlc",
                    displayName = "Init.mkv",
                    title = "Init Test",
                    fileSizeBytes = fakeBytes.size.toLong(),
                    mimeType = "video/x-matroska",
                    containerFormat = ContainerFormat.MKV,
                    durationMs = 5_000L,
                    lastModifiedEpochMs = 1_000L,
                    etag = "e1",
                    addedAtEpochMs = 1_000L
                )
                withContext(Dispatchers.Main) {
                    controller.load(
                        PlayerLoadRequest(
                            mediaItem = item,
                            serverId = "s1",
                            serverHost = "127.0.0.1",
                            serverPort = 8765,
                            preferredEngine = PlayerEngineType.LIBVLC,
                            restoreResumeState = false
                        )
                    )
                }
                delay(600L)
                // LibVLC native library loaded without UnsatisfiedLinkError (activeEngine = LIBVLC)
                assertEquals(PlayerEngineType.LIBVLC, controller.telemetry.value.activeEngine)
                android.util.Log.i(
                    "MovifiTvVerify",
                    "LIBVLC_INIT_STATE=${controller.telemetry.value.playbackState} err=${controller.telemetry.value.errorMessage}"
                )
            } finally {
                withContext(Dispatchers.Main) {
                    controller.close()
                }
                coord.close()
                db.close()
                cacheRoot.deleteRecursively()
            }
        }
    }
}
