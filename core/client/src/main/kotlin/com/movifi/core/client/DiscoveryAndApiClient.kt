package com.movifi.core.client

import com.movifi.core.protocol.DiscoveryAnnounceDto
import com.movifi.core.protocol.DiscoveryQueryDto
import com.movifi.core.protocol.ErrorResponseDto
import com.movifi.core.protocol.LibraryResponseDto
import com.movifi.core.protocol.LocalNetworkGuard
import com.movifi.core.protocol.MediaMetadataResponseDto
import com.movifi.core.protocol.MovifiControlJson
import com.movifi.core.protocol.MovifiProtocolConstants
import com.movifi.core.protocol.PairRequestDto
import com.movifi.core.protocol.PairResponseDto
import com.movifi.core.protocol.PairRevokeRequestDto
import com.movifi.core.protocol.QrPairInviteDto
import com.movifi.core.protocol.SecurityTokens
import com.movifi.core.protocol.ServerHealthDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class DiscoverySource {
    NSD,
    UDP_BEACON,
    MANUAL
}

data class DiscoveredServer(
    val serverId: String,
    val serverName: String,
    val hostIp: String,
    val httpPort: Int,
    val pairingRequired: Boolean = true,
    val source: DiscoverySource = DiscoverySource.UDP_BEACON,
    val lastSeenEpochMs: Long = System.currentTimeMillis()
)

/**
 * Dual-subnet UDP discovery scanner broadcasting `MOVIFI_DISCOVER_V1` probes across
 * directed private interface broadcast addresses and `255.255.255.255`.
 */
class UdpDiscoveryScanner(
    private val targetPort: Int = MovifiProtocolConstants.UDP_DISCOVERY_PORT
) {
    suspend fun scanOnce(
        tvDeviceId: String,
        tvName: String,
        listenWindowMs: Long = 1_200L,
        explicitTargetIps: List<String> = emptyList()
    ): List<DiscoveredServer> = withContext(Dispatchers.IO) {
        val nonce = SecurityTokens.generateNonce()
        val query = DiscoveryQueryDto(
            tvDeviceId = tvDeviceId,
            tvName = tvName,
            nonce = nonce
        )
        val payload = MovifiControlJson.lenient
            .encodeToString(DiscoveryQueryDto.serializer(), query)
            .toByteArray(Charsets.UTF_8)

        val discovered = LinkedHashMap<String, DiscoveredServer>()
        DatagramSocket(0).use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250

            val targets = collectBroadcastAddresses(explicitTargetIps)
            for (addr in targets) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, targetPort))
                }
            }

            val deadline = System.currentTimeMillis() + listenWindowMs.coerceIn(150L, 5_000L)
            val rxBuf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val rx = DatagramPacket(rxBuf, rxBuf.size)
                    socket.receive(rx)
                    val peerIp = rx.address.hostAddress ?: continue
                    if (!LocalNetworkGuard.isLocalNetworkAddress(peerIp)) continue

                    val text = String(rx.data, 0, rx.length, Charsets.UTF_8)
                    val announce = runCatching {
                        MovifiControlJson.lenient.decodeFromString(DiscoveryAnnounceDto.serializer(), text)
                    }.getOrNull() ?: continue

                    if (announce.magic != "MOVIFI_ANNOUNCE_V1" || announce.nonce != nonce) continue
                    val advertisedIp = announce.hostIp.takeIf { LocalNetworkGuard.isLocalNetworkAddress(it) }
                        ?: peerIp

                    discovered[announce.serverId] = DiscoveredServer(
                        serverId = announce.serverId,
                        serverName = announce.serverName,
                        hostIp = advertisedIp,
                        httpPort = announce.httpPort,
                        pairingRequired = announce.pairingRequired,
                        source = DiscoverySource.UDP_BEACON,
                        lastSeenEpochMs = System.currentTimeMillis()
                    )
                } catch (_: SocketTimeoutException) {
                    // keep waiting until deadline
                }
            }
        }
        discovered.values.toList()
    }

    private fun collectBroadcastAddresses(explicitIps: List<String>): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        explicitIps.forEach { ip ->
            runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { result += it }
        }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val addr = ifaceAddr.address
                    if (addr is Inet4Address && LocalNetworkGuard.isLocalNetworkAddress(addr.hostAddress.orEmpty())) {
                        ifaceAddr.broadcast?.let { result += it }
                    }
                }
            }
        }
        runCatching { result += InetAddress.getByName("255.255.255.255") }
        return result.toList()
    }
}

