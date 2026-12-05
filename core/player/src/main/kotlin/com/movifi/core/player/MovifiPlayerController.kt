package com.movifi.core.player

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.view.Display
import androidx.media3.common.C
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.movifi.core.buffer.BufferCoordinator
import com.movifi.core.compatibility.AndroidDeviceCapabilityInspector
import com.movifi.core.compatibility.DeviceMediaCapabilities
import com.movifi.core.compatibility.MediaCompatibilityClassifier
import com.movifi.core.database.tv.ResumeStateEntity
import com.movifi.core.database.tv.TvResumeDao
import com.movifi.core.model.AspectRatioMode
import com.movifi.core.model.CompatibilityReport
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.model.MediaTrackInfo
import com.movifi.core.model.PlaybackClassification
import com.movifi.core.model.PlaybackMetrics
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.SubtitleFormat
import com.movifi.core.model.SubtitleStyle
import com.movifi.core.model.TrackType
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.model.VolumeDirection
import com.movifi.core.protocol.MovifiProtocolConstants
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout

data class PlayerLoadRequest(
    val mediaItem: MediaItem,
    val serverId: String,
    val serverHost: String,
    val serverPort: Int,
    val sessionToken: String? = null,
    val preferredEngine: PlayerEngineType = PlayerEngineType.AUTO,
    val startPositionMs: Long? = null,
    val restoreResumeState: Boolean = true,
    val display: Display? = null
)

/**
 * Unified Android TV dual-engine playback controller wrapping Media3 ExoPlayer (primary) and
 * LibVLC (fallback) over the single shared [BufferCoordinator] cache.
 */
