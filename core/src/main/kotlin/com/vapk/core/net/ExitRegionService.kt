package com.vapk.core.net

import com.vapk.core.config.SimpleJson
import com.vapk.core.model.ProxyNode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ExitRegionCached(
    val label: String,
    val ip: String,
    val timestamp: Long,
)

interface ExitRegionPersistence {
    fun load(): Map<String, ExitRegionCached>
    fun save(cache: Map<String, ExitRegionCached>)
}

/** Platform runner that starts a temporary core exposing one SOCKS port per node. */
interface ProbePoolRunner {
    fun <T> withProbePorts(nodes: List<ProxyNode>, block: (Map<String, Int>) -> T): T?
}

/**
 * Measures a node's real egress IP/region through a temporary probe core. Shared by Android and
 * Windows; platforms only provide a temporary core runner and cache persistence.
 */
class ExitRegionService(
    private val persistence: ExitRegionPersistence,
    private val runner: ProbePoolRunner,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val jobExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vapk-exit-probe").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private val retryAfter = ConcurrentHashMap<String, Long>()
    private val cache = ConcurrentHashMap<String, ExitRegionCached>()

    init {
        runCatching { cache.putAll(persistence.load()) }
    }

    fun isRunning(): Boolean = running.get()

    fun key(node: ProxyNode): String = "${node.server}:${node.port}"

    fun cached(node: ProxyNode): ExitRegionCached? = cache[key(node)]

    fun needsRefresh(node: ProxyNode, now: Long = clock()): Boolean {
        val c = cache[key(node)]
        return c == null || now - c.timestamp > CACHE_TTL_MS
    }

    /**
     * Starts a background egress-region detection for pending nodes. Returns false when there is
     * nothing to do, a job is already running, or all pending nodes are in retry cooldown.
     */
    fun detectAsync(
        nodes: List<ProxyNode>,
        forceRefresh: Boolean = false,
        onUpdated: (() -> Unit)? = null,
    ): Boolean {
        val now = clock()
        val pending = LinkedHashMap<String, ProxyNode>()
        for (node in nodes) {
            val k = key(node)
            if (!forceRefresh && !needsRefresh(node, now)) continue
            if ((retryAfter[k] ?: 0L) > now) continue
            pending[k] = node
        }
        if (pending.isEmpty()) return false
        if (!running.compareAndSet(false, true)) return false

        jobExecutor.execute {
            var changed = false
            try {
                val list = pending.values.toList()
                val results = runner.withProbePorts(list) { ports ->
                    val workers = Executors.newFixedThreadPool(4) { r ->
                        Thread(r, "vapk-exit-query").apply { isDaemon = true }
                    }
                    try {
                        val futures = list.map { node ->
                            workers.submit<Pair<ProxyNode, ExitResult?>> {
                                val port = ports[node.uniqueKey()]
                                node to runCatching { queryExit(port ?: -1) }.getOrNull()
                            }
                        }
                        futures.mapNotNull { f -> runCatching { f.get() }.getOrNull() }
                    } finally {
                        workers.shutdownNow()
                    }
                } ?: error("probe core unavailable")
                for ((node, info) in results) {
                    val k = key(node)
                    if (info != null) {
                        cache[k] = ExitRegionCached(info.label, info.ip, clock())
                        changed = true
                    } else {
                        retryAfter[k] = clock() + RETRY_COOLDOWN_MS
                    }
                }
            } catch (_: Throwable) {
                // Leave pending nodes in cooldown to avoid hammering on repeated UI renders.
                val until = clock() + RETRY_COOLDOWN_MS
                pending.keys.forEach { retryAfter[it] = until }
            } finally {
                if (changed) runCatching { persistence.save(cache.toMap()) }
                running.set(false)
                if (changed) runCatching { onUpdated?.invoke() }
            }
        }
        return true
    }

    private data class ExitResult(val label: String, val ip: String)

    private fun queryExit(socksPort: Int): ExitResult? {
        if (socksPort <= 0) return null
        queryIpApi(socksPort)?.let { return it }
        return queryIpInfo(socksPort)
    }

    private fun queryIpApi(socksPort: Int): ExitResult? {
        val res = SocksHttpClient.request(
            socksPort = socksPort,
            url = "http://ip-api.com/json/?lang=zh-CN&fields=status,country,regionName,city,isp,query",
            readBody = true,
            maxBodyBytes = 64 * 1024,
            timeoutMs = 7000,
            captureBody = true,
        )
        if (res.status != 200 || res.body.isNullOrBlank()) return null
        val o = SimpleJson.parseObject(res.body) ?: return null
        if (SimpleJson.optString(o, "status") != "success") return null
        val ip = SimpleJson.optString(o, "query")
        val parts = LinkedHashSet<String>()
        listOf("country", "regionName", "city", "isp").forEach { key ->
            val v = SimpleJson.optString(o, key)
            if (v.isNotEmpty()) parts.add(v)
        }
        if (ip.isNotEmpty()) parts.add(ip)
        return if (parts.isEmpty()) null else ExitResult(parts.joinToString(" · "), ip)
    }

    private fun queryIpInfo(socksPort: Int): ExitResult? {
        val res = SocksHttpClient.request(
            socksPort = socksPort,
            url = "http://ipinfo.io/json",
            readBody = true,
            maxBodyBytes = 64 * 1024,
            timeoutMs = 7000,
            captureBody = true,
        )
        if (res.status != 200 || res.body.isNullOrBlank()) return null
        val o = SimpleJson.parseObject(res.body) ?: return null
        val ip = SimpleJson.optString(o, "ip")
        val country = SimpleJson.optString(o, "country")
        val parts = LinkedHashSet<String>()
        if (country.isNotEmpty()) parts.add(IpLocationService.localizedCountry(country))
        listOf("region", "city", "org").forEach { key ->
            val v = SimpleJson.optString(o, key)
            if (v.isNotEmpty()) parts.add(v)
        }
        if (ip.isNotEmpty()) parts.add(ip)
        return if (parts.isEmpty()) null else ExitResult(parts.joinToString(" · "), ip)
    }

    companion object {
        private const val CACHE_TTL_MS = 30 * 60 * 1000L
        private const val RETRY_COOLDOWN_MS = 60 * 1000L
    }
}
