package com.movifi.mobile

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.movifi.core.database.mobile.DiagnosticEventEntity
import com.movifi.core.database.mobile.PairedDeviceEntity
import com.movifi.core.database.mobile.PlaybackHistoryEntity
import com.movifi.core.diagnostics.HotspotStatusInfo
import com.movifi.core.model.AspectRatioMode
import com.movifi.core.model.DeviceHealthSnapshot
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MobileStreamingPreferences
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.RemoteScreenRoute
import com.movifi.core.model.SubtitleStyle
import com.movifi.core.model.TrackType
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.model.VolumeDirection
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.server.ActivePinChallengeState
import com.movifi.core.server.ConnectedTvClient
import com.movifi.core.server.ServerState
import java.util.Locale

@Composable
fun MobileMediaDetailsDialog(
    item: MediaItem,
    canSendToTv: Boolean,
    onPlayOnTv: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("File: ${item.displayName}", style = MaterialTheme.typography.bodySmall)
                Text("Size: ${formatByteSize(item.fileSizeBytes)} • ${item.containerFormat}", style = MaterialTheme.typography.bodySmall)
                Text("Duration: ${formatDurationMs(item.durationMs)} • ETag: ${item.etag}", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                Text("Tracks (${item.tracks.size})", style = MaterialTheme.typography.labelLarge)
                item.tracks.forEach { t ->
                    val detail = when (t.trackType) {
                        TrackType.VIDEO -> "${t.codec} ${t.width ?: "?"}x${t.height ?: "?"} HDR=${t.hdrFormat?.name ?: "SDR"}"
                        TrackType.AUDIO -> "${t.codec} ${t.language ?: "und"} ${t.channelCount ?: 2}ch"
                        TrackType.SUBTITLE -> "${t.codec} ${t.language ?: "und"} ${t.label ?: ""}"
                    }
                    Text("• [${t.trackType}] $detail", style = MaterialTheme.typography.bodySmall)
                }
                if (item.externalSubtitles.isNotEmpty()) {
                    HorizontalDivider()
                    Text("External Subtitles", style = MaterialTheme.typography.labelLarge)
                    item.externalSubtitles.forEach { sub ->
                        Text("• ${sub.fileName} (${sub.format}, ${sub.language ?: "und"})", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onPlayOnTv()
                onDismiss()
            }, enabled = item.isAvailable && canSendToTv) {
                Text("Cast to TV")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
fun MobileConnectPairTab(
    serverState: ServerState,
    activeStreams: Int,
    hotspotStatus: HotspotStatusInfo,
    pinState: ActivePinChallengeState,
    connectedTvs: List<ConnectedTvClient>,
    pairedDevices: List<PairedDeviceEntity>,
    activeTargetTvId: String?,
    onStartServer: (Int) -> Unit,
    onStopServer: () -> Unit,
    onGeneratePin: () -> Unit,
    onPushQrInvite: (String) -> Unit,
    onSelectTv: (String) -> Unit,
    onRevokeDevice: (String) -> Unit,
    onOpenSystemHotspot: () -> Unit,
    onToggleLocalHotspot: (Boolean) -> Unit,
    onRefreshNetwork: () -> Unit
) {
    var portText by rememberSaveable { mutableStateOf(MovifiProtocolConstants.DEFAULT_HTTP_PORT.toString()) }
    var qrUriText by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Mobile Streaming Server", style = MaterialTheme.typography.titleMedium)
                    val label = when (serverState) {
                        ServerState.Stopped -> "Stopped"
                        ServerState.Starting -> "Starting..."
                        is ServerState.Running -> "Running on ${hotspotStatus.activeIpAddress ?: serverState.host}:${serverState.port}"
                        ServerState.Stopping -> "Stopping..."
                        is ServerState.Failed -> "Error: ${serverState.reason}"
                    }
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    Text("Active HTTP streams: $activeStreams • Connected TVs: ${connectedTvs.size}", style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                            label = { Text("Port") },
                            singleLine = true,
                            enabled = serverState !is ServerState.Running,
                            modifier = Modifier.weight(1f)
                        )
                        if (serverState is ServerState.Running) {
                            OutlinedButton(onClick = onStopServer) { Text("Stop Server") }
                        } else {
                            Button(onClick = { onStartServer(portText.toIntOrNull() ?: MovifiProtocolConstants.DEFAULT_HTTP_PORT) }) {
                                Text("Start Server")
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Hotspot & Local Network", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Interface: ${hotspotStatus.activeInterfaceName ?: "None"} • IP: ${hotspotStatus.activeIpAddress ?: "Disconnected"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (hotspotStatus.localOnlySsid != null) {
                        Text(
                            "Local-Only AP: SSID=${hotspotStatus.localOnlySsid} • Pass=${hotspotStatus.localOnlyPassphrase}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (hotspotStatus.localOnlyError != null) {
                        Text(hotspotStatus.localOnlyError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenSystemHotspot, modifier = Modifier.weight(1f)) {
                            Text("System Hotspot")
                        }
                        OutlinedButton(
                            onClick = { onToggleLocalHotspot(hotspotStatus.localOnlySsid == null) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (hotspotStatus.localOnlySsid == null) "Local AP" else "Stop AP")
                        }
                    }
                    TextButton(onClick = onRefreshNetwork) { Text("Refresh IP Detection") }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Pair Android TV (PIN & QR)", style = MaterialTheme.typography.titleMedium)
                    if (pinState.activePin != null) {
                        Text(
                            "One-Time PIN: ${pinState.activePin}",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text("Enter this 6-digit PIN on Movifi TV (valid 120s).", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("Generate a 6-digit PIN for TV entry, or paste a Movifi TV QR payload below.", style = MaterialTheme.typography.bodySmall)
                    }
                    Button(onClick = onGeneratePin, modifier = Modifier.fillMaxWidth()) {
                        Text(if (pinState.activePin == null) "Generate 6-Digit Pairing PIN" else "Rotate Pairing PIN")
                    }
                    OutlinedTextField(
                        value = qrUriText,
                        onValueChange = { qrUriText = it },
                        label = { Text("TV QR Pairing URI (movifi://pair?...)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(
                        onClick = { onPushQrInvite(qrUriText) },
                        enabled = qrUriText.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Confirm & Send Pairing Invite to TV")
                    }
                }
            }
        }

        item {
            Text("Trusted / Paired TVs (${pairedDevices.size})", style = MaterialTheme.typography.titleMedium)
        }

        items(pairedDevices, key = { it.deviceId }) { dev ->
            val isLive = connectedTvs.any { it.deviceId == dev.deviceId }
            val isTarget = dev.deviceId == activeTargetTvId
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dev.deviceName, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${if (isLive) "Online (WS Connected)" else "Remembered (Offline)"} • ${dev.deviceId.take(8)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isLive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isLive) {
                            FilterChip(
                                selected = isTarget,
                                onClick = { onSelectTv(dev.deviceId) },
                                label = { Text(if (isTarget) "Active" else "Control") }
                            )
                        }
                        OutlinedButton(
                            onClick = { onRevokeDevice(dev.deviceId) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text("Unpair")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MobileRemoteTab(
    telemetry: TvTelemetrySnapshot?,
    connectedTvCount: Int,
    onCommand: (RemoteCommand) -> Unit
) {
    var remoteTextInput by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (connectedTvCount == 0) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No Android TV Connected", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Start the Mobile server and pair Movifi TV via PIN or QR in the Connect tab to enable live remote control.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            return
        }

        val snap = telemetry ?: TvTelemetrySnapshot()
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(snap.mediaTitle ?: "No Media Loaded on TV", style = MaterialTheme.typography.titleMedium)
                Text(
                    "State: ${snap.playbackState} • Engine: ${snap.activeEngine} • ${snap.classification ?: "N/A"}",
                    style = MaterialTheme.typography.bodySmall
                )
                if (snap.errorMessage != null) {
                    Text("TV Error: ${snap.errorMessage}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                val dur = snap.durationMs.coerceAtLeast(1L)
                var sliderPos by remember(snap.positionMs) { mutableStateOf(snap.positionMs.toFloat()) }
                Slider(
                    value = sliderPos.coerceIn(0f, dur.toFloat()),
                    onValueChange = { sliderPos = it },
                    onValueChangeFinished = { onCommand(RemoteCommand.SeekTo(sliderPos.toLong())) },
                    valueRange = 0f..dur.toFloat()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatDurationMs(snap.positionMs), style = MaterialTheme.typography.bodySmall)
                    Text(formatDurationMs(snap.durationMs), style = MaterialTheme.typography.bodySmall)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SeekRelative(-snap.seekIntervalMs)) }, modifier = Modifier.weight(1f)) {
                        Text("-${snap.seekIntervalMs / 1000}s")
                    }
                    Button(
                        onClick = {
                            if (snap.playbackState == PlaybackState.PLAYING) onCommand(RemoteCommand.Pause)
                            else onCommand(RemoteCommand.Play)
                        },
                        modifier = Modifier.weight(1.4f)
                    ) {
                        Text(if (snap.playbackState == PlaybackState.PLAYING) "Pause" else "Play")
                    }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SeekRelative(snap.seekIntervalMs)) }, modifier = Modifier.weight(1f)) {
                        Text("+${snap.seekIntervalMs / 1000}s")
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onCommand(RemoteCommand.Restart) }, modifier = Modifier.weight(1f)) { Text("Restart") }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.Stop) }, modifier = Modifier.weight(1f)) { Text("Stop") }
                }
            }
        }

        // Volume & Passthrough
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Volume & Aspect Ratio", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text("Player Gain: ${(snap.playerVolume * 100).toInt()}% ${if (snap.isMuted) "(MUTED)" else ""}")
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetMuted(!snap.isMuted)) }) {
                        Text(if (snap.isMuted) "Unmute" else "Mute")
                    }
                }
                Slider(
                    value = snap.playerVolume,
                    onValueChange = { onCommand(RemoteCommand.SetPlayerVolume(it)) },
                    valueRange = 0f..1f
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !snap.isSystemVolumeFixed,
                        onClick = { onCommand(RemoteCommand.AdjustSystemVolume(VolumeDirection.DOWN)) },
                        modifier = Modifier.weight(1f)
                    ) { Text("TV Vol -") }
                    OutlinedButton(
                        enabled = !snap.isSystemVolumeFixed,
                        onClick = { onCommand(RemoteCommand.AdjustSystemVolume(VolumeDirection.UP)) },
                        modifier = Modifier.weight(1f)
                    ) { Text("TV Vol +") }
                }
                if (snap.isSystemVolumeFixed) {
                    Text("TV reports fixed HDMI/CEC system volume; use player gain or TV hardware remote.", style = MaterialTheme.typography.bodySmall)
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AspectRatioMode.entries.forEach { mode ->
                        FilterChip(
                            selected = snap.aspectRatioMode == mode,
                            onClick = { onCommand(RemoteCommand.SetAspectRatio(mode)) },
                            label = { Text(mode.name) }
                        )
                    }
                }
            }
        }

        // Speed, Audio & Subtitles
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Speed, Audio & Subtitles", style = MaterialTheme.typography.titleSmall)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { spd ->
                        FilterChip(
                            selected = snap.playbackSpeed == spd,
                            onClick = { onCommand(RemoteCommand.SetPlaybackSpeed(spd)) },
                            label = { Text("${spd}x") }
                        )
                    }
                }
                Text("Audio Tracks (${snap.availableAudioTracks.size}) • Delay: ${snap.audioDelayMs} ms", style = MaterialTheme.typography.bodySmall)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    snap.availableAudioTracks.forEach { tr ->
                        FilterChip(
                            selected = snap.activeAudioTrackId == tr.trackId,
                            onClick = { onCommand(RemoteCommand.SelectAudioTrack(tr.trackId)) },
                            label = { Text("${tr.language ?: "und"} ${tr.codec} (${tr.channelCount ?: 2}ch)") }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetAudioDelay(snap.audioDelayMs - 250L)) }) { Text("A -250ms") }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetAudioDelay(0L)) }) { Text("Reset") }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetAudioDelay(snap.audioDelayMs + 250L)) }) { Text("A +250ms") }
                }

                HorizontalDivider()
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Subtitles (${snap.availableSubtitleTracks.size + snap.externalSubtitles.size}) • Delay: ${snap.subtitleDelayMs} ms", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = snap.subtitlesEnabled, onCheckedChange = { onCommand(RemoteCommand.SetSubtitlesEnabled(it)) })
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !snap.subtitlesEnabled || snap.activeSubtitleTrackId == null,
                        onClick = { onCommand(RemoteCommand.SelectSubtitleTrack(null)) },
                        label = { Text("Off") }
                    )
                    snap.availableSubtitleTracks.forEach { tr ->
                        FilterChip(
                            selected = snap.subtitlesEnabled && snap.activeSubtitleTrackId == tr.trackId,
                            onClick = { onCommand(RemoteCommand.SelectSubtitleTrack(tr.trackId)) },
                            label = { Text(tr.label ?: "${tr.language ?: "und"} ${tr.codec}") }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetSubtitleDelay(snap.subtitleDelayMs - 250L)) }) { Text("S -250ms") }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetSubtitleDelay(0L)) }) { Text("Reset") }
                    OutlinedButton(onClick = { onCommand(RemoteCommand.SetSubtitleDelay(snap.subtitleDelayMs + 250L)) }) { Text("S +250ms") }
                    OutlinedButton(onClick = {
                        val nextSize = if (snap.subtitleStyle.sizeSp >= 28f) 18f else snap.subtitleStyle.sizeSp + 4f
                        onCommand(RemoteCommand.SetSubtitleStyle(snap.subtitleStyle.copy(sizeSp = nextSize)))
                    }) { Text("Size ${snap.subtitleStyle.sizeSp.toInt()}sp") }
                }
            }
        }

        // TV App D-pad & Navigation
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(
                modifier = Modifier.padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Movifi TV Navigation & Text Input", style = MaterialTheme.typography.titleSmall)
                Button(onClick = { onCommand(RemoteCommand.DpadUp) }) { Text("Up") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onCommand(RemoteCommand.DpadLeft) }) { Text("Left") }
                    Button(onClick = { onCommand(RemoteCommand.DpadSelect) }) { Text("OK") }
                    Button(onClick = { onCommand(RemoteCommand.DpadRight) }) { Text("Right") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onCommand(RemoteCommand.NavigateBack) }) { Text("Back") }
                    Button(onClick = { onCommand(RemoteCommand.DpadDown) }) { Text("Down") }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        RemoteScreenRoute.HOME to "Home",
                        RemoteScreenRoute.PLAYER to "Player",
                        RemoteScreenRoute.CACHE_DASHBOARD to "Cache",
                        RemoteScreenRoute.SETTINGS to "Settings"
                    ).forEach { (route, label) ->
                        AssistChip(onClick = { onCommand(RemoteCommand.NavigateScreen(route)) }, label = { Text(label) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = remoteTextInput,
                        onValueChange = { remoteTextInput = it },
                        label = { Text("Send text to TV") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        onCommand(RemoteCommand.SendTextInput("tv_input", remoteTextInput))
                        remoteTextInput = ""
                    }, enabled = remoteTextInput.isNotBlank()) { Text("Send") }
                }
            }
        }
    }
}