@UnstableApi
class MovifiPlayerController(
    context: Context,
    private val bufferCoordinator: BufferCoordinator,
    private val resumeDao: TvResumeDao? = null,
    private val capabilityInspector: AndroidDeviceCapabilityInspector = AndroidDeviceCapabilityInspector(context)
) : Closeable {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val delayAudioProcessor = DelayAudioProcessor()

    private var exoPlayer: ExoPlayer? = null
    private var exoTrackSelector: DefaultTrackSelector? = null
    private var boundPlayerView: PlayerView? = null

    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null
    private var boundVlcLayout: VLCVideoLayout? = null
    private var loopbackProxy: LoopbackBufferHttpProxy? = null

    private var tickerJob: Job? = null
    private var lastResumeSaveEpochMs: Long = 0L

    private var currentRequest: PlayerLoadRequest? = null
    private var currentReport: CompatibilityReport? = null
    private var currentCapabilities: DeviceMediaCapabilities? = null
    private var fallbackAttemptedForLoad: Boolean = false
    private var pendingSeekAfterPrepareMs: Long = 0L

    private val _telemetry = MutableStateFlow(TvTelemetrySnapshot())
    val telemetry: StateFlow<TvTelemetrySnapshot> = _telemetry.asStateFlow()

    private val _subtitleLines = MutableStateFlow<List<String>>(emptyList())
    val subtitleLines: StateFlow<List<String>> = _subtitleLines.asStateFlow()

    private val _activeCompatibilityReport = MutableStateFlow<CompatibilityReport?>(null)
    val activeCompatibilityReport: StateFlow<CompatibilityReport?> = _activeCompatibilityReport.asStateFlow()

    private var externalTimedCues: List<TimedSubtitleCue> = emptyList()

    init {
        scope.launch {
            bufferCoordinator.snapshotFlow.collect { snap ->
                _telemetry.value = _telemetry.value.copy(bufferSnapshot = snap)
            }
        }
    }

    fun attachMedia3View(playerView: PlayerView?) {
        boundPlayerView?.player = null
        boundPlayerView = playerView
        if (playerView != null && _telemetry.value.activeEngine == PlayerEngineType.MEDIA3) {
            playerView.player = exoPlayer
        }
    }

    fun attachLibVlcLayout(layout: VLCVideoLayout?) {
        if (boundVlcLayout !== layout) {
            runCatching { vlcPlayer?.detachViews() }
        }
        boundVlcLayout = layout
        if (layout != null && _telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            runCatching { vlcPlayer?.attachViews(layout, null, false, false) }
        }
    }

    suspend fun load(request: PlayerLoadRequest) {
        releaseEnginesInternal()
        currentRequest = request
        fallbackAttemptedForLoad = false
        externalTimedCues = emptyList()
        _subtitleLines.value = emptyList()

        val capabilities = withContext(Dispatchers.Default) {
            capabilityInspector.inspect(request.display)
        }
        currentCapabilities = capabilities
        val report = MediaCompatibilityClassifier.classify(request.mediaItem, capabilities)
        currentReport = report
        _activeCompatibilityReport.value = report

        val savedResume = if (request.restoreResumeState && resumeDao != null) {
            withContext(Dispatchers.IO) { resumeDao.getResumeState(request.mediaItem.mediaId) }
        } else {
            null
        }

        val startPosMs = request.startPositionMs ?: savedResume?.positionMs ?: 0L
        val initialSpeed = savedResume?.playbackSpeed ?: 1.0f
        val audioDelay = savedResume?.audioDelayMs ?: 0L
        val subDelay = savedResume?.subtitleDelayMs ?: 0L
        val aspectMode = savedResume?.aspectRatioMode?.let { raw ->
            runCatching { AspectRatioMode.valueOf(raw) }.getOrDefault(AspectRatioMode.FIT)
        } ?: AspectRatioMode.FIT
        val preferredSubId = savedResume?.preferredSubtitleTrackId
        val preferredAudioId = savedResume?.preferredAudioTrackId

        val engineChoice = when (request.preferredEngine) {
            PlayerEngineType.AUTO -> savedResume?.preferredEngine?.let {
                runCatching { PlayerEngineType.valueOf(it) }.getOrNull()
            }?.takeIf { it != PlayerEngineType.AUTO } ?: report.recommendedEngine
            PlayerEngineType.MEDIA3 -> PlayerEngineType.MEDIA3
            PlayerEngineType.LIBVLC -> PlayerEngineType.LIBVLC
        }

        val videoBitrate = request.mediaItem.tracks
            .firstOrNull { it.trackType == TrackType.VIDEO }?.bitrateBps
            ?: estimateBitrate(request.mediaItem)

        bufferCoordinator.openSession(
            mediaId = request.mediaItem.mediaId,
            serverId = request.serverId,
            etag = request.mediaItem.etag,
            totalFileBytes = request.mediaItem.fileSizeBytes,
            bitrateBps = videoBitrate
        )

        val audioTracks = request.mediaItem.tracks.filter { it.trackType == TrackType.AUDIO }
        val subTracks = request.mediaItem.tracks.filter { it.trackType == TrackType.SUBTITLE }
        val passthroughSupported = capabilities.audioCapabilities.directEncodings.isNotEmpty()
        val (sysVolPct, isFixedVol) = readSystemVolumeState()

        _telemetry.value = TvTelemetrySnapshot(
            mediaId = request.mediaItem.mediaId,
            mediaTitle = request.mediaItem.title,
            playbackState = PlaybackState.BUFFERING,
            activeEngine = engineChoice,
            classification = report.classification,
            positionMs = startPosMs,
            durationMs = request.mediaItem.durationMs,
            playbackSpeed = initialSpeed,
            aspectRatioMode = aspectMode,
            systemVolumePercent = sysVolPct,
            isSystemVolumeFixed = isFixedVol,
            availableAudioTracks = audioTracks,
            activeAudioTrackId = preferredAudioId ?: audioTracks.firstOrNull { it.isDefault }?.trackId ?: audioTracks.firstOrNull()?.trackId,
            audioDelayMs = audioDelay,
            passthroughSupported = passthroughSupported,
            passthroughEnabled = passthroughSupported,
            availableSubtitleTracks = subTracks,
            externalSubtitles = request.mediaItem.externalSubtitles,
            activeSubtitleTrackId = preferredSubId?.takeUnless { it == "OFF" },
            subtitlesEnabled = preferredSubId != "OFF" && (preferredSubId != null || subTracks.any { it.isDefault }),
            subtitleDelayMs = subDelay,
            bufferSnapshot = bufferCoordinator.snapshotFlow.value,
            errorMessage = if (report.classification == PlaybackClassification.UNSUPPORTED) report.primaryReason else null
        )

        if (report.classification == PlaybackClassification.UNSUPPORTED) {
            _telemetry.value = _telemetry.value.copy(playbackState = PlaybackState.ERROR)
            return
        }

        pendingSeekAfterPrepareMs = startPosMs
        startEngine(engineChoice, request, startPosMs)
        startTicker()
    }

    private fun startEngine(
        engine: PlayerEngineType,
        request: PlayerLoadRequest,
        startPositionMs: Long
    ) {
        if (engine == PlayerEngineType.LIBVLC) {
            startLibVlcEngine(request, startPositionMs)
        } else {
            startMedia3Engine(request, startPositionMs)
        }
    }

    private fun startMedia3Engine(request: PlayerLoadRequest, startPositionMs: Long) {
        val snap = _telemetry.value
        delayAudioProcessor.setDelayMs(snap.audioDelayMs.coerceAtLeast(0L))

        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(delayAudioProcessor))
                    .build()
            }
        }.setEnableDecoderFallback(true)

        val selector = DefaultTrackSelector(appContext).apply {
            parameters = buildUponParameters()
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedSampleRateAdaptiveness(true)
                .build()
        }
        exoTrackSelector = selector

        val dataSourceFactory = MovifiMediaDataSourceFactory(
            coordinator = bufferCoordinator,
            totalFileBytes = request.mediaItem.fileSizeBytes,
            bearerTokenProvider = { request.sessionToken }
        )

        val loadControl = MovifiLoadControlFactory.build(
            bufferCoordinator.currentEffectiveProfile.playbackDurations
        )

        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(selector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()

        val subtitleConfigs = request.mediaItem.externalSubtitles.map { ext ->
            val subUrl = "http://${request.serverHost}:${request.serverPort}" +
                "${MovifiProtocolConstants.API_PREFIX}/media/${request.mediaItem.mediaId}/subtitles/${ext.subtitleId}"
            Media3Item.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                .setId(ext.subtitleId)
                .setMimeType(subtitleFormatToMime(ext.format))
                .setLanguage(ext.language)
                .setLabel(ext.fileName)
                .build()
        }

        val media3Item = Media3Item.Builder()
            .setMediaId(request.mediaItem.mediaId)
            .setUri(BufferCoordinatorDataSource.mediaUri(request.mediaItem.mediaId))
            .setMimeType(request.mediaItem.mimeType)
            .setSubtitleConfigurations(subtitleConfigs)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val mapped = when (playbackState) {
                    Player.STATE_IDLE -> PlaybackState.IDLE
                    Player.STATE_BUFFERING -> PlaybackState.BUFFERING
                    Player.STATE_READY -> if (player.playWhenReady) PlaybackState.PLAYING else PlaybackState.PAUSED
                    Player.STATE_ENDED -> PlaybackState.ENDED
                    else -> PlaybackState.IDLE
                }
                val dur = player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: request.mediaItem.durationMs
                _telemetry.value = _telemetry.value.copy(
                    playbackState = mapped,
                    durationMs = dur,
                    errorMessage = if (mapped == PlaybackState.ERROR) _telemetry.value.errorMessage else null
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player.playbackState == Player.STATE_READY) {
                    _telemetry.value = _telemetry.value.copy(
                        playbackState = if (isPlaying) PlaybackState.PLAYING else PlaybackState.PAUSED
                    )
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                syncMedia3Tracks(tracks)
            }

            override fun onCues(cueGroup: CueGroup) {
                if (externalTimedCues.isEmpty()) {
                    _subtitleLines.value = if (_telemetry.value.subtitlesEnabled) {
                        cueGroup.cues.mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }
                    } else {
                        emptyList()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val canFallback = currentRequest?.preferredEngine == PlayerEngineType.AUTO &&
                    !fallbackAttemptedForLoad &&
                    PlaybackErrorMapper.shouldFallbackToLibVlc(error)
                if (canFallback && currentRequest != null) {
                    fallbackAttemptedForLoad = true
                    val resumePos = player.currentPosition.coerceAtLeast(pendingSeekAfterPrepareMs)
                    scope.launch {
                        releaseMedia3Only()
                        _telemetry.value = _telemetry.value.copy(
                            activeEngine = PlayerEngineType.LIBVLC,
                            playbackState = PlaybackState.BUFFERING,
                            errorMessage = null
                        )
                        startLibVlcEngine(currentRequest!!, resumePos)
                    }
                } else {
                    _telemetry.value = _telemetry.value.copy(
                        playbackState = PlaybackState.ERROR,
                        errorMessage = PlaybackErrorMapper.formatMedia3Error(error)
                    )
                }
            }
        })

        player.volume = snap.playerVolume.let { if (snap.isMuted) 0f else it }
        player.playbackParameters = PlaybackParameters(snap.playbackSpeed)
        player.setMediaItem(media3Item, startPositionMs.coerceAtLeast(0L))
        player.prepare()
        player.playWhenReady = true

        exoPlayer = player
        boundPlayerView?.player = player
        _telemetry.value = _telemetry.value.copy(activeEngine = PlayerEngineType.MEDIA3)
    }

    private fun startLibVlcEngine(request: PlayerLoadRequest, startPositionMs: Long) {
        val snap = _telemetry.value
        val proxy = LoopbackBufferHttpProxy(
            coordinator = bufferCoordinator,
            totalFileBytes = request.mediaItem.fileSizeBytes,
            mimeType = request.mediaItem.mimeType,
            mediaId = request.mediaItem.mediaId
        )
        loopbackProxy = proxy

        val vlcInitResult = runCatching {
            val options = arrayListOf(
                "--network-caching=1000",
                "--file-caching=500",
                "--no-drop-late-frames",
                "--no-skip-frames"
            )
            val vlc = LibVLC(appContext, options)
            val player = VlcMediaPlayer(vlc)
            val media = Media(vlc, Uri.parse(proxy.streamUrl())).apply {
                setHWDecoderEnabled(true, false)
            }
            player.media = media
            media.release()

            player.setEventListener { event ->
                when (event.type) {
                    VlcMediaPlayer.Event.Opening,
                    VlcMediaPlayer.Event.Buffering -> {
                        if (event.buffering < 100f) {
                            _telemetry.value = _telemetry.value.copy(playbackState = PlaybackState.BUFFERING)
                        }
                    }
                    VlcMediaPlayer.Event.Playing -> {
                        val pos = pendingSeekAfterPrepareMs
                        if (pos > 0L) {
                            pendingSeekAfterPrepareMs = 0L
                            player.time = pos
                        }
                        syncLibVlcTracks(player)
                        _telemetry.value = _telemetry.value.copy(
                            playbackState = PlaybackState.PLAYING,
                            durationMs = player.length.takeIf { it > 0L } ?: request.mediaItem.durationMs,
                            errorMessage = null
                        )
                    }
                    VlcMediaPlayer.Event.Paused -> {
                        _telemetry.value = _telemetry.value.copy(playbackState = PlaybackState.PAUSED)
                    }
                    VlcMediaPlayer.Event.EndReached -> {
                        _telemetry.value = _telemetry.value.copy(playbackState = PlaybackState.ENDED)
                    }
                    VlcMediaPlayer.Event.EncounteredError -> {
                        _telemetry.value = _telemetry.value.copy(
                            playbackState = PlaybackState.ERROR,
                            errorMessage = "LibVLC failed to play ${request.mediaItem.displayName}"
                        )
                    }
                }
            }

            boundVlcLayout?.let { layout ->
                player.attachViews(layout, null, false, false)
            }
            pendingSeekAfterPrepareMs = startPositionMs
            player.rate = snap.playbackSpeed
            player.audioDelay = snap.audioDelayMs * 1000L
            player.spuDelay = snap.subtitleDelayMs * 1000L
            player.volume = if (snap.isMuted) 0 else (snap.playerVolume * 100f).toInt().coerceIn(0, 100)

            request.mediaItem.externalSubtitles.forEach { ext ->
                val subUrl = "http://${request.serverHost}:${request.serverPort}" +
                    "${MovifiProtocolConstants.API_PREFIX}/media/${request.mediaItem.mediaId}/subtitles/${ext.subtitleId}"
                player.addSlave(IMedia.Slave.Type.Subtitle, subUrl, false)
            }

            libVlc = vlc
            vlcPlayer = player
            player.play()
        }

        if (vlcInitResult.isFailure) {
            proxy.close()
            loopbackProxy = null
            _telemetry.value = _telemetry.value.copy(
                activeEngine = PlayerEngineType.LIBVLC,
                playbackState = PlaybackState.ERROR,
                errorMessage = "LibVLC native engine unavailable on this environment: ${vlcInitResult.exceptionOrNull()?.message}"
            )
            return
        }

        _telemetry.value = _telemetry.value.copy(activeEngine = PlayerEngineType.LIBVLC)
    }

    fun play() {
        when (_telemetry.value.activeEngine) {
            PlayerEngineType.LIBVLC -> vlcPlayer?.play()
            else -> exoPlayer?.play()
        }
    }

    fun pause() {
        when (_telemetry.value.activeEngine) {
            PlayerEngineType.LIBVLC -> vlcPlayer?.pause()
            else -> exoPlayer?.pause()
        }
        persistResumeAsync(force = true)
    }

    fun togglePlayPause() {
        if (_telemetry.value.playbackState == PlaybackState.PLAYING) pause() else play()
    }

    fun seekTo(positionMs: Long) {
        val dur = _telemetry.value.durationMs
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        when (_telemetry.value.activeEngine) {
            PlayerEngineType.LIBVLC -> vlcPlayer?.time = clamped
            else -> exoPlayer?.seekTo(clamped)
        }
        _telemetry.value = _telemetry.value.copy(positionMs = clamped)
        pushMetricsToBuffer(clamped, isSeeking = true)
        persistResumeAsync(force = true)
    }

    fun seekRelative(deltaMs: Long) {
        val cur = currentPositionMs()
        seekTo(cur + deltaMs)
    }

    fun restart() {
        seekTo(0L)
        play()
    }

    fun stop() {
        persistResumeAsync(force = true)
        releaseEnginesInternal()
        _telemetry.value = _telemetry.value.copy(
            playbackState = PlaybackState.IDLE,
            positionMs = 0L
        )
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 2.0f)
        when (_telemetry.value.activeEngine) {
            PlayerEngineType.LIBVLC -> vlcPlayer?.rate = clamped
            else -> exoPlayer?.playbackParameters = PlaybackParameters(clamped)
        }
        _telemetry.value = _telemetry.value.copy(playbackSpeed = clamped)
        persistResumeAsync(force = true)
    }

    fun setPlayerVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        val effective = if (_telemetry.value.isMuted) 0f else clamped
        exoPlayer?.volume = effective
        vlcPlayer?.volume = (effective * 100f).toInt().coerceIn(0, 100)
        _telemetry.value = _telemetry.value.copy(playerVolume = clamped)
    }

    fun setMuted(muted: Boolean) {
        val effective = if (muted) 0f else _telemetry.value.playerVolume
        exoPlayer?.volume = effective
        vlcPlayer?.volume = (effective * 100f).toInt().coerceIn(0, 100)
        _telemetry.value = _telemetry.value.copy(isMuted = muted)
    }

    fun adjustSystemVolume(direction: VolumeDirection) {
        val am = audioManager ?: return
        if (runCatching { am.isVolumeFixed }.getOrDefault(true)) {
            _telemetry.value = _telemetry.value.copy(isSystemVolumeFixed = true)
            return
        }
        val flag = AudioManager.FLAG_SHOW_UI
        val adj = if (direction == VolumeDirection.UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, adj, flag) }
        val (pct, fixed) = readSystemVolumeState()
        _telemetry.value = _telemetry.value.copy(systemVolumePercent = pct, isSystemVolumeFixed = fixed)
    }

    fun selectAudioTrack(trackId: String) {
        _telemetry.value = _telemetry.value.copy(activeAudioTrackId = trackId)
        val track = _telemetry.value.availableAudioTracks.firstOrNull { it.trackId == trackId }
        val targetIndex = track?.trackIndex

        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            val vlcTracks = vlcPlayer?.audioTracks.orEmpty()
            val chosen = vlcTracks.firstOrNull { it.id == targetIndex }
                ?: vlcTracks.getOrNull(
                    _telemetry.value.availableAudioTracks.indexOfFirst { it.trackId == trackId }.coerceAtLeast(0)
                )
            if (chosen != null) {
                vlcPlayer?.audioTrack = chosen.id
            }
        } else {
            val player = exoPlayer
            val selector = exoTrackSelector
            if (player != null && selector != null) {
                val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val ord = _telemetry.value.availableAudioTracks.indexOfFirst { it.trackId == trackId }
                val group = audioGroups.getOrNull(ord.coerceAtLeast(0))
                if (group != null) {
                    selector.parameters = selector.buildUponParameters()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                        .build()
                }
            }
        }
        persistResumeAsync(force = true)
    }

    fun setAudioDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(-5_000L, 5_000L)
        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            vlcPlayer?.audioDelay = clamped * 1_000L
        } else {
            delayAudioProcessor.setDelayMs(clamped.coerceAtLeast(0L))
        }
        _telemetry.value = _telemetry.value.copy(audioDelayMs = clamped)
        persistResumeAsync(force = true)
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        exoTrackSelector?.let { selector ->
            selector.parameters = selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
                .build()
        }
        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            if (!enabled) vlcPlayer?.spuTrack = -1
        }
        _telemetry.value = _telemetry.value.copy(subtitlesEnabled = enabled)
        if (!enabled) _subtitleLines.value = emptyList()
        persistResumeAsync(force = true)
    }

    fun selectSubtitleTrack(trackId: String?) {
        if (trackId == null || trackId == "OFF") {
            setSubtitlesEnabled(false)
            _telemetry.value = _telemetry.value.copy(activeSubtitleTrackId = null)
            return
        }
        setSubtitlesEnabled(true)
        _telemetry.value = _telemetry.value.copy(activeSubtitleTrackId = trackId)
        val ord = _telemetry.value.availableSubtitleTracks.indexOfFirst { it.trackId == trackId }
        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            val spuTracks = vlcPlayer?.spuTracks.orEmpty()
            val candidate = spuTracks.filter { it.id >= 0 }.getOrNull(ord.coerceAtLeast(0))
            if (candidate != null) {
                vlcPlayer?.spuTrack = candidate.id
            }
        } else {
            val player = exoPlayer
            val selector = exoTrackSelector
            if (player != null && selector != null) {
                val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                val group = textGroups.firstOrNull { g ->
                    (0 until g.length).any { idx -> g.getTrackFormat(idx).id == trackId }
                } ?: textGroups.getOrNull(ord.coerceAtLeast(0))
                if (group != null) {
                    selector.parameters = selector.buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
                        .build()
                }
            }
        }
        persistResumeAsync(force = true)
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(-5_000L, 5_000L)
        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            vlcPlayer?.spuDelay = clamped * 1_000L
        }
        _telemetry.value = _telemetry.value.copy(subtitleDelayMs = clamped)
        refreshTimedSubtitleLines()
        persistResumeAsync(force = true)
    }

    fun setSubtitleStyle(style: SubtitleStyle) {
        _telemetry.value = _telemetry.value.copy(subtitleStyle = style)
    }

    fun setAspectRatioMode(mode: AspectRatioMode) {
        if (_telemetry.value.activeEngine == PlayerEngineType.LIBVLC) {
            vlcPlayer?.videoScale = when (mode) {
                AspectRatioMode.FIT -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                AspectRatioMode.FILL -> VlcMediaPlayer.ScaleType.SURFACE_FILL
                AspectRatioMode.ZOOM -> VlcMediaPlayer.ScaleType.SURFACE_FIT_SCREEN
                AspectRatioMode.ORIGINAL -> VlcMediaPlayer.ScaleType.SURFACE_ORIGINAL
            }
        }
        _telemetry.value = _telemetry.value.copy(aspectRatioMode = mode)
        persistResumeAsync(force = true)
    }

    fun setSeekIntervalMs(intervalMs: Long) {
        _telemetry.value = _telemetry.value.copy(seekIntervalMs = intervalMs.coerceIn(1_000L, 120_000L))
    }

    fun executeRemoteCommand(command: RemoteCommand) {
        when (command) {
            RemoteCommand.Play -> play()
            RemoteCommand.Pause -> pause()
            RemoteCommand.TogglePlayPause -> togglePlayPause()
            is RemoteCommand.SeekTo -> seekTo(command.positionMs)
            is RemoteCommand.SeekRelative -> seekRelative(command.deltaMs)
            is RemoteCommand.SetSeekInterval -> setSeekIntervalMs(command.intervalMs)
            is RemoteCommand.SetPlaybackSpeed -> setPlaybackSpeed(command.speed)
            RemoteCommand.Restart -> restart()
            RemoteCommand.Stop -> stop()
            is RemoteCommand.SetPlayerVolume -> setPlayerVolume(command.volume)
            is RemoteCommand.AdjustSystemVolume -> adjustSystemVolume(command.direction)
            is RemoteCommand.SetMuted -> setMuted(command.muted)
            is RemoteCommand.SelectAudioTrack -> selectAudioTrack(command.trackId)
            is RemoteCommand.SetAudioDelay -> setAudioDelayMs(command.delayMs)
            is RemoteCommand.SetAudioPassthrough -> {
                _telemetry.value = _telemetry.value.copy(passthroughEnabled = command.enabled)
            }
            is RemoteCommand.SetSubtitlesEnabled -> setSubtitlesEnabled(command.enabled)
            is RemoteCommand.SelectSubtitleTrack -> selectSubtitleTrack(command.trackId)
            is RemoteCommand.SetSubtitleStyle -> setSubtitleStyle(command.style)
            is RemoteCommand.SetSubtitleDelay -> setSubtitleDelayMs(command.delayMs)
            is RemoteCommand.SetAspectRatio -> setAspectRatioMode(command.mode)
            else -> Unit // UI navigation / disconnect handled by TV UI host
        }
    }

    private fun currentPositionMs(): Long = when (_telemetry.value.activeEngine) {
        PlayerEngineType.LIBVLC -> vlcPlayer?.time?.takeIf { it >= 0L } ?: _telemetry.value.positionMs
        else -> exoPlayer?.currentPosition?.takeIf { it >= 0L && it != C.TIME_UNSET } ?: _telemetry.value.positionMs
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val pos = currentPositionMs()
                val dur = when (_telemetry.value.activeEngine) {
                    PlayerEngineType.LIBVLC -> vlcPlayer?.length?.takeIf { it > 0L } ?: _telemetry.value.durationMs
                    else -> exoPlayer?.duration?.takeIf { it > 0L && it != C.TIME_UNSET } ?: _telemetry.value.durationMs
                }
                if (pos != _telemetry.value.positionMs || dur != _telemetry.value.durationMs) {
                    _telemetry.value = _telemetry.value.copy(positionMs = pos, durationMs = dur)
                    pushMetricsToBuffer(pos, isSeeking = false)
                }
                refreshTimedSubtitleLines()
                persistResumeAsync(force = false)
                delay(500L)
            }
        }
    }

    private fun pushMetricsToBuffer(positionMs: Long, isSeeking: Boolean) {
        val item = currentRequest?.mediaItem ?: return
        val bitrate = item.tracks.firstOrNull { it.trackType == TrackType.VIDEO }?.bitrateBps
            ?: estimateBitrate(item)
        scope.launch(Dispatchers.IO) {
            bufferCoordinator.updatePlaybackMetrics(
                PlaybackMetrics(
                    positionMs = positionMs,
                    durationMs = _telemetry.value.durationMs.takeIf { it > 0L } ?: item.durationMs,
                    playbackSpeed = _telemetry.value.playbackSpeed,
                    mediaBitrateBps = bitrate,
                    isSeeking = isSeeking
                )
            )
        }
    }

    private fun refreshTimedSubtitleLines() {
        if (externalTimedCues.isEmpty() || !_telemetry.value.subtitlesEnabled) return
        val active = SubtitleDelayController.activeCuesAt(
            cues = externalTimedCues,
            playbackPositionMs = _telemetry.value.positionMs,
            subtitleDelayMs = _telemetry.value.subtitleDelayMs
        )
        _subtitleLines.value = active.map { it.text }
    }

    private fun syncMedia3Tracks(tracks: Tracks) {
        val mediaId = currentRequest?.mediaItem?.mediaId ?: return
        val mappedAudio = ArrayList<MediaTrackInfo>()
        val mappedSubs = ArrayList<MediaTrackInfo>()

        var audioIdx = 0
        var subIdx = 0
        var selectedAudio: String? = _telemetry.value.activeAudioTrackId
        var selectedSub: String? = _telemetry.value.activeSubtitleTrackId

        for (group in tracks.groups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val mime = fmt.sampleMimeType.orEmpty()
                if (group.type == C.TRACK_TYPE_AUDIO) {
                    val tid = fmt.id ?: "$mediaId:AUDIO:$audioIdx"
                    mappedAudio += MediaTrackInfo(
                        trackId = tid,
                        mediaId = mediaId,
                        trackIndex = audioIdx,
                        trackType = TrackType.AUDIO,
                        codec = mime.substringAfter('/').uppercase(),
                        mimeType = mime,
                        language = fmt.language,
                        label = fmt.label,
                        channelCount = fmt.channelCount.takeIf { it > 0 },
                        sampleRateHz = fmt.sampleRate.takeIf { it > 0 },
                        bitrateBps = fmt.bitrate.takeIf { it > 0 }?.toLong(),
                        isDefault = group.isTrackSelected(i)
                    )
                    if (group.isTrackSelected(i)) selectedAudio = tid
                    audioIdx++
                } else if (group.type == C.TRACK_TYPE_TEXT) {
                    val tid = fmt.id ?: "$mediaId:SUBTITLE:$subIdx"
                    mappedSubs += MediaTrackInfo(
                        trackId = tid,
                        mediaId = mediaId,
                        trackIndex = subIdx,
                        trackType = TrackType.SUBTITLE,
                        codec = mime.substringAfter('/').uppercase(),
                        mimeType = mime,
                        language = fmt.language,
                        label = fmt.label,
                        isDefault = group.isTrackSelected(i)
                    )
                    if (group.isTrackSelected(i)) selectedSub = tid
                    subIdx++
                }
            }
        }

        _telemetry.value = _telemetry.value.copy(
            availableAudioTracks = if (mappedAudio.isNotEmpty()) mappedAudio else _telemetry.value.availableAudioTracks,
            availableSubtitleTracks = if (mappedSubs.isNotEmpty()) mappedSubs else _telemetry.value.availableSubtitleTracks,
            activeAudioTrackId = selectedAudio,
            activeSubtitleTrackId = selectedSub
        )
    }

    private fun syncLibVlcTracks(player: VlcMediaPlayer) {
        val mediaId = currentRequest?.mediaItem?.mediaId ?: return
        val vlcAudio = player.audioTracks.orEmpty()
            .filter { it.id >= 0 }
            .mapIndexed { idx, desc ->
                MediaTrackInfo(
                    trackId = "$mediaId:AUDIO:${desc.id}",
                    mediaId = mediaId,
                    trackIndex = desc.id,
                    trackType = TrackType.AUDIO,
                    codec = desc.name,
                    mimeType = "audio/unknown",
                    label = desc.name,
                    isDefault = desc.id == player.audioTrack || idx == 0
                )
            }
        val vlcSubs = player.spuTracks.orEmpty()
            .filter { it.id >= 0 }
            .map { desc ->
                MediaTrackInfo(
                    trackId = "$mediaId:SUBTITLE:${desc.id}",
                    mediaId = mediaId,
                    trackIndex = desc.id,
                    trackType = TrackType.SUBTITLE,
                    codec = desc.name,
                    mimeType = "application/sub",
                    label = desc.name,
                    isDefault = desc.id == player.spuTrack
                )
            }
        _telemetry.value = _telemetry.value.copy(
            availableAudioTracks = if (vlcAudio.isNotEmpty()) vlcAudio else _telemetry.value.availableAudioTracks,
            availableSubtitleTracks = if (vlcSubs.isNotEmpty()) vlcSubs else _telemetry.value.availableSubtitleTracks
        )
    }

    private fun readSystemVolumeState(): Pair<Int?, Boolean> {
        val am = audioManager ?: return null to true
        val fixed = runCatching { am.isVolumeFixed }.getOrDefault(true)
        if (fixed) return null to true
        val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val pct = if (max > 0) ((cur * 100f) / max).toInt().coerceIn(0, 100) else null
        return pct to false
    }

    private fun persistResumeAsync(force: Boolean) {
        val dao = resumeDao ?: return
        val req = currentRequest ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastResumeSaveEpochMs < 5_000L) return
        lastResumeSaveEpochMs = now

        val snap = _telemetry.value
        val entity = ResumeStateEntity(
            mediaId = req.mediaItem.mediaId,
            serverId = req.serverId,
            positionMs = snap.positionMs,
            durationMs = snap.durationMs,
            playbackSpeed = snap.playbackSpeed,
            preferredAudioTrackId = snap.activeAudioTrackId,
            preferredSubtitleTrackId = if (snap.subtitlesEnabled) snap.activeSubtitleTrackId else "OFF",
            audioDelayMs = snap.audioDelayMs,
            subtitleDelayMs = snap.subtitleDelayMs,
            aspectRatioMode = snap.aspectRatioMode.name,
            preferredEngine = snap.activeEngine.name,
            updatedAtEpochMs = now
        )
        scope.launch(Dispatchers.IO) {
            runCatching { dao.upsertResumeState(entity) }
        }
    }

    private fun releaseMedia3Only() {
        boundPlayerView?.player = null
        exoPlayer?.release()
        exoPlayer = null
        exoTrackSelector = null
    }

    private fun releaseLibVlcOnly() {
        runCatching { vlcPlayer?.stop() }
        runCatching { vlcPlayer?.detachViews() }
        runCatching { vlcPlayer?.release() }
        vlcPlayer = null
        runCatching { libVlc?.release() }
        libVlc = null
        loopbackProxy?.close()
        loopbackProxy = null
    }

    private fun releaseEnginesInternal() {
        tickerJob?.cancel()
        tickerJob = null
        releaseMedia3Only()
        releaseLibVlcOnly()
    }

    override fun close() {
        persistResumeAsync(force = true)
        releaseEnginesInternal()
        scope.cancel()
    }

    private fun estimateBitrate(item: MediaItem): Long {
        if (item.durationMs <= 0L) return 25_000_000L
        return ((item.fileSizeBytes * 8_000L) / item.durationMs).coerceAtLeast(1_000_000L)
    }

    private fun subtitleFormatToMime(format: SubtitleFormat): String = when (format) {
        SubtitleFormat.SRT -> MimeTypes.APPLICATION_SUBRIP
        SubtitleFormat.VTT -> MimeTypes.TEXT_VTT
        SubtitleFormat.ASS, SubtitleFormat.SSA -> MimeTypes.TEXT_SSA
        else -> MimeTypes.APPLICATION_SUBRIP
    }
}
