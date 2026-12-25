package com.vapk.core.profile

import java.security.MessageDigest
import java.util.Locale

/**
 * Shared network-profile identity helpers. A profile id is a stable local hash of network
 * characteristics (transport/interface/subnet/gateway); no raw network identifiers are exposed.
 */
object NetworkProfile {
    const val VERSION = "vapk-network-v1"
    const val MAX_PROFILES = 12

    private val HEX = "0123456789abcdef".toCharArray()
    private val PROFILE_ID_REGEX = Regex("^[0-9a-f]{16}$")

    /**
     * Fixed 16-hex id for "no network details". Literal value is
     * SHA-256("vapk-network-v1|7:default")[0..8] so storage filenames never change when
     * unrelated code is refactored.
     */
    const val DEFAULT_PROFILE_ID: String = "47dc982b36d46084"

    fun idOf(vararg parts: String?): String {
        val normalized = parts.mapNotNull { part ->
            part?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        }
        if (normalized.isEmpty()) return DEFAULT_PROFILE_ID
        return digest(normalized)
    }

    fun isValidId(id: String): Boolean = PROFILE_ID_REGEX.matches(id)

    /**
     * Normalizes an IP address into a masked subnet key, e.g. 192.168.1.23/24 -> c0a80100/24.
     * This keeps the profile stable across DHCP host-address changes in the same subnet.
     */
    fun subnetKey(address: ByteArray, prefixLength: Int): String? {
        if (address.isEmpty() || prefixLength !in 0..(address.size * 8)) return null
        val bytes = address.copyOf()
        val fullBytes = prefixLength / 8
        val remainingBits = prefixLength % 8
        for (i in fullBytes until bytes.size) bytes[i] = 0
        if (remainingBits > 0 && fullBytes < bytes.size) {
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            bytes[fullBytes] = (address[fullBytes].toInt() and mask).toByte()
        }
        val hex = buildString(bytes.size * 2) {
            bytes.forEach { b ->
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
        return "$hex/$prefixLength"
    }

    private fun digest(parts: List<String>): String {
        // Length-prefix each part so different part boundaries can never collide.
        val input = VERSION + "|" + parts.joinToString("|") { "${it.length}:$it" }
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val v = bytes[i].toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }
}
