package com.movifi.tv.connectivity

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import com.movifi.core.client.DiscoveredServer
import com.movifi.core.client.DiscoverySource
import com.movifi.core.client.MovifiApiClient
import com.movifi.core.client.MovifiWsControlClient
import com.movifi.core.client.PendingQrInvite
import com.movifi.core.client.ReceivedControlCommand
import com.movifi.core.client.ServerEndpointConfig
import com.movifi.core.client.TvQrPairingReceiver
import com.movifi.core.client.UdpDiscoveryScanner
import com.movifi.core.client.WsConnectionState
import com.movifi.core.compatibility.AndroidDeviceCapabilityInspector
import com.movifi.core.compatibility.DeviceMediaCapabilities
import com.movifi.core.compatibility.MediaCompatibilityClassifier
import com.movifi.core.database.tv.PairedServerEntity
import com.movifi.core.database.tv.TvPairingDao
import com.movifi.core.diagnostics.AndroidDeviceHealthMonitor
import com.movifi.core.diagnostics.AndroidNsdHelper
import com.movifi.core.model.CompatibilityReport
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.RemoteScreenRoute
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.ServerHealthDto
import com.movifi.tv.buffer.TvBufferManager
import com.movifi.core.player.MovifiPlayerController
import com.movifi.core.player.PlayerLoadRequest
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object MovifiTvIdentity {
    private const val PREFS = "movifi_tv_identity"
    private const val KEY_DEVICE_ID = "tv_device_id"

    fun getOrCreateDeviceId(context: Context): String {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = sp.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "tv_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        sp.edit { putString(KEY_DEVICE_ID, created) }
        return created
    }
}

sealed interface TvUiNavigationEvent {
    data class OpenRoute(val route: RemoteScreenRoute) : TvUiNavigationEvent
    data object Back : TvUiNavigationEvent
    data class Dpad(val cmd: RemoteCommand) : TvUiNavigationEvent
    data class TextInput(val fieldId: String, val text: String) : TvUiNavigationEvent
}

/**
 * Coordinates TV-side server discovery (NSD + UDP + remembered servers), PIN/QR pairing,
 * library synchronization, WebSocket control reception, compatibility probing, and playback launch.
 */