/**
 * Authenticated Ktor CIO HTTP client for Movifi REST API calls (pairing, library, metadata,
 * server health, revocation, and TV QR invitation).
 */
class MovifiApiClient : Closeable {
    private val httpClient = HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000L
            socketTimeoutMillis = 15_000L
            requestTimeoutMillis = 15_000L
        }
    }

    suspend fun pairWithPin(
        host: String,
        port: Int,
        tvDeviceId: String,
        tvName: String,
        pin: String
    ): Result<PairResponseDto> = runCatching {
        if (!LocalNetworkGuard.isLocalNetworkAddress(host)) {
            error("Refusing to pair with non-local host: $host")
        }
        val url = "http://$host:$port${MovifiProtocolConstants.API_PREFIX}/pair/request"
        val response = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            setBody(
                MovifiControlJson.lenient.encodeToString(
                    PairRequestDto.serializer(),
                    PairRequestDto(deviceId = tvDeviceId, deviceName = tvName, pin = pin)
                )
            )
        }
        val raw = response.bodyAsText()
        if (response.status != HttpStatusCode.OK) {
            val errMsg = runCatching {
                MovifiControlJson.lenient.decodeFromString(ErrorResponseDto.serializer(), raw).message
            }.getOrDefault("Pairing failed (${response.status.value})")
            error(errMsg)
        }
        MovifiControlJson.lenient.decodeFromString(PairResponseDto.serializer(), raw)
    }

    suspend fun revokePairing(endpoint: ServerEndpointConfig, deviceId: String): Result<Unit> = runCatching {
        val url = "${endpoint.baseUrl}${MovifiProtocolConstants.API_PREFIX}/pair/revoke"
        val response = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            endpoint.sessionToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(
                MovifiControlJson.lenient.encodeToString(
                    PairRevokeRequestDto.serializer(),
                    PairRevokeRequestDto(deviceId = deviceId)
                )
            )
        }
        if (response.status != HttpStatusCode.OK) {
            error("Revoke failed (${response.status.value})")
        }
    }

    suspend fun fetchHealth(endpoint: ServerEndpointConfig): Result<ServerHealthDto> = runCatching {
        val url = "${endpoint.baseUrl}${MovifiProtocolConstants.API_PREFIX}/health"
        val response = httpClient.get(url) {
            endpoint.sessionToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }
        if (response.status != HttpStatusCode.OK) {
            error("Health check failed (${response.status.value})")
        }
        MovifiControlJson.lenient.decodeFromString(ServerHealthDto.serializer(), response.bodyAsText())
    }

    suspend fun fetchLibrary(endpoint: ServerEndpointConfig): Result<LibraryResponseDto> = runCatching {
        val url = "${endpoint.baseUrl}${MovifiProtocolConstants.API_PREFIX}/library"
        val response = httpClient.get(url) {
            endpoint.sessionToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }
        if (response.status != HttpStatusCode.OK) {
            error("Library request failed (${response.status.value})")
        }
        MovifiControlJson.lenient.decodeFromString(LibraryResponseDto.serializer(), response.bodyAsText())
    }

    suspend fun fetchMediaMetadata(
        endpoint: ServerEndpointConfig,
        mediaId: String
    ): Result<MediaMetadataResponseDto> = runCatching {
        val url = "${endpoint.baseUrl}${MovifiProtocolConstants.API_PREFIX}/media/$mediaId/metadata"
        val response = httpClient.get(url) {
            endpoint.sessionToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }
        if (response.status != HttpStatusCode.OK) {
            error("Metadata request failed (${response.status.value})")
        }
        MovifiControlJson.lenient.decodeFromString(MediaMetadataResponseDto.serializer(), response.bodyAsText())
    }

    suspend fun sendQrInvite(
        tvIp: String,
        tvPort: Int,
        invite: QrPairInviteDto
    ): Result<Unit> = runCatching {
        if (!LocalNetworkGuard.isLocalNetworkAddress(tvIp)) {
            error("Refusing to push QR pairing invite to non-local TV IP: $tvIp")
        }
        val url = "http://$tvIp:$tvPort${MovifiProtocolConstants.API_PREFIX}/pair/qr-invite"
        val response = httpClient.post(url) {
            contentType(ContentType.Application.Json)
            setBody(MovifiControlJson.lenient.encodeToString(QrPairInviteDto.serializer(), invite))
        }
        if (response.status != HttpStatusCode.OK && response.status != HttpStatusCode.Accepted) {
            error("TV declined pairing invite (${response.status.value})")
        }
    }

    override fun close() {
        httpClient.close()
    }
}
