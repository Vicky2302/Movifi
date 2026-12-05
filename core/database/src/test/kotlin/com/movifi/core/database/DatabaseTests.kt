package com.movifi.core.database

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.movifi.core.database.mobile.DiagnosticEventEntity
import com.movifi.core.database.mobile.ExternalSubtitleEntity
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.database.mobile.PairedDeviceEntity
import com.movifi.core.database.mobile.PlaybackHistoryEntity
import com.movifi.core.database.tv.CacheChunkEntity
import com.movifi.core.database.tv.CacheSessionEntity
import com.movifi.core.database.tv.PairedServerEntity
import com.movifi.core.database.tv.ResumeStateEntity
import com.movifi.core.database.tv.TvDatabase
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.TrackType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DatabaseTests {

    private lateinit var mobileDb: MobileDatabase
    private lateinit var tvDb: TvDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        mobileDb = Room.inMemoryDatabaseBuilder(context, MobileDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tvDb = Room.inMemoryDatabaseBuilder(context, TvDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        mobileDb.close()
        tvDb.close()
    }

    @Test
    fun `mobile database stores 20 GiB movie with multi-audio tracks and cascades delete`() = runTest {
        val twentyGiB = 20L * 1024L * 1024L * 1024L
        val item = MediaItem(
            mediaId = "movie_4k_01",
            contentUri = "content://docs/movie_4k_01",
            displayName = "Demo.4K.HEVC.mkv",
            title = "Demo 4K",
            fileSizeBytes = twentyGiB,
            mimeType = "video/x-matroska",
            containerFormat = ContainerFormat.MKV,
            durationMs = 7_500_000L,
            lastModifiedEpochMs = 1_764_000_000_000L,
            etag = "movie_4k_01-21474836480-1764000000000",
            addedAtEpochMs = 1_764_000_000_000L
        )
        val tracks = listOf(
            MediaTrackInfo(
                trackId = "movie_4k_01:VIDEO:0",
                mediaId = "movie_4k_01",
                trackIndex = 0,
                trackType = TrackType.VIDEO,
                codec = "HEVC",
                mimeType = "video/hevc",
                width = 3840,
                height = 2160,
                frameRate = 23.976f,
                bitDepth = 8,
                isDefault = true
            ),
            MediaTrackInfo(
                trackId = "movie_4k_01:AUDIO:1",
                mediaId = "movie_4k_01",
                trackIndex = 1,
                trackType = TrackType.AUDIO,
                codec = "EAC3",
                mimeType = "audio/eac3",
                language = "eng",
                channelCount = 6,
                sampleRateHz = 48000,
                isDefault = true
            )
        )

        mobileDb.libraryDao().replaceMediaAndTracks(item.toEntity(), tracks.map { it.toEntity() })
        val loaded = mobileDb.libraryDao().getMediaWithDetails("movie_4k_01")?.toDomain()
        assertNotNull(loaded)
        assertEquals(twentyGiB, loaded.fileSizeBytes)
        assertEquals(2, loaded.tracks.size)

        mobileDb.libraryDao().deleteMediaItem("movie_4k_01")
        assertNull(mobileDb.libraryDao().getMediaWithDetails("movie_4k_01"))
    }

    @Test
    fun `mobile pairing DAO revokes devices cleanly`() = runTest {
        mobileDb.pairingDao().upsertDevice(
            PairedDeviceEntity(
                deviceId = "tv-01",
                deviceName = "Living Room TV",
                sessionTokenHash = "hash-abc",
                pairedAtEpochMs = 1000L,
                lastSeenEpochMs = 2000L,
                isRevoked = false
            )
        )
        assertNotNull(mobileDb.pairingDao().findActiveDeviceByTokenHash("hash-abc"))
        mobileDb.pairingDao().revokeDevice("tv-01")
        assertNull(mobileDb.pairingDao().findActiveDeviceByTokenHash("hash-abc"))
        assertEquals(0, mobileDb.pairingDao().observeActiveDevices().first().size)
    }

    @Test
    fun `tv database tracks cache chunks with 64-bit offsets and totals`() = runTest {
        val cacheKey = "srv1:movie_4k_01"
        val twentyGiB = 20L * 1024L * 1024L * 1024L
        tvDb.cacheDao().upsertSession(
            CacheSessionEntity(
                cacheKey = cacheKey,
                serverId = "srv1",
                mediaId = "movie_4k_01",
                etag = "etag-1",
                totalFileBytes = twentyGiB,
                chunkSizeBytes = 8_388_608,
                totalChunks = 2560,
                lastAccessedEpochMs = 1000L
            )
        )
        tvDb.cacheDao().upsertChunk(
            CacheChunkEntity(
                chunkPk = "$cacheKey:2000",
                cacheKey = cacheKey,
                chunkIndex = 2000,
                byteOffset = 2000L * 8_388_608L,
                expectedBytes = 8_388_608,
                downloadedBytes = 8_388_608,
                state = "COMPLETE",
                crc32 = 0x12345678L,
                lastReadEpochMs = 2000L,
                consumedAtEpochMs = null
            )
        )

        assertEquals(8_388_608L, tvDb.cacheDao().totalCachedBytes())
        val chunks = tvDb.cacheDao().getChunksForSession(cacheKey)
        assertEquals(1, chunks.size)
        assertEquals(16_777_216_000L, chunks.first().byteOffset)
    }

    @Test
    fun `mobile database stores external subtitles, playback history, and prunes diagnostics`() = runTest {
        val item = MediaItem(
            mediaId = "movie_sub_01",
            contentUri = "content://docs/movie_sub_01",
            displayName = "Movie.mkv",
            title = "Movie",
            fileSizeBytes = 1_000_000_000L,
            mimeType = "video/x-matroska",
            containerFormat = ContainerFormat.MKV,
            durationMs = 5_400_000L,
            lastModifiedEpochMs = 1_764_000_000_000L,
            etag = "etag-sub",
            addedAtEpochMs = 1_764_000_000_000L
        )
        mobileDb.libraryDao().upsertMediaItem(item.toEntity())
        mobileDb.libraryDao().upsertExternalSubtitle(
            ExternalSubtitleEntity(
                subtitleId = "sub-1",
                mediaId = item.mediaId,
                contentUri = "content://docs/movie_sub_01.srt",
                fileName = "movie_sub_01.srt",
                format = "SRT",
                language = "eng",
                fileSizeBytes = 42_000L
            )
        )
        mobileDb.libraryDao().upsertPlaybackHistory(
            PlaybackHistoryEntity(
                mediaId = item.mediaId,
                lastPositionMs = 1_234_567L,
                durationMs = item.durationMs,
                completed = false,
                lastWatchedEpochMs = 5_000L,
                lastDeviceId = "tv-01"
            )
        )

        val loaded = mobileDb.libraryDao().getMediaWithDetails(item.mediaId)?.toDomain()
        assertNotNull(loaded)
        assertEquals(1, loaded.externalSubtitles.size)
        assertEquals("eng", loaded.externalSubtitles.first().language)
        assertEquals(1, mobileDb.libraryDao().observeRecentHistory(limit = 5).first().size)

        repeat(5) { idx ->
            mobileDb.diagnosticsDao().insertEvent(
                DiagnosticEventEntity(
                    timestampEpochMs = 1000L + idx,
                    severity = "INFO",
                    category = "HTTP_RANGE",
                    message = "event-$idx"
                )
            )
        }
        mobileDb.diagnosticsDao().pruneOldEvents(maxRows = 2)
        val remaining = mobileDb.diagnosticsDao().observeRecentEvents(limit = 10).first()
        assertEquals(2, remaining.size)
        assertEquals("event-4", remaining.first().message)
    }

    @Test
    fun `tv database stores paired servers and resume states`() = runTest {
        tvDb.pairingDao().upsertServer(
            PairedServerEntity(
                serverId = "srv-1",
                serverName = "Pixel Phone",
                lastHostIp = "192.168.43.1",
                lastPort = 8765,
                sessionToken = "tok-secret",
                pairedAtEpochMs = 1000L,
                lastConnectedEpochMs = 2000L
            )
        )
        assertNotNull(tvDb.pairingDao().getServer("srv-1"))
        assertEquals(1, tvDb.pairingDao().observeServers().first().size)

        tvDb.resumeDao().upsertResumeState(
            ResumeStateEntity(
                mediaId = "movie_4k_01",
                serverId = "srv-1",
                positionMs = 3_600_000L,
                durationMs = 7_200_000L,
                playbackSpeed = 1.25f,
                preferredAudioTrackId = "movie_4k_01:AUDIO:1",
                preferredSubtitleTrackId = "sub-1",
                audioDelayMs = -150L,
                subtitleDelayMs = 200L,
                aspectRatioMode = "FIT",
                preferredEngine = "MEDIA3",
                updatedAtEpochMs = 3000L
            )
        )
        val resume = tvDb.resumeDao().observeResumeState("movie_4k_01").first()
        assertNotNull(resume)
        assertEquals(1.25f, resume.playbackSpeed)
        assertEquals(-150L, resume.audioDelayMs)
    }

    @Test
    fun `exported v1 Room schemas create valid MobileDatabase and TvDatabase instances`() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val mobileHelper = MigrationTestHelper(instrumentation, MobileDatabase::class.java)
        mobileHelper.createDatabase("migration_test_mobile.db", 1).use { db ->
            assertEquals(1, db.version)
        }

        val tvHelper = MigrationTestHelper(instrumentation, TvDatabase::class.java)
        tvHelper.createDatabase("migration_test_tv.db", 1).use { db ->
            assertEquals(1, db.version)
            db.execSQL(
                """
                INSERT INTO cache_sessions
                (cache_key, server_id, media_id, etag, total_file_bytes, chunk_size_bytes, total_chunks, last_accessed_epoch_ms)
                VALUES ('srv1:m1', 'srv1', 'm1', 'etag1', 21474836480, 8388608, 2560, 1000)
                """.trimIndent()
            )
        }
        tvHelper.runMigrationsAndValidate("migration_test_tv.db", 2, true, TvDatabase.MIGRATION_1_2).use { migrated ->
            assertEquals(2, migrated.version)
            migrated.query("SELECT cache_mode, location_id FROM cache_sessions WHERE cache_key = 'srv1:m1'").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals("PERSISTENT", cursor.getString(0))
                assertEquals("internal", cursor.getString(1))
            }
        }
    }

    @Test
    fun `DataStore preferences stores persist separate TV and Mobile settings`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tvStore = TvBufferPreferencesStore(context)
        val mobileStore = MobileStreamingPreferencesStore(context)

        val updatedTv = tvStore.update { current ->
            current.copy(
                strategy = com.movifi.core.model.BufferStrategy.CUSTOM,
                httpChunkConfig = com.movifi.core.model.HttpChunkConfig(chunkSizeBytes = 4 * 1024 * 1024, maxConcurrentDownloads = 3),
                playbackDurations = com.movifi.core.model.PlaybackBufferDurations(
                    initialBufferMs = 3_000L,
                    forwardBufferMs = 50_000L,
                    backBufferMs = 20_000L,
                    rebufferResumeMs = 5_000L
                ),
                diskCache = com.movifi.core.model.DiskCacheAllocation(
                    maxDiskCacheBytes = 512L * 1024L * 1024L,
                    cacheMode = com.movifi.core.model.CacheMode.TEMPORARY,
                    cacheLocationId = "external_primary"
                )
            )
        }
        val reloadedTv = TvBufferPreferencesStore(context).current()
        assertEquals(updatedTv, reloadedTv)
        assertEquals(4 * 1024 * 1024, reloadedTv.httpChunkConfig.chunkSizeBytes)
        assertEquals(50_000L, reloadedTv.playbackDurations.forwardBufferMs)
        assertEquals(com.movifi.core.model.CacheMode.TEMPORARY, reloadedTv.diskCache.cacheMode)

        val updatedMobile = mobileStore.update { current ->
            current.copy(
                streamReadBufferBytes = 512 * 1024,
                throttleOnSevereThermal = false,
                lowBatteryThresholdPercent = 20
            )
        }
        val reloadedMobile = MobileStreamingPreferencesStore(context).current()
        assertEquals(updatedMobile, reloadedMobile)
        assertEquals(512 * 1024, reloadedMobile.streamReadBufferBytes)
        assertEquals(20, reloadedMobile.lowBatteryThresholdPercent)

        tvStore.resetToDefault()
        mobileStore.resetToDefault()
    }
}
