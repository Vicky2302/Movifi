package com.movifi.core.protocol

import com.movifi.core.model.RemoteCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PairingAndControlProtocolTest {

    @Test
    fun `QrPairingPayload encodes parses and rejects WAN hosts cleanly`() {
        val original = QrPairingPayload(
            tvIp = "192.168.43.120",
            tvPort = 49152,
            challenge = "nonce-abc-123",
            tvId = "tv_device_001",
            tvName = "Living Room Android TV"
        )
        val uri = original.toUriString()
        val parsed = QrPairingPayload.parse(uri)
        assertNotNull(parsed)
        assertEquals(original, parsed)

        // Reject public WAN IP
        val wanUri = original.copy(tvIp = "8.8.8.8").toUriString()
        assertNull(QrPairingPayload.parse(wanUri))
    }

    @Test
    fun `MovifiControlJson strict schema rejects unknown injected fields`() {
        val malformed = """
            {"type":"COMMAND","messageId":"m1","timestampMs":1000,"command":{"type":"play"},"shellExec":"rm -rf"}
        """.trimIndent()
        assertFailsWith<Exception> {
            MovifiControlJson.strict.decodeFromString(WsEnvelope.serializer(), malformed)
        }

        val valid = WsEnvelope(
            type = WsMessageType.COMMAND,
            messageId = "msg-1",
            timestampMs = 1234L,
            command = RemoteCommand.Play
        )
        val encoded = MovifiControlJson.strict.encodeToString(WsEnvelope.serializer(), valid)
        val decoded = MovifiControlJson.strict.decodeFromString(WsEnvelope.serializer(), encoded)
        assertEquals(RemoteCommand.Play, decoded.command)
    }
}
