package com.movifi.tv

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.RemoteScreenRoute
import com.movifi.tv.connectivity.TvUiNavigationEvent
import com.movifi.tv.ui.TvCacheDashboardScreen
import com.movifi.tv.ui.TvCapabilitiesAndSettingsScreen
import com.movifi.tv.ui.TvConnectionPairingScreen
import com.movifi.tv.ui.TvHomeLibraryScreen
import com.movifi.tv.ui.TvPlayerScreen
import kotlinx.coroutines.delay

private val MovifiTvColorScheme = darkColorScheme(
    primary = Color(0xFF4F8EF7),
    background = Color(0xFF0A0C10),
    surface = Color(0xFF141820),
    onBackground = Color(0xFFE8ECF4),
    onSurface = Color(0xFFE8ECF4)
)

@UnstableApi
class MainActivity : ComponentActivity() {

    private var osdStateToggle: (() -> Unit)? = null
    private var backOverrideHandler: (() -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme(colorScheme = MovifiTvColorScheme) {
                val vm: TvViewModel = viewModel()
                val route by vm.selectedRoute.collectAsState()
                val activeServer by vm.activeServer.collectAsState()
                val wsState by vm.wsConnectionState.collectAsState()
                val libraryItems by vm.libraryItems.collectAsState()
                val compatMap by vm.compatibilityByMediaId.collectAsState()
                val isScanning by vm.isScanning.collectAsState()
                val discoveredServers by vm.discoveredServers.collectAsState()
                val rememberedServers by vm.rememberedServers.collectAsState()
                val qrUri by vm.qrUri.collectAsState()
                val pendingInvite by vm.pendingQrInvite.collectAsState()
                val telemetry by vm.telemetry.collectAsState()
                val subtitleLines by vm.subtitleLines.collectAsState()
                val bufferPrefs by vm.bufferPreferences.collectAsState()
                val bufferSnapshot by vm.bufferSnapshot.collectAsState()
                val capabilities by vm.deviceCapabilities.collectAsState()
                val remoteHealth by vm.remoteServerHealth.collectAsState()
                val statusMsg by vm.statusMessage.collectAsState()
                val locations = remember(route) { vm.availableCacheLocations() }

                var osdVisible by remember { mutableStateOf(true) }
                var externalTextInput by remember { mutableStateOf("") }

                osdStateToggle = { osdVisible = !osdVisible }
                backOverrideHandler = {
                    if (route == RemoteScreenRoute.PLAYER && osdVisible) {
                        osdVisible = false
                        true
                    } else if (route != RemoteScreenRoute.HOME) {
                        vm.navigateTo(RemoteScreenRoute.HOME)
                        true
                    } else {
                        false
                    }
                }

                LaunchedEffect(osdVisible, route) {
                    if (route == RemoteScreenRoute.PLAYER && osdVisible) {
                        delay(7_000L)
                        osdVisible = false
                    }
                }

                LaunchedEffect(Unit) {
                    vm.uiNavEvents.collect { ev ->
                        when (ev) {
                            is TvUiNavigationEvent.OpenRoute -> {
                                vm.navigateTo(ev.route)
                                if (ev.route == RemoteScreenRoute.PLAYER) osdVisible = true
                            }
                            TvUiNavigationEvent.Back -> backOverrideHandler?.invoke()
                            is TvUiNavigationEvent.Dpad -> {
                                if (route == RemoteScreenRoute.PLAYER) {
                                    when (ev.cmd) {
                                        RemoteCommand.DpadSelect -> vm.playerController.togglePlayPause()
                                        RemoteCommand.DpadLeft -> vm.playerController.seekRelative(-telemetry.seekIntervalMs)
                                        RemoteCommand.DpadRight -> vm.playerController.seekRelative(+telemetry.seekIntervalMs)
                                        RemoteCommand.DpadUp, RemoteCommand.DpadDown -> osdVisible = !osdVisible
                                        else -> Unit
                                    }
                                }
                            }
                            is TvUiNavigationEvent.TextInput -> {
                                externalTextInput = ev.text
                            }
                        }
                    }
                }

                val activeMediaItem = remember(telemetry.mediaId, libraryItems) {
                    libraryItems.firstOrNull { it.mediaId == telemetry.mediaId }
                }

                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MovifiTvColorScheme.background)
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (route != RemoteScreenRoute.PLAYER) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MovifiTvColorScheme.surface)
                                    .padding(horizontal = 24.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val tabs = listOf(
                                    RemoteScreenRoute.HOME to "Library",
                                    RemoteScreenRoute.CONNECTION to "Connect & Pair",
                                    RemoteScreenRoute.PLAYER to "Now Playing",
                                    RemoteScreenRoute.CACHE_DASHBOARD to "Buffer & Cache",
                                    RemoteScreenRoute.SETTINGS to "Capabilities"
                                )
                                tabs.forEach { (r, label) ->
                                    if (route == r) {
                                        Button(onClick = { vm.navigateTo(r) }) { Text(label) }
                                    } else {
                                        OutlinedButton(onClick = { vm.navigateTo(r) }) { Text(label) }
                                    }
                                }
                            }
                        }

                        statusMsg?.let { msg ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF1E293B))
                                    .padding(horizontal = 24.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(msg, style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = { vm.clearStatusMessage() }) { Text("Dismiss") }
                            }
                        }

                        when (route) {
                            RemoteScreenRoute.HOME,
                            RemoteScreenRoute.LIBRARY -> TvHomeLibraryScreen(
                                activeServer = activeServer,
                                wsState = wsState,
                                libraryItems = libraryItems,
                                compatByMediaId = compatMap,
                                onGoConnect = { vm.navigateTo(RemoteScreenRoute.CONNECTION) },
                                onRefreshLibrary = { vm.refreshLibrary() },
                                onPlayMedia = { item, engine, pos -> vm.playMedia(item, engine, pos) }
                            )
                            RemoteScreenRoute.CONNECTION -> TvConnectionPairingScreen(
                                isScanning = isScanning,
                                discoveredServers = discoveredServers,
                                rememberedServers = rememberedServers,
                                qrUri = qrUri,
                                pendingQrInvite = pendingInvite,
                                externalInputText = externalTextInput,
                                onScan = { vm.triggerDiscoveryScan() },
                                onPairWithPin = { h, p, pin -> vm.pairWithPin(h, p, pin) },
                                onAcceptQrInvite = { vm.acceptPendingQrInvite() },
                                onDeclineQrInvite = { vm.declinePendingQrInvite() },
                                onRefreshQr = { vm.refreshQrCode() },
                                onConnectRemembered = { vm.connectToRemembered(it) },
                                onUnpair = { vm.unpairServer(it) }
                            )
                            RemoteScreenRoute.PLAYER -> TvPlayerScreen(
                                controller = vm.playerController,
                                telemetry = telemetry,
                                subtitleLines = subtitleLines,
                                showOsd = osdVisible,
                                activeItem = activeMediaItem,
                                onToggleOsd = { osdVisible = !osdVisible },
                                onRetryEngine = { eng ->
                                    activeMediaItem?.let {
                                        vm.playMedia(it, eng, telemetry.positionMs)
                                    }
                                },
                                onBackToHome = { vm.navigateTo(RemoteScreenRoute.HOME) }
                            )
                            RemoteScreenRoute.CACHE_DASHBOARD -> TvCacheDashboardScreen(
                                prefs = bufferPrefs,
                                snapshot = bufferSnapshot,
                                locations = locations,
                                onApplyStrategy = { vm.applyBufferStrategy(it) },
                                onUpdatePrefs = { vm.updateBufferPreferences(it) },
                                onSelectLocation = { vm.setCacheLocation(it) },
                                onClearCache = { vm.clearAllCache() },
                                onResetDefaults = { vm.resetBufferDefaults() }
                            )
                            RemoteScreenRoute.SETTINGS -> TvCapabilitiesAndSettingsScreen(
                                capabilities = capabilities,
                                remoteHealth = remoteHealth
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO) {
            osdStateToggle?.invoke()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && backOverrideHandler?.invoke() == true) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
