package com.movifi.core.server

import com.movifi.core.model.DiagnosticCategory
import com.movifi.core.model.DiagnosticSeverity
import com.movifi.core.model.SubtitleFormat
import com.movifi.core.protocol.ErrorResponseDto
import com.movifi.core.protocol.LibraryResponseDto
import com.movifi.core.protocol.LocalNetworkGuard
import com.movifi.core.protocol.MediaMetadataResponseDto
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.PairRequestDto
import com.movifi.core.protocol.PairRevokeRequestDto
import com.movifi.core.protocol.SecurityTokens
import com.movifi.core.protocol.ServerHealthDto
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded Ktor CIO HTTP streaming server for Movifi Mobile.
 *
 * Exposes authenticated, local-network-restricted endpoints for library listing,
 * metadata retrieval, external subtitle serving, and 64-bit HTTP Byte-Range video streaming.
 */
class MovifiHttpServer(
    private val config: ServerConfig,
    private val catalogProvider: MediaCatalogProvider,
    private val mediaSourceFactory: MediaSourceFactory,
    private val tokenValidator: SessionTokenValidator,
    private val healthProvider: ServerHealthProvider = ServerHealthProvider.Default,
    private val diagnosticsSink: ServerDiagnosticsSink = ServerDiagnosticsSink.NoOp,
    val pairingManager: PinPairingManager = PinPairingManager(
        serverId = config.serverId,
        serverName = config.serverName,
        diagnosticsSink = diagnosticsSink
    ),
    val wsControlHub: MovifiWsControlHub = MovifiWsControlHub(diagnosticsSink)
) {
    private val lifecycleMutex = Mutex()
    private val activeStreamsAtomic = AtomicInteger(0)
    private val _state = MutableStateFlow<ServerState>(ServerState.Stopped)
    private val _activeStreamCount = MutableStateFlow(0)

    @Volatile
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @Volatile
    private var startedAtEpochMs: Long = 0L

    private var serverScope: CoroutineScope? = null

    val state: StateFlow<ServerState> = _state.asStateFlow()
    val activeStreamCount: StateFlow<Int> = _activeStreamCount.asStateFlow()

    val boundPort: Int?
        get() = (state.value as? ServerState.Running)?.port

    suspend fun start(): ServerState.Running = lifecycleMutex.withLock {
        val current = _state.value
        if (current is ServerState.Running) return current

        _state.value = ServerState.Starting
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serverScope = scope
        startedAtEpochMs = System.currentTimeMillis()

        try {
            val server = embeddedServer(
                factory = CIO,
                configure = {
                    connector {
                        host = config.host
                        port = config.port
                    }
                }
            ) {
                installMovifiStreamingModule(
                    config = config,
                    catalogProvider = catalogProvider,
                    mediaSourceFactory = mediaSourceFactory,
                    tokenValidator = tokenValidator,
                    healthProvider = healthProvider,
                    diagnosticsSink = diagnosticsSink,
                    uptimeProvider = { (System.currentTimeMillis() - startedAtEpochMs).coerceAtLeast(0L) },
                    activeStreamCountProvider = { activeStreamsAtomic.get() },
                    onStreamStarted = {
                        val count = activeStreamsAtomic.incrementAndGet()
                        _activeStreamCount.value = count
                    },
                    onStreamFinished = {
                        val count = activeStreamsAtomic.decrementAndGet().coerceAtLeast(0)
                        _activeStreamCount.value = count
                    },
                    logScope = scope,
                    pairingManager = pairingManager,
                    wsControlHub = wsControlHub
                )
            }

            withContext(Dispatchers.IO) {
                server.start(wait = false)
            }
            val connectors = withContext(Dispatchers.IO) {
                server.engine.resolvedConnectors()
            }
            val actualPort = connectors.firstOrNull()?.port ?: config.port
            val actualHost = connectors.firstOrNull()?.host ?: config.host
            engine = server
            val running = ServerState.Running(host = actualHost, port = actualPort)
            _state.value = running
            scope.launch {
                diagnosticsSink.record(
                    DiagnosticSeverity.INFO,
                    DiagnosticCategory.HTTP_RANGE,
                    "Movifi HTTP server started on $actualHost:$actualPort"
                )
            }
            running
        } catch (t: Throwable) {
            runCatching { engine?.stop(200, 1000) }
            engine = null
            scope.cancel()
            serverScope = null
            _state.value = ServerState.Failed(t.message ?: "Server failed to start", t)
            throw t
        }
    }

    suspend fun stop(gracePeriodMillis: Long = 500L, timeoutMillis: Long = 2_000L): Unit = lifecycleMutex.withLock {
        val currentEngine = engine
        if (currentEngine == null && _state.value == ServerState.Stopped) return@withLock
        _state.value = ServerState.Stopping
        try {
            withContext(Dispatchers.IO) {
                currentEngine?.stop(gracePeriodMillis, timeoutMillis)
            }
        } finally {
            engine = null
            activeStreamsAtomic.set(0)
            _activeStreamCount.value = 0
            serverScope?.cancel()
            serverScope = null
            _state.value = ServerState.Stopped
        }
    }
}

