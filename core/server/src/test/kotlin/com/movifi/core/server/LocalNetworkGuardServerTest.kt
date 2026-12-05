package com.movifi.core.server

import com.movifi.core.model.ExternalSubtitleInfo
import com.movifi.core.model.MediaItem
import com.movifi.core.protocol.ErrorResponseDto
import com.movifi.core.protocol.MovifiProtocolConstants
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals

class LocalNetworkGuardServerTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `rejects public internet peer address with 403 Forbidden`() = testApplication {
        application {
            installMovifiStreamingModule(
                config = ServerConfig(
                    serverId = "srv-guard",
                    serverName = "Guard Test",
                    enforceLocalNetworkOnly = true,
                    requireAuth = false
                ),
                catalogProvider = object : MediaCatalogProvider {
                    override suspend fun listAvailableMedia(): List<MediaItem> = emptyList()
                    override suspend fun getMediaById(mediaId: String): MediaItem? = null
                    override suspend fun getExternalSubtitle(mediaId: String, subtitleId: String): ExternalSubtitleInfo? = null
                },
                mediaSourceFactory = object : MediaSourceFactory {
                    override suspend fun openMediaSource(item: MediaItem): MediaSourceOpenResult = MediaSourceOpenResult.NotFound
                    override suspend fun openSubtitleSource(subtitle: ExternalSubtitleInfo): MediaSourceOpenResult = MediaSourceOpenResult.NotFound
                },
                tokenValidator = SessionTokenValidator { null },
                remoteAddressResolver = { call ->
                    call.request.headers["X-Peer-IP"] ?: "127.0.0.1"
                }
            )
        }

        val publicResponse = client.get("${MovifiProtocolConstants.API_PREFIX}/library") {
            header("X-Peer-IP", "8.8.8.8")
        }
        assertEquals(HttpStatusCode.Forbidden, publicResponse.status)
        val err = json.decodeFromString<ErrorResponseDto>(publicResponse.bodyAsText())
        assertEquals("FORBIDDEN_NETWORK", err.errorCode)

        val lanResponse = client.get("${MovifiProtocolConstants.API_PREFIX}/library") {
            header("X-Peer-IP", "192.168.43.10")
        }
        assertEquals(HttpStatusCode.OK, lanResponse.status)
    }
}
