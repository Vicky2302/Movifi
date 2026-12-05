package com.movifi.mobile.library

import android.content.ContentResolver
import android.content.Intent
import android.database.Cursor
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.movifi.core.database.mobile.ExternalSubtitleEntity
import com.movifi.core.database.mobile.MediaItemEntity
import com.movifi.core.database.mobile.MediaTrackEntity
import com.movifi.core.database.mobile.MobileDiagnosticsDao
import com.movifi.core.database.mobile.MobileLibraryDao
import com.movifi.core.database.mobile.DiagnosticEventEntity
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.DiagnosticCategory
import com.movifi.core.model.DiagnosticSeverity
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.SubtitleFormat
import com.movifi.core.model.TrackType
import com.movifi.core.protocol.SecurityTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

sealed interface PermissionGrantResult {
    data object Granted : PermissionGrantResult
    data object NotPersistable : PermissionGrantResult
    data object Denied : PermissionGrantResult
}

interface SafPermissionStore {
    fun takeReadPermission(treeUri: Uri): PermissionGrantResult
    fun getPersistedReadTreeUris(): List<Uri>
    fun hasPersistedReadPermission(treeUri: Uri): Boolean
    fun releaseReadPermission(treeUri: Uri)
}

class AndroidSafPermissionStore(
    private val contentResolver: ContentResolver
) : SafPermissionStore {

    override fun takeReadPermission(treeUri: Uri): PermissionGrantResult {
        return try {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            PermissionGrantResult.Granted
        } catch (_: SecurityException) {
            // Check if transient read access exists even if provider did not allow persisting
            if (hasPersistedReadPermission(treeUri)) {
                PermissionGrantResult.Granted
            } else {
                PermissionGrantResult.NotPersistable
            }
        } catch (_: IllegalArgumentException) {
            PermissionGrantResult.Denied
        }
    }

    override fun getPersistedReadTreeUris(): List<Uri> {
        return contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri }
    }

    override fun hasPersistedReadPermission(treeUri: Uri): Boolean {
        val target = treeUri.toString()
        return contentResolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.toString() == target
        }
    }

    override fun releaseReadPermission(treeUri: Uri) {
        runCatching {
            contentResolver.releasePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }
}

data class ProbedMediaMetadata(
    val durationMs: Long,
    val tracks: List<MediaTrackInfo>
)

interface MediaMetadataProber {
    suspend fun probe(uri: Uri, mediaId: String, displayName: String, mimeType: String): ProbedMediaMetadata
}

