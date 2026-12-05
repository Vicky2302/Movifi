package com.movifi.core.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.buffer.ChunkFetchRequest
import com.movifi.core.buffer.ChunkFetchResult
import com.movifi.core.buffer.ChunkFetcher
import com.movifi.core.buffer.StorageMonitor
import com.movifi.core.buffer.StorageStats
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34])
class PlayerUnitTests {

    private lateinit var tempDir: File
    private val twentyGiB = 20L * 1024L * 1024L * 1024L

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("movifi-player-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun byteAt(offset: Long): Byte = ((offset * 1_103_515_245L + 12_345L) ushr 16).toByte()

    private fun newVirtualCoordinator(size: Long): BufferCoordinator {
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
        return BufferCoordinator(
            rootDirectory = File(tempDir, "cache_${System.nanoTime()}"),
            chunkFetcher = fetcher,
            storageMonitor = StorageMonitor { StorageStats(32L shl 30, 16L shl 30) },
            initialPreferences = TvBufferPreferences(
                strategy = BufferStrategy.CUSTOM,
                httpChunkConfig = HttpChunkConfig(chunkSizeBytes = 512 * 1024, maxConcurrentDownloads = 1),
                playbackDurations = PlaybackBufferDurations(),
                diskCache = DiskCacheAllocation(
                    maxDiskCacheBytes = 8L * 1024L * 1024L,
                    cacheMode = CacheMode.PERSISTENT
                ),
                prefetch = PrefetchConfig(enabled = false, ramReadAheadBudgetBytes = 1024 * 1024)
            )
        )
    }

    @Test
    fun `BufferCoordinatorDataSource delivers exact 64-bit byte slices past 4 GiB`() = runBlocking {
        val coord = newVirtualCoordinator(twentyGiB)
        try {
            coord.openSession("m_20g", "srv", "e1", twentyGiB)
            val ds = BufferCoordinatorDataSource(coord, twentyGiB)

            val offset = 4_294_967_296L + 513L
            val spec = DataSpec.Builder()
                .setUri(BufferCoordinatorDataSource.mediaUri("m_20g"))
                .setPosition(offset)
                .setLength(2048L)
                .build()

            assertEquals(2048L, ds.open(spec))
            val out = ByteArray(2048)
            var total = 0
            while (total < out.size) {
                val n = ds.read(out, total, out.size - total)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
            }
            ds.close()
            assertEquals(2048, total)
            assertContentEquals(ByteArray(2048) { i -> byteAt(offset + i) }, out)
        } finally {
            coord.close()
        }
    }

    @Test
    fun `LoopbackBufferHttpProxy serves authenticated 206 ranges and rejects unauthorized tokens`() = runBlocking {
        val coord = newVirtualCoordinator(twentyGiB)
        coord.openSession("m_proxy", "srv", "e1", twentyGiB)
        val proxy = LoopbackBufferHttpProxy(coord, totalFileBytes = twentyGiB, mediaId = "m_proxy")
        try {
            val offset = 2_147_483_648L + 99L
            val end = offset + 511L
            val conn = (URL(proxy.streamUrl()).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=$offset-$end")
            }
            assertEquals(206, conn.responseCode)
            val actual = conn.inputStream.readBytes()
            conn.disconnect()
            assertContentEquals(ByteArray(512) { i -> byteAt(offset + i) }, actual)

            // Reject invalid secret token path cleanly
            val badConn = (URL("http://127.0.0.1:${proxy.port}/proxy/wrongtoken/m_proxy").openConnection() as HttpURLConnection)
            assertEquals(403, badConn.responseCode)
            badConn.disconnect()

            // Verify 416 on out-of-bounds range
            val oobConn = (URL(proxy.streamUrl()).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=${twentyGiB + 100}-")
            }
            assertEquals(416, oobConn.responseCode)
            oobConn.disconnect()
        } finally {
            proxy.close()
            coord.close()
        }
    }

    @Test
    fun `DelayAudioProcessor delays PCM frames by exact byte count and resets cleanly`() {
        val proc = DelayAudioProcessor()
        // 1000 Hz sample rate, 1 channel, 16-bit PCM -> bytesPerFrame=2, 100ms delay = 200 bytes silence
        val fmt = AudioFormat(1_000, 1, C.ENCODING_PCM_16BIT)
        proc.configure(fmt)
        proc.setDelayMs(100L)
        proc.flush()

        val inputSamples = ByteBuffer.allocate(400)
        for (i in 0 until 400) inputSamples.put((i + 1).toByte())
        inputSamples.flip()

        proc.queueInput(inputSamples)
        val out = proc.output
        assertEquals(400, out.remaining())

        val outBytes = ByteArray(out.remaining())
        out.get(outBytes)
        // First 200 bytes must be zero silence
        for (i in 0 until 200) {
            assertEquals(0, outBytes[i].toInt(), "Expected silence at delayed offset $i")
        }
        // Next 200 bytes must match first 200 bytes of original audio
        for (i in 0 until 200) {
            assertEquals((i + 1).toByte(), outBytes[200 + i], "Expected delayed sample at $i")
        }
    }

    @Test
    fun `SubtitleDelayController parses SRT cues and applies positive and negative timing shift`() {
        val srt = """
            1
            00:00:10,000 --> 00:00:12,500
            Hello <i>Movifi</i>

            2
            00:00:20,000 --> 00:00:22,000
            Line Two
        """.trimIndent()

        val cues = SubtitleDelayController.parseSrtOrVtt(srt)
        assertEquals(2, cues.size)
        assertEquals("Hello Movifi", cues[0].text)

        // Zero delay at 11s -> active
        assertEquals(1, SubtitleDelayController.activeCuesAt(cues, 11_000L, 0L).size)
        // +2000ms delay means subtitle appears 2s later -> at 11s lookup is 9s (not active), at 13s lookup is 11s (active)
        assertTrue(SubtitleDelayController.activeCuesAt(cues, 11_000L, +2_000L).isEmpty())
        assertEquals("Hello Movifi", SubtitleDelayController.activeCuesAt(cues, 13_000L, +2_000L).first().text)
        // -2000ms delay shifts subtitles earlier -> at 8.5s lookup is 10.5s (active)
        assertEquals("Hello Movifi", SubtitleDelayController.activeCuesAt(cues, 8_500L, -2_000L).first().text)
    }

    @Test
    fun `MovifiLoadControlFactory accepts configurable PlaybackBufferDurations cleanly`() {
        val loadControl = MovifiLoadControlFactory.build(
            PlaybackBufferDurations(
                initialBufferMs = 2_500L,
                forwardBufferMs = 45_000L,
                backBufferMs = 20_000L,
                rebufferResumeMs = 4_500L
            )
        )
        assertTrue(loadControl.getBackBufferDurationUs(PlayerId.UNSET) >= 20_000_000L)
    }
}
