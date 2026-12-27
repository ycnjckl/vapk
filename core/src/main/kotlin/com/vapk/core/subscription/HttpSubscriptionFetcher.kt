package com.vapk.core.subscription

import com.vapk.core.net.SocksHttpClient
import java.io.IOException

/**
 * Shared JVM implementation of the subscription fetcher used by Android and Windows.
 *
 * Subscription pulls are always direct application traffic: system/JVM HTTP proxies are never
 * consulted (a system proxy would nest the app's own Xray tunnel and distort quota/testing).
 * Connections are IPv4-only because some TV/Windows networks advertise unreachable IPv6 routes.
 */
class HttpSubscriptionFetcher(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 20_000,
    private val maxBytes: Int = 25 * 1024 * 1024,
    private val maxAttempts: Int = 2,
) : SubscriptionFetcher {
    override fun fetch(url: String, headers: Map<String, String>): String {
        var lastError: IOException? = null
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 0 until attempts) {
            if (attempt > 0) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            try {
                return fetchDirect(url, headers)
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("subscription fetch failed")
    }

    private fun fetchDirect(url: String, headers: Map<String, String>): String {
        val requestHeaders = LinkedHashMap(headers)
        if (requestHeaders.keys.none { it.equals("Accept-Encoding", ignoreCase = true) }) {
            requestHeaders["Accept-Encoding"] = "identity"
        }
        val result = SocksHttpClient.directRequest(
            url = url,
            headers = requestHeaders,
            maxBodyBytes = maxBytes.toLong(),
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        if (result.status !in 200..299) throw IOException("HTTP ${result.status}")
        if (result.truncatedByLimit) throw IOException("Subscription exceeds ${maxBytes / 1024 / 1024} MB limit")
        if (result.truncatedByServer) throw IOException("Subscription response truncated")
        val text = result.body ?: throw IOException("Subscription response empty")
        if (text.toByteArray(Charsets.UTF_8).size > maxBytes) {
            throw IOException("Subscription exceeds ${maxBytes / 1024 / 1024} MB limit")
        }
        return text
    }
}
