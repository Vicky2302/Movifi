package com.movifi.core.client

import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.protocol.MovifiControlJson
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.ServerHealthDto
import com.movifi.core.protocol.WsEnvelope
import com.movifi.core.protocol.WsMessageType
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class WsConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    UNAUTHORIZED
}

data class ReceivedControlCommand(
    val messageId: String,
    val command: RemoteCommand
)

/**
 * Reconnecting WebSocket client running on Android TV to receive verified [RemoteCommand]s
 * from Mobile and stream live [TvTelemetrySnapshot] updates back over `/ws/control`.
 */
class MovifiWsControlClient : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = HttpClient(CIO) {
        install(WebSockets) {
            pingIntervalMillis = 5_000L
        }
    }

    private val outgoingTelemetryQueue = Channel<WsEnvelope>(Channel.CONFLATED)
    private val outgoingReliableQueue = Channel<WsEnvelope>(64)
    private val desiredConnected = AtomicBoolean(false)

    @Volatile
    private var endpoint: ServerEndpointConfig? = null
    private var connectionJob: Job? = null

    private val _connectionState = MutableStateFlow(WsConnectionState.DISCONNECTED)
    val connectionState: StateFlow<WsConnectionState> = _connectionState.asStateFlow()

    private val _incomingCommands = MutableSharedFlow<ReceivedControlCommand>(extraBufferCapacity = 64)
    val incomingCommands: SharedFlow<ReceivedControlCommand> = _incomingCommands.asSharedFlow()

    private val _serverHealth = MutableStateFlow<ServerHealthDto?>(null)
    val serverHealth: StateFlow<ServerHealthDto?> = _serverHealth.asStateFlow()

    @Volatile
    private var latestTelemetryProvider: () -> TvTelemetrySnapshot? = { null }

    fun setTelemetrySnapshotProvider(provider: () -> TvTelemetrySnapshot?) {
        latestTelemetryProvider = provider
    }

    fun connect(serverEndpoint: ServerEndpointConfig) {
        endpoint = serverEndpoint
        desiredConnected.set(true)
        connectionJob?.cancel()
        connectionJob = scope.launch {
            runReconnectLoop()
        }
    }

    fun updateEndpoint(newEndpoint: ServerEndpointConfig) {
        val current = endpoint
        if (current == newEndpoint && connectionJob?.isActive == true) return
        endpoint = newEndpoint
        if (desiredConnected.get()) {
            connect(newEndpoint)
        }
    }

    fun disconnect() {
        desiredConnected.set(false)
        connectionJob?.cancel()
        connectionJob = null
        _connectionState.value = WsConnectionState.DISCONNECTED
    }

    fun sendTelemetry(snapshot: TvTelemetrySnapshot) {
        if (!desiredConnected.get()) return
        outgoingTelemetryQueue.trySend(
            WsEnvelope(
                type = WsMessageType.TELEMETRY,
                messageId = UUID.randomUUID().toString(),
                timestampMs = System.currentTimeMillis(),
                telemetry = snapshot
            )
        )
    }

    fun sendAck(forMessageId: String) {
        if (!desiredConnected.get()) return
        outgoingReliableQueue.trySend(
            WsEnvelope(
                type = WsMessageType.ACK,
                messageId = UUID.randomUUID().toString(),
                timestampMs = System.currentTimeMillis(),
                ackForMessageId = forMessageId
            )
        )
    }

    private suspend fun runReconnectLoop() {
        var backoffMs = 500L
        while (desiredConnected.get() && scope.isActive) {
            val target = endpoint
            if (target == null || target.sessionToken.isNullOrBlank()) {
                _connectionState.value = WsConnectionState.DISCONNECTED
                return
            }

            val isRetry = backoffMs > 500L
            _connectionState.value = if (isRetry) WsConnectionState.RECONNECTING else WsConnectionState.CONNECTING

            var authRejected = false
            try {
                httpClient.webSocket(
                    urlString = "ws://${target.host}:${target.port}${MovifiProtocolConstants.WS_CONTROL_PATH}",
                    request = {
                        header(HttpHeaders.Authorization, "Bearer ${target.sessionToken}")
                    }
                ) {
                    _connectionState.value = WsConnectionState.CONNECTED
                    backoffMs = 500L

                    // Push immediate telemetry snapshot on connect/reconnect so Mobile syncs immediately
                    latestTelemetryProvider()?.let { snap ->
                        val initEnv = WsEnvelope(
                            type = WsMessageType.TELEMETRY,
                            messageId = UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            telemetry = snap
                        )
                        send(Frame.Text(MovifiControlJson.strict.encodeToString(WsEnvelope.serializer(), initEnv)))
                    }

                    val telemetryWriter = launch {
                        for (env in outgoingTelemetryQueue) {
                            val txt = MovifiControlJson.strict.encodeToString(WsEnvelope.serializer(), env)
                            send(Frame.Text(txt))
                        }
                    }
                    val reliableWriter = launch {
                        for (env in outgoingReliableQueue) {
                            val txt = MovifiControlJson.strict.encodeToString(WsEnvelope.serializer(), env)
                            send(Frame.Text(txt))
                        }
                    }

                    try {
                        for (frame in incoming) {
                            when (frame) {
                                is Frame.Text -> handleIncomingText(frame.readText())
                                is Frame.Close -> {
                                    val reason = frame.readReason()
                                    if (reason?.code == CloseReason.Codes.VIOLATED_POLICY.code) {
                                        authRejected = true
                                    }
                                }
                                else -> Unit
                            }
                        }
                    } finally {
                        telemetryWriter.cancel()
                        reliableWriter.cancel()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message.orEmpty()
                if (msg.contains("401") || msg.contains("403") || msg.contains("Unauthorized", ignoreCase = true)) {
                    authRejected = true
                }
            }

            if (authRejected) {
                desiredConnected.set(false)
                _connectionState.value = WsConnectionState.UNAUTHORIZED
                return
            }

            if (!desiredConnected.get()) {
                _connectionState.value = WsConnectionState.DISCONNECTED
                return
            }

            _connectionState.value = WsConnectionState.RECONNECTING
            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
        }
    }

    private fun handleIncomingText(text: String) {
        val env = runCatching {
            MovifiControlJson.strict.decodeFromString(WsEnvelope.serializer(), text)
        }.getOrNull() ?: return

        when (env.type) {
            WsMessageType.COMMAND -> {
                env.command?.let { cmd ->
                    _incomingCommands.tryEmit(ReceivedControlCommand(env.messageId, cmd))
                }
            }
            WsMessageType.SERVER_HEALTH -> {
                env.serverHealth?.let { _serverHealth.value = it }
            }
            else -> Unit
        }
    }

    override fun close() {
        disconnect()
        httpClient.close()
        scope.cancel()
    }
}
