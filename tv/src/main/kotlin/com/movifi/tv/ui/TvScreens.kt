package com.movifi.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.movifi.core.client.DiscoveredServer
import com.movifi.core.client.PendingQrInvite
import com.movifi.core.client.WsConnectionState
import com.movifi.core.compatibility.DeviceMediaCapabilities
import com.movifi.core.database.tv.PairedServerEntity
import com.movifi.core.model.AspectRatioMode
import com.movifi.core.model.BufferSnapshot
import com.movifi.core.model.BufferStrategy
import com.movifi.core.model.CacheLocationInfo
import com.movifi.core.model.CacheMode
import com.movifi.core.model.CachePolicy
import com.movifi.core.model.CompatibilityReport
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlaybackClassification
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.TrackType
import com.movifi.core.model.TvBufferPreferences
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.player.MovifiPlayerController
import com.movifi.core.player.MovifiPlayerSurface
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.ServerHealthDto
import java.util.Locale

@Composable
fun TvHomeLibraryScreen(
    activeServer: PairedServerEntity?,
    wsState: WsConnectionState,
    libraryItems: List<MediaItem>,
    compatByMediaId: Map<String, CompatibilityReport>,
    onGoConnect: () -> Unit,
    onRefreshLibrary: () -> Unit,
    onPlayMedia: (MediaItem, PlayerEngineType, Long?) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("Movifi Android TV", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = if (activeServer != null) {
                        "Connected: ${activeServer.serverName} (${activeServer.lastHostIp}:${activeServer.lastPort}) • WS: $wsState"
                    } else {
                        "Not paired to a Mobile Server"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (activeServer != null) {
                    OutlinedButton(onClick = onRefreshLibrary) { Text("Refresh Library") }
                }
                Button(onClick = onGoConnect) { Text(if (activeServer == null) "Connect / Pair" else "Connections") }
            }
        }

        if (libraryItems.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("No Movies Available", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (activeServer == null) {
                            "Select 'Connect / Pair' above to discover Movifi Mobile via Wi-Fi / Hotspot, scan QR, or enter PIN."
                        } else {
                            "Library is empty. Select a folder in Movifi Mobile and click 'Refresh Library'."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(libraryItems, key = { it.mediaId }) { item ->
                    val report = compatByMediaId[item.mediaId]
                    val video = item.tracks.firstOrNull { it.trackType == TrackType.VIDEO }
                    val audios = item.tracks.filter { it.trackType == TrackType.AUDIO }
                    val subs = item.tracks.filter { it.trackType == TrackType.SUBTITLE }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${formatBytesTv(item.fileSizeBytes)} • ${item.containerFormat} • ${video?.codec ?: "?"} ${video?.width ?: "?"}x${video?.height ?: "?"} HDR=${video?.hdrFormat?.name ?: "SDR"} • ${audios.size} audio • ${subs.size + item.externalSubtitles.size} subs",
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (report != null) {
                                Text(
                                    "Compat: ${report.classification} (${report.recommendedEngine}) • HW Video=${report.hardwareAcceleratedVideo} — ${report.primaryReason}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when (report.classification) {
                                        PlaybackClassification.DIRECT_PLAYBACK -> Color(0xFF7CE8A0)
                                        PlaybackClassification.ALTERNATIVE_ENGINE_REQUIRED -> Color(0xFFFFD166)
                                        else -> MaterialTheme.colorScheme.error
                                    }
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onPlayMedia(item, PlayerEngineType.AUTO, null) }) {
                                    Text("Play (Auto)")
                                }
                                OutlinedButton(onClick = { onPlayMedia(item, PlayerEngineType.MEDIA3, null) }) {
                                    Text("Media3")
                                }
                                OutlinedButton(onClick = { onPlayMedia(item, PlayerEngineType.LIBVLC, null) }) {
                                    Text("LibVLC")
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
fun TvConnectionPairingScreen(
    isScanning: Boolean,
    discoveredServers: List<DiscoveredServer>,
    rememberedServers: List<PairedServerEntity>,
    qrUri: String,
    pendingQrInvite: PendingQrInvite?,
    externalInputText: String,
    onScan: () -> Unit,
    onPairWithPin: (String, Int, String) -> Unit,
    onAcceptQrInvite: () -> Unit,
    onDeclineQrInvite: () -> Unit,
    onRefreshQr: () -> Unit,
    onConnectRemembered: (PairedServerEntity) -> Unit,
    onUnpair: (PairedServerEntity) -> Unit
) {
    var hostInput by rememberSaveable { mutableStateOf("192.168.43.1") }
    var portInput by rememberSaveable { mutableStateOf(MovifiProtocolConstants.DEFAULT_HTTP_PORT.toString()) }
    var pinInput by rememberSaveable { mutableStateOf("") }

    if (externalInputText.isNotBlank() && externalInputText.length == 6 && externalInputText.all(Char::isDigit)) {
        pinInput = externalInputText
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Left: Discovery, PIN & Remembered Servers
        Column(
            modifier = Modifier
                .weight(1.3f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Discover & Pair Server", style = MaterialTheme.typography.titleLarge)
                Button(onClick = onScan, enabled = !isScanning) {
                    Text(if (isScanning) "Scanning..." else "Scan Network")
                }
            }

            if (pendingQrInvite != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2A3C)),
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Confirm Pairing Invitation", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Allow '${pendingQrInvite.invite.serverName}' (${pendingQrInvite.invite.hostIp}:${pendingQrInvite.invite.httpPort}) to pair with this TV?",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onAcceptQrInvite) { Text("Accept & Pair") }
                            OutlinedButton(onClick = onDeclineQrInvite) { Text("Decline") }
                        }
                    }
                }
            }

            if (discoveredServers.isNotEmpty()) {
                Text("Discovered Mobile Servers (${discoveredServers.size})", style = MaterialTheme.typography.titleSmall)
                discoveredServers.forEach { srv ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(srv.serverName, style = MaterialTheme.typography.titleSmall)
                                Text("${srv.hostIp}:${srv.httpPort} • ${srv.source}", style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(onClick = {
                                hostInput = srv.hostIp
                                portInput = srv.httpPort.toString()
                            }) { Text("Select") }
                        }
                    }
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("PIN Pairing (Manual or Selected Server)", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hostInput,
                            onValueChange = { hostInput = it },
                            label = { Text("Host IP") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it.filter(Char::isDigit).take(5) },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(6) },
                        label = { Text("6-Digit PIN from Mobile") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            onPairWithPin(hostInput, portInput.toIntOrNull() ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT, pinInput)
                        },
                        enabled = hostInput.isNotBlank() && pinInput.length == 6,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Confirm & Pair with PIN") }
                }
            }

            if (rememberedServers.isNotEmpty()) {
                Text("Remembered Servers (${rememberedServers.size})", style = MaterialTheme.typography.titleSmall)
                rememberedServers.forEach { srv ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(srv.serverName, style = MaterialTheme.typography.titleSmall)
                                Text("${srv.lastHostIp}:${srv.lastPort}", style = MaterialTheme.typography.bodySmall)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(onClick = { onConnectRemembered(srv) }) { Text("Connect") }
                                OutlinedButton(
                                    onClick = { onUnpair(srv) },
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                ) { Text("Unpair") }
                            }
                        }
                    }
                }
            }
        }

        // Right: QR Pairing Panel
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.weight(0.7f)
        ) {
            Column(
                modifier = Modifier.padding(16.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("QR Pairing", style = MaterialTheme.typography.titleMedium)
                TvQrCodeImage(payload = qrUri, size = 180.dp)
                Text(
                    qrUri,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                )
                OutlinedButton(onClick = onRefreshQr) { Text("Rotate QR Challenge") }
            }
        }
    }
}

