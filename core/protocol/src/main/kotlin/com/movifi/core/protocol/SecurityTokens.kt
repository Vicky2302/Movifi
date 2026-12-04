package com.movifi.core.protocol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object SecurityTokens {
    private val secureRandom = SecureRandom()
    private val SAFE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{8,64}$")

    fun generateSessionToken(): String {
        val bytes = ByteArray(32) // 256-bit token
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun generatePairingPin(): String {
        val code = secureRandom.nextInt(1_000_000)
        return code.toString().padStart(6, '0')
    }

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { b -> "%02x".format(b) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    fun isValidResourceId(id: String): Boolean = SAFE_ID_REGEX.matches(id)
}

object LocalNetworkGuard {

    /**
     * Restricts incoming HTTP/WS peers to private local/hotspot subnets or loopback.
     * Rejects public internet IP addresses.
     */
    fun isLocalNetworkAddress(hostAddress: String): Boolean {
        val normalized = hostAddress.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')

        if (normalized.isEmpty()) return false

        val addr = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) {
            return true
        }

        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val first = b[0].toInt() and 0xFF
                val second = b[1].toInt() and 0xFF
                // 10.0.0.0/8
                first == 10 ||
                    // 172.16.0.0/12
                    (first == 172 && second in 16..31) ||
                    // 192.168.0.0/16
                    (first == 192 && second == 168) ||
                    // 100.64.0.0/10 (occasionally used by tethering/VPN local links)
                    (first == 100 && second in 64..127) ||
                    // 169.254.0.0/16 link-local
                    (first == 169 && second == 254)
            }

            is Inet6Address -> {
                val b = addr.address
                val first = b[0].toInt() and 0xFF
                // Unique local address fc00::/7
                (first and 0xFE) == 0xFC
            }
        }
    }
}