@UnstableApi
class TvSessionCoordinator(
    context: Context,
    private val pairingDao: TvPairingDao,
    private val bufferManager: TvBufferManager,
    private val playerController: MovifiPlayerController,
    private val capabilityInspector: AndroidDeviceCapabilityInspector
) : Closeable {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val tvDeviceId: String = MovifiTvIdentity.getOrCreateDeviceId(appContext)
    val tvDeviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Movifi TV" }

    private val apiClient = MovifiApiClient()
    private val udpScanner = UdpDiscoveryScanner()
    private val nsdHelper = AndroidNsdHelper(appContext)
    private val qrReceiver = TvQrPairingReceiver()
    private val wsClient = MovifiWsControlClient()

    private val _udpServers = MutableStateFlow<Map<String, DiscoveredServer>>(emptyMap())
    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    val discoveredServers: StateFlow<List<DiscoveredServer>> = combine(
        _udpServers,
        nsdHelper.discovered
    ) { udp, nsd ->
        val merged = LinkedHashMap<String, DiscoveredServer>(udp)
        nsd.forEach { (id, ep) ->
            if (!merged.containsKey(id)) {
                merged[id] = DiscoveredServer(
                    serverId = id,
                    serverName = ep.serverName,
                    hostIp = ep.hostIp,
                    httpPort = ep.port,
                    pairingRequired = true,
                    source = DiscoverySource.NSD
                )
            }
        }
        merged.values.sortedByDescending { it.lastSeenEpochMs }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val rememberedServers: StateFlow<List<PairedServerEntity>> = pairingDao.observeServers()
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    private val _activeServer = MutableStateFlow<PairedServerEntity?>(null)
    val activeServer: StateFlow<PairedServerEntity?> = _activeServer.asStateFlow()

    private val _libraryItems = MutableStateFlow<List<MediaItem>>(emptyList())
    val libraryItems: StateFlow<List<MediaItem>> = _libraryItems.asStateFlow()

    private val _compatibilityByMediaId = MutableStateFlow<Map<String, CompatibilityReport>>(emptyMap())
    val compatibilityByMediaId: StateFlow<Map<String, CompatibilityReport>> = _compatibilityByMediaId.asStateFlow()

    private val _deviceCapabilities = MutableStateFlow<DeviceMediaCapabilities?>(null)
    val deviceCapabilities: StateFlow<DeviceMediaCapabilities?> = _deviceCapabilities.asStateFlow()

    private val _qrUri = MutableStateFlow("")
    val qrUri: StateFlow<String> = _qrUri.asStateFlow()

    val pendingQrInvite: StateFlow<PendingQrInvite?> = qrReceiver.pendingInvite
    val wsConnectionState: StateFlow<WsConnectionState> = wsClient.connectionState
    val remoteServerHealth: StateFlow<ServerHealthDto?> = wsClient.serverHealth

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _uiNavEvents = MutableSharedFlow<TvUiNavigationEvent>(extraBufferCapacity = 32)
    val uiNavEvents: SharedFlow<TvUiNavigationEvent> = _uiNavEvents.asSharedFlow()

    init {
        wsClient.setTelemetrySnapshotProvider { playerController.telemetry.value }
        refreshQrCodePayload()

        scope.launch {
            _deviceCapabilities.value = capabilityInspector.inspect(display = null)
        }

        // Auto-reconnect most recently connected remembered server cleanly on startup
        scope.launch {
            val saved = pairingDao.observeServers()
            saved.collect { servers ->
                val cur = _activeServer.value
                if (cur == null && servers.isNotEmpty()) {
                    connectToRememberedServer(servers.first())
                }
            }
        }

        // Handle changing Mobile IPs transparently when NSD/UDP rediscovers a paired serverId
        scope.launch {
            discoveredServers.collect { discovered ->
                val active = _activeServer.value ?: return@collect
                val match = discovered.firstOrNull { it.serverId == active.serverId } ?: return@collect
                if (match.hostIp != active.lastHostIp || match.httpPort != active.lastPort) {
                    val updated = active.copy(
                        lastHostIp = match.hostIp,
                        lastPort = match.httpPort,
                        lastConnectedEpochMs = System.currentTimeMillis()
                    )
                    pairingDao.upsertServer(updated)
                    _activeServer.value = updated
                    bufferManager.updateServerEndpoint(updated.lastHostIp, updated.lastPort, updated.sessionToken)
                    wsClient.updateEndpoint(ServerEndpointConfig(updated.lastHostIp, updated.lastPort, updated.sessionToken))
                    _statusMessage.value = "Updated server IP automatically to ${updated.lastHostIp}:${updated.lastPort}"
                }
            }
        }

        // Execute incoming Mobile WebSocket commands on TV
        scope.launch {
            wsClient.incomingCommands.collect { received ->
                handleRemoteCommand(received)
            }
        }

        // Stream live TV telemetry to Mobile over WebSocket
        scope.launch {
            playerController.telemetry.collect { snap ->
                if (wsConnectionState.value == WsConnectionState.CONNECTED) {
                    wsClient.sendTelemetry(snap)
                }
            }
        }

        // Periodic heartbeat telemetry so buffered progress and position stay current
        scope.launch {
            while (isActive) {
                if (wsConnectionState.value == WsConnectionState.CONNECTED) {
                    wsClient.sendTelemetry(playerController.telemetry.value)
                }
                delay(500L)
            }
        }

        nsdHelper.startTvDiscovery()
        triggerDiscoveryScan()
    }

    fun refreshQrCodePayload() {
        val localIp = AndroidDeviceHealthMonitor.detectBestLocalInterface()?.second ?: "127.0.0.1"
        qrReceiver.rotateChallenge()
        _qrUri.value = qrReceiver.createQrPayload(
            tvIp = localIp,
            tvId = tvDeviceId,
            tvName = tvDeviceName
        ).toUriString()
    }

    fun triggerDiscoveryScan() {
        if (_isScanning.value) return
        scope.launch {
            _isScanning.value = true
            try {
                nsdHelper.startTvDiscovery()
                val found = udpScanner.scanOnce(tvDeviceId, tvDeviceName, listenWindowMs = 1_500L)
                _udpServers.value = found.associateBy { it.serverId }
                refreshQrCodePayload()
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun pairWithPin(host: String, port: Int, pin: String) {
        scope.launch {
            _statusMessage.value = "Pairing with $host:$port..."
            val res = apiClient.pairWithPin(
                host = host.trim(),
                port = port,
                tvDeviceId = tvDeviceId,
                tvName = tvDeviceName,
                pin = pin.trim()
            )
            res.onSuccess { pair ->
                val entity = PairedServerEntity(
                    serverId = pair.serverId,
                    serverName = pair.serverName,
                    lastHostIp = host.trim(),
                    lastPort = port,
                    sessionToken = pair.sessionToken,
                    pairedAtEpochMs = System.currentTimeMillis(),
                    lastConnectedEpochMs = System.currentTimeMillis()
                )
                pairingDao.upsertServer(entity)
                connectToRememberedServer(entity)
                _statusMessage.value = "Paired & connected to ${pair.serverName}"
                _uiNavEvents.tryEmit(TvUiNavigationEvent.OpenRoute(RemoteScreenRoute.HOME))
            }.onFailure { err ->
                _statusMessage.value = "Pairing failed: ${err.message}"
            }
        }
    }

    fun acceptPendingQrInvite() {
        val pending = pendingQrInvite.value ?: return
        qrReceiver.dismissPendingInvite()
        pairWithPin(pending.invite.hostIp, pending.invite.httpPort, pending.invite.pin)
    }

    fun declinePendingQrInvite() {
        qrReceiver.dismissPendingInvite()
        refreshQrCodePayload()
        _statusMessage.value = "Declined pairing request"
    }

    fun connectToRememberedServer(server: PairedServerEntity) {
        _activeServer.value = server
        bufferManager.updateServerEndpoint(server.lastHostIp, server.lastPort, server.sessionToken)
        wsClient.connect(ServerEndpointConfig(server.lastHostIp, server.lastPort, server.sessionToken))
        syncLibraryFromServer(server)
    }

    fun unpairServer(server: PairedServerEntity) {
        scope.launch {
            runCatching {
                apiClient.revokePairing(
                    ServerEndpointConfig(server.lastHostIp, server.lastPort, server.sessionToken),
                    tvDeviceId
                )
            }
            pairingDao.deleteServer(server.serverId)
            if (_activeServer.value?.serverId == server.serverId) {
                wsClient.disconnect()
                _activeServer.value = null
                _libraryItems.value = emptyList()
                _compatibilityByMediaId.value = emptyMap()
            }
            _statusMessage.value = "Unpaired ${server.serverName}"
        }
    }

    fun refreshLibrary() {
        val srv = _activeServer.value ?: return
        syncLibraryFromServer(srv)
    }

    private fun syncLibraryFromServer(server: PairedServerEntity) {
        scope.launch {
            val ep = ServerEndpointConfig(server.lastHostIp, server.lastPort, server.sessionToken)
            val libRes = apiClient.fetchLibrary(ep)
            libRes.onSuccess { dto ->
                _libraryItems.value = dto.items
                val caps = _deviceCapabilities.value ?: capabilityInspector.inspect(null).also {
                    _deviceCapabilities.value = it
                }
                _compatibilityByMediaId.value = dto.items.associate { item ->
                    item.mediaId to MediaCompatibilityClassifier.classify(item, caps)
                }
                pairingDao.upsertServer(server.copy(lastConnectedEpochMs = System.currentTimeMillis()))
            }.onFailure { err ->
                _statusMessage.value = "Library sync error: ${err.message}"
            }
        }
    }

    fun launchMediaPlayback(
        item: MediaItem,
        preferredEngine: PlayerEngineType = PlayerEngineType.AUTO,
        startPositionMs: Long? = null
    ) {
        val server = _activeServer.value ?: run {
            _statusMessage.value = "No connected Movifi Mobile server"
            return
        }
        bufferManager.updateServerEndpoint(server.lastHostIp, server.lastPort, server.sessionToken)
        scope.launch(Dispatchers.Main.immediate) {
            playerController.load(
                PlayerLoadRequest(
                    mediaItem = item,
                    serverId = server.serverId,
                    serverHost = server.lastHostIp,
                    serverPort = server.lastPort,
                    sessionToken = server.sessionToken,
                    preferredEngine = preferredEngine,
                    startPositionMs = startPositionMs,
                    restoreResumeState = (startPositionMs == null)
                )
            )
            _uiNavEvents.tryEmit(TvUiNavigationEvent.OpenRoute(RemoteScreenRoute.PLAYER))
        }
    }

    private suspend fun handleRemoteCommand(received: ReceivedControlCommand) {
        val cmd = received.command
        when (cmd) {
            is RemoteCommand.LoadMedia -> {
                val item = _libraryItems.value.firstOrNull { it.mediaId == cmd.mediaId }
                if (item != null) {
                    launchMediaPlayback(
                        item = item,
                        preferredEngine = cmd.preferredEngine,
                        startPositionMs = cmd.startPositionMs.takeIf { it > 0L }
                    )
                } else {
                    refreshLibrary()
                    val refreshed = _libraryItems.value.firstOrNull { it.mediaId == cmd.mediaId }
                    if (refreshed != null) {
                        launchMediaPlayback(refreshed, cmd.preferredEngine, cmd.startPositionMs.takeIf { it > 0L })
                    } else {
                        _statusMessage.value = "Requested media '${cmd.mediaId}' not found on server"
                    }
                }
            }
            is RemoteCommand.NavigateScreen -> {
                _uiNavEvents.tryEmit(TvUiNavigationEvent.OpenRoute(cmd.route))
            }
            RemoteCommand.NavigateBack -> {
                _uiNavEvents.tryEmit(TvUiNavigationEvent.Back)
            }
            RemoteCommand.DpadUp,
            RemoteCommand.DpadDown,
            RemoteCommand.DpadLeft,
            RemoteCommand.DpadRight,
            RemoteCommand.DpadSelect -> {
                _uiNavEvents.tryEmit(TvUiNavigationEvent.Dpad(cmd))
            }
            is RemoteCommand.SendTextInput -> {
                _uiNavEvents.tryEmit(TvUiNavigationEvent.TextInput(cmd.fieldId, cmd.text))
            }
            RemoteCommand.DisconnectSession -> {
                wsClient.disconnect()
                _activeServer.value = null
                _statusMessage.value = "Disconnected by Mobile remote"
            }
            else -> {
                scope.launch(Dispatchers.Main.immediate) {
                    playerController.executeRemoteCommand(cmd)
                }
            }
        }
        wsClient.sendAck(received.messageId)
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    override fun close() {
        wsClient.close()
        apiClient.close()
        qrReceiver.close()
        nsdHelper.close()
        scope.cancel()
    }
}
