package com.vapk.tv.xray

import com.vapk.core.config.HealthDefaults
import com.vapk.core.net.SocksHttpClient

/**
 * Checks the active VPN data path through Xray's local SOCKS inbound (127.0.0.1:10808).
 * Uses the shared core SOCKS HTTP client instead of a hand-rolled SOCKS handshake.
 */
object ActivePathChecker {
    private const val SOCKS_PORT = 10808
    private const val PROBE_URL = "http://cp.cloudflare.com/generate_204"

    fun check(timeoutMs: Int = HealthDefaults.TIMEOUT_MS.toInt()): Boolean {
        return try {
            val res = SocksHttpClient.request(
                socksPort = SOCKS_PORT,
                url = PROBE_URL,
                readBody = false,
                maxBodyBytes = 0,
                timeoutMs = timeoutMs,
            )
            res.status == 204 || res.status == 200
        } catch (_: Throwable) {
            false
        }
    }
}