class AndroidMediaMetadataProber(
    private val contentResolver: ContentResolver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : MediaMetadataProber {

    override suspend fun probe(
        uri: Uri,
        mediaId: String,
        displayName: String,
        mimeType: String
    ): ProbedMediaMetadata = withContext(ioDispatcher) {
        var durationMs = 0L
        val tracks = mutableListOf<MediaTrackInfo>()

        val extractor = MediaExtractor()
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
                val trackCount = extractor.trackCount
                for (index in 0 until trackCount) {
                    currentCoroutineContext().ensureActive()
                    val format = extractor.getTrackFormat(index)
                    val trackMime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    val trackDurationUs = format.getLongOrNull(MediaFormat.KEY_DURATION) ?: 0L
                    if (trackDurationUs > 0L) {
                        durationMs = maxOf(durationMs, trackDurationUs / 1000L)
                    }

                    val trackType = when {
                        trackMime.startsWith("video/") -> TrackType.VIDEO
                        trackMime.startsWith("audio/") -> TrackType.AUDIO
                        trackMime.startsWith("text/") || trackMime.startsWith("application/") -> TrackType.SUBTITLE
                        else -> continue
                    }
                    val language = format.getStringOrNull(MediaFormat.KEY_LANGUAGE)
                        ?.takeIf { it.isNotBlank() && it != "und" }
                    val codec = SafMediaIndexer.normalizeCodecName(trackMime)
                    val profile = format.getIntOrNull(MediaFormat.KEY_PROFILE)
                    val level = format.getIntOrNull(MediaFormat.KEY_LEVEL)
                    val hdrFormat = if (trackType == TrackType.VIDEO) {
                        detectHdrFormat(format, trackMime, profile)
                    } else {
                        null
                    }
                    val bitDepth = if (trackType == TrackType.VIDEO) {
                        inferVideoBitDepth(trackMime, profile, hdrFormat)
                    } else {
                        null
                    }
                    val isDefault = format.getIntOrNull(MediaFormat.KEY_IS_DEFAULT)?.let { it != 0 } ?: (index == 0)

                    tracks += MediaTrackInfo(
                        trackId = "$mediaId:${trackType.name}:$index",
                        mediaId = mediaId,
                        trackIndex = index,
                        trackType = trackType,
                        codec = codec,
                        mimeType = trackMime,
                        language = language,
                        width = if (trackType == TrackType.VIDEO) format.getIntOrNull(MediaFormat.KEY_WIDTH) else null,
                        height = if (trackType == TrackType.VIDEO) format.getIntOrNull(MediaFormat.KEY_HEIGHT) else null,
                        frameRate = if (trackType == TrackType.VIDEO) format.getFloatOrNull(MediaFormat.KEY_FRAME_RATE) else null,
                        profile = profile,
                        level = level,
                        bitDepth = bitDepth,
                        hdrFormat = hdrFormat,
                        channelCount = if (trackType == TrackType.AUDIO) format.getIntOrNull(MediaFormat.KEY_CHANNEL_COUNT) else null,
                        sampleRateHz = if (trackType == TrackType.AUDIO) format.getIntOrNull(MediaFormat.KEY_SAMPLE_RATE) else null,
                        bitrateBps = format.getIntOrNull(MediaFormat.KEY_BIT_RATE)?.toLong(),
                        isDefault = isDefault
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Unsupported containers (e.g. certain MKV/AVI tracks on older extractors) fall back cleanly.
        } finally {
            runCatching { extractor.release() }
        }

        val isMatroska = mimeType.contains("matroska", ignoreCase = true) ||
            mimeType.contains("webm", ignoreCase = true) ||
            displayName.endsWith(".mkv", ignoreCase = true) ||
            displayName.endsWith(".webm", ignoreCase = true)
        val finalTracks = if (isMatroska) {
            val mkvHeader = runCatching {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    MkvTrackHeaderParser.parse(pfd, mediaId)
                }
            }.getOrNull()
            if (mkvHeader != null) {
                if (durationMs <= 0L && mkvHeader.durationMs > 0L) {
                    durationMs = mkvHeader.durationMs
                }
                if (mkvHeader.tracks.isNotEmpty()) {
                    mergeMkvAndExtractorTracks(mediaId, mkvHeader.tracks, tracks)
                } else {
                    tracks
                }
            } else {
                tracks
            }
        } else {
            tracks
        }

        if (durationMs <= 0L) {
            val retriever = MediaMetadataRetriever()
            try {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    retriever.setDataSource(pfd.fileDescriptor)
                    val rawDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    durationMs = rawDuration?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                durationMs = 0L
            } finally {
                runCatching { retriever.release() }
            }
        }

        ProbedMediaMetadata(durationMs = durationMs, tracks = finalTracks)
    }

    private fun MediaFormat.getIntOrNull(key: String): Int? =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    private fun MediaFormat.getLongOrNull(key: String): Long? =
        if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null

    private fun MediaFormat.getFloatOrNull(key: String): Float? =
        if (containsKey(key)) {
            runCatching { getFloat(key) }.getOrNull()
                ?: runCatching { getInteger(key).toFloat() }.getOrNull()
        } else {
            null
        }

    private fun MediaFormat.getStringOrNull(key: String): String? =
        if (containsKey(key)) runCatching { getString(key) }.getOrNull() else null

    companion object {
        private fun getFormatIntOrNull(format: MediaFormat, key: String): Int? =
            if (format.containsKey(key)) runCatching { format.getInteger(key) }.getOrNull() else null

        internal fun detectHdrFormat(
            format: MediaFormat,
            trackMime: String,
            profile: Int?
        ): HdrFormat {
            if (trackMime.equals("video/dolby-vision", ignoreCase = true)) {
                return HdrFormat.DOLBY_VISION
            }
            val colorTransfer = getFormatIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
            if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084) {
                return HdrFormat.HDR10
            }
            if (colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
                return HdrFormat.HLG
            }
            if (format.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO) ||
                format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
            ) {
                return HdrFormat.HDR10
            }
            if (trackMime.equals("video/hevc", ignoreCase = true) && profile != null) {
                if (profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                ) {
                    return HdrFormat.HDR10
                }
            }
            return HdrFormat.SDR
        }

        internal fun inferVideoBitDepth(
            trackMime: String,
            profile: Int?,
            hdrFormat: HdrFormat?
        ): Int {
            if (hdrFormat != null && hdrFormat != HdrFormat.SDR && hdrFormat != HdrFormat.UNKNOWN) {
                return 10
            }
            if (trackMime.equals("video/hevc", ignoreCase = true) &&
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            ) {
                return 10
            }
            return 8
        }

        internal fun mergeMkvAndExtractorTracks(
            mediaId: String,
            mkvTracks: List<MediaTrackInfo>,
            extractorTracks: List<MediaTrackInfo>
        ): List<MediaTrackInfo> {
            val remainingExtractor = extractorTracks.toMutableList()
            val merged = mutableListOf<MediaTrackInfo>()

            for ((index, mkv) in mkvTracks.withIndex()) {
                val matchIdx = findMatchingExtractorTrack(mkv, remainingExtractor)
                val ex = if (matchIdx >= 0) remainingExtractor.removeAt(matchIdx) else null
                val hdr = when {
                    ex?.hdrFormat != null && ex.hdrFormat != HdrFormat.SDR && ex.hdrFormat != HdrFormat.UNKNOWN -> ex.hdrFormat
                    mkv.hdrFormat != null && mkv.hdrFormat != HdrFormat.SDR -> mkv.hdrFormat
                    else -> ex?.hdrFormat ?: mkv.hdrFormat
                }
                val mkvBits = mkv.bitDepth
                val exBits = ex?.bitDepth
                val bitDepth = when {
                    mkvBits != null && mkvBits >= 10 -> mkvBits
                    exBits != null && exBits >= 10 -> exBits
                    hdr != null && hdr != HdrFormat.SDR && hdr != HdrFormat.UNKNOWN -> 10
                    else -> mkvBits ?: exBits
                }
                merged += MediaTrackInfo(
                    trackId = "$mediaId:${mkv.trackType.name}:$index",
                    mediaId = mediaId,
                    trackIndex = index,
                    trackType = mkv.trackType,
                    codec = mkv.codec.ifBlank { ex?.codec ?: "UNKNOWN" },
                    mimeType = mkv.mimeType.ifBlank { ex?.mimeType ?: "application/octet-stream" },
                    language = mkv.language ?: ex?.language,
                    label = mkv.label ?: ex?.label,
                    width = ex?.width ?: mkv.width,
                    height = ex?.height ?: mkv.height,
                    frameRate = ex?.frameRate ?: mkv.frameRate,
                    profile = ex?.profile ?: mkv.profile,
                    level = ex?.level ?: mkv.level,
                    bitDepth = bitDepth,
                    hdrFormat = hdr,
                    channelCount = ex?.channelCount ?: mkv.channelCount,
                    sampleRateHz = ex?.sampleRateHz ?: mkv.sampleRateHz,
                    bitrateBps = ex?.bitrateBps ?: mkv.bitrateBps,
                    isDefault = mkv.isDefault
                )
            }

            for (extra in remainingExtractor) {
                val idx = merged.size
                merged += extra.copy(
                    trackId = "$mediaId:${extra.trackType.name}:$idx",
                    trackIndex = idx
                )
            }
            return merged
        }

        private fun findMatchingExtractorTrack(
            mkv: MediaTrackInfo,
            candidates: List<MediaTrackInfo>
        ): Int {
            val exactLang = candidates.indexOfFirst { ex ->
                ex.trackType == mkv.trackType &&
                    baseCodec(ex.codec) == baseCodec(mkv.codec) &&
                    !mkv.language.isNullOrBlank() &&
                    ex.language.equals(mkv.language, ignoreCase = true)
            }
            if (exactLang >= 0) return exactLang
            return candidates.indexOfFirst { ex ->
                ex.trackType == mkv.trackType &&
                    baseCodec(ex.codec) == baseCodec(mkv.codec)
            }
        }

        private fun baseCodec(codec: String): String = codec.substringBefore('-').uppercase(Locale.ROOT)
    }
}

