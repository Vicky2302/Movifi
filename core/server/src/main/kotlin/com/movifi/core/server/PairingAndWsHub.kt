package com.movifi.core.server

import com.movifi.core.model.DiagnosticCategory
import com.movifi.core.model.DiagnosticSeverity
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.protocol.DiscoveryAnnounceDto
import com.movifi.core.protocol.DiscoveryQueryDto
import com.movifi.core.protocol.LocalNetworkGuard
import com.movifi.core.protocol.MovifiControlJson
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.PairRequestDto
import com.movifi.core.protocol.PairResponseDto
import com.movifi.core.protocol.SecurityTokens
import com.movifi.core.protocol.ServerHealthDto
import com.movifi.core.protocol.WsEnvelope
import com.movifi.core.protocol.WsMessageType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface PairingDeviceRegistrar {
    suspend fun registerPairedDevice(
        deviceId: String,
        deviceName: String,
        sessionTokenHash: String,
        pairedAtEpochMs: Long
    )

    suspend fun revokeDevice(deviceId: String)
}

object NoOpPairingDeviceRegistrar : PairingDeviceRegistrar {
    override suspend fun registerPairedDevice(
        deviceId: String,
        deviceName: String,
        sessionTokenHash: String,
        pairedAtEpochMs: Long
    ) = Unit

    override suspend fun revokeDevice(deviceId: String) = Unit
}

data class ActivePinChallengeState(
    val activePin: String? = null,
    val expiresAtEpochMs: Long = 0L,
    val failedAttempts: Int = 0,
    val lockoutUntilEpochMs: Long = 0L,
    val lastPairedDeviceName: String? = null
)

sealed interface PinVerifyOutcome {
    data class Approved(val response: PairResponseDto) : PinVerifyOutcome
    data class Rejected(val httpStatus: Int, val errorCode: String, val message: String) : PinVerifyOutcome
}

/**
 * Coordinates one-time 6-digit PIN pairing, exponential brute-force lockout, CSPRNG 256-bit
 * session token issuance, and device revocation on the Mobile server.
 */
