package com.movifi.core.server

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.MediaItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SafRandomAccessMediaSourceTest {

    private lateinit var tempFile: File
    private lateinit var context: Context
    private val payload = ByteArray(100_000) { idx -> ((idx * 13 + 7) and 0xFF).toByte() }

    private val authority = "com.movifi.test.safprovider"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempFile = File.createTempFile("movifi_saf_test", ".mkv", context.cacheDir)
        tempFile.writeBytes(payload)

        val provider = TestSafProvider(tempFile)
        val info = android.content.pm.ProviderInfo().apply {
            this.authority = this@SafRandomAccessMediaSourceTest.authority
        }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private class TestSafProvider(private val file: File) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null

        override fun getType(uri: Uri): String = "video/x-matroska"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            return when (uri.lastPathSegment) {
                "video.mkv" -> ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                "revoked.mkv" -> throw SecurityException("Permission revoked by user")
                else -> throw FileNotFoundException("Missing file: $uri")
            }
        }
    }

    @After
    fun tearDown() {
        tempFile.delete()
    }

    @Test
    fun `opens seekable ParcelFileDescriptor and performs concurrent positional reads`() = runTest {
        val factory = SafMediaSourceFactory(
            contentResolver = context.contentResolver,
            seekabilityProber = FdSeekabilityProber { true }
        )
        val item = testMediaItem("content://$authority/video.mkv")
        val result = factory.openMediaSource(item)
        val ready = assertIs<MediaSourceOpenResult.Ready>(result)

        ready.source.use { source ->
            assertTrue(source.isSeekable)
            assertEquals(payload.size.toLong(), source.contentLength)

            val slices = listOf(0 to 4096, 32_768 to 8192, 95_000 to 5000)
            slices.map { (pos, len) ->
                async {
                    val buf = ByteArray(len)
                    val read = source.readAt(pos.toLong(), buf, 0, len)
                    assertEquals(len, read)
                    assertContentEquals(payload.copyOfRange(pos, pos + len), buf)
                }
            }.awaitAll()
        }
    }

    @Test
    fun `non-seekable file descriptor falls back to SequentialStreamMediaSource`() = runTest {
        val factory = SafMediaSourceFactory(
            contentResolver = context.contentResolver,
            seekabilityProber = FdSeekabilityProber { false }
        )
        val item = testMediaItem("content://$authority/video.mkv")
        val result = factory.openMediaSource(item)
        val ready = assertIs<MediaSourceOpenResult.Ready>(result)

        ready.source.use { source ->
            assertFalse(source.isSeekable)
            val streamBytes = source.openSequentialStream().use { it.readBytes() }
            assertContentEquals(payload, streamBytes)
        }
    }

    @Test
    fun `maps SecurityException FileNotFoundException and rejects file scheme URIs`() = runTest {
        val factory = SafMediaSourceFactory(context.contentResolver)

        val denied = factory.openMediaSource(testMediaItem("content://$authority/revoked.mkv"))
        assertIs<MediaSourceOpenResult.PermissionDenied>(denied)

        val missing = factory.openMediaSource(testMediaItem("content://$authority/missing.mkv"))
        assertIs<MediaSourceOpenResult.NotFound>(missing)

        val fileScheme = factory.openMediaSource(testMediaItem("file://${tempFile.absolutePath}"))
        val err = assertIs<MediaSourceOpenResult.Error>(fileScheme)
        assertTrue(err.message.contains("Unsupported URI scheme"))
    }

    private fun testMediaItem(uri: String) = MediaItem(
        mediaId = "vid_saf_001",
        contentUri = uri,
        displayName = "video.mkv",
        title = "video",
        fileSizeBytes = payload.size.toLong(),
        mimeType = "video/x-matroska",
        containerFormat = ContainerFormat.MKV,
        durationMs = 10_000L,
        lastModifiedEpochMs = 1_700_000_000_000L,
        etag = "etag-saf",
        addedAtEpochMs = 1_700_000_000_000L
    )
}