@UnstableApi
@Composable
fun TvPlayerScreen(
    controller: MovifiPlayerController,
    telemetry: TvTelemetrySnapshot,
    subtitleLines: List<String>,
    showOsd: Boolean,
    activeItem: MediaItem?,
    onToggleOsd: () -> Unit,
    onRetryEngine: (PlayerEngineType) -> Unit,
    onBackToHome: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        MovifiPlayerSurface(
            controller = controller,
            activeEngine = telemetry.activeEngine,
            aspectRatioMode = telemetry.aspectRatioMode,
            modifier = Modifier.fillMaxSize()
        )

        // Timed / Stylized Subtitle Overlay
        if (telemetry.subtitlesEnabled && subtitleLines.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = (420f * telemetry.subtitleStyle.bottomFraction).dp.coerceIn(24.dp, 140.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                subtitleLines.forEach { line ->
                    Text(
                        text = line,
                        color = Color(telemetry.subtitleStyle.colorArgb),
                        fontSize = telemetry.subtitleStyle.sizeSp.sp
                    )
                }
            }
        }

        // Error & Recovery Banner
        if (telemetry.playbackState == PlaybackState.ERROR && telemetry.errorMessage != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF28161A)),
                modifier = Modifier.align(Alignment.Center).padding(32.dp)
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Playback Recovery Required", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                    Text(telemetry.errorMessage!!, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (activeItem != null) {
                            Button(onClick = { onRetryEngine(PlayerEngineType.LIBVLC) }) {
                                Text("Try LibVLC Fallback")
                            }
                            OutlinedButton(onClick = { onRetryEngine(PlayerEngineType.MEDIA3) }) {
                                Text("Retry Media3")
                            }
                        }
                        OutlinedButton(onClick = onBackToHome) { Text("Back to Library") }
                    }
                }
            }
        }

        // D-pad & Remote OSD Overlay
        if (showOsd) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xD80A0C10))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text(telemetry.mediaTitle ?: "Player Idle", style = MaterialTheme.typography.titleMedium)
                        val bufSnap = telemetry.bufferSnapshot
                        Text(
                            "Engine: ${telemetry.activeEngine} • State: ${telemetry.playbackState} • Ahead: ${(bufSnap?.bufferedAheadMs ?: 0L) / 1000}s • Speed: ${String.format(Locale.US, "%.1f", (bufSnap?.downloadSpeedBps ?: 0L) / 1_000_000.0)} Mbps",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedButton(onClick = onToggleOsd) { Text("Hide OSD") }
                }

                val dur = telemetry.durationMs.coerceAtLeast(1L)
                LinearProgressIndicator(
                    progress = { (telemetry.positionMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatDurationTv(telemetry.positionMs), style = MaterialTheme.typography.bodySmall)
                    Text(formatDurationTv(telemetry.durationMs), style = MaterialTheme.typography.bodySmall)
                }

                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { controller.seekRelative(-30_000L) }) { Text("-30s") }
                    Button(onClick = { controller.togglePlayPause() }) {
                        Text(if (telemetry.playbackState == PlaybackState.PLAYING) "Pause" else "Play")
                    }
                    OutlinedButton(onClick = { controller.seekRelative(+30_000L) }) { Text("+30s") }
                    OutlinedButton(onClick = {
                        val tracks = telemetry.availableAudioTracks
                        if (tracks.isNotEmpty()) {
                            val idx = tracks.indexOfFirst { it.trackId == telemetry.activeAudioTrackId }
                            controller.selectAudioTrack(tracks[(idx + 1) % tracks.size].trackId)
                        }
                    }) {
                        val activeAudio = telemetry.availableAudioTracks.firstOrNull { it.trackId == telemetry.activeAudioTrackId }
                        Text("Audio: ${activeAudio?.language ?: activeAudio?.codec ?: "Default"}")
                    }
                    OutlinedButton(onClick = {
                        val subs = telemetry.availableSubtitleTracks
                        if (!telemetry.subtitlesEnabled && subs.isNotEmpty()) {
                            controller.selectSubtitleTrack(subs.first().trackId)
                        } else if (subs.isNotEmpty()) {
                            val idx = subs.indexOfFirst { it.trackId == telemetry.activeSubtitleTrackId }
                            if (idx + 1 < subs.size) controller.selectSubtitleTrack(subs[idx + 1].trackId)
                            else controller.selectSubtitleTrack(null)
                        } else {
                            controller.setSubtitlesEnabled(!telemetry.subtitlesEnabled)
                        }
                    }) {
                        Text("Sub: ${if (!telemetry.subtitlesEnabled) "Off" else telemetry.activeSubtitleTrackId?.substringAfterLast(':') ?: "On"}")
                    }
                    OutlinedButton(onClick = {
                        val modes = AspectRatioMode.entries
                        controller.setAspectRatioMode(modes[(telemetry.aspectRatioMode.ordinal + 1) % modes.size])
                    }) { Text("Aspect: ${telemetry.aspectRatioMode}") }
                    OutlinedButton(onClick = {
                        val nextSpd = when (telemetry.playbackSpeed) {
                            1.0f -> 1.25f
                            1.25f -> 1.5f
                            1.5f -> 2.0f
                            else -> 1.0f
                        }
                        controller.setPlaybackSpeed(nextSpd)
                    }) { Text("${telemetry.playbackSpeed}x") }
                    if (activeItem != null) {
                        OutlinedButton(onClick = {
                            val next = if (telemetry.activeEngine == PlayerEngineType.MEDIA3) PlayerEngineType.LIBVLC else PlayerEngineType.MEDIA3
                            onRetryEngine(next)
                        }) { Text("Switch Engine") }
                    }
                }
            }
        }
    }
}

