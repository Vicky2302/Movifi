package com.movifi.core.protocol

import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class QrPairInviteDto(
    val serverId: String,
    val serverName: String,
    val hostIp: String,
    val httpPort: Int,
    val pin: String,
    val challenge: String
)

@Serializable
data class PairRevokeRequestDto(
    val deviceId: String
)

/**
 * Closed-schema JSON codec for WebSocket control envelopes so unknown keys or injected
 * arbitrary command payloads are rejected strictly.
 */
object MovifiControlJson {
    val strict: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    val lenient: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
}

/**
 * Encodes and parses Movifi's camera-optional TV QR pairing URI:
 * `movifi://pair?tvIp=<ip>&tvPort=<port>&challenge=<nonce>&tvId=<uuid>&tvName=<name>`
 */
data class QrPairingPayload(
    val tvIp: String,
    val tvPort: Int,
    val challenge: String,
    val tvId: String,
    val tvName: String
) {
    fun toUriString(): String {
        fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8.name())
        return "movifi://pair?tvIp=${enc(tvIp)}&tvPort=$tvPort&challenge=${enc(challenge)}&tvId=${enc(tvId)}&tvName=${enc(tvName)}"
    }

    companion object {
        fun parse(rawUri: String): QrPairingPayload? {
            val trimmed = rawUri.trim()
            if (!trimmed.startsWith("movifi://pair?", ignoreCase = true)) return null
            val query = trimmed.substringAfter('?', "")
            if (query.isBlank()) return null

            val params = HashMap<String, String>()
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = URLDecoder.decode(pair.substring(0, eq), Charsets.UTF_8.name())
                val value = URLDecoder.decode(pair.substring(eq + 1), Charsets.UTF_8.name())
                params[key] = value
            }

            val tvIp = params["tvIp"]?.takeIf { LocalNetworkGuard.isLocalNetworkAddress(it) } ?: return null
            val tvPort = params["tvPort"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val challenge = params["challenge"]?.takeIf { it.isNotBlank() } ?: return null
            val tvId = params["tvId"]?.takeIf { SecurityTokens.isValidResourceId(it) } ?: return null
            val tvName = params["tvName"]?.takeIf { it.isNotBlank() } ?: "Movifi TV"
            return QrPairingPayload(
                tvIp = tvIp,
                tvPort = tvPort,
                challenge = challenge,
                tvId = tvId,
                tvName = tvName
            )
        }
    }
}
