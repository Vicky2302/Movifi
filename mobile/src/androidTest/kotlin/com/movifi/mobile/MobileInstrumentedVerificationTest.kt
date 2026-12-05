package com.movifi.mobile

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.movifi.core.client.MovifiApiClient
import com.movifi.core.client.MovifiWsControlClient
import com.movifi.core.client.ServerEndpointConfig
import com.movifi.core.model.MobileStreamingPreferences
import com.movifi.core.model.PlaybackState
import com.movifi.core.model.RemoteCommand
import com.movifi.core.model.TvTelemetrySnapshot
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MobileInstrumentedVerificationTest {

    @Test
    fun verifyMobileServerPinPairingWsControlHealthAndPreferencesOnAndroid() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val graph = MobileAppGraph.get(context)

            graph.streamingPreferencesStore.update {
                MobileStreamingPreferences(streamReadBufferBytes = 256 * 1024)
            }

            val running = graph.serverController.startServer(port = 0)
            val apiClient = MovifiApiClient()
            val wsClient = MovifiWsControlClient()
            try {
                val pin = graph.serverController.generatePairingPin().activePin!!
                assertEquals(6, pin.length)

                val paired = apiClient.pairWithPin(
                    host = "127.0.0.1",
                    port = running.port,
                    tvDeviceId = "tv_mob_instr_01",
                    tvName = "Android Instrumented TV",
                    pin = pin
                ).getOrThrow()
                assertFalse(paired.sessionToken.isBlank())

                val health = apiClient.fetchHealth(
                    ServerEndpointConfig("127.0.0.1", running.port, paired.sessionToken)
                ).getOrThrow()
                assertEquals(paired.serverId, health.serverId)

                val received = ArrayList<RemoteCommand>()
                val collectJob = launch {
                    wsClient.incomingCommands.collect { msg ->
                        received += msg.command
                        wsClient.sendAck(msg.messageId)
                        wsClient.sendTelemetry(TvTelemetrySnapshot(playbackState = PlaybackState.PLAYING))
                    }
                }
                try {
                    wsClient.connect(ServerEndpointConfig("127.0.0.1", running.port, paired.sessionToken))
                    withTimeout(5_000L) {
                        graph.serverController.connectedClients.first { it.any { c -> c.deviceId == "tv_mob_instr_01" } }
                    }
                    graph.serverController.sendRemoteCommand(RemoteCommand.TogglePlayPause, "tv_mob_instr_01").getOrThrow()
                    withTimeout(3_000L) {
                        graph.serverController.telemetryByDevice.first {
                            it["tv_mob_instr_01"]?.playbackState == PlaybackState.PLAYING
                        }
                    }
                    assertEquals(listOf<RemoteCommand>(RemoteCommand.TogglePlayPause), received)
                } finally {
                    collectJob.cancel()
                }

                // Revoke and verify clean lockout
                graph.serverController.revokeDevice("tv_mob_instr_01")
                delay(200L)
                val postRevoke = apiClient.fetchHealth(
                    ServerEndpointConfig("127.0.0.1", running.port, paired.sessionToken)
                )
                assertTrue(postRevoke.isFailure)
            } finally {
                wsClient.close()
                apiClient.close()
                graph.serverController.stopServer()
            }
        }
    }
}
