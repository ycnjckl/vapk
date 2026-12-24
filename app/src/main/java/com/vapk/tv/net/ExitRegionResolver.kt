package com.vapk.tv.net

import android.content.Context
import com.vapk.core.model.ProxyNode
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measures a node's real egress IP/region by starting a temporary local Xray core (SOCKS inbounds,
 * no TUN) and requesting ip-api.com through that node. This does not disturb the active VPN core.
 * Results are cached per server:port in SharedPreferences.
 */
object ExitRegionResolver {
    private const val PREFS = "vapk_exit_geo_v1"
    private const val KEY_CACHE = "cache"
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val RETRY_COOLDOWN_MS = 60 * 1000L

    data class Cached(val label: String, val ip: String, val timestamp: Long)

    private val jobExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vapk-exit-probe").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)
    private val retryAfter = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var appContext: Context? = null
    @Volatile private var prefs: android.content.SharedPreferences? = null
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    private val callback = object : CoreCallbackHandler {
        override fun startup(): Long = 0L
        override fun shutdown(): Long = 0L
        override fun onEmitStatus(code: Long, message: String?): Long = 0L
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        runCatching {
            val o = JSONObject(p.getString(KEY_CACHE, "{}") ?: "{}")
            o.keys().forEach { k ->
                val v = o.optJSONObject(k) ?: return@forEach
                val label = v.optString("label")
                if (label.isNotBlank()) {
                    cache[k] = Cached(label, v.optString("ip"), v.optLong("ts", 0L))
                }
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    fun key(node: ProxyNode): String = "${node.server}:${node.port}"

    fun cached(node: ProxyNode): Cached? = cache[key(node)]

    fun needsRefresh(node: ProxyNode, now: Long = System.currentTimeMillis()): Boolean {
        val c = cache[key(node)]
        return c == null || now - c.timestamp > CACHE_TTL_MS
    }

    /**
     * Starts a background egress-region detection for the pending nodes. Returns false when there
     * is nothing to do, a job is already running, or all pending nodes are in retry cooldown.
     */
    fun detectAsync(
        nodes: List<ProxyNode>,
        forceRefresh: Boolean = false,
        onUpdated: (() -> Unit)? = null,
    ): Boolean {
        val ctx = appContext ?: return false
        val now = System.currentTimeMillis()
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
            var core: CoreController? = null
            var started = false
            try {
                XrayNative.ensureInitialized(ctx)
                val list = pending.values.toList()
                val basePort = 39000 + (System.nanoTime().ushr(8) % 500).toInt()
                val pool = XrayConfigBuilderHolder.builder.buildProbePoolConfig(list, basePort)
                val c = Libv2ray.newCoreController(callback)
                core = c
                c.startLoop(pool.json, -1)
                started = true

                val progress = AtomicInteger(0)
                val workers = Executors.newFixedThreadPool(4) { r ->
                    Thread(r, "vapk-exit-query").apply { isDaemon = true }
                }
                try {
                    val futures = list.map { node ->
                        val port = pool.portsByNodeKey[node.uniqueKey()]
                        workers.submit<Pair<ProxyNode, ExitResult?>> {
                            val info = try {
                                queryExit(port ?: -1)
                            } catch (_: Throwable) {
                                null
                            } finally {
                                progress.incrementAndGet()
                            }
                            node to info
                        }
                    }
                    for (f in futures) {
                        val (node, info) = runCatching { f.get() }.getOrNull() ?: continue
                        val k = key(node)
                        if (info != null) {
                            cache[k] = Cached(info.label, info.ip, System.currentTimeMillis())
                            changed = true
                        } else {
                            retryAfter[k] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                        }
                    }
                } finally {
                    workers.shutdownNow()
                }
            } catch (_: Throwable) {
                // Leave pending nodes in cooldown to avoid hammering on repeated UI renders.
                val until = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                pending.keys.forEach { retryAfter[it] = until }
            } finally {
                if (started) runCatching { core?.stopLoop() }
                if (changed) persistCache()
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
        val body = httpViaSocks(
            socksPort,
            "ip-api.com",
            80,
            "/json/?lang=zh-CN&fields=status,country,regionName,city,isp,query",
        ) ?: return null
        return runCatching {
            val o = JSONObject(body)
            if (o.optString("status") != "success") return null
            val ip = o.optString("query").trim()
            val parts = LinkedHashSet<String>()
            listOf("country", "regionName", "city", "isp").forEach { key ->
                val v = o.optString(key).trim()
                if (v.isNotEmpty()) parts.add(v)
            }
            if (ip.isNotEmpty()) parts.add(ip)
            if (parts.isEmpty()) null else ExitResult(parts.joinToString(" · "), ip)
        }.getOrNull()
    }

    private fun queryIpInfo(socksPort: Int): ExitResult? {
        val body = httpViaSocks(socksPort, "ipinfo.io", 80, "/json") ?: return null
        return runCatching {
            val o = JSONObject(body)
            val ip = o.optString("ip").trim()
            val country = o.optString("country").trim()
            val parts = LinkedHashSet<String>()
            if (country.isNotEmpty()) parts.add(IpLocationResolver.countryName(country))
            listOf("region", "city", "org").forEach { key ->
                val v = o.optString(key).trim()
                if (v.isNotEmpty()) parts.add(v)
            }
            if (ip.isNotEmpty()) parts.add(ip)
            if (parts.isEmpty()) null else ExitResult(parts.joinToString(" · "), ip)
        }.getOrNull()
    }

    private fun httpViaSocks(socksPort: Int, host: String, port: Int, path: String): String? {
        val socket = Socket()
        try {
            socket.soTimeout = 7000
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), 3000)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val greeting = readExact(input, 2)
            if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) return null

            val hostBytes = host.toByteArray(Charsets.US_ASCII)
            val req = ByteArray(4 + 1 + hostBytes.size + 2)
            req[0] = 5
            req[1] = 1
            req[2] = 0
            req[3] = 3
            req[4] = hostBytes.size.toByte()
            hostBytes.copyInto(req, 5)
            req[5 + hostBytes.size] = ((port shr 8) and 0xFF).toByte()
            req[6 + hostBytes.size] = (port and 0xFF).toByte()
            out.write(req)
            out.flush()

            val header = readExact(input, 4)
            if (header[0].toInt() != 5 || header[1].toInt() != 0) return null
            when (header[3].toInt()) {
                1 -> readExact(input, 4 + 2)
                3 -> {
                    val len = readExact(input, 1)[0].toInt() and 0xFF
                    readExact(input, len + 2)
                }
                4 -> readExact(input, 16 + 2)
                else -> return null
            }

            val http = "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: vapk/0.1\r\nAccept: application/json\r\nConnection: close\r\n\r\n"
            out.write(http.toByteArray(Charsets.US_ASCII))
            out.flush()

            val all = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (total < 64 * 1024) {
                val n = input.read(buf)
                if (n < 0) break
                all.write(buf, 0, n)
                total += n
            }
            val raw = all.toByteArray()
            val split = indexOfHeaderEnd(raw)
            if (split < 0) return null
            val head = String(raw, 0, split, Charsets.US_ASCII)
            if (!head.startsWith("HTTP/1.") && !head.startsWith("HTTP/2")) return null
            val statusLine = head.lineSequence().firstOrNull() ?: return null
            if (!statusLine.contains(" 200")) return null
            return String(raw, split + 4, raw.size - split - 4, Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw java.io.EOFException()
            offset += n
        }
        return buf
    }

    private fun indexOfHeaderEnd(b: ByteArray): Int {
        for (i in 0..b.size - 4) {
            if (b[i].toInt() == 13 && b[i + 1].toInt() == 10 && b[i + 2].toInt() == 13 && b[i + 3].toInt() == 10) return i
        }
        return -1
    }

    private fun persistCache() {
        val p = prefs ?: return
        val o = JSONObject()
        cache.forEach { (k, v) ->
            runCatching {
                o.put(k, JSONObject().put("label", v.label).put("ip", v.ip).put("ts", v.timestamp))
            }
        }
        p.edit().putString(KEY_CACHE, o.toString()).apply()
    }
}
