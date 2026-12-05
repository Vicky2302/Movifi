package com.movifi.core.database

import com.movifi.core.database.mobile.ExternalSubtitleEntity
import com.movifi.core.database.mobile.MediaItemEntity
import com.movifi.core.database.mobile.MediaItemWithDetails
import com.movifi.core.database.mobile.MediaTrackEntity
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.SubtitleFormat
import com.movifi.core.model.TrackType

private inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, fallback: T): T {
    if (raw == null) return fallback
    return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
}

fun MediaItemWithDetails.toDomain(): MediaItem = MediaItem(
    mediaId = item.mediaId,
    contentUri = item.contentUri,
    displayName = item.displayName,
    title = item.title,
    fileSizeBytes = item.fileSizeBytes,
    mimeType = item.mimeType,
    containerFormat = enumOrDefault(item.containerFormat, ContainerFormat.UNKNOWN),
    durationMs = item.durationMs,
    lastModifiedEpochMs = item.lastModifiedEpochMs,
    etag = item.etag,
    addedAtEpochMs = item.addedAtEpochMs,
    isAvailable = item.isAvailable,
    tracks = tracks.map { it.toDomain() },
    externalSubtitles = externalSubtitles.map { it.toDomain() }
)

fun MediaTrackEntity.toDomain(): MediaTrackInfo = MediaTrackInfo(
    trackId = trackId,
    mediaId = mediaId,
    trackIndex = trackIndex,
    trackType = enumOrDefault(trackType, TrackType.VIDEO),
    codec = codec,
    mimeType = mimeType,
    language = language,
    label = label,
    width = width,
    height = height,
    frameRate = frameRate,
    profile = profile,
    level = level,
    bitDepth = bitDepth,
    hdrFormat = hdrFormat?.let { enumOrDefault(it, HdrFormat.UNKNOWN) },
    channelCount = channelCount,
    sampleRateHz = sampleRateHz,
    bitrateBps = bitrateBps,
    isDefault = isDefault
)

fun ExternalSubtitleEntity.toDomain(): ExternalSubtitleInfo = ExternalSubtitleInfo(
    subtitleId = subtitleId,
    mediaId = mediaId,
    contentUri = contentUri,
    fileName = fileName,
    format = enumOrDefault(format, SubtitleFormat.UNKNOWN),
    language = language,
    fileSizeBytes = fileSizeBytes
)

fun MediaItem.toEntity(): MediaItemEntity = MediaItemEntity(
    mediaId = mediaId,
    contentUri = contentUri,
    displayName = displayName,
    title = title,
    fileSizeBytes = fileSizeBytes,
    mimeType = mimeType,
    containerFormat = containerFormat.name,
    durationMs = durationMs,
    lastModifiedEpochMs = lastModifiedEpochMs,
    etag = etag,
    addedAtEpochMs = addedAtEpochMs,
    isAvailable = isAvailable
)

fun MediaTrackInfo.toEntity(): MediaTrackEntity = MediaTrackEntity(
    trackId = trackId,
    mediaId = mediaId,
    trackIndex = trackIndex,
    trackType = trackType.name,
    codec = codec,
    mimeType = mimeType,
    language = language,
    label = label,
    width = width,
    height = height,
    frameRate = frameRate,
    profile = profile,
    level = level,
    bitDepth = bitDepth,
    hdrFormat = hdrFormat?.name,
    channelCount = channelCount,
    sampleRateHz = sampleRateHz,
    bitrateBps = bitrateBps,
    isDefault = isDefault
)

fun ExternalSubtitleInfo.toEntity(): ExternalSubtitleEntity = ExternalSubtitleEntity(
    subtitleId = subtitleId,
    mediaId = mediaId,
    contentUri = contentUri,
    fileName = fileName,
    format = format.name,
    language = language,
    fileSizeBytes = fileSizeBytes
)
