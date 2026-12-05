package com.movifi.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.movifi.core.database.mobile.DiagnosticEventEntity
import com.movifi.core.database.mobile.PairedDeviceEntity
import com.movifi.core.database.mobile.PlaybackHistoryEntity
import com.movifi.core.database.toDomain
import com.movifi.core.diagnostics.HotspotStatusInfo
import com.movifi.core.model.AspectRatioMode
import com.movifi.core.model.DeviceHealthSnapshot
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MobileStreamingPreferences
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.SubtitleStyle
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.model.VolumeDirection
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.server.ActivePinChallengeState
import com.movifi.core.server.ConnectedTvClient
import com.movifi.core.server.ServerState
import com.movifi.mobile.library.LibraryScanState
import com.movifi.mobile.server.StreamingForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MobileLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = MobileAppGraph.get(application)

    val mediaItems: StateFlow<List<MediaItem>> = graph.database.libraryDao()
        .observeAllMediaWithDetails()
        .combine(MutableStateFlow(Unit)) { rows, _ -> rows.map { it.toDomain() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val scanState: StateFlow<LibraryScanState> = graph.mediaIndexer.scanState
    val persistedFolders: StateFlow<List<Uri>> = graph.mediaIndexer.persistedFolders
    val serverState: StateFlow<ServerState> = graph.serverController.serverState
    val activeStreamCount: StateFlow<Int> = graph.serverController.activeStreamCount
    val pairingPinState: StateFlow<ActivePinChallengeState> = graph.serverController.pairingPinState
    val connectedTvs: StateFlow<List<ConnectedTvClient>> = graph.serverController.connectedClients
    val activeTargetTvId: StateFlow<String?> = graph.serverController.activeTargetTvId
    val hotspotStatus: StateFlow<HotspotStatusInfo> = graph.hotspotHelper.status

    val streamingPreferences: StateFlow<MobileStreamingPreferences> =
        graph.streamingPreferencesStore.preferencesFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), MobileStreamingPreferences())

    val pairedDevices: StateFlow<List<PairedDeviceEntity>> =
        graph.database.pairingDao().observeActiveDevices()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val playbackHistory: StateFlow<List<PlaybackHistoryEntity>> =
        graph.database.libraryDao().observeRecentHistory(limit = 30)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val diagnosticEvents: StateFlow<List<DiagnosticEventEntity>> =
        graph.database.diagnosticsDao().observeRecentEvents(limit = 100)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val activeTelemetry: StateFlow<TvTelemetrySnapshot?> = combine(
        graph.serverController.telemetryByDevice,
        activeTargetTvId,
        connectedTvs
    ) { map, targetId, clients ->
        val resolved = targetId ?: clients.firstOrNull()?.deviceId ?: return@combine null
        map[resolved]
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    private val _deviceHealth = MutableStateFlow(graph.healthMonitor.captureHealthSnapshot())
    val deviceHealth: StateFlow<DeviceHealthSnapshot> = _deviceHealth.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    init {
        viewModelScope.launch {
            graph.mediaIndexer.refreshPersistedFolders()
        }
        // Mirror TV playback positions into Mobile playback_history automatically
        viewModelScope.launch(Dispatchers.IO) {
            graph.serverController.telemetryByDevice.collect { telemetryMap ->
                val now = System.currentTimeMillis()
                telemetryMap.forEach { (tvId, snap) ->
                    val mediaId = snap.mediaId
                    if (!mediaId.isNullOrBlank() && snap.durationMs > 0L) {
                        val completed = snap.positionMs >= (snap.durationMs * 0.95).toLong()
                        runCatching {
                            graph.database.libraryDao().upsertPlaybackHistory(
                                PlaybackHistoryEntity(
                                    mediaId = mediaId,
                                    lastPositionMs = snap.positionMs,
                                    durationMs = snap.durationMs,
                                    completed = completed,
                                    lastWatchedEpochMs = now,
                                    lastDeviceId = tvId
                                )
                            )
                        }
                    }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                graph.hotspotHelper.refreshStatus()
                _deviceHealth.value = graph.healthMonitor.captureHealthSnapshot()
                delay(3_000L)
            }
        }
    }

    fun onFolderPicked(treeUri: Uri) {
        viewModelScope.launch {
            graph.mediaIndexer.indexSelectedFolder(treeUri)
        }
    }

    fun rescanLibrary() {
        viewModelScope.launch {
            graph.mediaIndexer.rescanAllFolders()
        }
    }

    fun startServer(port: Int = MovifiProtocolConstants.DEFAULT_HTTP_PORT) {
        val validPort = port.takeIf { it in 1024..65535 } ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
        val context = getApplication<Application>()
        ContextCompat.startForegroundService(
            context,
            StreamingForegroundService.startIntent(context, validPort)
        )
        refreshNetworkStatus()
    }

    fun stopServer() {
        val context = getApplication<Application>()
        context.stopService(Intent(context, StreamingForegroundService::class.java))
    }

    fun generatePairingPin() {
        viewModelScope.launch {
            graph.serverController.generatePairingPin()
        }
    }

    fun pushQrPairingInvite(qrUriRaw: String) {
        viewModelScope.launch {
            val res = graph.serverController.pushQrPairingInvite(qrUriRaw)
            _statusBanner.value = res.getOrElse { "QR Pairing Error: ${it.message}" }
        }
    }

    fun revokePairedDevice(deviceId: String) {
        viewModelScope.launch {
            graph.serverController.revokeDevice(deviceId)
            _statusBanner.value = "Unpaired & revoked access for device $deviceId"
        }
    }

    fun selectTargetTv(deviceId: String) {
        graph.serverController.selectTargetTv(deviceId)
    }

    fun sendRemoteCommand(command: RemoteCommand) {
        viewModelScope.launch {
            val res = graph.serverController.sendRemoteCommand(command)
            if (res.isFailure) {
                _statusBanner.value = res.exceptionOrNull()?.message ?: "No connected Android TV"
            }
        }
    }

    fun playMediaOnTv(mediaId: String, startPosMs: Long = 0L) {
        sendRemoteCommand(RemoteCommand.LoadMedia(mediaId = mediaId, startPositionMs = startPosMs))
        _statusBanner.value = "Dispatched LoadMedia command to TV"
    }

    fun refreshNetworkStatus() {
        graph.hotspotHelper.refreshStatus()
        _deviceHealth.value = graph.healthMonitor.captureHealthSnapshot()
    }

    fun openSystemHotspotSettings() {
        val ctx = getApplication<Application>()
        runCatching { ctx.startActivity(graph.hotspotHelper.buildHotspotSettingsIntent()) }
            .onFailure { _statusBanner.value = "Unable to open settings: ${it.message}" }
    }

    fun startLocalOnlyHotspot() {
        graph.hotspotHelper.startLocalOnlyHotspot()
    }

    fun stopLocalOnlyHotspot() {
        graph.hotspotHelper.stopLocalOnlyHotspot()
    }

    fun updateStreamingPreferences(transform: (MobileStreamingPreferences) -> MobileStreamingPreferences) {
        viewModelScope.launch {
            graph.streamingPreferencesStore.update(transform)
            _statusBanner.value = "Saved mobile server buffer settings (applies cleanly on next stream/restart)"
        }
    }

    fun clearBanner() {
        _statusBanner.value = null
    }
}
