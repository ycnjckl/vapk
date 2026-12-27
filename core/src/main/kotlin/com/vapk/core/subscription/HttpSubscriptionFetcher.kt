package com.vapk.core.subscription

import java.io.ByteArrayOutputStream
import java.io.IOException
import com.vapk.core.net.SocksHttpClient
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URL

/**
 * Shared JVM implementation of the subscription fetcher used by Android and Windows.
 * Android previously had its own copy; Windows had another with different timeouts.
 *
 * Transient network failures (timeouts / reset connections) are retried once using a direct
 * connection if the first attempt went through a system/JVM proxy, so a stale Windows proxy
 * configuration cannot make subscription refresh fail while phone/direct access works.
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
                // Attempt 1 honors system proxy settings; subsequent attempts go direct so a
                // broken/stale system proxy cannot permanently block refresh.
                return fetchOnce(url, headers, direct = attempt > 0)
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw lastError ?: IOException("subscription fetch failed")
    }

    private fun fetchOnce(url: String, headers: Map<String, String>, direct: Boolean): String {
        if (direct || !hasSystemProxy(url)) {
            return fetchDirect(url, headers)
        }
        val rawConnection = URL(url).openConnection()
        val conn = (rawConnection as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val error = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300).orEmpty()
                throw IOException("HTTP $code $error")
            }
            val input = conn.inputStream
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw IOException("Subscription exceeds ${maxBytes / 1024 / 1024} MB limit")
                out.write(buf, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    private fun hasSystemProxy(url: String): Boolean = runCatching {
        val uri = URI(url)
        ProxySelector.getDefault()?.select(uri)?.any { it.type() != Proxy.Type.DIRECT } == true
    }.getOrDefault(false)

    /**
     * Direct HTTP(S) over IPv4-first dialing. Avoids JVM IPv6 attempts stalling on TV boxes with
     * advertised-but-unreachable IPv6 routes; falls back to IPv6 addresses only if no IPv4 works.
     */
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
            ipv4First = true,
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
