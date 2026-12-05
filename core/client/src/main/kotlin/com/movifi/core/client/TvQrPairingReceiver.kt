package com.movifi.core.client

import com.movifi.core.protocol.LocalNetworkGuard
import com.movifi.core.protocol.MovifiControlJson
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.QrPairInviteDto
import com.movifi.core.protocol.QrPairingPayload
import com.movifi.core.protocol.SecurityTokens
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PendingQrInvite(
    val invite: QrPairInviteDto,
    val remotePeerIp: String,
    val receivedAtEpochMs: Long
)

/**
 * Local-network HTTP listener hosted by Movifi TV when displaying a QR pairing code.
 * Guards incoming invites with both [LocalNetworkGuard] and constant-time challenge matching,
 * surfacing valid invites in [pendingInvite] so the user confirms on the TV before pairing.
 */
class TvQrPairingReceiver(
    bindAddress: String = "0.0.0.0"
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val acceptExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MovifiQrPairAccept").apply { isDaemon = true }
    }
    private val serverSocket = ServerSocket(0, 8, InetAddress.getByName(bindAddress))

    @Volatile
    var activeChallenge: String = SecurityTokens.generateNonce()
        private set

    private val _pendingInvite = MutableStateFlow<PendingQrInvite?>(null)
    val pendingInvite: StateFlow<PendingQrInvite?> = _pendingInvite.asStateFlow()

    val listenPort: Int get() = serverSocket.localPort

    init {
        acceptExecutor.execute {
            while (!closed.get() && !serverSocket.isClosed) {
                try {
                    val client = serverSocket.accept()
                    handleClient(client)
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    if (closed.get()) break
                }
            }
        }
    }

    fun rotateChallenge(): String {
        val next = SecurityTokens.generateNonce()
        activeChallenge = next
        _pendingInvite.value = null
        return next
    }

    fun createQrPayload(tvIp: String, tvId: String, tvName: String): QrPairingPayload {
        return QrPairingPayload(
            tvIp = tvIp,
            tvPort = listenPort,
            challenge = activeChallenge,
            tvId = tvId,
            tvName = tvName
        )
    }

    fun dismissPendingInvite() {
        _pendingInvite.value = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 5_000
            val peerIp = sock.inetAddress?.hostAddress.orEmpty()
            val out = sock.getOutputStream()
            if (!LocalNetworkGuard.isLocalNetworkAddress(peerIp)) {
                writeResponse(out, 403, "Forbidden", """{"error":"non_local_peer"}""")
                return
            }

            val input = BufferedInputStream(sock.getInputStream())
            val rawHeader = readHttpHeaderBytes(input)
            val headerText = rawHeader.toString(Charsets.UTF_8)
            val lines = headerText.split("\r\n")
            val reqParts = lines.firstOrNull()?.split(' ').orEmpty()
            val method = reqParts.getOrNull(0).orEmpty().uppercase()
            val path = reqParts.getOrNull(1).orEmpty()

            if (method != "POST" || path != "${MovifiProtocolConstants.API_PREFIX}/pair/qr-invite") {
                writeResponse(out, 404, "Not Found", """{"error":"not_found"}""")
                return
            }

            val contentLen = lines
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0

            val bodyBytes = ByteArray(contentLen)
            var read = 0
            while (read < contentLen) {
                val n = input.read(bodyBytes, read, contentLen - read)
                if (n <= 0) break
                read += n
            }

            val invite = runCatching {
                MovifiControlJson.lenient.decodeFromString(
                    QrPairInviteDto.serializer(),
                    String(bodyBytes, 0, read, Charsets.UTF_8)
                )
            }.getOrNull()

            if (invite == null || !LocalNetworkGuard.isLocalNetworkAddress(invite.hostIp)) {
                writeResponse(out, 400, "Bad Request", """{"error":"invalid_invite"}""")
                return
            }

            if (!SecurityTokens.constantTimeEquals(activeChallenge, invite.challenge)) {
                writeResponse(out, 401, "Unauthorized", """{"error":"challenge_mismatch"}""")
                return
            }

            _pendingInvite.value = PendingQrInvite(
                invite = invite,
                remotePeerIp = peerIp,
                receivedAtEpochMs = System.currentTimeMillis()
            )
            writeResponse(out, 202, "Accepted", """{"status":"awaiting_tv_confirmation"}""")
        }
    }

    private fun readHttpHeaderBytes(input: BufferedInputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (out.size() < 8192) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                break
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return out.toByteArray()
    }

    private fun writeResponse(out: java.io.OutputStream, code: Int, reason: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        out.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        acceptExecutor.shutdownNow()
    }
}
