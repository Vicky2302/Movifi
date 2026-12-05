package com.movifi.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.TrackType
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.mobile.library.LibraryScanState

private val MovifiDarkColorScheme = darkColorScheme(
    primary = Color(0xFF4F8EF7),
    background = Color(0xFF0D0F14),
    surface = Color(0xFF161A22),
    onBackground = Color(0xFFE8ECF4),
    onSurface = Color(0xFFE8ECF4)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            MaterialTheme(colorScheme = MovifiDarkColorScheme) {
                val vm: MobileLibraryViewModel = viewModel()
                val mediaItems by vm.mediaItems.collectAsState()
                val scanState by vm.scanState.collectAsState()
                val persistedFolders by vm.persistedFolders.collectAsState()
                val serverState by vm.serverState.collectAsState()
                val activeStreams by vm.activeStreamCount.collectAsState()
                val pinState by vm.pairingPinState.collectAsState()
                val hotspotStatus by vm.hotspotStatus.collectAsState()
                val connectedTvs by vm.connectedTvs.collectAsState()
                val pairedDevices by vm.pairedDevices.collectAsState()
                val activeTargetTvId by vm.activeTargetTvId.collectAsState()
                val activeTelemetry by vm.activeTelemetry.collectAsState()
                val streamingPrefs by vm.streamingPreferences.collectAsState()
                val deviceHealth by vm.deviceHealth.collectAsState()
                val history by vm.playbackHistory.collectAsState()
                val events by vm.diagnosticEvents.collectAsState()
                val statusBanner by vm.statusBanner.collectAsState()

                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                var selectedItem by remember { mutableStateOf<MediaItem?>(null) }
                var pendingPort by rememberSaveable { mutableStateOf<Int?>(null) }
                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(statusBanner) {
                    statusBanner?.let { msg ->
                        snackbarHostState.showSnackbar(msg)
                        vm.clearBanner()
                    }
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ ->
                    val portToStart = pendingPort ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
                    pendingPort = null
                    vm.startServer(portToStart)
                }

                val hotspotPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { grants ->
                    val fineOrNearbyGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        grants[Manifest.permission.NEARBY_WIFI_DEVICES] == true
                    } else {
                        grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
                    }
                    if (fineOrNearbyGranted) vm.startLocalOnlyHotspot()
                }

                val folderPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { uri: Uri? ->
                    if (uri != null) {
                        vm.onFolderPicked(uri)
                    }
                }

                selectedItem?.let { detailItem ->
                    MobileMediaDetailsDialog(
                        item = detailItem,
                        canSendToTv = connectedTvs.isNotEmpty(),
                        onPlayOnTv = { vm.playMediaOnTv(detailItem.mediaId) },
                        onDismiss = { selectedItem = null }
                    )
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        NavigationBar(containerColor = MovifiDarkColorScheme.surface) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.FolderOpen, contentDescription = "Library") },
                                label = { Text("Library") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.CastConnected, contentDescription = "Connect") },
                                label = { Text("Connect") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.SettingsRemote, contentDescription = "Remote") },
                                label = { Text("Remote") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                icon = { Icon(Icons.Default.Tune, contentDescription = "Diagnostics") },
                                label = { Text("Settings") }
                            )
                        }
                    }
                ) { paddingValues ->
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                    ) {
                        when (selectedTab) {
                            0 -> MobileLibraryTab(
                                mediaItems = mediaItems,
                                scanState = scanState,
                                persistedFolders = persistedFolders,
                                canCastToTv = connectedTvs.isNotEmpty(),
                                onPickFolder = { folderPickerLauncher.launch(null) },
                                onRescan = { vm.rescanLibrary() },
                                onInspectItem = { selectedItem = it },
                                onPlayOnTv = {
                                    vm.playMediaOnTv(it.mediaId)
                                    selectedTab = 2
                                }
                            )
                            1 -> MobileConnectPairTab(
                                serverState = serverState,
                                activeStreams = activeStreams,
                                hotspotStatus = hotspotStatus,
                                pinState = pinState,
                                connectedTvs = connectedTvs,
                                pairedDevices = pairedDevices,
                                activeTargetTvId = activeTargetTvId,
                                onStartServer = { port ->
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        ContextCompat.checkSelfPermission(
                                            this@MainActivity,
                                            Manifest.permission.POST_NOTIFICATIONS
                                        ) != PackageManager.PERMISSION_GRANTED
                                    ) {
                                        pendingPort = port
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        vm.startServer(port)
                                    }
                                },
                                onStopServer = { vm.stopServer() },
                                onGeneratePin = { vm.generatePairingPin() },
                                onPushQrInvite = { uri -> vm.pushQrPairingInvite(uri) },
                                onSelectTv = { vm.selectTargetTv(it) },
                                onRevokeDevice = { vm.revokePairedDevice(it) },
                                onOpenSystemHotspot = { vm.openSystemHotspotSettings() },
                                onToggleLocalHotspot = { start ->
                                    if (!start) {
                                        vm.stopLocalOnlyHotspot()
                                    } else {
                                        val requiredPerms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                                        } else {
                                            arrayOf(
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                Manifest.permission.ACCESS_COARSE_LOCATION
                                            )
                                        }
                                        val primaryPerm = requiredPerms.first()
                                        if (ContextCompat.checkSelfPermission(this@MainActivity, primaryPerm) == PackageManager.PERMISSION_GRANTED) {
                                            vm.startLocalOnlyHotspot()
                                        } else {
                                            hotspotPermissionLauncher.launch(requiredPerms)
                                        }
                                    }
                                },
                                onRefreshNetwork = { vm.refreshNetworkStatus() }
                            )
                            2 -> MobileRemoteTab(
                                telemetry = activeTelemetry,
                                connectedTvCount = connectedTvs.size,
                                onCommand = { cmd -> vm.sendRemoteCommand(cmd) }
                            )
                            else -> MobileDiagnosticsAndSettingsTab(
                                prefs = streamingPrefs,
                                telemetry = activeTelemetry,
                                health = deviceHealth,
                                history = history,
                                events = events,
                                onUpdatePrefs = { transform -> vm.updateStreamingPreferences(transform) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileLibraryTab(
    mediaItems: List<MediaItem>,
    scanState: LibraryScanState,
    persistedFolders: List<Uri>,
    canCastToTv: Boolean,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onInspectItem: (MediaItem) -> Unit,
    onPlayOnTv: (MediaItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(text = "Movifi Library", style = MaterialTheme.typography.headlineSmall)
        Spacer(modifier = Modifier.height(10.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPickFolder, modifier = Modifier.weight(1f)) { Text("Add Media Folder") }
            OutlinedButton(
                onClick = onRescan,
                enabled = scanState !is LibraryScanState.Scanning,
                modifier = Modifier.weight(1f)
            ) { Text("Rescan") }
        }
        Spacer(modifier = Modifier.height(8.dp))
        ScanStatusBanner(scanState = scanState, folderCount = persistedFolders.size)
        Spacer(modifier = Modifier.height(10.dp))

        Text("Indexed Media (${mediaItems.size})", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))

        if (mediaItems.isEmpty()) {
            Text(
                text = "No videos indexed yet. Tap 'Add Media Folder' to select a folder via SAF.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(mediaItems, key = { it.mediaId }) { item ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onInspectItem(item) }
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text = item.title, style = MaterialTheme.typography.titleSmall)
                            val statusText = if (item.isAvailable) "Available" else "Unavailable / Revoked"
                            Text(
                                text = "${item.containerFormat} • ${formatByteSize(item.fileSizeBytes)} • ${item.tracks.size} tracks • ${item.externalSubtitles.size} subs • $statusText",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (item.isAvailable) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                                else MaterialTheme.colorScheme.error
                            )
                            buildTrackSummary(item)?.let { summary ->
                                Text(
                                    text = summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { onInspectItem(item) }) { Text("Details") }
                                if (canCastToTv && item.isAvailable) {
                                    Button(onClick = { onPlayOnTv(item) }) { Text("Play on TV") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanStatusBanner(scanState: LibraryScanState, folderCount: Int) {
    when (scanState) {
        LibraryScanState.Idle -> Text(
            text = "Persisted SAF folders: $folderCount",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
        is LibraryScanState.Scanning -> Column(modifier = Modifier.fillMaxWidth()) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Scanning ${scanState.currentFolder}: ${scanState.filesDiscovered} found, ${scanState.filesIndexed} indexed",
                style = MaterialTheme.typography.bodySmall
            )
        }
        is LibraryScanState.Completed -> {
            val revoked = if (scanState.revokedTreeUris.isNotEmpty()) " • ${scanState.revokedTreeUris.size} revoked" else ""
            Text("Scan complete: ${scanState.discoveredCount} videos, ${scanState.unavailableCount} unavailable$revoked", style = MaterialTheme.typography.bodySmall)
        }
        is LibraryScanState.Error -> Text(
            text = "Scan error: ${scanState.message}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

private fun buildTrackSummary(item: MediaItem): String? {
    if (item.tracks.isEmpty()) return null
    val video = item.tracks.firstOrNull { it.trackType == TrackType.VIDEO }
    val audioTracks = item.tracks.filter { it.trackType == TrackType.AUDIO }
    val embeddedSubs = item.tracks.count { it.trackType == TrackType.SUBTITLE }
    val parts = mutableListOf<String>()
    if (video != null) {
        val res = if (video.width != null && video.height != null) "${video.width}x${video.height}" else null
        val hdr = video.hdrFormat?.takeIf { it != HdrFormat.SDR && it != HdrFormat.UNKNOWN }?.name
        parts += listOfNotNull(video.codec, res, hdr).joinToString(" ")
    }
    if (audioTracks.isNotEmpty()) {
        val codecs = audioTracks.map { it.codec }.distinct().joinToString("/")
        val maxCh = audioTracks.mapNotNull { it.channelCount }.maxOrNull()
        val chTag = if (maxCh != null && maxCh > 2) " (${if (maxCh == 6) "5.1" else "${maxCh}ch"})" else ""
        parts += "${audioTracks.size} audio [$codecs$chTag]"
    }
    if (embeddedSubs > 0) parts += "$embeddedSubs embedded sub"
    return parts.joinToString(" • ").ifBlank { null }
}