@Composable
fun TvCacheDashboardScreen(
    prefs: TvBufferPreferences,
    snapshot: BufferSnapshot,
    locations: List<CacheLocationInfo>,
    onApplyStrategy: (BufferStrategy) -> Unit,
    onUpdatePrefs: ((TvBufferPreferences) -> TvBufferPreferences) -> Unit,
    onSelectLocation: (String) -> Unit,
    onClearCache: () -> Unit,
    onResetDefaults: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Buffer & Disk Cache Engine", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onResetDefaults) { Text("Reset Defaults") }
                Button(onClick = onClearCache) { Text("Clear Cache Now") }
            }
        }

        // Live Cache Usage Monitoring
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Live Telemetry • Health: ${snapshot.state}", style = MaterialTheme.typography.titleMedium)
                val progress = if (snapshot.effectiveDiskBudgetBytes > 0L) {
                    (snapshot.diskUsedBytes.toFloat() / snapshot.effectiveDiskBudgetBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    "Disk Used: ${formatBytesTv(snapshot.diskUsedBytes)} / Effective Budget: ${formatBytesTv(snapshot.effectiveDiskBudgetBytes)} • System Free: ${formatBytesTv(snapshot.freeStorageBytes)} (Reserve Floor: ${formatBytesTv(snapshot.minFreeSpaceReserveBytes)})",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "RAM Window: ${formatBytesTv(snapshot.ramUsedBytes.toLong())} / ${formatBytesTv(snapshot.ramBudgetBytes.toLong())} • Buffered Ahead: ${snapshot.bufferedAheadMs / 1000}s • Speed: ${String.format(Locale.US, "%.1f", snapshot.downloadSpeedBps / 1_000_000.0)} Mbps",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Chunks: ${snapshot.cachedChunkCount}/${snapshot.totalChunks} Complete • Pinned: ${snapshot.pinnedChunkCount} • Evicted: ${snapshot.evictedChunkCount} • Recovered Corrupt: ${snapshot.corruptChunksRecovered}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // Strategy Presets
        Text("Buffering Strategy", style = MaterialTheme.typography.titleMedium)
        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BufferStrategy.entries.forEach { strat ->
                FilterChip(
                    selected = prefs.strategy == strat,
                    onClick = { onApplyStrategy(strat) },
                    label = { Text(strat.name) }
                )
            }
        }

        // 1. Separate Setting Group: HTTP Chunk Transfer
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("1. HTTP Chunk Transfer (Separate from Duration & Disk)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Chunk Size: ${prefs.httpChunkConfig.chunkSizeBytes / (1024 * 1024)} MiB • Concurrent Workers: ${prefs.httpChunkConfig.maxConcurrentDownloads}",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(2, 4, 8, 16).forEach { mib ->
                        FilterChip(
                            selected = prefs.httpChunkConfig.chunkSizeBytes == mib * 1024 * 1024,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(
                                        strategy = BufferStrategy.CUSTOM,
                                        httpChunkConfig = it.httpChunkConfig.copy(chunkSizeBytes = mib * 1024 * 1024)
                                    )
                                }
                            },
                            label = { Text("$mib MiB") }
                        )
                    }
                    listOf(1, 2, 3, 4).forEach { workers ->
                        FilterChip(
                            selected = prefs.httpChunkConfig.maxConcurrentDownloads == workers,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(
                                        strategy = BufferStrategy.CUSTOM,
                                        httpChunkConfig = it.httpChunkConfig.copy(maxConcurrentDownloads = workers)
                                    )
                                }
                            },
                            label = { Text("${workers}x Conn") }
                        )
                    }
                }
            }
        }

        // 2. Separate Setting Group: Playback Buffer Durations
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("2. Playback Buffer Durations (Milliseconds)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Initial: ${prefs.playbackDurations.initialBufferMs}ms • Forward: ${prefs.playbackDurations.forwardBufferMs / 1000}s • Back: ${prefs.playbackDurations.backBufferMs / 1000}s",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15_000L, 30_000L, 60_000L, 90_000L).forEach { fwd ->
                        FilterChip(
                            selected = prefs.playbackDurations.forwardBufferMs == fwd,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(
                                        strategy = BufferStrategy.CUSTOM,
                                        playbackDurations = it.playbackDurations.copy(forwardBufferMs = fwd)
                                    )
                                }
                            },
                            label = { Text("Fwd ${fwd / 1000}s") }
                        )
                    }
                    listOf(1_000L, 2_000L, 4_000L).forEach { initMs ->
                        FilterChip(
                            selected = prefs.playbackDurations.initialBufferMs == initMs,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(
                                        strategy = BufferStrategy.CUSTOM,
                                        playbackDurations = it.playbackDurations.copy(initialBufferMs = initMs)
                                    )
                                }
                            },
                            label = { Text("Start ${initMs / 1000.0}s") }
                        )
                    }
                }
            }
        }

        // 3. Separate Setting Group: Disk Cache Allocation, Policy, Mode & Location
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("3. Disk Cache Allocation, Policy & Storage Location", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Max Cap: ${formatBytesTv(prefs.diskCache.maxDiskCacheBytes)} • Free-Space Reserve: ${formatBytesTv(prefs.diskCache.minFreeSpaceReserveBytes)}",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(256L, 512L, 1024L, 2560L, 4096L).forEach { mib ->
                        FilterChip(
                            selected = prefs.diskCache.maxDiskCacheBytes == mib * 1024L * 1024L,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(
                                        strategy = BufferStrategy.CUSTOM,
                                        diskCache = it.diskCache.copy(maxDiskCacheBytes = mib * 1024L * 1024L)
                                    )
                                }
                            },
                            label = { Text(if (mib >= 1024) "${String.format(Locale.US, "%.1f", mib / 1024.0)} GiB" else "$mib MiB") }
                        )
                    }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CachePolicy.entries.forEach { pol ->
                        FilterChip(
                            selected = prefs.diskCache.cachePolicy == pol,
                            onClick = {
                                onUpdatePrefs { it.copy(diskCache = it.diskCache.copy(cachePolicy = pol)) }
                            },
                            label = { Text("Policy: ${pol.name}") }
                        )
                    }
                    CacheMode.entries.forEach { mode ->
                        FilterChip(
                            selected = prefs.diskCache.cacheMode == mode,
                            onClick = {
                                onUpdatePrefs {
                                    it.copy(diskCache = it.diskCache.copy(cacheMode = mode, autoCleanupOnExit = mode == CacheMode.TEMPORARY))
                                }
                            },
                            label = { Text("Mode: ${mode.name}") }
                        )
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Prefetching Enabled (Adaptive Network Tuning=${prefs.prefetch.adaptiveNetworkOptimization})", style = MaterialTheme.typography.bodySmall)
                    Switch(
                        checked = prefs.prefetch.enabled,
                        onCheckedChange = { enabled ->
                            onUpdatePrefs { it.copy(prefetch = it.prefetch.copy(enabled = enabled)) }
                        }
                    )
                }
                HorizontalDivider()
                Text("Cache Storage Locations", style = MaterialTheme.typography.labelLarge)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    locations.forEach { loc ->
                        FilterChip(
                            selected = prefs.diskCache.cacheLocationId == loc.locationId,
                            onClick = { onSelectLocation(loc.locationId) },
                            label = { Text("${loc.label} (${formatBytesTv(loc.availableBytes)} free)") }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun TvCapabilitiesAndSettingsScreen(
    capabilities: DeviceMediaCapabilities?,
    remoteHealth: ServerHealthDto?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("TV Hardware Decoding & System Telemetry", style = MaterialTheme.typography.headlineSmall)
        remoteHealth?.let { srv ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Mobile Server Health: ${srv.serverName}", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Battery: ${srv.deviceHealth.batteryPercent}% • Thermal: ${srv.deviceHealth.thermalLevel} • Streams: ${srv.activeStreamCount}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        if (capabilities == null) {
            Text("Inspecting MediaCodecList...", style = MaterialTheme.typography.bodyMedium)
        } else {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Audio Output Capabilities", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "HDMI/Digital Output: ${capabilities.audioCapabilities.hasHdmiOrDigitalOut} • Max Ch: ${capabilities.audioCapabilities.maxChannelCount} • Fixed System Volume: ${capabilities.audioCapabilities.isVolumeFixed}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Direct Passthrough Encodings: ${capabilities.audioCapabilities.directEncodings}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("Display HDR Types: ${capabilities.displayHdrTypes}", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("Detected Video Decoders (${capabilities.videoDecoders.size})", style = MaterialTheme.typography.titleMedium)
            capabilities.videoDecoders.forEach { dec ->
                Text(
                    "• ${dec.codecName} [${dec.mimeType}] • HW=${dec.isHardwareAccelerated} • Max=${dec.maxWidth}x${dec.maxHeight}@${dec.maxFrameRate}fps • HDR10=${dec.supportsHdr10}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun formatBytesTv(bytes: Long): String {
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return when {
        bytes >= gib -> String.format(Locale.US, "%.2f GiB", bytes / gib)
        bytes >= mib -> String.format(Locale.US, "%.1f MiB", bytes / mib)
        bytes >= 1024L -> "${bytes / 1024L} KiB"
        else -> "$bytes B"
    }
}

private fun formatDurationTv(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}
