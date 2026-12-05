package com.movifi.core.server

import com.movifi.core.client.MovifiApiClient
import com.movifi.core.client.MovifiWsControlClient
import com.movifi.core.client.ServerEndpointConfig
import com.movifi.core.client.TvQrPairingReceiver
import com.movifi.core.client.UdpDiscoveryScanner
import com.movifi.core.client.WsConnectionState
import com.movifi.core.model.ContainerFormat
import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.TvTelemetrySnapshot
import com.movifi.core.protocol.QrPairInviteDto
import com.movifi.core.protocol.QrPairingPayload
import com.movifi.core.protocol.SecurityTokens
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class Phase5DiscoveryPairingWsTest {

    private val cleanup = mutableListOf<() -> Unit>()

    @AfterTest
    fun tearDown() {
        cleanup.asReversed().forEach { runCatching { it() } }
        cleanup.clear()
    }

    @Test
    fun `end to end UDP discovery PIN and QR pairing multi-TV WebSocket control and revocation`() = runBlocking {
        val pairedTokens = ConcurrentHashMap<String, String>() // tokenHash -> deviceId
        val deviceNames = ConcurrentHashMap<String, String>()
        val registrar = object : PairingDeviceRegistrar {
            override suspend fun registerPairedDevice(
                deviceId: String,
                deviceName: String,
                sessionTokenHash: String,
                pairedAtEpochMs: Long
            ) {
                pairedTokens.entries.removeIf { it.value == deviceId }
                pairedTokens[sessionTokenHash] = deviceId
                deviceNames[deviceId] = deviceName
            }

            override suspend fun revokeDevice(deviceId: String) {
                pairedTokens.entries.removeIf { it.value == deviceId }
            }
        }
        val validator = SessionTokenValidator { token ->
            val hash = SecurityTokens.sha256Hex(token)
            val devId = pairedTokens[hash] ?: return@SessionTokenValidator null
            AuthenticatedSession(deviceId = devId, deviceName = deviceNames[devId] ?: devId)
        }
        val sampleItem = MediaItem(
            mediaId = "movie_phase5_01",
            contentUri = "content://synthetic/movie_phase5_01",
            displayName = "Test.mkv",
            title = "Test Movie",
            fileSizeBytes = 1024L,
            mimeType = "video/x-matroska",
            containerFormat = ContainerFormat.MKV,
            durationMs = 60_000L,
            lastModifiedEpochMs = 1_000L,
            etag = "etag-p5",
            addedAtEpochMs = 1_000L
        )
        val catalog = object : MediaCatalogProvider {
            override suspend fun listAvailableMedia() = listOf(sampleItem)
            override suspend fun getMediaById(mediaId: String) = if (mediaId == sampleItem.mediaId) sampleItem else null
            override suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo? = null
        }
        val factory = object : MediaSourceFactory {
            override suspend fun openMediaSource(item: MediaItem) = MediaSourceOpenResult.Ready(
                object : RandomAccessMediaSource {
                    override val contentLength: Long = 1024L
                    override val isSeekable: Boolean = true
                    override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) = -1
                    override suspend fun openSequentialStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun close() {}
                }
            )
            override suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo) = MediaSourceOpenResult.NotFound
        }

        val pairingManager = PinPairingManager(
            serverId = "mobile-srv-01",
            serverName = "Pixel Test",
            registrar = registrar
        )
        val wsHub = MovifiWsControlHub()
        val server = MovifiHttpServer(
            config = ServerConfig(
                host = "127.0.0.1",
                port = 0,
                serverId = "mobile-srv-01",
                serverName = "Pixel Test",
                enforceLocalNetworkOnly = true,
                requireAuth = true
            ),
            catalogProvider = catalog,
            mediaSourceFactory = factory,
            tokenValidator = validator,
            pairingManager = pairingManager,
            wsControlHub = wsHub
        )
        val running = server.start()
        cleanup += { runBlocking { server.stop() } }

        // 1. UDP Discovery on ephemeral port over 127.0.0.1
        val responder = UdpDiscoveryResponder(
            listenPort = 0,
            serverId = "mobile-srv-01",
            serverName = "Pixel Test",
            httpPortProvider = { running.port },
            hostIpProvider = { "127.0.0.1" }
        )
        val udpPort = responder.start()
        cleanup += { responder.close() }

        val scanner = UdpDiscoveryScanner(targetPort = udpPort)
        val discovered = scanner.scanOnce("tv_living_01", "Living TV", listenWindowMs = 600L, explicitTargetIps = listOf("127.0.0.1"))
        assertEquals(1, discovered.size)
        assertEquals("mobile-srv-01", discovered.first().serverId)
        assertEquals(running.port, discovered.first().httpPort)

        val apiClient = MovifiApiClient()
        cleanup += { apiClient.close() }

        // 2. Brute-force PIN lockout + genuine PIN pairing
        val pinState = pairingManager.generatePairingPin()
        val realPin = pinState.activePin!!
        repeat(5) {
            val bad = apiClient.pairWithPin("127.0.0.1", running.port, "tv_attacker_01", "Rogue", "000000")
            assertTrue(bad.isFailure)
        }
        val lockedOut = apiClient.pairWithPin("127.0.0.1", running.port, "tv_living_01", "Living TV", realPin)
        assertTrue(lockedOut.isFailure, "Should lock out after 5 failed PIN attempts")

        val freshPin = pairingManager.generatePairingPin().activePin!!
        val pairOk1 = apiClient.pairWithPin("127.0.0.1", running.port, "tv_living_01", "Living TV", freshPin).getOrThrow()
        assertFalse(pairOk1.sessionToken.isBlank())

        // 3. QR Pairing flow for a second TV (handles multiple TVs simultaneously + mutual confirmation!)
        val qrReceiver = TvQrPairingReceiver(bindAddress = "127.0.0.1")
        cleanup += { qrReceiver.close() }
        val qrUri = qrReceiver.createQrPayload("127.0.0.1", "tv_bedroom_02", "Bedroom TV").toUriString()
        val parsedQr = QrPairingPayload.parse(qrUri)
        assertNotNull(parsedQr)

        val qrPin = pairingManager.generatePairingPin().activePin!!
        apiClient.sendQrInvite(
            parsedQr.tvIp,
            parsedQr.tvPort,
            QrPairInviteDto(
                serverId = "mobile-srv-01",
                serverName = "Pixel Test",
                hostIp = "127.0.0.1",
                httpPort = running.port,
                pin = qrPin,
                challenge = parsedQr.challenge
            )
        ).getOrThrow()

        val pendingInvite = withTimeout(2_000L) {
            qrReceiver.pendingInvite.first { it != null }
        }!!
        val pairOk2 = apiClient.pairWithPin(
            pendingInvite.invite.hostIp,
            pendingInvite.invite.httpPort,
            "tv_bedroom_02",
            "Bedroom TV",
            pendingInvite.invite.pin
        ).getOrThrow()

        // Unauthorized health request must fail
        val unauthHealth = apiClient.fetchHealth(ServerEndpointConfig("127.0.0.1", running.port, "invalid-tok"))
        assertTrue(unauthHealth.isFailure)
        val okLib = apiClient.fetchLibrary(ServerEndpointConfig("127.0.0.1", running.port, pairOk1.sessionToken)).getOrThrow()
        assertEquals(1, okLib.items.size)

        // 4. WebSocket connection for BOTH TVs simultaneously + command dispatch + telemetry round-trip + revoke
        val ws1 = MovifiWsControlClient()
        val ws2 = MovifiWsControlClient()
        cleanup += { ws1.close(); ws2.close() }

        val tv1Received = mutableListOf<RemoteCommand>()
        val tv1CollectJob = launch {
            ws1.incomingCommands.collect { cmd ->
                tv1Received += cmd.command
                ws1.sendAck(cmd.messageId)
                ws1.sendTelemetry(TvTelemetrySnapshot(mediaId = sampleItem.mediaId, playbackState = PlaybackState.PLAYING))
            }
        }
        try {
            ws1.connect(ServerEndpointConfig("127.0.0.1", running.port, pairOk1.sessionToken))
            ws2.connect(ServerEndpointConfig("127.0.0.1", running.port, pairOk2.sessionToken))

            withTimeout(5_000L) {
                wsHub.connectedClients.first { it.size == 2 }
            }

            wsHub.selectTargetTv("tv_living_01")
            wsHub.sendCommand(RemoteCommand.Play, targetDeviceId = "tv_living_01").getOrThrow()
            wsHub.sendCommand(RemoteCommand.SeekTo(12_345L), targetDeviceId = "tv_living_01").getOrThrow()

            withTimeout(3_000L) {
                wsHub.telemetryByDevice.first { it["tv_living_01"]?.playbackState == PlaybackState.PLAYING }
            }
            assertEquals(listOf(RemoteCommand.Play, RemoteCommand.SeekTo(12_345L)), tv1Received)

            // 5. Revoke TV1 access -> WebSocket closes cleanly as UNAUTHORIZED and library rejects token!
            apiClient.revokePairing(ServerEndpointConfig("127.0.0.1", running.port, pairOk1.sessionToken), "tv_living_01").getOrThrow()
            withTimeout(5_000L) {
                ws1.connectionState.first {
                    it == WsConnectionState.UNAUTHORIZED || it == WsConnectionState.DISCONNECTED
                }
            }
            val revokedLib = apiClient.fetchLibrary(ServerEndpointConfig("127.0.0.1", running.port, pairOk1.sessionToken))
            assertTrue(revokedLib.isFailure)
        } finally {
            tv1CollectJob.cancel()
        }
    }
}