@Composable
fun MobileDiagnosticsAndSettingsTab(
    prefs: MobileStreamingPreferences,
    telemetry: TvTelemetrySnapshot?,
    health: DeviceHealthSnapshot,
    history: List<PlaybackHistoryEntity>,
    events: List<DiagnosticEventEntity>,
    onUpdatePrefs: ((MobileStreamingPreferences) -> MobileStreamingPreferences) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Mobile Device Health", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Battery: ${health.batteryPercent}% ${if (health.isCharging) "(Charging)" else ""} • Temp: ${health.batteryTempCelsius}°C • Thermal: ${health.thermalLevel}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "IP: ${health.activeIpAddress ?: "None"} (${health.hotspotInterfaceName ?: "-"})",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Mobile Server Streaming Buffer Settings", style = MaterialTheme.typography.titleMedium)
                    Text("HTTP Socket Read Buffer: ${prefs.streamReadBufferBytes / 1024} KiB", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(64 * 1024, 256 * 1024, 512 * 1024, 1024 * 1024).forEach { sz ->
                            FilterChip(
                                selected = prefs.streamReadBufferBytes == sz,
                                onClick = { onUpdatePrefs { it.copy(streamReadBufferBytes = sz) } },
                                label = { Text("${sz / 1024}K") }
                            )
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Throttle on severe thermal state", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = prefs.throttleOnSevereThermal,
                            onCheckedChange = { checked -> onUpdatePrefs { it.copy(throttleOnSevereThermal = checked) } }
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Prefer hotspot-only binding where active", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = prefs.preferHotspotBinding,
                            onCheckedChange = { checked -> onUpdatePrefs { it.copy(preferHotspotBinding = checked) } }
                        )
                    }
                }
            }
        }

        telemetry?.bufferSnapshot?.let { snap ->
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Live TV Cache & Buffer Telemetry", style = MaterialTheme.typography.titleMedium)
                        val progress = if (snap.effectiveDiskBudgetBytes > 0L) {
                            (snap.diskUsedBytes.toFloat() / snap.effectiveDiskBudgetBytes.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text(
                            "Disk: ${formatByteSize(snap.diskUsedBytes)} / ${formatByteSize(snap.effectiveDiskBudgetBytes)} • Reserve Free: ${formatByteSize(snap.freeStorageBytes)}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "RAM: ${formatByteSize(snap.ramUsedBytes.toLong())} / ${formatByteSize(snap.ramBudgetBytes.toLong())} • Ahead: ${snap.bufferedAheadMs / 1000}s • Speed: ${String.format(Locale.US, "%.1f", snap.downloadSpeedBps / 1_000_000.0)} Mbps",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Strategy: ${snap.strategy} • Policy: ${snap.cachePolicy} • Mode: ${snap.cacheMode} • Health: ${snap.state}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        item {
            Text("Playback History (${history.size})", style = MaterialTheme.typography.titleMedium)
        }
        items(history, key = { it.mediaId }) { h ->
            Text(
                "• ${h.mediaId}: ${formatDurationMs(h.lastPositionMs)} / ${formatDurationMs(h.durationMs)} ${if (h.completed) "[Done]" else ""}",
                style = MaterialTheme.typography.bodySmall
            )
        }

        item {
            Text("Diagnostics Events (${events.size})", style = MaterialTheme.typography.titleMedium)
        }
        items(events.take(25), key = { it.eventId }) { ev ->
            Text(
                "[${ev.severity}/${ev.category}] ${ev.message}",
                style = MaterialTheme.typography.bodySmall,
                color = if (ev.severity == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
            )
        }
    }
}

internal fun formatByteSize(bytes: Long): String {
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return when {
        bytes >= gib -> String.format(Locale.US, "%.2f GiB", bytes / gib)
        bytes >= mib -> String.format(Locale.US, "%.1f MiB", bytes / mib)
        bytes >= 1024L -> "${bytes / 1024L} KiB"
        else -> "$bytes B"
    }
}

internal fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}
