package com.movifi.mobile

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.movifi.core.model.HdrFormat
import com.movifi.core.model.MediaItem
import com.movifi.core.model.TrackType
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.server.ServerState
import com.movifi.mobile.library.LibraryScanState
import java.util.Locale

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

                var pendingPort by rememberSaveable {
                    mutableStateOf<Int?>(null)
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ ->
                    val portToStart = pendingPort ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
                    pendingPort = null
                    vm.startServer(portToStart)
                }

                val folderPickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocumentTree()
                ) { uri: Uri? ->
                    if (uri != null) {
                        vm.onFolderPicked(uri)
                    }
                }

                MobileLibraryServerScreen(
                    mediaItems = mediaItems,
                    scanState = scanState,
                    persistedFolders = persistedFolders,
                    serverState = serverState,
                    activeStreams = activeStreams,
                    onPickFolder = { folderPickerLauncher.launch(null) },
                    onRescan = { vm.rescanLibrary() },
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
                    onStopServer = { vm.stopServer() }
                )
            }
        }
    }
}

@Composable
fun MobileLibraryServerScreen(
    mediaItems: List<MediaItem>,
    scanState: LibraryScanState,
    persistedFolders: List<Uri>,
    serverState: ServerState,
    activeStreams: Int,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onStartServer: (Int) -> Unit,
    onStopServer: () -> Unit
) {
    var portText by rememberSaveable {
        mutableStateOf(MovifiProtocolConstants.DEFAULT_HTTP_PORT.toString())
    }

    Scaffold { paddingValues ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                Text(
                    text = "Movifi Mobile Server",
                    style = MaterialTheme.typography.headlineSmall
                )
                Spacer(modifier = Modifier.height(12.dp))

                ServerControlCard(
                    serverState = serverState,
                    activeStreams = activeStreams,
                    portText = portText,
                    onPortChanged = { portText = it.filter(Char::isDigit).take(5) },
                    onStartServer = {
                        val parsed = portText.toIntOrNull() ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT
                        onStartServer(parsed)
                    },
                    onStopServer = onStopServer
                )

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onPickFolder,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Add Media Folder")
                    }
                    OutlinedButton(
                        onClick = onRescan,
                        enabled = scanState !is LibraryScanState.Scanning,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Rescan Library")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                ScanStatusBanner(scanState = scanState, folderCount = persistedFolders.size)

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Indexed Media (${mediaItems.size})",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (mediaItems.isEmpty()) {
                    Text(
                        text = "No videos indexed yet. Select a folder via SAF to index local movies.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(mediaItems, key = { it.mediaId }) { item ->
                            MediaItemCard(item = item)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerControlCard(
    serverState: ServerState,
    activeStreams: Int,
    portText: String,
    onPortChanged: (String) -> Unit,
    onStartServer: () -> Unit,
    onStopServer: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            val statusLabel = when (serverState) {
                ServerState.Stopped -> "Stopped"
                ServerState.Starting -> "Starting..."
                is ServerState.Running -> "Running on ${serverState.host}:${serverState.port}"
                ServerState.Stopping -> "Stopping..."
                is ServerState.Failed -> "Failed: ${serverState.reason}"
            }
            Text(text = "HTTP Range Server: $statusLabel", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "Active streams: $activeStreams",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = onPortChanged,
                    label = { Text("Port") },
                    singleLine = true,
                    enabled = serverState is ServerState.Stopped || serverState is ServerState.Failed,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f)
                )
                if (serverState is ServerState.Running || serverState is ServerState.Starting) {
                    OutlinedButton(onClick = onStopServer) {
                        Text("Stop")
                    }
                } else {
                    Button(onClick = onStartServer) {
                        Text("Start")
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanStatusBanner(scanState: LibraryScanState, folderCount: Int) {
    when (scanState) {
        LibraryScanState.Idle -> {
            Text(
                text = "Persisted SAF folders: $folderCount",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
        }

        is LibraryScanState.Scanning -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Scanning ${scanState.currentFolder}: ${scanState.filesDiscovered} found, ${scanState.filesIndexed} indexed",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        is LibraryScanState.Completed -> {
            val revokedNote = if (scanState.revokedTreeUris.isNotEmpty()) {
                " • ${scanState.revokedTreeUris.size} folder permission(s) revoked"
            } else {
                ""
            }
            Text(
                text = "Scan complete: ${scanState.discoveredCount} videos, ${scanState.unavailableCount} unavailable$revokedNote",
                style = MaterialTheme.typography.bodySmall
            )
        }

        is LibraryScanState.Error -> {
            Text(
                text = "Scan error: ${scanState.message}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun MediaItemCard(item: MediaItem) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(text = item.title, style = MaterialTheme.typography.titleSmall)
            val statusText = if (item.isAvailable) "Available" else "Unavailable / Revoked"
            Text(
                text = "${item.containerFormat} • ${formatBytes(item.fileSizeBytes)} • ${item.tracks.size} tracks • ${item.externalSubtitles.size} subs • $statusText",
                style = MaterialTheme.typography.bodySmall,
                color = if (item.isAvailable) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            val trackSummary = buildTrackSummary(item)
            if (trackSummary != null) {
                Text(
                    text = trackSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                )
            }
        }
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
    if (embeddedSubs > 0) {
        parts += "$embeddedSubs embedded sub"
    }
    return parts.joinToString(" • ").ifBlank { null }
}

private fun formatBytes(bytes: Long): String {
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return when {
        bytes >= gib -> String.format(Locale.US, "%.2f GiB", bytes / gib)
        bytes >= mib -> String.format(Locale.US, "%.1f MiB", bytes / mib)
        else -> "$bytes B"
    }
}
