package com.movifi.core.buffer

import com.movifi.core.model.AdaptiveBufferPolicyResolver
import com.movifi.core.model.BufferHealthState
import com.movifi.core.model.BufferRuntimeConditions
import com.movifi.core.model.BufferSnapshot
import com.movifi.core.model.CacheMode
import com.movifi.core.model.ChunkState
import com.movifi.core.model.DiskCacheAllocation
import com.movifi.core.model.EffectiveBufferProfile
import com.movifi.core.model.PlaybackMetrics
import com.movifi.core.model.ThermalLevel
import com.movifi.core.model.TvBufferPreferences
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Core single-cache owner for Movifi TV streaming.
 *
 * Strictly separates HTTP chunk transfer units, playback buffer durations, and disk cache
 * allocation while coordinating pinned random-access reads, RAM read-ahead, prioritized HTTP
 * Range downloads, `.part` resume recovery, CRC32 self-healing, and pin-safe eviction.
 */
class BufferCoordinator(
    rootDirectory: File,
    private val chunkFetcher: ChunkFetcher,
    private val indexStore: CacheIndexStore = InMemoryCacheIndexStore(),
    private val storageMonitor: StorageMonitor = JvmStorageMonitor,
    private val memoryMonitor: MemoryMonitor = JvmMemoryMonitor,
    initialPreferences: TvBufferPreferences = TvBufferPreferences(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeProvider: () -> Long = { System.currentTimeMillis() }
) : Closeable {

    private data class ChunkRuntimeState(
        val chunkIndex: Int,
        val byteOffset: Long,
        val expectedBytes: Int
    ) {
        @Volatile var state: ChunkState = ChunkState.ABSENT
        @Volatile var downloadedBytes: Int = 0
        @Volatile var crc32: Long? = null
        @Volatile var crcVerifiedThisProcess: Boolean = false
        @Volatile var lastReadEpochMs: Long = 0L
        @Volatile var consumedAtEpochMs: Long? = null
        @Volatile var isDownloading: Boolean = false
        @Volatile var lastError: Throwable? = null
        @Volatile var lastErrorEpochMs: Long = 0L
        val activeReaders = AtomicInteger(0)

        @Volatile var progressSignal = CompletableDeferred<Unit>()
        @Volatile var downloadJob: Job? = null

        fun notifyProgress() {
            val current = progressSignal
            progressSignal = CompletableDeferred()
            current.complete(Unit)
        }
    }

    private data class SessionRuntime(
        val cacheKey: String,
        val serverId: String,
        val mediaId: String,
        val etag: String,
        val totalFileBytes: Long,
        val chunkSizeBytes: Int,
        val totalChunks: Int,
        val cacheMode: CacheMode,
        val locationId: String,
        val chunks: ConcurrentHashMap<Int, ChunkRuntimeState> = ConcurrentHashMap()
    ) {
        fun expectedBytesFor(chunkIndex: Int): Int {
            val start = chunkIndex.toLong() * chunkSizeBytes.toLong()
            return minOf(chunkSizeBytes.toLong(), (totalFileBytes - start).coerceAtLeast(0L)).toInt()
        }
    }

    private val coordinatorScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val stateMutex = Mutex()
    private val diskStore = DiskChunkStore(rootDirectory)
    private val bandwidthEstimator = EwmaBandwidthEstimator()
    private val prefetchWakeup = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var preferences: TvBufferPreferences = initialPreferences
    @Volatile private var activeProfile: EffectiveBufferProfile = AdaptiveBufferPolicyResolver.resolve(
        initialPreferences,
        BufferRuntimeConditions()
    )
    private val ramCache = RamReadAheadCache(activeProfile.effectiveRamBudgetBytes)

    @Volatile private var currentSession: SessionRuntime? = null
    @Volatile private var cursorByteOffset: Long = 0L
    @Volatile private var cursorChunkIndex: Int = 0
    @Volatile private var latestPlaybackMetrics: PlaybackMetrics = PlaybackMetrics()
    @Volatile private var currentThermalLevel: ThermalLevel = ThermalLevel.NONE

    private val corruptChunksRecovered = AtomicInteger(0)
    private val cacheHits = AtomicLong(0L)
    private val cacheMisses = AtomicLong(0L)
    private val evictedChunksCount = AtomicInteger(0)
    private val isClosed = AtomicBoolean(false)
    private val activeDownloadsCount = AtomicInteger(0)

    @Volatile private var healthOverride: BufferHealthState? = null
    @Volatile private var schedulerJob: Job? = null
    @Volatile private var prefetchPausedAfterClear: Boolean = false

    private val _snapshotFlow = MutableStateFlow(emptySnapshot())
    val snapshotFlow: StateFlow<BufferSnapshot> = _snapshotFlow.asStateFlow()

    val currentEffectiveProfile: EffectiveBufferProfile
        get() = activeProfile

    init {
        recomputeEffectiveProfileLocked()
    }

    suspend fun openSession(
        mediaId: String,
        serverId: String,
        etag: String,
        totalFileBytes: Long,
        bitrateBps: Long = 0L,
        cacheModeOverride: CacheMode? = null
    ): BufferSnapshot {
        require(!isClosed.get()) { "BufferCoordinator is closed" }
        require(totalFileBytes > 0L) { "totalFileBytes must be positive" }

        return stateMutex.withLock {
            // Stop previous downloads/scheduler cleanly
            cancelAllActiveDownloadsAndWaitLocked()
            cleanupTemporarySessionsLocked(exceptCacheKey = null)
            prefetchPausedAfterClear = false

            latestPlaybackMetrics = PlaybackMetrics(mediaBitrateBps = bitrateBps)
            cursorByteOffset = 0L
            cursorChunkIndex = 0
            healthOverride = null
            recomputeEffectiveProfileLocked()

            val effectivePrefs = preferences.let {
                if (cacheModeOverride != null) {
                    it.copy(diskCache = it.diskCache.copy(cacheMode = cacheModeOverride))
                } else {
                    it
                }
            }
            preferences = effectivePrefs
            recomputeEffectiveProfileLocked()

            val cacheKey = "${serverId}:${mediaId}"
            val existingSession = indexStore.getSession(cacheKey)
            val resolvedChunkSize = if (
                existingSession != null &&
                existingSession.etag == etag &&
                existingSession.totalFileBytes == totalFileBytes &&
                effectivePrefs.diskCache.cacheMode == CacheMode.PERSISTENT &&
                existingSession.chunkSizeBytes in com.movifi.core.model.HttpChunkConfig.MIN_CHUNK_SIZE_BYTES..com.movifi.core.model.HttpChunkConfig.MAX_CHUNK_SIZE_BYTES &&
                effectivePrefs.strategy != com.movifi.core.model.BufferStrategy.CUSTOM
            ) {
                existingSession.chunkSizeBytes
            } else {
                activeProfile.httpChunkConfig.chunkSizeBytes
            }

            if (existingSession != null &&
                (existingSession.etag != etag ||
                    existingSession.totalFileBytes != totalFileBytes ||
                    existingSession.chunkSizeBytes != resolvedChunkSize ||
                    effectivePrefs.diskCache.cacheMode == CacheMode.TEMPORARY)
            ) {
                diskStore.deleteSessionDirectory(cacheKey)
                indexStore.deleteSession(cacheKey)
                ramCache.removeSession(cacheKey)
            }

            val totalChunks = ((totalFileBytes + resolvedChunkSize.toLong() - 1L) / resolvedChunkSize.toLong()).toInt()
            val runtime = SessionRuntime(
                cacheKey = cacheKey,
                serverId = serverId,
                mediaId = mediaId,
                etag = etag,
                totalFileBytes = totalFileBytes,
                chunkSizeBytes = resolvedChunkSize,
                totalChunks = totalChunks,
                cacheMode = effectivePrefs.diskCache.cacheMode,
                locationId = effectivePrefs.diskCache.cacheLocationId
            )

            indexStore.upsertSession(
                CacheSessionRecord(
                    cacheKey = cacheKey,
                    serverId = serverId,
                    mediaId = mediaId,
                    etag = etag,
                    totalFileBytes = totalFileBytes,
                    chunkSizeBytes = resolvedChunkSize,
                    totalChunks = totalChunks,
                    lastAccessedEpochMs = timeProvider(),
                    cacheMode = runtime.cacheMode,
                    locationId = runtime.locationId
                )
            )

            reconcileSessionFromDiskLocked(runtime)
            currentSession = runtime
            ensureSchedulerStartedLocked()
            enforceDiskBudgetLocked(bytesNeeded = 0L, allowTrimImmediate = false)
            emitSnapshotLocked()
            _snapshotFlow.value
        }
    }

    suspend fun readAt(
        offset: Long,
        buffer: ByteArray,
        bufferOffset: Int,
        length: Int
    ): Int {
        if (length == 0) return 0
        require(bufferOffset >= 0 && length > 0 && bufferOffset + length <= buffer.size) {
            "Invalid destination slice: bufferOffset=$bufferOffset length=$length size=${buffer.size}"
        }
        val session = currentSession ?: throw IOException("No active buffer session")
        if (offset < 0L) throw IllegalArgumentException("offset must be non-negative: $offset")
        if (offset >= session.totalFileBytes) return -1
        prefetchPausedAfterClear = false

        val chunkIndex = (offset / session.chunkSizeBytes.toLong()).toInt()
        val inChunkOffset = (offset % session.chunkSizeBytes.toLong()).toInt()
        val expectedBytes = session.expectedBytesFor(chunkIndex)

        // Advance sequential cursor only when read stays near the active sequential window
        // so initial container tail probes (MKV Cues / MP4 moov) do not hijack prefetch.
        val isNearCursor = chunkIndex <= cursorChunkIndex + 3
        if (isNearCursor && offset >= cursorByteOffset) {
            advanceCursor(session, offset, chunkIndex)
        }

        val chunkMeta = getOrCreateChunkMeta(session, chunkIndex)
        chunkMeta.activeReaders.incrementAndGet()
        try {
            chunkMeta.lastReadEpochMs = timeProvider()
            emitSnapshotSoon()

            // 1. RAM read-ahead fast path
            val ramRead = ramCache.readSlice(session.cacheKey, chunkIndex, inChunkOffset, buffer, bufferOffset, length)
            if (ramRead > 0) {
                cacheHits.incrementAndGet()
                return ramRead
            }

            // 2. Complete disk hit path (with CRC32 check on first read)
            if (chunkMeta.state == ChunkState.COMPLETE) {
                val verifyNow = activeProfile.diskCache.verifyChecksumOnRead && !chunkMeta.crcVerifiedThisProcess
                try {
                    val read = diskStore.readCompleteSlice(
                        cacheKey = session.cacheKey,
                        chunkIndex = chunkIndex,
                        inChunkOffset = inChunkOffset,
                        expectedBytes = expectedBytes,
                        expectedCrc32 = chunkMeta.crc32,
                        verifyCrc32Now = verifyNow,
                        dst = buffer,
                        dstOffset = bufferOffset,
                        length = length
                    )
                    if (read > 0) {
                        chunkMeta.crcVerifiedThisProcess = true
                        cacheHits.incrementAndGet()
                        persistChunkRecordAsync(session, chunkMeta)
                        if (isNearCursor && chunkIndex in cursorChunkIndex..(cursorChunkIndex + 2)) {
                            diskStore.loadCompleteChunkBytes(session.cacheKey, chunkIndex, expectedBytes)?.let { full ->
                                ramCache.putIfFits(session.cacheKey, chunkIndex, full)
                            }
                        }
                        return read
                    }
                } catch (_: CorruptChunkException) {
                    handleCorruptChunk(session, chunkMeta)
                }
            }

            // 3. Cache miss or interrupted partial: trigger urgent download & stream read-through
            cacheMisses.incrementAndGet()
            var attempts = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (isClosed.get() || currentSession !== session) {
                    throw CancellationException("Buffer session closed")
                }

                if (chunkMeta.state == ChunkState.COMPLETE) {
                    val read = try {
                        diskStore.readCompleteSlice(
                            cacheKey = session.cacheKey,
                            chunkIndex = chunkIndex,
                            inChunkOffset = inChunkOffset,
                            expectedBytes = expectedBytes,
                            expectedCrc32 = chunkMeta.crc32,
                            verifyCrc32Now = false,
                            dst = buffer,
                            dstOffset = bufferOffset,
                            length = length
                        )
                    } catch (_: CorruptChunkException) {
                        handleCorruptChunk(session, chunkMeta)
                        -1
                    }
                    if (read > 0) {
                        if (isNearCursor && chunkIndex in cursorChunkIndex..(cursorChunkIndex + 2)) {
                            diskStore.loadCompleteChunkBytes(session.cacheKey, chunkIndex, expectedBytes)?.let { full ->
                                ramCache.putIfFits(session.cacheKey, chunkIndex, full)
                            }
                        }
                        return read
                    }
                }

                // Streaming read-through: serve available bytes from active .part file as soon as inChunkOffset arrives
                if (chunkMeta.downloadedBytes > inChunkOffset && chunkMeta.state != ChunkState.CORRUPT) {
                    val partialRead = diskStore.readPartBytes(
                        cacheKey = session.cacheKey,
                        chunkIndex = chunkIndex,
                        inChunkOffset = inChunkOffset,
                        dst = buffer,
                        dstOffset = bufferOffset,
                        length = length
                    )
                    if (partialRead > 0) {
                        return partialRead
                    }
                }

                // Check storage availability before waiting forever when storage is completely exhausted
                if (activeProfile.storagePressurePaused && chunkMeta.downloadedBytes <= inChunkOffset) {
                    throw IOException("Storage reserve floor reached; cannot allocate chunk $chunkIndex")
                }

                val waiter = chunkMeta.progressSignal
                ensureUrgentDownload(session, chunkMeta)

                val error = chunkMeta.lastError
                if (!chunkMeta.isDownloading && error != null && chunkMeta.downloadedBytes <= inChunkOffset) {
                    attempts++
                    if (attempts > activeProfile.httpChunkConfig.retryMaxAttempts) {
                        throw IOException("Failed to fetch chunk $chunkIndex after $attempts attempts: ${error.message}", error)
                    }
                    chunkMeta.lastError = null
                    delay(activeProfile.httpChunkConfig.retryBaseDelayMs * attempts)
                    continue
                }

                // Wait bounded time for chunk progress notification so seek cancellations wake immediately
                withTimeoutOrNull(2_000L) {
                    waiter.await()
                }
            }
        } finally {
            chunkMeta.activeReaders.decrementAndGet()
            emitSnapshotSoon()
        }
    }

    suspend fun updatePlaybackMetrics(metrics: PlaybackMetrics) {
        val session = currentSession ?: return
        prefetchPausedAfterClear = false
        latestPlaybackMetrics = metrics
        if (metrics.durationMs > 0L && session.totalFileBytes > 0L) {
            val estByte = ((metrics.positionMs.toDouble() / metrics.durationMs.toDouble()) * session.totalFileBytes.toDouble())
                .toLong()
                .coerceIn(0L, (session.totalFileBytes - 1L).coerceAtLeast(0L))
            val newCursorChunk = (estByte / session.chunkSizeBytes.toLong()).toInt()
            if (metrics.isSeeking || kotlin.math.abs(newCursorChunk - cursorChunkIndex) > 3) {
                // Explicit seek jump: reset backward/forward boundary
                cursorByteOffset = estByte
                cursorChunkIndex = newCursorChunk
                cancelOutOfWindowPrefetches(session)
            } else if (estByte > cursorByteOffset) {
                advanceCursor(session, estByte, newCursorChunk)
            }
        }
        stateMutex.withLock {
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
        }
        prefetchWakeup.trySend(Unit)
    }

    suspend fun updateThermalLevel(level: ThermalLevel) {
        currentThermalLevel = level
        stateMutex.withLock {
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
        }
    }

    suspend fun updatePreferences(newPreferences: TvBufferPreferences): EffectiveBufferProfile {
        return stateMutex.withLock {
            val locationChanged = newPreferences.diskCache.cacheLocationId != preferences.diskCache.cacheLocationId
            preferences = newPreferences
            recomputeEffectiveProfileLocked()
            ramCache.updateMaxBytes(activeProfile.effectiveRamBudgetBytes)
            enforceDiskBudgetLocked(bytesNeeded = 0L, allowTrimImmediate = false)
            if (locationChanged) {
                emitSnapshotLocked()
            } else {
                emitSnapshotLocked()
            }
            prefetchWakeup.trySend(Unit)
            activeProfile
        }
    }

    suspend fun switchCacheRootDirectory(newRootDirectory: File, newLocationId: String) {
        stateMutex.withLock {
            cancelAllActiveDownloadsAndWaitLocked()
            ramCache.clear()
            diskStore.deleteAllCachedFiles()
            indexStore.clearAll()
            diskStore.updateRootDirectory(newRootDirectory)
            preferences = preferences.copy(
                diskCache = preferences.diskCache.copy(cacheLocationId = newLocationId)
            )
            currentSession?.chunks?.clear()
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
        }
        prefetchWakeup.trySend(Unit)
    }

    suspend fun clearSession(cacheKey: String): Long {
        return stateMutex.withLock {
            val isCurrent = currentSession?.cacheKey == cacheKey
            if (isCurrent) {
                prefetchPausedAfterClear = true
                cancelAllActiveDownloadsAndWaitLocked()
            }
            ramCache.removeSession(cacheKey)
            val freed = diskStore.deleteSessionDirectory(cacheKey)
            indexStore.deleteSession(cacheKey)
            if (isCurrent) {
                currentSession?.chunks?.clear()
            }
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
            freed
        }
    }

    suspend fun clearAllCache(): Long {
        return stateMutex.withLock {
            prefetchPausedAfterClear = true
            cancelAllActiveDownloadsAndWaitLocked()
            ramCache.clear()
            val freed = diskStore.deleteAllCachedFiles()
            indexStore.clearAll()
            currentSession?.chunks?.clear()
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
            freed
        }
    }

    suspend fun reconcileAndEnforceStorageLimits(): BufferSnapshot {
        return stateMutex.withLock {
            recomputeEffectiveProfileLocked()
            enforceDiskBudgetLocked(bytesNeeded = 0L, allowTrimImmediate = true)
            emitSnapshotLocked()
            _snapshotFlow.value
        }
    }

    suspend fun closeSession() {
        stateMutex.withLock {
            val session = currentSession ?: return@withLock
            cancelAllActiveDownloadsAndWaitLocked()
            if (session.cacheMode == CacheMode.TEMPORARY || activeProfile.diskCache.autoCleanupOnExit) {
                ramCache.removeSession(session.cacheKey)
                diskStore.deleteSessionDirectory(session.cacheKey)
                indexStore.deleteSession(session.cacheKey)
            }
            currentSession = null
            recomputeEffectiveProfileLocked()
            emitSnapshotLocked()
        }
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        schedulerJob?.cancel()
        val session = currentSession
        currentSession = null
        val rootJob = coordinatorScope.coroutineContext[Job]
        coordinatorScope.cancel()
        if (rootJob != null) {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1_500L) {
                    rootJob.join()
                }
            }
        }
        if (session != null && (session.cacheMode == CacheMode.TEMPORARY || preferences.diskCache.autoCleanupOnExit)) {
            diskStore.deleteSessionDirectory(session.cacheKey)
        }
        ramCache.clear()
        diskStore.close()
    }

    private fun advanceCursor(session: SessionRuntime, newByteOffset: Long, newChunkIndex: Int) {
        val prevChunk = cursorChunkIndex
        cursorByteOffset = newByteOffset
        cursorChunkIndex = newChunkIndex
        if (newChunkIndex > prevChunk) {
            val now = timeProvider()
            for (idx in prevChunk until newChunkIndex) {
                session.chunks[idx]?.let { chunk ->
                    if (chunk.consumedAtEpochMs == null) {
                        chunk.consumedAtEpochMs = now
                    }
                }
            }
            prefetchWakeup.trySend(Unit)
        }
    }

    private fun ensureSchedulerStartedLocked() {
        if (schedulerJob?.isActive == true) return
        schedulerJob = coordinatorScope.launch {
            while (!isClosed.get()) {
                val session = currentSession
                if (session != null && activeProfile.prefetch.enabled && !activeProfile.storagePressurePaused && !prefetchPausedAfterClear) {
                    scheduleAheadDownloads(session)
                }
                withTimeoutOrNull(250L) {
                    prefetchWakeup.receive()
                }
            }
        }
    }

    private suspend fun scheduleAheadDownloads(session: SessionRuntime) {
        val concurrencyCap = activeProfile.effectiveConcurrency
        val horizonChunks = (activeProfile.forwardPrefetchHorizonBytes / session.chunkSizeBytes.toLong())
            .toInt()
            .coerceAtLeast(if (activeProfile.prefetch.enabled) 1 else 0)
        val endChunk = (cursorChunkIndex + horizonChunks).coerceAtMost(session.totalChunks - 1)

        val now = timeProvider()
        var idx = cursorChunkIndex
        while (idx <= endChunk && activeDownloadsCount.get() < concurrencyCap) {
            val chunk = getOrCreateChunkMeta(session, idx)
            val canRetryBackground = chunk.lastError == null || (now - chunk.lastErrorEpochMs >= 1_000L)
            if (!chunk.isDownloading && chunk.state != ChunkState.COMPLETE && canRetryBackground) {
                ensureChunkDownloadStarted(session, chunk, urgent = (idx <= cursorChunkIndex + 1))
            }
            idx++
        }
    }

    private suspend fun ensureUrgentDownload(session: SessionRuntime, chunk: ChunkRuntimeState) {
        if (chunk.isDownloading || chunk.state == ChunkState.COMPLETE) return
        // If worker pool is full with distant prefetches, cancel the farthest non-pinned prefetch
        if (activeDownloadsCount.get() >= activeProfile.effectiveConcurrency) {
            session.chunks.values
                .filter { it.isDownloading && it.activeReaders.get() == 0 && it.chunkIndex != chunk.chunkIndex }
                .maxByOrNull { kotlin.math.abs(it.chunkIndex - cursorChunkIndex) }
                ?.let { victim ->
                    if (kotlin.math.abs(victim.chunkIndex - cursorChunkIndex) > kotlin.math.abs(chunk.chunkIndex - cursorChunkIndex)) {
                        victim.downloadJob?.cancel()
                    }
                }
        }
        ensureChunkDownloadStarted(session, chunk, urgent = true)
    }

    private fun cancelOutOfWindowPrefetches(session: SessionRuntime) {
        val horizonChunks = (activeProfile.forwardPrefetchHorizonBytes / session.chunkSizeBytes.toLong()).toInt()
        val windowStart = (cursorChunkIndex - 2).coerceAtLeast(0)
        val windowEnd = (cursorChunkIndex + horizonChunks).coerceAtMost(session.totalChunks - 1)
        session.chunks.values.forEach { chunk ->
            if (chunk.isDownloading &&
                chunk.activeReaders.get() == 0 &&
                chunk.chunkIndex !in windowStart..windowEnd
            ) {
                chunk.downloadJob?.cancel()
            }
        }
    }

    private suspend fun ensureChunkDownloadStarted(
        session: SessionRuntime,
        chunk: ChunkRuntimeState,
        urgent: Boolean
    ) {
        stateMutex.withLock {
            if (currentSession !== session) return
            if (chunk.isDownloading || chunk.state == ChunkState.COMPLETE) return

            // Ensure storage capacity before allocating bytes for a new chunk
            val roomNeeded = (chunk.expectedBytes - chunk.downloadedBytes).coerceAtLeast(0).toLong()
            if (!ensureCapacityForChunkLocked(session, roomNeeded, allowTrimAhead = urgent)) {
                healthOverride = BufferHealthState.STORAGE_EXHAUSTED
                chunk.lastError = IOException("Disk cache budget / free-space reserve exhausted")
                chunk.notifyProgress()
                emitSnapshotLocked()
                return
            }

            if (healthOverride == BufferHealthState.STORAGE_EXHAUSTED) {
                healthOverride = null
            }
            chunk.isDownloading = true
            chunk.lastError = null
            chunk.lastErrorEpochMs = 0L
            activeDownloadsCount.incrementAndGet()

            chunk.downloadJob = coordinatorScope.launch {
                runChunkDownload(session, chunk)
            }
            emitSnapshotLocked()
        }
    }

    private suspend fun runChunkDownload(session: SessionRuntime, chunk: ChunkRuntimeState) {
        var bytesDeltaBatch = 0L
        var batchStartNs = System.nanoTime()
        try {
            // Prepare existing partial data if resuming cleanly
            val validResumeOffset = diskStore.preparePartForResume(
                cacheKey = session.cacheKey,
                chunkIndex = chunk.chunkIndex,
                recordedBytes = chunk.downloadedBytes
            )
            chunk.downloadedBytes = validResumeOffset
            if (validResumeOffset >= chunk.expectedBytes) {
                finalizeCompletedChunk(session, chunk)
                return
            }

            val reqStart = chunk.byteOffset + validResumeOffset.toLong()
            val reqEnd = chunk.byteOffset + chunk.expectedBytes.toLong() - 1L
            var writeOffsetInChunk = validResumeOffset

            val result = chunkFetcher.fetchRange(
                ChunkFetchRequest(
                    mediaId = session.mediaId,
                    etag = session.etag,
                    startOffset = reqStart,
                    endInclusive = reqEnd
                )
            ) { bytes, len ->
                if (len <= 0) return@fetchRange
                val remainingExpected = (chunk.expectedBytes - writeOffsetInChunk).coerceAtLeast(0)
                val toWrite = minOf(len, remainingExpected)
                if (toWrite <= 0) return@fetchRange

                writeOffsetInChunk = diskStore.appendPartBytes(
                    cacheKey = session.cacheKey,
                    chunkIndex = chunk.chunkIndex,
                    offsetInChunk = writeOffsetInChunk,
                    bytes = bytes,
                    length = toWrite
                )
                chunk.downloadedBytes = writeOffsetInChunk
                chunk.state = ChunkState.PARTIAL
                chunk.notifyProgress()

                bytesDeltaBatch += toWrite
                if (bytesDeltaBatch >= 64 * 1024) {
                    val nowNs = System.nanoTime()
                    bandwidthEstimator.recordBytes(bytesDeltaBatch, nowNs - batchStartNs)
                    bytesDeltaBatch = 0L
                    batchStartNs = nowNs
                    emitSnapshotSoon()
                }
            }

            if (bytesDeltaBatch > 0L) {
                bandwidthEstimator.recordBytes(bytesDeltaBatch, System.nanoTime() - batchStartNs)
            }

            when (result) {
                is ChunkFetchResult.Completed -> {
                    if (chunk.downloadedBytes == chunk.expectedBytes) {
                        finalizeCompletedChunk(session, chunk)
                    } else {
                        bandwidthEstimator.markStallOrReconnect()
                        chunk.state = ChunkState.PARTIAL
                        persistChunkRecordNow(session, chunk)
                        chunk.lastErrorEpochMs = timeProvider()
                        chunk.lastError = IOException("Truncated chunk transfer (${chunk.downloadedBytes}/${chunk.expectedBytes})")
                    }
                }
                is ChunkFetchResult.Interrupted -> {
                    bandwidthEstimator.markStallOrReconnect()
                    chunk.state = if (chunk.downloadedBytes > 0) ChunkState.PARTIAL else ChunkState.ABSENT
                    persistChunkRecordNow(session, chunk)
                    chunk.lastErrorEpochMs = timeProvider()
                    chunk.lastError = result.cause ?: IOException(result.reason)
                    healthOverride = BufferHealthState.DEGRADED_NETWORK
                }
                is ChunkFetchResult.Failed -> {
                    bandwidthEstimator.markStallOrReconnect()
                    chunk.state = if (chunk.downloadedBytes > 0) ChunkState.PARTIAL else ChunkState.ABSENT
                    persistChunkRecordNow(session, chunk)
                    chunk.lastErrorEpochMs = timeProvider()
                    chunk.lastError = result.cause ?: IOException(result.reason)
                    healthOverride = BufferHealthState.DEGRADED_NETWORK
                }
            }
        } catch (ce: CancellationException) {
            // Preserve partial progress safely on disk/index when cancelled due to seek or close
            if (chunk.downloadedBytes in 1 until chunk.expectedBytes) {
                chunk.state = ChunkState.PARTIAL
                runCatching {
                    indexStore.upsertChunk(toRecord(session, chunk))
                }
            }
            throw ce
        } catch (t: Throwable) {
            bandwidthEstimator.markStallOrReconnect()
            chunk.state = if (chunk.downloadedBytes > 0) ChunkState.PARTIAL else ChunkState.ABSENT
            runCatching { persistChunkRecordNow(session, chunk) }
            chunk.lastErrorEpochMs = timeProvider()
            chunk.lastError = t
            healthOverride = BufferHealthState.DEGRADED_NETWORK
        } finally {
            chunk.isDownloading = false
            activeDownloadsCount.decrementAndGet().coerceAtLeast(0)
            chunk.notifyProgress()
            emitSnapshotSoon()
            prefetchWakeup.trySend(Unit)
        }
    }

    private suspend fun finalizeCompletedChunk(session: SessionRuntime, chunk: ChunkRuntimeState) {
        val crc32 = diskStore.finalizePartToComplete(
            cacheKey = session.cacheKey,
            chunkIndex = chunk.chunkIndex,
            expectedBytes = chunk.expectedBytes
        )
        chunk.crc32 = crc32
        chunk.crcVerifiedThisProcess = true
        chunk.state = ChunkState.COMPLETE
        chunk.lastError = null
        if (chunk.chunkIndex in cursorChunkIndex..(cursorChunkIndex + 2)) {
            diskStore.loadCompleteChunkBytes(session.cacheKey, chunk.chunkIndex, chunk.expectedBytes)?.let { full ->
                ramCache.putIfFits(session.cacheKey, chunk.chunkIndex, full)
            }
        }
        persistChunkRecordNow(session, chunk)
        if (healthOverride == BufferHealthState.DEGRADED_NETWORK || healthOverride == BufferHealthState.STORAGE_LOW) {
            healthOverride = null
        }
    }

    private suspend fun handleCorruptChunk(session: SessionRuntime, chunk: ChunkRuntimeState) {
        corruptChunksRecovered.incrementAndGet()
        ramCache.removeChunk(session.cacheKey, chunk.chunkIndex)
        diskStore.deleteChunkFiles(session.cacheKey, chunk.chunkIndex)
        chunk.state = ChunkState.CORRUPT
        chunk.downloadedBytes = 0
        chunk.crc32 = null
        chunk.crcVerifiedThisProcess = false
        indexStore.deleteChunk(session.cacheKey, chunk.chunkIndex)
        emitSnapshotSoon()
    }

    private suspend fun ensureCapacityForChunkLocked(
        session: SessionRuntime,
        bytesNeeded: Long,
        allowTrimAhead: Boolean
    ): Boolean {
        recomputeEffectiveProfileLocked()
        if (activeProfile.storagePressurePaused) return false
        val used = diskStore.computeTotalDiskUsedBytes()
        val effectiveCap = activeProfile.effectiveMaxDiskCacheBytes
        if (used + bytesNeeded <= effectiveCap) return true
        val deficit = (used + bytesNeeded) - effectiveCap
        enforceDiskBudgetLocked(bytesNeeded = deficit, allowTrimImmediate = allowTrimAhead)
        val afterEvictionUsed = diskStore.computeTotalDiskUsedBytes()
        recomputeEffectiveProfileLocked(afterEvictionUsed)
        return afterEvictionUsed + bytesNeeded <= activeProfile.effectiveMaxDiskCacheBytes
    }

    private suspend fun enforceDiskBudgetLocked(bytesNeeded: Long, allowTrimImmediate: Boolean) {
        val used = diskStore.computeTotalDiskUsedBytes()
        val effectiveCap = activeProfile.effectiveMaxDiskCacheBytes
        val excess = maxOf(bytesNeeded, (used - effectiveCap).coerceAtLeast(0L))
        if (excess <= 0L) return

        val descriptors = buildEvictableDescriptorsLocked()
        val backwardRetentionChunks = (activeProfile.diskCache.backwardRetentionBytes /
            (currentSession?.chunkSizeBytes?.toLong() ?: activeProfile.httpChunkConfig.chunkSizeBytes.toLong()))
            .toInt()
        val forwardHorizonChunks = (activeProfile.forwardPrefetchHorizonBytes /
            (currentSession?.chunkSizeBytes?.toLong() ?: activeProfile.httpChunkConfig.chunkSizeBytes.toLong()))
            .toInt()

        val candidates = EvictionPlanner.selectCandidates(
            policy = activeProfile.diskCache.cachePolicy,
            chunks = descriptors,
            activeCacheKey = currentSession?.cacheKey,
            cursorChunk = cursorChunkIndex,
            backwardRetentionChunks = backwardRetentionChunks,
            forwardHorizonChunks = forwardHorizonChunks,
            bytesNeeded = excess,
            allowTrimmingImmediateAhead = allowTrimImmediate
        )

        for (candidate in candidates) {
            ramCache.removeChunk(candidate.cacheKey, candidate.chunkIndex)
            diskStore.deleteChunkFiles(candidate.cacheKey, candidate.chunkIndex)
            indexStore.deleteChunk(candidate.cacheKey, candidate.chunkIndex)
            if (currentSession?.cacheKey == candidate.cacheKey) {
                currentSession?.chunks?.remove(candidate.chunkIndex)
            }
            evictedChunksCount.incrementAndGet()
        }
    }

    private suspend fun buildEvictableDescriptorsLocked(): List<EvictableChunkDescriptor> {
        val descriptors = ArrayList<EvictableChunkDescriptor>()
        val active = currentSession
        val activeSeenIndices = HashSet<Int>()

        if (active != null) {
            active.chunks.values.forEach { chunk ->
                if (chunk.downloadedBytes > 0 || chunk.state == ChunkState.COMPLETE || chunk.state == ChunkState.PARTIAL) {
                    val fileSize = diskStore.completeFile(active.cacheKey, chunk.chunkIndex)
                        .takeIf { it.exists() }?.length()
                        ?: diskStore.partFile(active.cacheKey, chunk.chunkIndex).takeIf { it.exists() }?.length()
                        ?: 0L
                    if (fileSize > 0L) {
                        activeSeenIndices.add(chunk.chunkIndex)
                        descriptors.add(
                            EvictableChunkDescriptor(
                                cacheKey = active.cacheKey,
                                chunkIndex = chunk.chunkIndex,
                                diskBytes = fileSize,
                                lastReadEpochMs = chunk.lastReadEpochMs,
                                consumedAtEpochMs = chunk.consumedAtEpochMs,
                                isDownloading = chunk.isDownloading,
                                activeReaders = chunk.activeReaders.get()
                            )
                        )
                    }
                }
            }
        }

        indexStore.getAllChunks().forEach { record ->
            if (active != null && record.cacheKey == active.cacheKey && record.chunkIndex in activeSeenIndices) {
                return@forEach
            }
            val diskBytes = maxOf(
                diskStore.completeFile(record.cacheKey, record.chunkIndex).takeIf { it.exists() }?.length() ?: 0L,
                diskStore.partFile(record.cacheKey, record.chunkIndex).takeIf { it.exists() }?.length() ?: 0L
            )
            if (diskBytes > 0L) {
                descriptors.add(
                    EvictableChunkDescriptor(
                        cacheKey = record.cacheKey,
                        chunkIndex = record.chunkIndex,
                        diskBytes = diskBytes,
                        lastReadEpochMs = record.lastReadEpochMs,
                        consumedAtEpochMs = record.consumedAtEpochMs,
                        isDownloading = false,
                        activeReaders = 0
                    )
                )
            }
        }

        return descriptors
    }

    private suspend fun reconcileSessionFromDiskLocked(session: SessionRuntime) {
        val records = indexStore.getChunksForSession(session.cacheKey)
        for (rec in records) {
            if (rec.chunkIndex !in 0 until session.totalChunks) {
                indexStore.deleteChunk(session.cacheKey, rec.chunkIndex)
                continue
            }
            val expectedBytes = session.expectedBytesFor(rec.chunkIndex)
            val meta = ChunkRuntimeState(
                chunkIndex = rec.chunkIndex,
                byteOffset = rec.byteOffset,
                expectedBytes = expectedBytes
            )
            val bin = diskStore.completeFile(session.cacheKey, rec.chunkIndex)
            if (rec.state == ChunkState.COMPLETE && bin.exists() && bin.length() == expectedBytes.toLong()) {
                meta.state = ChunkState.COMPLETE
                meta.downloadedBytes = expectedBytes
                meta.crc32 = rec.crc32
                meta.lastReadEpochMs = rec.lastReadEpochMs
                meta.consumedAtEpochMs = rec.consumedAtEpochMs
                session.chunks[rec.chunkIndex] = meta
            } else {
                val safePart = diskStore.preparePartForResume(session.cacheKey, rec.chunkIndex, rec.downloadedBytes)
                if (safePart > 0) {
                    meta.state = ChunkState.PARTIAL
                    meta.downloadedBytes = safePart
                    meta.lastReadEpochMs = rec.lastReadEpochMs
                    meta.consumedAtEpochMs = rec.consumedAtEpochMs
                    session.chunks[rec.chunkIndex] = meta
                    indexStore.upsertChunk(toRecord(session, meta))
                } else {
                    diskStore.deleteChunkFiles(session.cacheKey, rec.chunkIndex)
                    indexStore.deleteChunk(session.cacheKey, rec.chunkIndex)
                }
            }
        }
    }

    private suspend fun cleanupTemporarySessionsLocked(exceptCacheKey: String?) {
        val tempSessions = indexStore.getSessionsByMode(CacheMode.TEMPORARY)
        for (sess in tempSessions) {
            if (sess.cacheKey != exceptCacheKey) {
                ramCache.removeSession(sess.cacheKey)
                diskStore.deleteSessionDirectory(sess.cacheKey)
                indexStore.deleteSession(sess.cacheKey)
            }
        }
    }

    private suspend fun cancelAllActiveDownloadsAndWaitLocked() {
        val jobs = currentSession?.chunks?.values?.mapNotNull { chunk ->
            val job = chunk.downloadJob
            chunk.isDownloading = false
            job
        }.orEmpty()
        jobs.forEach { it.cancel() }
        jobs.forEach { runCatching { it.join() } }
        activeDownloadsCount.set(0)
    }

    private fun getOrCreateChunkMeta(session: SessionRuntime, chunkIndex: Int): ChunkRuntimeState {
        return session.chunks.computeIfAbsent(chunkIndex) {
            ChunkRuntimeState(
                chunkIndex = chunkIndex,
                byteOffset = chunkIndex.toLong() * session.chunkSizeBytes.toLong(),
                expectedBytes = session.expectedBytesFor(chunkIndex)
            )
        }
    }

    private fun recomputeEffectiveProfileLocked(diskUsedOverride: Long? = null): EffectiveBufferProfile {
        val storage = storageMonitor.queryStorage(diskStore.rootDirectory.absolutePath)
        val memory = memoryMonitor.queryMemory()
        val used = diskUsedOverride ?: diskStore.computeTotalDiskUsedBytes()
        val conditions = BufferRuntimeConditions(
            availableRamBytes = memory.availableSystemBytes,
            maxHeapBytes = memory.maxJvmHeapBytes,
            freeStorageBytes = storage.availableBytes,
            totalStorageBytes = storage.totalBytes,
            currentDiskUsedBytes = used,
            estimatedBandwidthBps = bandwidthEstimator.currentEstimatedBps().takeIf { it > 0L } ?: 80_000_000L,
            mediaBitrateBps = latestPlaybackMetrics.mediaBitrateBps,
            playbackSpeed = latestPlaybackMetrics.playbackSpeed,
            thermalLevel = currentThermalLevel
        )
        val resolved = AdaptiveBufferPolicyResolver.resolve(preferences, conditions)
        activeProfile = resolved
        ramCache.updateMaxBytes(resolved.effectiveRamBudgetBytes)
        return resolved
    }

    private fun persistChunkRecordAsync(session: SessionRuntime, chunk: ChunkRuntimeState) {
        coordinatorScope.launch {
            runCatching { indexStore.upsertChunk(toRecord(session, chunk)) }
        }
    }

    private suspend fun persistChunkRecordNow(session: SessionRuntime, chunk: ChunkRuntimeState) {
        indexStore.upsertChunk(toRecord(session, chunk))
    }

    private fun toRecord(session: SessionRuntime, chunk: ChunkRuntimeState): CacheChunkRecord = CacheChunkRecord(
        chunkPk = "${session.cacheKey}:${chunk.chunkIndex}",
        cacheKey = session.cacheKey,
        chunkIndex = chunk.chunkIndex,
        byteOffset = chunk.byteOffset,
        expectedBytes = chunk.expectedBytes,
        downloadedBytes = chunk.downloadedBytes,
        state = chunk.state,
        crc32 = chunk.crc32,
        lastReadEpochMs = chunk.lastReadEpochMs,
        consumedAtEpochMs = chunk.consumedAtEpochMs
    )

    private fun emitSnapshotSoon() {
        _snapshotFlow.value = buildSnapshot()
    }

    private fun emitSnapshotLocked() {
        _snapshotFlow.value = buildSnapshot()
    }

    private fun emptySnapshot(): BufferSnapshot = buildSnapshot()

    private fun buildSnapshot(): BufferSnapshot {
        val session = currentSession
        val profile = activeProfile
        val storage = storageMonitor.queryStorage(diskStore.rootDirectory.absolutePath)
        val used = diskStore.computeTotalDiskUsedBytes()

        var completeCount = 0
        var pinnedCount = 0
        var contiguousAheadBytes = 0L

        if (session != null) {
            for (c in session.chunks.values) {
                if (c.state == ChunkState.COMPLETE) completeCount++
                if (c.activeReaders.get() > 0) pinnedCount++
            }
            var idx = cursorChunkIndex
            while (idx < session.totalChunks) {
                val c = session.chunks[idx] ?: break
                val startOffsetInChunk = if (idx == cursorChunkIndex) (cursorByteOffset % session.chunkSizeBytes).toInt() else 0
                val avail = (c.downloadedBytes - startOffsetInChunk).coerceAtLeast(0)
                contiguousAheadBytes += avail.toLong()
                if (c.state != ChunkState.COMPLETE) break
                idx++
            }
        }

        val bitrateBytesPerSec = (latestPlaybackMetrics.mediaBitrateBps.takeIf { it > 0L } ?: 25_000_000L) / 8L
        val bufferedAheadMs = if (bitrateBytesPerSec > 0L) {
            ((contiguousAheadBytes.toDouble() / bitrateBytesPerSec.toDouble()) * 1000.0).toLong()
        } else {
            0L
        }

        val derivedHealth = when {
            session == null -> BufferHealthState.IDLE
            profile.storagePressurePaused -> BufferHealthState.STORAGE_EXHAUSTED
            healthOverride != null -> healthOverride!!
            storage.availableBytes <= profile.diskCache.minFreeSpaceReserveBytes -> BufferHealthState.STORAGE_LOW
            activeDownloadsCount.get() > 0 && bufferedAheadMs < profile.playbackDurations.initialBufferMs -> BufferHealthState.BUFFERING
            else -> BufferHealthState.HEALTHY
        }

        return BufferSnapshot(
            mediaId = session?.mediaId ?: "",
            totalFileBytes = session?.totalFileBytes ?: 0L,
            chunkSizeBytes = session?.chunkSizeBytes ?: profile.httpChunkConfig.chunkSizeBytes,
            totalChunks = session?.totalChunks ?: 0,
            diskUsedBytes = used,
            effectiveDiskBudgetBytes = profile.effectiveMaxDiskCacheBytes,
            ramUsedBytes = ramCache.currentUsedBytes(),
            ramBudgetBytes = profile.effectiveRamBudgetBytes,
            bufferedAheadMs = bufferedAheadMs,
            downloadSpeedBps = bandwidthEstimator.currentEstimatedBps(),
            activeChunkIndex = cursorChunkIndex,
            cachedChunkCount = completeCount,
            pinnedChunkCount = pinnedCount,
            corruptChunksRecovered = corruptChunksRecovered.get(),
            state = derivedHealth,
            freeStorageBytes = storage.availableBytes,
            minFreeSpaceReserveBytes = profile.diskCache.minFreeSpaceReserveBytes,
            activeDownloads = activeDownloadsCount.get(),
            strategy = profile.strategy,
            cachePolicy = profile.diskCache.cachePolicy,
            cacheMode = profile.diskCache.cacheMode,
            cacheLocationId = profile.diskCache.cacheLocationId,
            initialBufferMs = profile.playbackDurations.initialBufferMs,
            forwardBufferMs = profile.playbackDurations.forwardBufferMs,
            backBufferMs = profile.playbackDurations.backBufferMs,
            totalBytesDownloaded = bandwidthEstimator.totalBytes(),
            cacheHitCount = cacheHits.get(),
            cacheMissCount = cacheMisses.get(),
            evictedChunkCount = evictedChunksCount.get()
        )
    }
}