internal fun Application.installMovifiStreamingModule(
    config: ServerConfig,
    catalogProvider: MediaCatalogProvider,
    mediaSourceFactory: MediaSourceFactory,
    tokenValidator: SessionTokenValidator,
    healthProvider: ServerHealthProvider = ServerHealthProvider.Default,
    diagnosticsSink: ServerDiagnosticsSink = ServerDiagnosticsSink.NoOp,
    uptimeProvider: () -> Long = { 0L },
    activeStreamCountProvider: () -> Int = { 0 },
    onStreamStarted: () -> Unit = {},
    onStreamFinished: () -> Unit = {},
    logScope: CoroutineScope? = null,
    remoteAddressResolver: (ApplicationCall) -> String = { it.request.local.remoteAddress },
    pairingManager: PinPairingManager = PinPairingManager(config.serverId, config.serverName, diagnosticsSink = diagnosticsSink),
    wsControlHub: MovifiWsControlHub = MovifiWsControlHub(diagnosticsSink)
) {
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
        )
    }
    install(WebSockets) {
        pingPeriodMillis = 5_000L
        timeoutMillis = 15_000L
        maxFrameSize = 1024L * 1024L
        masking = false
    }

    val authSessionAttr = AttributeKey<AuthenticatedSession>("movifi_auth_session")

    suspend fun ApplicationCall.verifyLocalNetworkOnly(): Boolean {
        if (!config.enforceLocalNetworkOnly) return true
        val remoteAddress = remoteAddressResolver(this)
        if (!LocalNetworkGuard.isLocalNetworkAddress(remoteAddress)) {
            logScope?.launch {
                diagnosticsSink.record(
                    DiagnosticSeverity.WARN,
                    DiagnosticCategory.AUTH,
                    "Rejected non-local HTTP request from $remoteAddress"
                )
            }
            respond(
                HttpStatusCode.Forbidden,
                ErrorResponseDto(
                    status = HttpStatusCode.Forbidden.value,
                    errorCode = "FORBIDDEN_NETWORK",
                    message = "Access is restricted to local network interfaces"
                )
            )
            return false
        }
        return true
    }

    suspend fun ApplicationCall.authorizeSession(): AuthenticatedSession? {
        if (!verifyLocalNetworkOnly()) return null

        if (!config.requireAuth) {
            return AuthenticatedSession(deviceId = "test-anon", deviceName = "Anonymous")
        }

        val authHeader = request.headers[HttpHeaders.Authorization]
        val bearerToken = authHeader
            ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val session = bearerToken?.let { tokenValidator.validateToken(it) }
        if (session == null) {
            logScope?.launch {
                diagnosticsSink.record(
                    DiagnosticSeverity.WARN,
                    DiagnosticCategory.AUTH,
                    "Unauthorized HTTP request to ${request.local.uri}"
                )
            }
            respond(
                HttpStatusCode.Unauthorized,
                ErrorResponseDto(
                    status = HttpStatusCode.Unauthorized.value,
                    errorCode = "UNAUTHORIZED",
                    message = "Valid Bearer session token is required"
                )
            )
            return null
        }
        return session
    }

    suspend fun ApplicationCall.authorizeAndGuard(): Boolean {
        return authorizeSession() != null
    }

    suspend fun ApplicationCall.handleStreamRequest(isHead: Boolean) {
        if (!authorizeAndGuard()) return

        val mediaId = parameters["mediaId"].orEmpty()
        if (!SecurityTokens.isValidResourceId(mediaId)) {
            respond(
                HttpStatusCode.BadRequest,
                ErrorResponseDto(
                    status = HttpStatusCode.BadRequest.value,
                    errorCode = "INVALID_MEDIA_ID",
                    message = "Malformed mediaId parameter"
                )
            )
            return
        }

        val item = catalogProvider.getMediaById(mediaId)
        if (item == null || !item.isAvailable) {
            respond(
                HttpStatusCode.NotFound,
                ErrorResponseDto(
                    status = HttpStatusCode.NotFound.value,
                    errorCode = "MEDIA_NOT_FOUND",
                    message = "Media item '$mediaId' is unavailable or not found"
                )
            )
            return
        }

        when (val openResult = mediaSourceFactory.openMediaSource(item)) {
            is MediaSourceOpenResult.Ready -> {
                respondWithMediaSource(
                    call = this,
                    source = openResult.source,
                    mimeType = item.mimeType,
                    etag = item.etag,
                    isHead = isHead,
                    bufferSizeBytes = config.streamBufferSizeBytes,
                    onStreamStarted = onStreamStarted,
                    onStreamFinished = onStreamFinished
                )
            }

            MediaSourceOpenResult.NotFound -> {
                respond(
                    HttpStatusCode.NotFound,
                    ErrorResponseDto(
                        status = HttpStatusCode.NotFound.value,
                        errorCode = "MEDIA_SOURCE_MISSING",
                        message = "Media file is no longer accessible"
                    )
                )
            }

            MediaSourceOpenResult.PermissionDenied -> {
                logScope?.launch {
                    diagnosticsSink.record(
                        DiagnosticSeverity.ERROR,
                        DiagnosticCategory.AUTH,
                        "SAF permission denied while opening $mediaId"
                    )
                }
                respond(
                    HttpStatusCode.Forbidden,
                    ErrorResponseDto(
                        status = HttpStatusCode.Forbidden.value,
                        errorCode = "SAF_PERMISSION_REVOKED",
                        message = "Read permission for this media item was revoked"
                    )
                )
            }

            is MediaSourceOpenResult.Error -> {
                respond(
                    HttpStatusCode.InternalServerError,
                    ErrorResponseDto(
                        status = HttpStatusCode.InternalServerError.value,
                        errorCode = "MEDIA_OPEN_ERROR",
                        message = openResult.message
                    )
                )
            }
        }
    }

    suspend fun ApplicationCall.handleSubtitleRequest(isHead: Boolean) {
        if (!authorizeAndGuard()) return

        val mediaId = parameters["mediaId"].orEmpty()
        val subtitleId = parameters["subtitleId"].orEmpty()
        if (!SecurityTokens.isValidResourceId(mediaId) || !SecurityTokens.isValidResourceId(subtitleId)) {
            respond(
                HttpStatusCode.BadRequest,
                ErrorResponseDto(
                    status = HttpStatusCode.BadRequest.value,
                    errorCode = "INVALID_ID",
                    message = "Malformed mediaId or subtitleId parameter"
                )
            )
            return
        }

        val parentItem = catalogProvider.getMediaById(mediaId)
        val subtitle = if (parentItem != null && parentItem.isAvailable) {
            catalogProvider.getExternalSubtitle(mediaId, subtitleId)
        } else {
            null
        }
        if (subtitle == null) {
            respond(
                HttpStatusCode.NotFound,
                ErrorResponseDto(
                    status = HttpStatusCode.NotFound.value,
                    errorCode = "SUBTITLE_NOT_FOUND",
                    message = "External subtitle '$subtitleId' was not found"
                )
            )
            return
        }

        when (val openResult = mediaSourceFactory.openSubtitleSource(subtitle)) {
            is MediaSourceOpenResult.Ready -> {
                respondWithMediaSource(
                    call = this,
                    source = openResult.source,
                    mimeType = subtitleMimeType(subtitle.format),
                    etag = "${subtitle.subtitleId}-${subtitle.fileSizeBytes}",
                    isHead = isHead,
                    bufferSizeBytes = config.streamBufferSizeBytes,
                    onStreamStarted = onStreamStarted,
                    onStreamFinished = onStreamFinished
                )
            }

            MediaSourceOpenResult.NotFound -> {
                respond(
                    HttpStatusCode.NotFound,
                    ErrorResponseDto(
                        status = HttpStatusCode.NotFound.value,
                        errorCode = "SUBTITLE_SOURCE_MISSING",
                        message = "Subtitle file is no longer accessible"
                    )
                )
            }

            MediaSourceOpenResult.PermissionDenied -> {
                respond(
                    HttpStatusCode.Forbidden,
                    ErrorResponseDto(
                        status = HttpStatusCode.Forbidden.value,
                        errorCode = "SAF_PERMISSION_REVOKED",
                        message = "Read permission for subtitle file was revoked"
                    )
                )
            }

            is MediaSourceOpenResult.Error -> {
                respond(
                    HttpStatusCode.InternalServerError,
                    ErrorResponseDto(
                        status = HttpStatusCode.InternalServerError.value,
                        errorCode = "SUBTITLE_OPEN_ERROR",
                        message = openResult.message
                    )
                )
            }
        }
    }

    routing {
        route(MovifiProtocolConstants.API_PREFIX) {
            post("/pair/request") {
                if (!call.verifyLocalNetworkOnly()) return@post
                val req = runCatching { call.receive<PairRequestDto>() }.getOrNull()
                if (req == null) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponseDto(400, "INVALID_PAIR_PAYLOAD", "Invalid JSON pairing payload")
                    )
                    return@post
                }
                when (val outcome = pairingManager.verifyPinAndPair(req, remoteAddressResolver(call))) {
                    is PinVerifyOutcome.Approved -> call.respond(HttpStatusCode.OK, outcome.response)
                    is PinVerifyOutcome.Rejected -> call.respond(
                        HttpStatusCode.fromValue(outcome.httpStatus),
                        ErrorResponseDto(outcome.httpStatus, outcome.errorCode, outcome.message)
                    )
                }
            }

            post("/pair/revoke") {
                val auth = call.authorizeSession() ?: return@post
                val body = runCatching { call.receive<PairRevokeRequestDto>() }.getOrNull()
                val targetId = body?.deviceId?.takeIf { SecurityTokens.isValidResourceId(it) } ?: auth.deviceId
                pairingManager.revokeDevice(targetId)
                wsControlHub.disconnectDevice(targetId, "Access revoked by server")
                call.respond(HttpStatusCode.OK, mapOf("revoked" to targetId))
            }

            get("/health") {
                if (!call.authorizeAndGuard()) return@get
                call.respond(
                    ServerHealthDto(
                        serverId = config.serverId,
                        serverName = config.serverName,
                        uptimeMs = uptimeProvider(),
                        activeStreamCount = activeStreamCountProvider(),
                        deviceHealth = healthProvider.snapshot()
                    )
                )
            }

            get("/library") {
                if (!call.authorizeAndGuard()) return@get
                val items = catalogProvider.listAvailableMedia().filter { it.isAvailable }
                call.respond(LibraryResponseDto(items = items))
            }

            get("/media/{mediaId}/metadata") {
                if (!call.authorizeAndGuard()) return@get
                val mediaId = call.parameters["mediaId"].orEmpty()
                if (!SecurityTokens.isValidResourceId(mediaId)) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponseDto(
                            status = HttpStatusCode.BadRequest.value,
                            errorCode = "INVALID_MEDIA_ID",
                            message = "Malformed mediaId parameter"
                        )
                    )
                    return@get
                }

                val item = catalogProvider.getMediaById(mediaId)
                if (item == null || !item.isAvailable) {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorResponseDto(
                            status = HttpStatusCode.NotFound.value,
                            errorCode = "MEDIA_NOT_FOUND",
                            message = "Media item '$mediaId' is unavailable or not found"
                        )
                    )
                    return@get
                }

                call.respond(
                    MediaMetadataResponseDto(
                        item = item,
                        tracks = item.tracks,
                        externalSubtitles = item.externalSubtitles
                    )
                )
            }

            head("/media/{mediaId}/stream") {
                call.handleStreamRequest(isHead = true)
            }

            get("/media/{mediaId}/stream") {
                call.handleStreamRequest(isHead = false)
            }

            head("/media/{mediaId}/subtitles/{subtitleId}") {
                call.handleSubtitleRequest(isHead = true)
            }

            get("/media/{mediaId}/subtitles/{subtitleId}") {
                call.handleSubtitleRequest(isHead = false)
            }
        }

        val wsAuthPlugin = createRouteScopedPlugin("MovifiWsAuth") {
            onCall { call ->
                val session = call.authorizeSession()
                if (session != null) {
                    call.attributes.put(authSessionAttr, session)
                }
            }
        }

        route(MovifiProtocolConstants.WS_CONTROL_PATH) {
            install(wsAuthPlugin)
            webSocket {
                val session = call.attributes.getOrNull(authSessionAttr)
                if (session == null) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                    return@webSocket
                }
                wsControlHub.handleClientSession(
                    auth = session,
                    remoteIp = remoteAddressResolver(call),
                    wsSession = this
                )
            }
        }
    }
}

private fun subtitleMimeType(format: SubtitleFormat): String = when (format) {
    SubtitleFormat.SRT -> "application/x-subrip; charset=utf-8"
    SubtitleFormat.VTT -> "text/vtt; charset=utf-8"
    SubtitleFormat.ASS, SubtitleFormat.SSA -> "text/x-ssa; charset=utf-8"
    else -> "application/octet-stream"
}