class PinPairingManager(
    private val serverId: String,
    private val serverName: String,
    private val registrar: PairingDeviceRegistrar = NoOpPairingDeviceRegistrar,
    private val diagnosticsSink: ServerDiagnosticsSink = ServerDiagnosticsSink.NoOp,
    private val timeProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(ActivePinChallengeState())
    val state: StateFlow<ActivePinChallengeState> = _state.asStateFlow()

    suspend fun generatePairingPin(ttlMs: Long = DEFAULT_PIN_TTL_MS): ActivePinChallengeState = mutex.withLock {
        val now = timeProvider()
        val pin = SecurityTokens.generatePairingPin()
        val next = ActivePinChallengeState(
            activePin = pin,
            expiresAtEpochMs = now + ttlMs,
            failedAttempts = 0,
            lockoutUntilEpochMs = 0L,
            lastPairedDeviceName = _state.value.lastPairedDeviceName
        )
        _state.value = next
        diagnosticsSink.record(DiagnosticSeverity.INFO, DiagnosticCategory.AUTH, "Generated new 6-digit pairing PIN")
        next
    }

    suspend fun clearPin() = mutex.withLock {
        _state.value = ActivePinChallengeState(lastPairedDeviceName = _state.value.lastPairedDeviceName)
    }

    suspend fun verifyPinAndPair(
        request: PairRequestDto,
        remoteIp: String
    ): PinVerifyOutcome = mutex.withLock {
        val now = timeProvider()
        val cur = _state.value

        if (!SecurityTokens.isValidResourceId(request.deviceId)) {
            return@withLock PinVerifyOutcome.Rejected(400, "INVALID_DEVICE_ID", "Invalid TV deviceId format")
        }
        if (request.deviceName.isBlank()) {
            return@withLock PinVerifyOutcome.Rejected(400, "INVALID_DEVICE_NAME", "Device name cannot be blank")
        }
        if (cur.lockoutUntilEpochMs > now) {
            val waitSec = ((cur.lockoutUntilEpochMs - now + 999L) / 1000L).coerceAtLeast(1L)
            return@withLock PinVerifyOutcome.Rejected(
                429,
                "PAIRING_LOCKED_OUT",
                "Too many failed pairing attempts. Try again in ${waitSec}s."
            )
        }
        val activePin = cur.activePin
        if (activePin == null || now > cur.expiresAtEpochMs) {
            return@withLock PinVerifyOutcome.Rejected(
                401,
                "PIN_EXPIRED_OR_INACTIVE",
                "Generate an active 6-digit pairing PIN on Movifi Mobile first."
            )
        }

        val presented = request.pin.trim()
        if (!SecurityTokens.constantTimeEquals(activePin, presented)) {
            val newFailures = cur.failedAttempts + 1
            val lockoutUntil = if (newFailures >= MAX_FAILED_ATTEMPTS) {
                val backoffMs = 5_000L * (1L shl (newFailures - MAX_FAILED_ATTEMPTS).coerceAtMost(5))
                now + backoffMs
            } else {
                0L
            }
            _state.value = cur.copy(failedAttempts = newFailures, lockoutUntilEpochMs = lockoutUntil)
            diagnosticsSink.record(
                DiagnosticSeverity.WARN,
                DiagnosticCategory.AUTH,
                "Failed pairing PIN attempt #$newFailures from $remoteIp (${request.deviceName})"
            )
            return@withLock PinVerifyOutcome.Rejected(
                401,
                "INVALID_PIN",
                if (lockoutUntil > 0L) "Incorrect PIN. Pairing temporarily locked." else "Incorrect pairing PIN."
            )
        }

        val token = SecurityTokens.generateSessionToken()
        val tokenHash = SecurityTokens.sha256Hex(token)
        registrar.registerPairedDevice(
            deviceId = request.deviceId,
            deviceName = request.deviceName.trim(),
            sessionTokenHash = tokenHash,
            pairedAtEpochMs = now
        )
        // One-time PIN consumed immediately on success
        _state.value = ActivePinChallengeState(
            activePin = null,
            expiresAtEpochMs = 0L,
            failedAttempts = 0,
            lockoutUntilEpochMs = 0L,
            lastPairedDeviceName = request.deviceName.trim()
        )
        diagnosticsSink.record(
            DiagnosticSeverity.INFO,
            DiagnosticCategory.AUTH,
            "Paired TV '${request.deviceName}' (${request.deviceId}) from $remoteIp"
        )
        PinVerifyOutcome.Approved(
            PairResponseDto(
                serverId = serverId,
                serverName = serverName,
                sessionToken = token,
                wsPath = MovifiProtocolConstants.WS_CONTROL_PATH
            )
        )
    }

    suspend fun revokeDevice(deviceId: String) {
        registrar.revokeDevice(deviceId)
        diagnosticsSink.record(DiagnosticSeverity.INFO, DiagnosticCategory.AUTH, "Revoked access for TV $deviceId")
    }

    companion object {
        const val DEFAULT_PIN_TTL_MS = 120_000L
        const val MAX_FAILED_ATTEMPTS = 5
    }
}

data class ConnectedTvClient(
    val deviceId: String,
    val deviceName: String,
    val remoteIp: String,
    val connectedAtEpochMs: Long
)

/**
 * Bidirectional WebSocket hub inside Movifi Mobile managing one or more simultaneously connected
 * Android TV clients, forwarding remote commands and tracking live TV playback telemetry.
 */
