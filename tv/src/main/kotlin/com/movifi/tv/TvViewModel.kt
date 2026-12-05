package com.movifi.tv

import android.app.Application
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.movifi.core.client.DiscoveredServer
import com.movifi.core.client.PendingQrInvite
import com.movifi.core.client.WsConnectionState
import com.movifi.core.compatibility.DeviceMediaCapabilities
import com.movifi.core.database.tv.PairedServerEntity
import com.movifi.core.model.BufferSnapshot
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheLocationInfo
import com.movifi.core.model.CompatibilityReport
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.RemoteScreenRoute
import com.movifi.core.model.TvBufferPreferences
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.protocol.ServerHealthDto
import com.movifi.tv.connectivity.TvUiNavigationEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class TvViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = TvAppGraph.get(application)

    val playerController = graph.playerController
    val telemetry: StateFlow<TvTelemetrySnapshot> = graph.playerController.telemetry
    val subtitleLines: StateFlow<List<String>> = graph.playerController.subtitleLines

    val bufferPreferences: StateFlow<TvBufferPreferences> = graph.bufferManager.preferences
    val bufferSnapshot: StateFlow<BufferSnapshot> = graph.bufferManager.bufferSnapshot

    val discoveredServers: StateFlow<List<DiscoveredServer>> = graph.sessionCoordinator.discoveredServers
    val isScanning: StateFlow<Boolean> = graph.sessionCoordinator.isScanning
    val rememberedServers: StateFlow<List<PairedServerEntity>> = graph.sessionCoordinator.rememberedServers
    val activeServer: StateFlow<PairedServerEntity?> = graph.sessionCoordinator.activeServer
    val libraryItems: StateFlow<List<MediaItem>> = graph.sessionCoordinator.libraryItems
    val compatibilityByMediaId: StateFlow<Map<String, CompatibilityReport>> = graph.sessionCoordinator.compatibilityByMediaId
    val deviceCapabilities: StateFlow<DeviceMediaCapabilities?> = graph.sessionCoordinator.deviceCapabilities
    val qrUri: StateFlow<String> = graph.sessionCoordinator.qrUri
    val pendingQrInvite: StateFlow<PendingQrInvite?> = graph.sessionCoordinator.pendingQrInvite
    val wsConnectionState: StateFlow<WsConnectionState> = graph.sessionCoordinator.wsConnectionState
    val remoteServerHealth: StateFlow<ServerHealthDto?> = graph.sessionCoordinator.remoteServerHealth
    val statusMessage: StateFlow<String?> = graph.sessionCoordinator.statusMessage
    val uiNavEvents: SharedFlow<TvUiNavigationEvent> = graph.sessionCoordinator.uiNavEvents

    private val _selectedRoute = MutableStateFlow(RemoteScreenRoute.HOME)
    val selectedRoute: StateFlow<RemoteScreenRoute> = _selectedRoute.asStateFlow()

    fun navigateTo(route: RemoteScreenRoute) {
        _selectedRoute.value = route
    }

    fun availableCacheLocations(): List<CacheLocationInfo> = graph.bufferManager.availableCacheLocations()

    fun triggerDiscoveryScan() = graph.sessionCoordinator.triggerDiscoveryScan()

    fun pairWithPin(host: String, port: Int, pin: String) = graph.sessionCoordinator.pairWithPin(host, port, pin)

    fun acceptPendingQrInvite() = graph.sessionCoordinator.acceptPendingQrInvite()

    fun declinePendingQrInvite() = graph.sessionCoordinator.declinePendingQrInvite()

    fun refreshQrCode() = graph.sessionCoordinator.refreshQrCodePayload()

    fun connectToRemembered(server: PairedServerEntity) = graph.sessionCoordinator.connectToRememberedServer(server)

    fun unpairServer(server: PairedServerEntity) = graph.sessionCoordinator.unpairServer(server)

    fun refreshLibrary() = graph.sessionCoordinator.refreshLibrary()

    fun playMedia(item: MediaItem, engine: PlayerEngineType = PlayerEngineType.AUTO, startPositionMs: Long? = null) {
        graph.sessionCoordinator.launchMediaPlayback(item, engine, startPositionMs)
    }

    fun applyBufferStrategy(strategy: BufferStrategy) {
        viewModelScope.launch {
            graph.bufferManager.applyStrategy(strategy)
        }
    }

    fun updateBufferPreferences(transform: (TvBufferPreferences) -> TvBufferPreferences) {
        viewModelScope.launch {
            graph.bufferManager.updatePreferences(transform)
        }
    }

    fun setCacheLocation(locationId: String) {
        viewModelScope.launch {
            graph.bufferManager.setCacheLocation(locationId)
        }
    }

    fun clearAllCache() {
        viewModelScope.launch {
            graph.bufferManager.clearCache()
        }
    }

    fun resetBufferDefaults() {
        viewModelScope.launch {
            graph.bufferManager.updatePreferences { TvBufferPreferences() }
        }
    }

    fun clearStatusMessage() = graph.sessionCoordinator.clearStatusMessage()
}