sealed interface LibraryScanState {
    data object Idle : LibraryScanState
    data class Scanning(
        val currentFolder: String,
        val filesDiscovered: Int,
        val filesIndexed: Int
    ) : LibraryScanState

    data class Completed(
        val discoveredCount: Int,
        val upsertedCount: Int,
        val unavailableCount: Int,
        val revokedTreeUris: List<String>,
        val completedAtEpochMs: Long
    ) : LibraryScanState

    data class Error(
        val message: String,
        val permissionRevoked: Boolean = false
    ) : LibraryScanState
}

/**
 * Indexes SAF document tree folders into [MobileLibraryDao] using Kotlin Coroutines and Flow.
 *
 * Uses [DocumentsContract] batch cursor queries on [Dispatchers.IO], derives deterministic IDs
 * from canonical SAF document URIs to prevent duplicates across rescans, detects deleted or
 * inaccessible files, and surfaces SAF permission revocation cleanly.
 */
class SafMediaIndexer(
    private val contentResolver: ContentResolver,
    private val libraryDao: MobileLibraryDao,
    private val diagnosticsDao: MobileDiagnosticsDao? = null,
    private val permissionStore: SafPermissionStore = AndroidSafPermissionStore(contentResolver),
    private val metadataProber: MediaMetadataProber = AndroidMediaMetadataProber(contentResolver),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val scanMutex = Mutex()
    private val _scanState = MutableStateFlow<LibraryScanState>(LibraryScanState.Idle)
    private val _persistedFolders = MutableStateFlow<List<Uri>>(emptyList())

    val scanState: StateFlow<LibraryScanState> = _scanState.asStateFlow()
    val persistedFolders: StateFlow<List<Uri>> = _persistedFolders.asStateFlow()

    suspend fun refreshPersistedFolders() {
        _persistedFolders.value = withContext(ioDispatcher) {
            permissionStore.getPersistedReadTreeUris()
        }
    }

    suspend fun indexSelectedFolder(treeUri: Uri): LibraryScanState = scanMutex.withLock {
        val grant = withContext(ioDispatcher) { permissionStore.takeReadPermission(treeUri) }
        refreshPersistedFolders()
        if (grant == PermissionGrantResult.Denied) {
            val err = LibraryScanState.Error("Folder read permission was denied", permissionRevoked = true)
            _scanState.value = err
            logDiagnostic(DiagnosticSeverity.WARN, DiagnosticCategory.AUTH, "SAF folder permission denied: $treeUri")
            return@withLock err
        }
        if (grant == PermissionGrantResult.NotPersistable) {
            logDiagnostic(
                DiagnosticSeverity.WARN,
                DiagnosticCategory.AUTH,
                "SAF provider did not grant persistable permission for $treeUri; indexing current session"
            )
        }
        scanTreesInternal(
            treeUris = listOf(treeUri),
            fullLibrarySweep = false
        )
    }

    suspend fun rescanAllFolders(): LibraryScanState = scanMutex.withLock {
        refreshPersistedFolders()
        val roots = _persistedFolders.value
        if (roots.isEmpty()) {
            // Verify whether previously indexed items are still accessible even if no persisted trees remain.
            val existing = withContext(ioDispatcher) { libraryDao.getAllMediaWithDetails() }
            val unavailableIds = existing.mapNotNull { itemWithDetails ->
                if (!itemWithDetails.item.isAvailable) return@mapNotNull null
                val uri = itemWithDetails.item.contentUri.toUri()
                if (!isUriAccessible(uri)) itemWithDetails.item.mediaId else null
            }
            if (unavailableIds.isNotEmpty()) {
                withContext(ioDispatcher) { libraryDao.markMediaUnavailable(unavailableIds) }
                logDiagnostic(
                    DiagnosticSeverity.WARN,
                    DiagnosticCategory.AUTH,
                    "Marked ${unavailableIds.size} media item(s) unavailable with no persisted SAF folders"
                )
            }
            val result = LibraryScanState.Completed(
                discoveredCount = 0,
                upsertedCount = 0,
                unavailableCount = unavailableIds.size,
                revokedTreeUris = emptyList(),
                completedAtEpochMs = clockMs()
            )
            _scanState.value = result
            return@withLock result
        }

        scanTreesInternal(
            treeUris = roots,
            fullLibrarySweep = true
        )
    }

    suspend fun verifyMediaAccessibility(mediaId: String): Boolean = withContext(ioDispatcher) {
        val record = libraryDao.getMediaWithDetails(mediaId) ?: return@withContext false
        val uri = runCatching { record.item.contentUri.toUri() }.getOrNull() ?: return@withContext false
        val accessible = isUriAccessible(uri)
        if (record.item.isAvailable != accessible) {
            libraryDao.updateAvailability(mediaId, accessible)
        }
        accessible
    }

    private suspend fun scanTreesInternal(
        treeUris: List<Uri>,
        fullLibrarySweep: Boolean
    ): LibraryScanState = withContext(ioDispatcher) {
        var discoveredCount = 0
        var upsertedCount = 0
        val seenMediaIds = HashSet<String>()
        val seenContentUris = HashSet<String>()
        val revokedRoots = mutableListOf<String>()
        val scannedTreePrefixes = mutableListOf<String>()

        val existingByUri = libraryDao.getAllMediaWithDetails()
            .associateBy { it.item.contentUri }

        try {
            for (treeUri in treeUris) {
                currentCoroutineContext().ensureActive()
                val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                if (rootDocId == null) {
                    logDiagnostic(DiagnosticSeverity.WARN, DiagnosticCategory.AUTH, "Invalid SAF tree URI: $treeUri")
                    continue
                }

                treeDocumentPrefix(treeUri)?.let { scannedTreePrefixes += it }

                val queue = ArrayDeque<String>()
                val visitedFolders = HashSet<String>()
                queue.addLast(rootDocId)

                while (queue.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val folderDocId = queue.removeFirst()
                    if (!visitedFolders.add(folderDocId)) continue

                    _scanState.value = LibraryScanState.Scanning(
                        currentFolder = folderDocId,
                        filesDiscovered = discoveredCount,
                        filesIndexed = upsertedCount
                    )

                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, folderDocId)
                    val folderEntries = try {
                        queryChildDocuments(treeUri, childrenUri)
                    } catch (_: SecurityException) {
                        revokedRoots += treeUri.toString()
                        logDiagnostic(
                            DiagnosticSeverity.ERROR,
                            DiagnosticCategory.AUTH,
                            "SAF read permission revoked for $treeUri"
                        )
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logDiagnostic(
                            DiagnosticSeverity.WARN,
                            DiagnosticCategory.HTTP_RANGE,
                            "Error querying SAF folder $folderDocId: ${e.message}"
                        )
                        continue
                    }

                    val videosInFolder = mutableListOf<SafChildDocument>()
                    val subtitlesInFolder = mutableListOf<SafChildDocument>()

                    for (entry in folderEntries) {
                        currentCoroutineContext().ensureActive()
                        if (entry.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                            queue.addLast(entry.documentId)
                        } else if (isSupportedVideo(entry.mimeType, entry.displayName)) {
                            videosInFolder += entry
                        } else if (detectSubtitleFormat(entry.displayName) != null) {
                            subtitlesInFolder += entry
                        }
                    }

                    for (video in videosInFolder) {
                        currentCoroutineContext().ensureActive()
                        discoveredCount++
                        val uriString = video.documentUri.toString()
                        if (!seenContentUris.add(uriString)) {
                            continue
                        }

                        val existing = existingByUri[uriString]
                        val mediaId = existing?.item?.mediaId ?: computeStableMediaId(uriString)

                        val container = detectContainerFormat(video.mimeType, video.displayName)
                        val resolvedMime = normalizeVideoMimeType(video.mimeType, container)
                        val etag = "$mediaId-${video.sizeBytes}-${video.lastModifiedMs}"

                        val needsProbe = existing == null ||
                            existing.item.fileSizeBytes != video.sizeBytes ||
                            existing.item.lastModifiedEpochMs != video.lastModifiedMs ||
                            existing.tracks.isEmpty()

                        if (needsProbe) {
                            if (!isUriAccessible(video.documentUri)) {
                                logDiagnostic(
                                    DiagnosticSeverity.WARN,
                                    DiagnosticCategory.AUTH,
                                    "Skipped inaccessible SAF document during scan: ${video.displayName}"
                                )
                                if (existing != null && existing.item.isAvailable) {
                                    libraryDao.updateAvailability(mediaId, false)
                                }
                                continue
                            }
                            seenMediaIds += mediaId
                            val probed = metadataProber.probe(
                                uri = video.documentUri,
                                mediaId = mediaId,
                                displayName = video.displayName,
                                mimeType = resolvedMime
                            )
                            val entity = MediaItemEntity(
                                mediaId = mediaId,
                                contentUri = uriString,
                                displayName = video.displayName,
                                title = cleanDisplayTitle(video.displayName),
                                fileSizeBytes = video.sizeBytes,
                                mimeType = resolvedMime,
                                containerFormat = container.name,
                                durationMs = probed.durationMs,
                                lastModifiedEpochMs = video.lastModifiedMs,
                                etag = etag,
                                addedAtEpochMs = existing?.item?.addedAtEpochMs ?: clockMs(),
                                isAvailable = true
                            )
                            val trackEntities = probed.tracks.map { track ->
                                MediaTrackEntity(
                                    trackId = track.trackId,
                                    mediaId = mediaId,
                                    trackIndex = track.trackIndex,
                                    trackType = track.trackType.name,
                                    codec = track.codec,
                                    mimeType = track.mimeType,
                                    language = track.language,
                                    label = track.label,
                                    width = track.width,
                                    height = track.height,
                                    frameRate = track.frameRate,
                                    profile = track.profile,
                                    level = track.level,
                                    bitDepth = track.bitDepth,
                                    hdrFormat = track.hdrFormat?.name,
                                    channelCount = track.channelCount,
                                    sampleRateHz = track.sampleRateHz,
                                    bitrateBps = track.bitrateBps,
                                    isDefault = track.isDefault
                                )
                            }
                            libraryDao.replaceMediaAndTracks(entity, trackEntities)
                            upsertedCount++
                        } else {
                            val accessible = isUriAccessible(video.documentUri)
                            if (!accessible) {
                                logDiagnostic(
                                    DiagnosticSeverity.WARN,
                                    DiagnosticCategory.AUTH,
                                    "Existing SAF document became inaccessible during scan: ${video.displayName}"
                                )
                                if (existing.item.isAvailable) {
                                    libraryDao.updateAvailability(mediaId, false)
                                }
                                continue
                            }
                            seenMediaIds += mediaId
                            if (!existing.item.isAvailable) {
                                libraryDao.updateAvailability(mediaId, true)
                                upsertedCount++
                            }
                        }

                        linkMatchingSidecarSubtitles(
                            mediaId = mediaId,
                            videoDisplayName = video.displayName,
                            subtitles = subtitlesInFolder
                        )

                        _scanState.value = LibraryScanState.Scanning(
                            currentFolder = folderDocId,
                            filesDiscovered = discoveredCount,
                            filesIndexed = upsertedCount
                        )
                    }
                }
            }

            // Detect deleted, moved, or permission-revoked items
            val unavailableIds = mutableListOf<String>()
            for ((uriString, existing) in existingByUri) {
                currentCoroutineContext().ensureActive()
                val mediaId = existing.item.mediaId
                if (mediaId in seenMediaIds) continue

                val belongsToScannedScope = fullLibrarySweep ||
                    scannedTreePrefixes.any { prefix -> uriString.startsWith(prefix) }

                if (belongsToScannedScope && existing.item.isAvailable) {
                    unavailableIds += mediaId
                }
            }

            if (unavailableIds.isNotEmpty()) {
                unavailableIds.chunked(200).forEach { batch ->
                    libraryDao.markMediaUnavailable(batch)
                }
            }

            val completed = LibraryScanState.Completed(
                discoveredCount = discoveredCount,
                upsertedCount = upsertedCount,
                unavailableCount = unavailableIds.size,
                revokedTreeUris = revokedRoots,
                completedAtEpochMs = clockMs()
            )
            _scanState.value = completed
            completed
        } catch (e: CancellationException) {
            _scanState.value = LibraryScanState.Idle
            throw e
        } catch (e: Throwable) {
            val error = LibraryScanState.Error(
                message = e.message ?: "Library scan failed",
                permissionRevoked = e is SecurityException
            )
            _scanState.value = error
            error
        }
    }

    private suspend fun linkMatchingSidecarSubtitles(
        mediaId: String,
        videoDisplayName: String,
        subtitles: List<SafChildDocument>
    ) {
        if (subtitles.isEmpty()) return
        val videoStem = videoDisplayName.substringBeforeLast('.').lowercase(Locale.ROOT)
        for (sub in subtitles) {
            val subStem = sub.displayName.substringBeforeLast('.').lowercase(Locale.ROOT)
            val matches = subStem == videoStem || subStem.startsWith("$videoStem.")
            if (!matches) continue
            val format = detectSubtitleFormat(sub.displayName) ?: continue
            val language = subStem.removePrefix(videoStem)
                .trimStart('.')
                .takeIf { it.length in 2..3 && it.all(Char::isLetter) }
            val subUriStr = sub.documentUri.toString()
            libraryDao.upsertExternalSubtitle(
                ExternalSubtitleEntity(
                    subtitleId = computeStableSubtitleId(subUriStr),
                    mediaId = mediaId,
                    contentUri = subUriStr,
                    fileName = sub.displayName,
                    format = format.name,
                    language = language,
                    fileSizeBytes = sub.sizeBytes
                )
            )
        }
    }

    private fun queryChildDocuments(treeUri: Uri, childrenUri: Uri): List<SafChildDocument> {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        val entries = mutableListOf<SafChildDocument>()
        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext()) {
                val docId = cursor.getStringOrNull(idIdx) ?: continue
                val displayName = cursor.getStringOrNull(nameIdx) ?: docId
                val mimeType = cursor.getStringOrNull(mimeIdx).orEmpty()
                val sizeBytes = cursor.getLongOrDefault(sizeIdx, 0L).coerceAtLeast(0L)
                val lastModified = cursor.getLongOrDefault(modIdx, 0L).coerceAtLeast(0L)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                entries += SafChildDocument(
                    documentId = docId,
                    documentUri = docUri,
                    displayName = displayName,
                    mimeType = mimeType,
                    sizeBytes = sizeBytes,
                    lastModifiedMs = lastModified
                )
            }
        }
        return entries
    }

    private fun isUriAccessible(uri: Uri): Boolean {
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: UnsupportedOperationException) {
            runCatching { contentResolver.openInputStream(uri)?.use { true } ?: false }.getOrDefault(false)
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun logDiagnostic(
        severity: DiagnosticSeverity,
        category: DiagnosticCategory,
        message: String
    ) {
        diagnosticsDao?.insertEvent(
            DiagnosticEventEntity(
                timestampEpochMs = clockMs(),
                severity = severity.name,
                category = category.name,
                message = message
            )
        )
    }

    private fun Cursor.getStringOrNull(columnIndex: Int): String? =
        if (columnIndex >= 0 && !isNull(columnIndex)) getString(columnIndex) else null

    private fun Cursor.getLongOrDefault(columnIndex: Int, fallback: Long): Long =
        if (columnIndex >= 0 && !isNull(columnIndex)) getLong(columnIndex) else fallback

    private data class SafChildDocument(
        val documentId: String,
        val documentUri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mkv", "mp4", "m4v", "mov", "ts", "m2ts", "mts", "webm", "avi", "flv", "wmv"
        )

        fun computeStableMediaId(contentUri: String): String {
            return "vid_${SecurityTokens.sha256Hex(contentUri).take(24)}"
        }

        fun computeStableSubtitleId(contentUri: String): String {
            return "sub_${SecurityTokens.sha256Hex(contentUri).take(24)}"
        }

        fun isSupportedVideo(mimeType: String, displayName: String): Boolean {
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) return false
            if (mimeType.startsWith("video/", ignoreCase = true)) return true
            val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in VIDEO_EXTENSIONS
        }

        fun detectContainerFormat(mimeType: String, displayName: String): ContainerFormat {
            val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val mime = mimeType.lowercase(Locale.ROOT)
            return when {
                ext == "mkv" || mime.contains("matroska") -> ContainerFormat.MKV
                ext in setOf("mp4", "m4v", "mov") || mime.contains("mp4") || mime.contains("quicktime") -> ContainerFormat.MP4
                ext in setOf("ts", "m2ts", "mts") || mime.contains("mp2t") -> ContainerFormat.TS
                ext == "webm" || mime.contains("webm") -> ContainerFormat.WEBM
                ext == "avi" || mime.contains("avi") || mime.contains("msvideo") -> ContainerFormat.AVI
                ext == "flv" || mime.contains("flv") -> ContainerFormat.FLV
                else -> ContainerFormat.UNKNOWN
            }
        }

        fun normalizeVideoMimeType(rawMime: String, container: ContainerFormat): String {
            if (rawMime.startsWith("video/", ignoreCase = true)) return rawMime
            return when (container) {
                ContainerFormat.MKV -> "video/x-matroska"
                ContainerFormat.MP4 -> "video/mp4"
                ContainerFormat.TS -> "video/mp2t"
                ContainerFormat.WEBM -> "video/webm"
                ContainerFormat.AVI -> "video/x-msvideo"
                ContainerFormat.FLV -> "video/x-flv"
                ContainerFormat.UNKNOWN -> "application/octet-stream"
            }
        }

        fun detectSubtitleFormat(displayName: String): SubtitleFormat? {
            return when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "srt" -> SubtitleFormat.SRT
                "vtt" -> SubtitleFormat.VTT
                "ass" -> SubtitleFormat.ASS
                "ssa" -> SubtitleFormat.SSA
                else -> null
            }
        }

        fun cleanDisplayTitle(displayName: String): String {
            val stem = displayName.substringBeforeLast('.').ifBlank { displayName }
            return stem.replace('.', ' ').replace('_', ' ').trim().ifBlank { displayName }
        }

        internal fun normalizeCodecName(mime: String): String = when (mime.lowercase(Locale.ROOT)) {
            "video/hevc" -> "HEVC"
            "video/avc" -> "AVC"
            "video/x-vnd.on2.vp9" -> "VP9"
            "video/av01" -> "AV1"
            "video/dolby-vision" -> "DOLBY_VISION"
            "audio/eac3" -> "EAC3"
            "audio/eac3-joc" -> "EAC3-ATMOS"
            "audio/ac3" -> "AC3"
            "audio/mp4a-latm" -> "AAC"
            "audio/opus" -> "OPUS"
            "audio/flac" -> "FLAC"
            "audio/true-hd" -> "TRUEHD"
            "audio/vnd.dts" -> "DTS"
            "application/x-subrip" -> "SRT"
            "text/vtt" -> "VTT"
            "text/x-ssa" -> "ASS"
            else -> mime.substringAfter('/').uppercase(Locale.ROOT)
        }

        private fun treeDocumentPrefix(treeUri: Uri): String? {
            val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
            val authority = treeUri.authority ?: return null
            return runCatching {
                DocumentsContract.buildTreeDocumentUri(authority, treeId).toString() + "/"
            }.getOrNull()
        }
    }
}
