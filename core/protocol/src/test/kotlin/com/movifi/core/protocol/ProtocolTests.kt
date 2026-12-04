package com.movifi.core.protocol

import com.movifi.core.model.PlayerEngineType
import com.movifi.core.model.RemoteCommand
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HttpByteRangeParserTest {

    private val twentyGiB = 20L * 1024L * 1024L * 1024L // 21,474,836,480 bytes

    @Test
    fun `parses closed 64-bit range past 4 GiB boundary`() {
        val start = 18_000_000_000L
        val end = 18_008_388_607L
        val res = HttpByteRangeParser.parse("bytes=$start-$end", twentyGiB)
        val valid = assertIs<ByteRangeParseResult.Valid>(res)
        assertEquals(start, valid.start)
        assertEquals(end, valid.endInclusive)
        assertEquals(8_388_608L, valid.contentLength)
        assertEquals("bytes $start-$end/$twentyGiB", valid.toContentRangeHeader())
    }

    @Test
    fun `clamps closed range end to totalLength minus 1`() {
        val start = twentyGiB - 1024L
        val res = HttpByteRangeParser.parse("bytes=$start-${twentyGiB + 9999L}", twentyGiB)
        val valid = assertIs<ByteRangeParseResult.Valid>(res)
        assertEquals(twentyGiB - 1L, valid.endInclusive)
        assertEquals(1024L, valid.contentLength)
    }

    @Test
    fun `parses open-ended range`() {
        val start = 5_000_000_000L
        val res = HttpByteRangeParser.parse("bytes=$start-", twentyGiB)
        val valid = assertIs<ByteRangeParseResult.Valid>(res)
        assertEquals(start, valid.start)
        assertEquals(twentyGiB - 1L, valid.endInclusive)
        assertEquals(twentyGiB - start, valid.contentLength)
    }

    @Test
    fun `parses suffix range`() {
        val res = HttpByteRangeParser.parse("bytes=-4096", twentyGiB)
        val valid = assertIs<ByteRangeParseResult.Valid>(res)
        assertEquals(twentyGiB - 4096L, valid.start)
        assertEquals(twentyGiB - 1L, valid.endInclusive)
        assertEquals(4096L, valid.contentLength)
    }

    @Test
    fun `returns Unsatisfiable 416 when start equals or exceeds totalLength`() {
        val res = HttpByteRangeParser.parse("bytes=$twentyGiB-", twentyGiB)
        val unsat = assertIs<ByteRangeParseResult.Unsatisfiable>(res)
        assertEquals("bytes */$twentyGiB", unsat.toContentRangeHeader())
    }

    @Test
    fun `returns Malformed when start exceeds end or multi-range is sent`() {
        assertIs<ByteRangeParseResult.Malformed>(HttpByteRangeParser.parse("bytes=100-50", twentyGiB))
        assertIs<ByteRangeParseResult.Malformed>(HttpByteRangeParser.parse("bytes=0-10,20-30", twentyGiB))
        assertIs<ByteRangeParseResult.Malformed>(HttpByteRangeParser.parse("items=0-10", twentyGiB))
    }
}

class SecurityAndWireTest {

    @Test
    fun `local network guard accepts RFC1918 and loopback and rejects public IPs`() {
        assertTrue(LocalNetworkGuard.isLocalNetworkAddress("192.168.43.1"))
        assertTrue(LocalNetworkGuard.isLocalNetworkAddress("10.0.0.12"))
        assertTrue(LocalNetworkGuard.isLocalNetworkAddress("172.16.5.4"))
        assertTrue(LocalNetworkGuard.isLocalNetworkAddress("127.0.0.1"))
        assertTrue(LocalNetworkGuard.isLocalNetworkAddress("169.254.10.2"))

        assertFalse(LocalNetworkGuard.isLocalNetworkAddress("8.8.8.8"))
        assertFalse(LocalNetworkGuard.isLocalNetworkAddress("1.1.1.1"))
        assertFalse(LocalNetworkGuard.isLocalNetworkAddress("172.32.0.1"))
        assertFalse(LocalNetworkGuard.isLocalNetworkAddress("not-an-ip"))
    }

    @Test
    fun `session tokens and PINs have expected format and sha256 verification`() {
        val token1 = SecurityTokens.generateSessionToken()
        val token2 = SecurityTokens.generateSessionToken()
        assertNotEquals(token1, token2)
        assertTrue(token1.length >= 40)
        assertTrue(SecurityTokens.constantTimeEquals(SecurityTokens.sha256Hex(token1), SecurityTokens.sha256Hex(token1)))

        val pin = SecurityTokens.generatePairingPin()
        assertEquals(6, pin.length)
        assertTrue(pin.all { it.isDigit() })
    }

    @Test
    fun `resource ID validator blocks path traversal`() {
        assertTrue(SecurityTokens.isValidResourceId("movie_4k_hevc-01"))
        assertFalse(SecurityTokens.isValidResourceId("../etc/passwd"))
        assertFalse(SecurityTokens.isValidResourceId("movie/12345678"))
        assertFalse(SecurityTokens.isValidResourceId("short"))
    }

    @Test
    fun `WsEnvelope roundtrips RemoteCommand via kotlinx serialization`() {
        val json = Json { encodeDefaults = true }
        val envelope = WsEnvelope(
            type = WsMessageType.COMMAND,
            messageId = "msg-12345678",
            timestampMs = 1_764_839_782_000L,
            command = RemoteCommand.LoadMedia(
                mediaId = "movie_01_test",
                startPositionMs = 123_456L,
                preferredEngine = PlayerEngineType.MEDIA3
            )
        )
        val encoded = json.encodeToString(envelope)
        val decoded = json.decodeFromString<WsEnvelope>(encoded)
        assertEquals(envelope, decoded)
    }
}