class MovifiWsControlHub(
    private val diagnosticsSink: ServerDiagnosticsSink = ServerDiagnosticsSink.NoOp
) {
    private class ActiveClientSession(
        val info: ConnectedTvClient,
        val wsSession: WebSocketSession,
        val outgoing: Channel<WsEnvelope> = Channel(Channel.BUFFERED)
    )

    private val clients = ConcurrentHashMap<String, ActiveClientSession>()

    private val _connectedClients = MutableStateFlow<List<ConnectedTvClient>>(emptyList())
    val connectedClients: StateFlow<List<ConnectedTvClient>> = _connectedClients.asStateFlow()

    private val _activeTargetDeviceId = MutableStateFlow<String?>(null)
    val activeTargetDeviceId: StateFlow<String?> = _activeTargetDeviceId.asStateFlow()

    private val _telemetryByDevice = MutableStateFlow<Map<String, TvTelemetrySnapshot>>(emptyMap())
    val telemetryByDevice: StateFlow<Map<String, TvTelemetrySnapshot>> = _telemetryByDevice.asStateFlow()

    private val _lastAckMessageId = MutableStateFlow<String?>(null)
    val lastAckMessageId: StateFlow<String?> = _lastAckMessageId.asStateFlow()

    fun selectTargetTv(deviceId: String?) {
        _activeTargetDeviceId.value = deviceId
    }

    fun currentTelemetry(deviceId: String? = _activeTargetDeviceId.value): TvTelemetrySnapshot? {
        val target = deviceId ?: _connectedClients.value.firstOrNull()?.deviceId ?: return null
        return _telemetryByDevice.value[target]
    }

    suspend fun sendCommand(
        command: RemoteCommand,
        targetDeviceId: String? = _activeTargetDeviceId.value
    ): Result<String> {
        val resolvedTarget = targetDeviceId ?: _connectedClients.value.firstOrNull()?.deviceId
        val session = resolvedTarget?.let { clients[it] }
            ?: return Result.failure(IllegalStateException("No connected Android TV target"))

        val msgId = UUID.randomUUID().toString()
        val envelope = WsEnvelope(
            type = WsMessageType.COMMAND,
            messageId = msgId,
            timestampMs = System.currentTimeMillis(),
            command = command
        )
        return runCatching {
            session.outgoing.send(envelope)
            msgId
        }
    }

    suspend fun broadcastServerHealth(health: ServerHealthDto) {
        val env = WsEnvelope(
            type = WsMessageType.SERVER_HEALTH,
            messageId = UUID.randomUUID().toString(),
            timestampMs = System.currentTimeMillis(),
            serverHealth = health
        )
        clients.values.forEach { client ->
            client.outgoing.trySend(env)
        }
    }

    suspend fun disconnectDevice(deviceId: String, reason: String = "Session revoked") {
        val existing = clients.remove(deviceId)
        if (existing != null) {
            existing.outgoing.close()
            runCatching {
                existing.wsSession.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason))
            }
        }
        refreshClientsState()
    }

    internal suspend fun handleClientSession(
        auth: AuthenticatedSession,
        remoteIp: String,
        wsSession: WebSocketSession
    ) {
        val info = ConnectedTvClient(
            deviceId = auth.deviceId,
            deviceName = auth.deviceName,
            remoteIp = remoteIp,
            connectedAtEpochMs = System.currentTimeMillis()
        )
        val entry = ActiveClientSession(info = info, wsSession = wsSession)
        clients.put(auth.deviceId, entry)?.let { previous ->
            previous.outgoing.close()
            runCatching { previous.wsSession.close(CloseReason(CloseReason.Codes.NORMAL, "Replaced by reconnect")) }
        }
        if (_activeTargetDeviceId.value == null || clients[_activeTargetDeviceId.value] == null) {
            _activeTargetDeviceId.value = auth.deviceId
        }
        refreshClientsState()
        diagnosticsSink.record(DiagnosticSeverity.INFO, DiagnosticCategory.WS, "TV connected over WS: ${auth.deviceName}")

        val senderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writerJob: Job = senderScope.launch {
            try {
                for (env in entry.outgoing) {
                    val jsonText = MovifiControlJson.strict.encodeToString(WsEnvelope.serializer(), env)
                    wsSession.send(Frame.Text(jsonText))
                }
            } catch (_: CancellationException) {
            } catch (_: Throwable) {
            }
        }

        try {
            for (frame in wsSession.incoming) {
                if (frame is Frame.Text) {
                    val raw = frame.readText()
                    val parsed = runCatching {
                        MovifiControlJson.strict.decodeFromString(WsEnvelope.serializer(), raw)
                    }.getOrNull()
                    if (parsed == null) {
                        val err = WsEnvelope(
                            type = WsMessageType.ERROR,
                            messageId = UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            errorCode = "INVALID_ENVELOPE",
                            errorMessage = "Malformed control envelope"
                        )
                        entry.outgoing.trySend(err)
                        continue
                    }
                    when (parsed.type) {
                        WsMessageType.TELEMETRY -> {
                            parsed.telemetry?.let { snap ->
                                _telemetryByDevice.value = _telemetryByDevice.value + (auth.deviceId to snap)
                            }
                        }
                        WsMessageType.ACK -> {
                            parsed.ackForMessageId?.let { _lastAckMessageId.value = it }
                        }
                        WsMessageType.ERROR -> {
                            diagnosticsSink.record(
                                DiagnosticSeverity.WARN,
                                DiagnosticCategory.WS,
                                "TV error (${auth.deviceName}): ${parsed.errorMessage}"
                            )
                        }
                        WsMessageType.COMMAND,
                        WsMessageType.SERVER_HEALTH -> Unit
                    }
                }
            }
        } finally {
            writerJob.cancel()
            senderScope.cancel()
            entry.outgoing.close()
            clients.remove(auth.deviceId, entry)
            refreshClientsState()
        }
    }

    private fun refreshClientsState() {
        val list = clients.values.map { it.info }.sortedBy { it.connectedAtEpochMs }
        _connectedClients.value = list
        if (_activeTargetDeviceId.value != null && list.none { it.deviceId == _activeTargetDeviceId.value }) {
            _activeTargetDeviceId.value = list.firstOrNull()?.deviceId
        }
    }
}

