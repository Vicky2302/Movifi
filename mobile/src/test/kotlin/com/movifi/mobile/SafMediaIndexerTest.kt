package com.movifi.mobile

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.database.mobile.MobileDatabase
import com.movifi.core.database.mobile.PairedDeviceEntity
import com.movifi.core.database.mobile.PlaybackHistoryEntity
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.TrackType
import com.movifi.core.protocol.SecurityTokens
import com.movifi.mobile.library.LibraryScanState
import com.movifi.mobile.library.MediaMetadataProber
import com.movifi.mobile.library.PermissionGrantResult
import com.movifi.mobile.library.ProbedMediaMetadata
import com.movifi.mobile.library.SafMediaIndexer
import com.movifi.mobile.library.SafPermissionStore
import com.movifi.mobile.server.RoomMediaCatalogProvider
import com.movifi.mobile.server.RoomSessionTokenValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SafMediaIndexerTest {

    private lateinit var context: Context
    private lateinit var database: MobileDatabase
    private lateinit var fakeProvider: FakeDocumentsProvider
    private lateinit var permissionStore: InMemoryPermissionStore
    private lateinit var prober: CountingMetadataProber
    private lateinit var tempFile: File

    private val authority = "com.movifi.test.documents"
    private val treeRootDocId = "primary:Movies"
    private val treeUri: Uri = DocumentsContract.buildTreeDocumentUri(authority, treeRootDocId)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, MobileDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        tempFile = File.createTempFile("movifi_idx_test", ".mkv", context.cacheDir)
        tempFile.writeBytes(ByteArray(1024) { 0x2A })

        fakeProvider = FakeDocumentsProvider().apply {
            sharedTempFile = tempFile
        }
        val providerInfo = android.content.pm.ProviderInfo().apply {
            this.authority = this@SafMediaIndexerTest.authority
        }
        fakeProvider.attachInfo(context, providerInfo)
        ShadowContentResolver.registerProviderInternal(authority, fakeProvider)

        permissionStore = InMemoryPermissionStore()
        prober = CountingMetadataProber()
    }

    @After
    fun tearDown() {
        database.close()
        tempFile.delete()
    }

    @Test
    fun `indexes folder recursively avoids duplicates and links sidecar subtitles`() = runTest {
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/Action", "Action", DocumentsContract.Document.MIME_TYPE_DIR, 0L, 100L),
            DocRow("primary:Movies/readme.txt", "readme.txt", "text/plain", 50L, 100L),
            DocRow("primary:Movies/Inception.2010.2160p.mkv", "Inception.2010.2160p.mkv", "application/octet-stream", 10_000_000_000L, 1000L),
            DocRow("primary:Movies/Inception.2010.2160p.eng.srt", "Inception.2010.2160p.eng.srt", "application/x-subrip", 12_000L, 1000L)
        )
        fakeProvider.childrenByParent["primary:Movies/Action"] = listOf(
            DocRow("primary:Movies/Action/Matrix.mp4", "Matrix.mp4", "video/mp4", 4_000_000_000L, 2000L)
        )
        fakeProvider.accessibleDocIds.addAll(
            listOf("primary:Movies/Inception.2010.2160p.mkv", "primary:Movies/Action/Matrix.mp4")
        )

        val indexer = createIndexer()
        val firstScan = indexer.indexSelectedFolder(treeUri)
        val completed1 = assertIs<LibraryScanState.Completed>(firstScan)
        assertEquals(2, completed1.discoveredCount)
        assertEquals(2, completed1.upsertedCount)
        assertEquals(1, permissionStore.getPersistedReadTreeUris().size)

        val stored = database.libraryDao().getAllMediaWithDetails()
        assertEquals(2, stored.size)
        val inception = stored.first { it.item.displayName.contains("Inception") }
        assertEquals("Inception 2010 2160p", inception.item.title)
        assertEquals(10_000_000_000L, inception.item.fileSizeBytes)
        assertEquals(1, inception.externalSubtitles.size)
        assertEquals("eng", inception.externalSubtitles.first().language)
        assertEquals(2, inception.tracks.size)
        assertEquals(2, prober.probeCalls)

        // Second scan of identical folder must not create duplicates or re-probe unchanged items
        val secondScan = indexer.indexSelectedFolder(treeUri)
        val completed2 = assertIs<LibraryScanState.Completed>(secondScan)
        assertEquals(2, completed2.discoveredCount)
        assertEquals(0, completed2.upsertedCount)
        assertEquals(2, database.libraryDao().getAllMediaWithDetails().size)
        assertEquals(2, prober.probeCalls)
    }

    @Test
    fun `rescan updates modified files and marks deleted files unavailable without breaking history`() = runTest {
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/MovieA.mkv", "MovieA.mkv", "video/x-matroska", 1_000_000L, 100L),
            DocRow("primary:Movies/MovieB.mp4", "MovieB.mp4", "video/mp4", 2_000_000L, 100L)
        )
        fakeProvider.accessibleDocIds.addAll(listOf("primary:Movies/MovieA.mkv", "primary:Movies/MovieB.mp4"))

        val indexer = createIndexer()
        indexer.indexSelectedFolder(treeUri)

        val movieA = database.libraryDao().getAllMediaWithDetails().first { it.item.displayName == "MovieA.mkv" }
        database.libraryDao().upsertPlaybackHistory(
            PlaybackHistoryEntity(
                mediaId = movieA.item.mediaId,
                lastPositionMs = 45_000L,
                durationMs = 120_000L,
                completed = false,
                lastWatchedEpochMs = 5_000L,
                lastDeviceId = "tv-1"
            )
        )

        // Delete MovieA and modify MovieB
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/MovieB.mp4", "MovieB.mp4", "video/mp4", 2_500_000L, 200L)
        )
        fakeProvider.accessibleDocIds.remove("primary:Movies/MovieA.mkv")

        val rescan = assertIs<LibraryScanState.Completed>(indexer.rescanAllFolders())
        assertEquals(1, rescan.discoveredCount)
        assertEquals(1, rescan.upsertedCount) // MovieB re-probed
        assertEquals(1, rescan.unavailableCount) // MovieA marked unavailable

        val updatedA = database.libraryDao().getMediaWithDetails(movieA.item.mediaId)!!
        assertFalse(updatedA.item.isAvailable)
        assertEquals(1, database.libraryDao().observeRecentHistory(10).first().size)

        val catalog = RoomMediaCatalogProvider(database.libraryDao())
        val available = catalog.listAvailableMedia()
        assertEquals(1, available.size)
        assertEquals("MovieB.mp4", available.first().displayName)
    }

    @Test
    fun `handles SAF permission revocation cleanly and logs diagnostic event`() = runTest {
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/MovieA.mkv", "MovieA.mkv", "video/x-matroska", 1_000_000L, 100L)
        )
        fakeProvider.accessibleDocIds.add("primary:Movies/MovieA.mkv")

        val indexer = createIndexer()
        indexer.indexSelectedFolder(treeUri)

        // Revoke permission at ContentProvider level
        fakeProvider.throwSecurityExceptionOnQuery = true
        val rescan = assertIs<LibraryScanState.Completed>(indexer.rescanAllFolders())
        assertEquals(listOf(treeUri.toString()), rescan.revokedTreeUris)
        assertEquals(1, rescan.unavailableCount)

        val events = database.diagnosticsDao().observeRecentEvents(10).first()
        assertTrue(events.any { it.category == "AUTH" && it.severity == "ERROR" })

        // Verify RoomSessionTokenValidator checks SHA-256 hash & revocation cleanly
        val rawToken = SecurityTokens.generateSessionToken()
        database.pairingDao().upsertDevice(
            PairedDeviceEntity(
                deviceId = "tv-1",
                deviceName = "Living Room TV",
                sessionTokenHash = SecurityTokens.sha256Hex(rawToken),
                pairedAtEpochMs = 100L,
                lastSeenEpochMs = 100L,
                isRevoked = false
            )
        )
        val validator = RoomSessionTokenValidator(database.pairingDao())
        assertNotNull(validator.validateToken(rawToken))
        database.pairingDao().revokeDevice("tv-1")
        assertNull(validator.validateToken(rawToken))
    }

    @Test
    fun `handles permission denial on folder selection`() = runTest {
        permissionStore.denyNext = true
        val indexer = createIndexer()
        val state = indexer.indexSelectedFolder(treeUri)
        val err = assertIs<LibraryScanState.Error>(state)
        assertTrue(err.permissionRevoked)
    }

    @Test
    fun `indexes large library batch asynchronously without duplicates`() = runTest {
        val entries = (1..250).map { i ->
            DocRow(
                docId = "primary:Movies/Movie_$i.mkv",
                displayName = "Movie_$i.mkv",
                mimeType = "video/x-matroska",
                sizeBytes = 1_500_000_000L + i,
                lastModifiedMs = 1000L + i
            )
        }
        fakeProvider.childrenByParent[treeRootDocId] = entries
        fakeProvider.accessibleDocIds.addAll(entries.map { it.docId })

        val indexer = createIndexer()
        val observedScanning = mutableListOf<LibraryScanState>()
        val collectJob = launch(Dispatchers.Unconfined) {
            indexer.scanState.collect { observedScanning += it }
        }

        val result = assertIs<LibraryScanState.Completed>(indexer.indexSelectedFolder(treeUri))
        assertEquals(250, result.discoveredCount)
        assertEquals(250, result.upsertedCount)
        assertEquals(250, database.libraryDao().getAllMediaWithDetails().size)
        assertTrue(observedScanning.any { it is LibraryScanState.Scanning })
        collectJob.cancel()
    }

    @Test
    fun `skips inaccessible documents listed by SAF cursor without marking them available`() = runTest {
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/Playable.mkv", "Playable.mkv", "video/x-matroska", 1_000_000L, 100L),
            DocRow("primary:Movies/Broken.mkv", "Broken.mkv", "video/x-matroska", 2_000_000L, 100L)
        )
        fakeProvider.accessibleDocIds.add("primary:Movies/Playable.mkv")
        // Broken.mkv is intentionally NOT in accessibleDocIds so openFile throws FileNotFoundException

        val indexer = createIndexer()
        val result = assertIs<LibraryScanState.Completed>(indexer.indexSelectedFolder(treeUri))
        assertEquals(2, result.discoveredCount)
        assertEquals(1, result.upsertedCount)

        val stored = database.libraryDao().getAllMediaWithDetails()
        assertEquals(1, stored.size)
        assertEquals("Playable.mkv", stored.first().item.displayName)
    }

    @Test
    fun `rescan marks unchanged-metadata item unavailable when file descriptor becomes inaccessible`() = runTest {
        fakeProvider.childrenByParent[treeRootDocId] = listOf(
            DocRow("primary:Movies/MovieA.mkv", "MovieA.mkv", "video/x-matroska", 1_000_000L, 100L)
        )
        fakeProvider.accessibleDocIds.add("primary:Movies/MovieA.mkv")

        val indexer = createIndexer()
        indexer.indexSelectedFolder(treeUri)
        assertEquals(1, RoomMediaCatalogProvider(database.libraryDao()).listAvailableMedia().size)

        // Keep cursor entry with identical size/mtime, but revoke file descriptor access
        fakeProvider.accessibleDocIds.remove("primary:Movies/MovieA.mkv")
        val rescan = assertIs<LibraryScanState.Completed>(indexer.rescanAllFolders())
        assertEquals(1, rescan.unavailableCount)
        assertEquals(0, RoomMediaCatalogProvider(database.libraryDao()).listAvailableMedia().size)
    }

    private fun createIndexer(): SafMediaIndexer {
        return SafMediaIndexer(
            contentResolver = context.contentResolver,
            libraryDao = database.libraryDao(),
            diagnosticsDao = database.diagnosticsDao(),
            permissionStore = permissionStore,
            metadataProber = prober,
            ioDispatcher = Dispatchers.IO
        )
    }

    private class InMemoryPermissionStore : SafPermissionStore {
        private val persisted = linkedSetOf<Uri>()
        var denyNext = false

        override fun takeReadPermission(treeUri: Uri): PermissionGrantResult {
            if (denyNext) {
                denyNext = false
                return PermissionGrantResult.Denied
            }
            persisted.add(treeUri)
            return PermissionGrantResult.Granted
        }

        override fun getPersistedReadTreeUris(): List<Uri> = persisted.toList()

        override fun hasPersistedReadPermission(treeUri: Uri): Boolean = treeUri in persisted

        override fun releaseReadPermission(treeUri: Uri) {
            persisted.remove(treeUri)
        }
    }

    private class CountingMetadataProber : MediaMetadataProber {
        var probeCalls = 0

        override suspend fun probe(
            uri: Uri,
            mediaId: String,
            displayName: String,
            mimeType: String
        ): ProbedMediaMetadata {
            probeCalls++
            return ProbedMediaMetadata(
                durationMs = 7_200_000L,
                tracks = listOf(
                    MediaTrackInfo(
                        trackId = "$mediaId:VIDEO:0",
                        mediaId = mediaId,
                        trackIndex = 0,
                        trackType = TrackType.VIDEO,
                        codec = "HEVC",
                        mimeType = "video/hevc",
                        width = 3840,
                        height = 2160,
                        hdrFormat = HdrFormat.SDR,
                        isDefault = true
                    ),
                    MediaTrackInfo(
                        trackId = "$mediaId:AUDIO:1",
                        mediaId = mediaId,
                        trackIndex = 1,
                        trackType = TrackType.AUDIO,
                        codec = "AAC",
                        mimeType = "audio/mp4a-latm",
                        language = "eng",
                        channelCount = 2,
                        sampleRateHz = 48000,
                        isDefault = true
                    )
                )
            )
        }
    }

    private data class DocRow(
        val docId: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    private class FakeDocumentsProvider : ContentProvider() {
        val childrenByParent = mutableMapOf<String, List<DocRow>>()
        val accessibleDocIds = mutableSetOf<String>()
        var throwSecurityExceptionOnQuery = false
        lateinit var sharedTempFile: File

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            if (throwSecurityExceptionOnQuery) {
                throw SecurityException("SAF tree permission revoked")
            }
            val segments = uri.pathSegments
            val childrenIdx = segments.indexOf("children")
            val parentDocId = if (childrenIdx > 0) segments[childrenIdx - 1] else ""
            val rows = childrenByParent[parentDocId].orEmpty()

            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            return MatrixCursor(cols).apply {
                for (row in rows) {
                    addRow(arrayOf<Any>(row.docId, row.displayName, row.mimeType, row.sizeBytes, row.lastModifiedMs))
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = DocumentsContract.getDocumentId(uri)
            if (docId !in accessibleDocIds) {
                throw FileNotFoundException("No such document: $docId")
            }
            return ParcelFileDescriptor.open(sharedTempFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
