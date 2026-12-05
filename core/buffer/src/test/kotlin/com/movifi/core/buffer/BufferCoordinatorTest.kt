package com.movifi.core.buffer

import com.movifi.core.model.BufferHealthState
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheMode
import com.movifi.core.model.CachePolicy
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.HttpChunkConfig
import com.movifi.core.model.PlaybackBufferDurations
import com.movifi.core.model.PlaybackMetrics
import com.movifi.core.model.PrefetchConfig
import com.movifi.core.model.TvBufferPreferences
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class BufferCoordinatorTest {

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("movifi-buffer-test").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private class DeterministicVirtualFetcher(
        private val totalFileBytes: Long,
        private val etag: String = "etag-v1",
        private val perReadDelayMs: Long = 0L,
        private val packetSize: Int = 64 * 1024
    ) : ChunkFetcher {
        val requests = CopyOnWriteArrayList<ChunkFetchRequest>()
        val failNextAfterBytes = AtomicLong(-1L)
        val offline = AtomicBoolean(false)
        val inFlight = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)

        override suspend fun probeMediaLength(mediaId: String): Long = totalFileBytes

        override suspend fun fetchRange(
            request: ChunkFetchRequest,
            onBytes: suspend (buffer: ByteArray, length: Int) -> Unit
        ): ChunkFetchResult {
            requests.add(request)
            if (offline.get()) {
                return ChunkFetchResult.Failed("Simulated offline", retryable = true)
            }
            val nowConcurrent = inFlight.incrementAndGet()
            while (true) {
                val cur = maxObservedConcurrency.get()
                if (nowConcurrent <= cur || maxObservedConcurrency.compareAndSet(cur, nowConcurrent)) break
            }
            try {
                val dropAfter = failNextAfterBytes.getAndSet(-1L)
                val buf = ByteArray(packetSize)
                var pos = request.startOffset
                var sent = 0L
                val end = min(request.endInclusive, totalFileBytes - 1L)
                while (pos <= end) {
                    if (perReadDelayMs > 0L) delay(perReadDelayMs)
                    if (offline.get()) {
                        return ChunkFetchResult.Interrupted(sent, "Link dropped")
                    }
                    val remaining = (end - pos) + 1L
                    var step = min(packetSize.toLong(), remaining).toInt()
                    if (dropAfter >= 0L && sent + step > dropAfter) {
                        step = (dropAfter - sent).toInt().coerceAtLeast(0)
                        if (step > 0) {
                            fillDeterministicBytes(pos, buf, step)
                            onBytes(buf, step)
                            sent += step
                        }
                        return ChunkFetchResult.Interrupted(sent, "Injected TCP drop at $sent bytes")
                    }
                    fillDeterministicBytes(pos, buf, step)
                    onBytes(buf, step)
                    pos += step
                    sent += step
                }
                return ChunkFetchResult.Completed(bytesReceived = sent, responseEtag = etag, serverTotalLength = totalFileBytes)
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private fun boundedPrefs(
        strategy: BufferStrategy = BufferStrategy.CUSTOM,
        chunkSizeBytes: Int = 512 * 1024,
        maxDiskBytes: Long = 16L * 1024L * 1024L,
        reserveBytes: Long = 2L * 1024L * 1024L,
        backwardRetentionBytes: Long = 1024L * 1024L,
        ramBytes: Int = 2 * 1024 * 1024,
        policy: CachePolicy = CachePolicy.HYBRID,
        mode: CacheMode = CacheMode.PERSISTENT,
        prefetchEnabled: Boolean = true,
        concurrency: Int = 2
    ): TvBufferPreferences = TvBufferPreferences(
        strategy = strategy,
        httpChunkConfig = HttpChunkConfig(
            chunkSizeBytes = chunkSizeBytes,
            maxConcurrentDownloads = concurrency,
            retryMaxAttempts = 2,
            retryBaseDelayMs = 50L
        ),
        playbackDurations = PlaybackBufferDurations(
            initialBufferMs = 1_500L,
            forwardBufferMs = 20_000L,
            backBufferMs = 10_000L,
            rebufferResumeMs = 3_000L
        ),
        diskCache = DiskCacheAllocation(
            maxDiskCacheBytes = maxDiskBytes,
            minFreeSpaceReserveBytes = reserveBytes,
            backwardRetentionBytes = backwardRetentionBytes,
            cachePolicy = policy,
            cacheMode = mode,
            autoCleanupOnExit = (mode == CacheMode.TEMPORARY)
        ),
        prefetch = PrefetchConfig(
            enabled = prefetchEnabled,
            ramReadAheadBudgetBytes = ramBytes,
            adaptiveNetworkOptimization = true
        )
    )

    private fun plentyStorageMonitor(availableBytes: Long = 32L * 1024L * 1024L * 1024L): StorageMonitor {
        return StorageMonitor { StorageStats(totalBytes = 64L * 1024L * 1024L * 1024L, availableBytes = availableBytes) }
    }

    private fun readExact(
        coordinator: BufferCoordinator,
        offset: Long,
        length: Int
    ): ByteArray = runBlocking {
        val out = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val n = coordinator.readAt(offset + filled, out, filled, length - filled)
            if (n <= 0) break
            filled += n
        }
        assertEquals(length, filled, "Expected $length bytes at offset $offset")
        out
    }

    @Test
    fun `20 GiB virtual media serves exact 64-bit offsets past 2 GiB 4 GiB and near EOF`() = runBlocking {
        val twentyGiB = 20L * 1024L * 1024L * 1024L // 21,474,836,480 bytes
        val fetcher = DeterministicVirtualFetcher(twentyGiB)
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "cache20g"),
            chunkFetcher = fetcher,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = 1024 * 1024,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = 2 * 1024 * 1024,
                prefetchEnabled = false
            )
        )
        try {
            coordinator.openSession("movie20g", "srv1", "etag-v1", twentyGiB)
            val offsets = listOf(
                0L,
                2_147_483_640L, // crosses 2 GiB Int.MAX_VALUE boundary
                4_294_967_290L, // crosses 4 GiB UInt.MAX_VALUE boundary
                13_743_895_347L,
                twentyGiB - 4_096L
            )
            for (pos in offsets) {
                val len = 4096
                val actual = readExact(coordinator, pos, len)
                val expected = ByteArray(len).also { fillDeterministicBytes(pos, it, len) }
                assertContentEquals(expected, actual, "Mismatch at 64-bit offset $pos")
            }
            val eofBuf = ByteArray(64)
            assertEquals(-1, coordinator.readAt(twentyGiB, eofBuf, 0, eofBuf.size))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `cache eviction respects max budget backward retention and active reader pins`() = runBlocking {
        val fileSize = 20L * 1024L * 1024L // 40 x 512 KiB chunks
        val chunkSize = 512 * 1024
        val capBytes = 3L * 1024L * 1024L // 6 chunks max on disk
        val fetcher = DeterministicVirtualFetcher(fileSize)
        val store = InMemoryCacheIndexStore()
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "evict"),
            chunkFetcher = fetcher,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = capBytes,
                backwardRetentionBytes = chunkSize.toLong() * 2L,
                ramBytes = chunkSize,
                policy = CachePolicy.HYBRID,
                prefetchEnabled = false
            )
        )
        try {
            coordinator.openSession("evict1", "srv1", "etag-v1", fileSize)
            // Read chunks sequentially 0..11 (6 MiB total > 3 MiB cap)
            for (c in 0 until 12) {
                val offset = c.toLong() * chunkSize.toLong()
                readExact(coordinator, offset, 1024)
            }
            val snap = coordinator.snapshotFlow.value
            assertTrue(snap.diskUsedBytes <= capBytes, "Disk used ${snap.diskUsedBytes} exceeded cap $capBytes")
            assertTrue(snap.evictedChunkCount > 0, "Expected eviction to occur")
            assertEquals(0, snap.pinnedChunkCount)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `storage safety reserve shrinks effective budget without exhausting free space`() = runBlocking {
        val fileSize = 12L * 1024L * 1024L
        val chunkSize = 512 * 1024
        val freeSpace = AtomicLong(2L * 1024L * 1024L * 1024L)
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "reserve"),
            chunkFetcher = DeterministicVirtualFetcher(fileSize),
            storageMonitor = StorageMonitor { StorageStats(4L * 1024L * 1024L * 1024L, freeSpace.get()) },
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                reserveBytes = 512L * 1024L * 1024L,
                ramBytes = chunkSize,
                prefetchEnabled = false
            )
        )
        try {
            coordinator.openSession("res1", "srv1", "etag-v1", fileSize)
            readExact(coordinator, 0L, 4096)
            readExact(coordinator, chunkSize.toLong(), 4096)
            readExact(coordinator, chunkSize.toLong() * 2L, 4096)

            // Drop device free space sharply below the 512 MiB reserve
            freeSpace.set(400L * 1024L * 1024L)
            val snap = coordinator.reconcileAndEnforceStorageLimits()
            assertTrue(
                snap.state == BufferHealthState.STORAGE_LOW || snap.state == BufferHealthState.STORAGE_EXHAUSTED,
                "Expected storage warning state, got ${snap.state}"
            )
            assertTrue(snap.diskUsedBytes < 1024L * 1024L * 1024L)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `interrupted chunk download resumes cleanly from part offset on reconnect`() = runBlocking {
        val chunkSize = 512 * 1024
        val fileSize = chunkSize.toLong() * 4L
        val fetcher = DeterministicVirtualFetcher(fileSize, packetSize = 32 * 1024)
        val store = InMemoryCacheIndexStore()
        val cacheDir = File(tempDir, "resume")

        // Fail first request after 128 KiB
        fetcher.failNextAfterBytes.set(128L * 1024L)

        val coordinator = BufferCoordinator(
            rootDirectory = cacheDir,
            chunkFetcher = fetcher,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                prefetchEnabled = false
            )
        )
        try {
            coordinator.openSession("resume1", "srv1", "etag-v1", fileSize)
            // Retry mechanism inside readAt recovers after interruption; check second Range started at partial offset!
            val actual = readExact(coordinator, 0L, chunkSize)
            val expected = ByteArray(chunkSize).also { fillDeterministicBytes(0L, it, chunkSize) }
            assertContentEquals(expected, actual)

            assertTrue(fetcher.requests.size >= 2, "Expected at least 2 requests (initial interrupted + resume)")
            assertEquals(0L, fetcher.requests[0].startOffset)
            assertEquals(128L * 1024L, fetcher.requests[1].startOffset, "Resume must start at partial offset 128 KiB")
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `corrupt bin chunk triggers CRC32 quarantine and self-healing re-fetch`() = runBlocking {
        val chunkSize = 512 * 1024
        val fileSize = chunkSize.toLong() * 3L
        val cacheDir = File(tempDir, "crc")
        val store = InMemoryCacheIndexStore()

        val firstFetcher = DeterministicVirtualFetcher(fileSize)
        val first = BufferCoordinator(
            rootDirectory = cacheDir,
            chunkFetcher = firstFetcher,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                prefetchEnabled = false
            )
        )
        first.openSession("crc1", "srv1", "etag-v1", fileSize)
        readExact(first, 0L, chunkSize)
        withTimeout(3_000L) {
            first.snapshotFlow.first { it.cachedChunkCount >= 1 }
        }
        first.close()

        // Corrupt bytes inside chunk_000000.bin on disk while coordinator is stopped
        val sessionDir = File(cacheDir, DiskChunkStore.sanitizeKey("srv1:crc1"))
        val chunkFile = File(sessionDir, "chunk_000000.bin")
        assertTrue(chunkFile.exists())
        val bytes = chunkFile.readBytes()
        bytes[123] = (bytes[123].toInt() xor 0xFF).toByte()
        chunkFile.writeBytes(bytes)

        val secondFetcher = DeterministicVirtualFetcher(fileSize)
        val second = BufferCoordinator(
            rootDirectory = cacheDir,
            chunkFetcher = secondFetcher,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                prefetchEnabled = false
            )
        )
        try {
            second.openSession("crc1", "srv1", "etag-v1", fileSize)
            val actual = readExact(second, 0L, 4096)
            val expected = ByteArray(4096).also { fillDeterministicBytes(0L, it, 4096) }
            assertContentEquals(expected, actual)
            assertEquals(1, second.snapshotFlow.value.corruptChunksRecovered)
            assertEquals(1, secondFetcher.requests.size)
        } finally {
            second.close()
        }
    }

    @Test
    fun `persistent vs temporary cache mode and ETag invalidation behave accurately across restarts`() = runBlocking {
        val chunkSize = 512 * 1024
        val fileSize = chunkSize.toLong() * 3L
        val store = InMemoryCacheIndexStore()

        // 1. PERSISTENT mode keeps chunks across close -> reopen (zero network fetch on reopen if cached & valid)
        val persistentDir = File(tempDir, "persist")
        val c1 = BufferCoordinator(
            rootDirectory = persistentDir,
            chunkFetcher = DeterministicVirtualFetcher(fileSize, etag = "e1"),
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                mode = CacheMode.PERSISTENT,
                prefetchEnabled = false
            )
        )
        c1.openSession("m1", "srv1", "e1", fileSize)
        readExact(c1, 0L, chunkSize)
        withTimeout(3_000L) {
            c1.snapshotFlow.first { it.cachedChunkCount >= 1 }
        }
        c1.close()

        val verifyNoFetch = DeterministicVirtualFetcher(fileSize, etag = "e1").apply { offline.set(true) }
        val c2 = BufferCoordinator(
            rootDirectory = persistentDir,
            chunkFetcher = verifyNoFetch,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                mode = CacheMode.PERSISTENT,
                prefetchEnabled = false
            )
        )
        c2.openSession("m1", "srv1", "e1", fileSize)
        val cachedRead = readExact(c2, 0L, 4096)
        assertEquals(0, verifyNoFetch.requests.size, "Persistent cache hit should not hit network")
        assertContentEquals(ByteArray(4096).also { fillDeterministicBytes(0L, it, 4096) }, cachedRead)

        // Changing ETag invalidates cached files cleanly
        val fetcherE2 = DeterministicVirtualFetcher(fileSize, etag = "e2")
        val c3 = BufferCoordinator(
            rootDirectory = persistentDir,
            chunkFetcher = fetcherE2,
            indexStore = store,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                mode = CacheMode.PERSISTENT,
                prefetchEnabled = false
            )
        )
        c2.close()
        c3.openSession("m1", "srv1", "e2", fileSize)
        assertEquals(0, c3.snapshotFlow.value.cachedChunkCount)
        c3.close()

        // 2. TEMPORARY mode cleans disk files automatically on close
        val tempCacheDir = File(tempDir, "temporary")
        val t1 = BufferCoordinator(
            rootDirectory = tempCacheDir,
            chunkFetcher = DeterministicVirtualFetcher(fileSize),
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = chunkSize,
                mode = CacheMode.TEMPORARY,
                prefetchEnabled = false
            )
        )
        t1.openSession("tempM", "srv1", "e1", fileSize)
        readExact(t1, 0L, 4096)
        assertTrue(t1.snapshotFlow.value.diskUsedBytes > 0L)
        t1.close()
        val leftover = tempCacheDir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(0, leftover.size, "Temporary cache files should be cleaned on close")
    }

    @Test
    fun `concurrent readers and random seek cancellation remain byte-accurate without leaked pins`() = runBlocking {
        val chunkSize = 512 * 1024
        val fileSize = chunkSize.toLong() * 12L
        val fetcher = DeterministicVirtualFetcher(fileSize, perReadDelayMs = 5L)
        val coordinator = BufferCoordinator(
            rootDirectory = File(tempDir, "concurrent"),
            chunkFetcher = fetcher,
            storageMonitor = plentyStorageMonitor(),
            initialPreferences = boundedPrefs(
                chunkSizeBytes = chunkSize,
                maxDiskBytes = 16L * 1024L * 1024L,
                ramBytes = 2 * 1024 * 1024,
                prefetchEnabled = true,
                concurrency = 3
            )
        )
        try {
            coordinator.openSession("conc1", "srv1", "etag-v1", fileSize)

            // Launch concurrent readers targeting chunk 0 simultaneously (deduplication check)
            val parallelReads = (0 until 5).map { readerIdx ->
                async {
                    val off = readerIdx * 1024L
                    val bytes = readExact(coordinator, off, 2048)
                    val exp = ByteArray(2048).also { fillDeterministicBytes(off, it, 2048) }
                    assertContentEquals(exp, bytes)
                }
            }
            parallelReads.awaitAll()
            val chunk0Requests = fetcher.requests.count { it.startOffset == 0L }
            assertEquals(1, chunk0Requests, "Multiple concurrent readers on chunk 0 should share 1 HTTP fetch")

            // Launch read job that gets cancelled mid-flight cleanly
            val cancelledJob = launch {
                val tmp = ByteArray(4096)
                coordinator.readAt(chunkSize.toLong() * 9L, tmp, 0, tmp.size)
            }
            delay(10L)
            cancelledJob.cancelAndJoin()

            // Verify random seeking works cleanly across multiple chunks and clearAllCache works
            val rng = Random(42)
            repeat(15) {
                val off = rng.nextLong(0L, fileSize - 1024L)
                val act = readExact(coordinator, off, 1024)
                val exp = ByteArray(1024).also { fillDeterministicBytes(off, it, 1024) }
                assertContentEquals(exp, act)
            }

            assertEquals(0, coordinator.snapshotFlow.value.pinnedChunkCount)
            coordinator.updatePlaybackMetrics(PlaybackMetrics(positionMs = 10_000L, durationMs = 100_000L))
            val freed = coordinator.clearAllCache()
            assertTrue(freed > 0L)
            assertEquals(0L, coordinator.snapshotFlow.value.diskUsedBytes)
        } finally {
            coordinator.close()
        }
    }

    companion object {
        fun fillDeterministicBytes(startOffset: Long, dst: ByteArray, length: Int) {
            for (i in 0 until length) {
                val abs = startOffset + i.toLong()
                // Deterministic hash across full 64-bit address space
                dst[i] = ((abs * 1_103_515_245L + 12_345L) ushr 16).toByte()
            }
        }
    }
}