/**
 * UDP subnet discovery responder listening on port [listenPort] (default 47890) and answering
 * valid local-network `MOVIFI_DISCOVER_V1` probes with server connection details.
 */
class UdpDiscoveryResponder(
    private val listenPort: Int = MovifiProtocolConstants.UDP_DISCOVERY_PORT,
    private val serverId: String,
    private val serverName: String,
    private val httpPortProvider: () -> Int,
    private val hostIpProvider: () -> String
) : Closeable {

    private var socket: DatagramSocket? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val boundPort: Int
        get() = socket?.localPort ?: -1

    fun start(): Int {
        if (socket != null && !socket!!.isClosed) return socket!!.localPort
        val ds = DatagramSocket(null).apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), listenPort))
        }
        socket = ds
        val actualPort = ds.localPort

        scope.launch {
            val buf = ByteArray(4096)
            while (!ds.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    ds.receive(packet)
                    val peerIp = packet.address.hostAddress ?: continue
                    if (!LocalNetworkGuard.isLocalNetworkAddress(peerIp)) continue

                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val query = runCatching {
                        MovifiControlJson.lenient.decodeFromString(DiscoveryQueryDto.serializer(), text)
                    }.getOrNull() ?: continue
                    if (query.magic != "MOVIFI_DISCOVER_V1") continue

                    val httpPort = httpPortProvider()
                    val hostIp = hostIpProvider()
                    if (httpPort <= 0 || hostIp.isBlank()) continue

                    val announce = DiscoveryAnnounceDto(
                        serverId = serverId,
                        serverName = serverName,
                        hostIp = hostIp,
                        httpPort = httpPort,
                        pairingRequired = true,
                        nonce = query.nonce
                    )
                    val replyBytes = MovifiControlJson.lenient
                        .encodeToString(DiscoveryAnnounceDto.serializer(), announce)
                        .toByteArray(Charsets.UTF_8)
                    ds.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    if (ds.isClosed) break
                }
            }
        }
        return actualPort
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null
        scope.cancel()
    }
}
