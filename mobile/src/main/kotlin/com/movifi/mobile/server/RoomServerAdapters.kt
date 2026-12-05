package com.movifi.mobile.server

import com.movifi.core.database.mobile.DiagnosticEventEntity
import com.movifi.core.database.mobile.MobileDiagnosticsDao
import com.movifi.core.database.mobile.MobileLibraryDao
import com.movifi.core.database.mobile.MobilePairingDao
import com.movifi.core.database.mobile.PairedDeviceEntity
import com.movifi.core.database.toDomain
import com.movifi.core.model.DiagnosticCategory
import com.movifi.core.model.DiagnosticSeverity
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.protocol.SecurityTokens
import com.movifi.core.server.AuthenticatedSession
import com.movifi.core.server.MediaCatalogProvider
import com.movifi.core.server.PairingDeviceRegistrar
import com.movifi.core.server.ServerDiagnosticsSink
import com.movifi.core.server.SessionTokenValidator

class RoomMediaCatalogProvider(
    private val libraryDao: MobileLibraryDao
) : MediaCatalogProvider {

    override suspend fun listAvailableMedia(): List<MediaItem> {
        return libraryDao.getAvailableMediaWithDetails().map { it.toDomain() }
    }

    override suspend fun getMediaById(mediaId: String): MediaItem? {
        return libraryDao.getMediaWithDetails(mediaId)?.toDomain()
    }

    override suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo? {
        return libraryDao.getExternalSubtitle(mediaId, subtitleId)?.toDomain()
    }
}

class RoomSessionTokenValidator(
    private val pairingDao: MobilePairingDao
) : SessionTokenValidator {

    override suspend fun validateToken(presentedToken: String): AuthenticatedSession? {
        if (presentedToken.isBlank()) return null
        val tokenHash = SecurityTokens.sha256Hex(presentedToken)
        val device = pairingDao.findActiveDeviceByTokenHash(tokenHash) ?: return null
        pairingDao.updateLastSeen(device.deviceId, System.currentTimeMillis())
        return AuthenticatedSession(
            deviceId = device.deviceId,
            deviceName = device.deviceName
        )
    }
}

class RoomServerDiagnosticsSink(
    private val diagnosticsDao: MobileDiagnosticsDao
) : ServerDiagnosticsSink {

    override suspend fun record(
        severity: DiagnosticSeverity,
        category: DiagnosticCategory,
        message: String
    ) {
        diagnosticsDao.insertEvent(
            DiagnosticEventEntity(
                timestampEpochMs = System.currentTimeMillis(),
                severity = severity.name,
                category = category.name,
                message = message
            )
        )
        diagnosticsDao.pruneOldEvents(maxRows = 1000)
    }
}

class RoomPairingDeviceRegistrar(
    private val pairingDao: MobilePairingDao
) : PairingDeviceRegistrar {

    override suspend fun registerPairedDevice(
        deviceId: String,
        deviceName: String,
        sessionTokenHash: String,
        pairedAtEpochMs: Long
    ) {
        pairingDao.upsertDevice(
            PairedDeviceEntity(
                deviceId = deviceId,
                deviceName = deviceName,
                sessionTokenHash = sessionTokenHash,
                pairedAtEpochMs = pairedAtEpochMs,
                lastSeenEpochMs = pairedAtEpochMs,
                isRevoked = false
            )
        )
    }

    override suspend fun revokeDevice(deviceId: String) {
        pairingDao.revokeDevice(deviceId)
    }
}
