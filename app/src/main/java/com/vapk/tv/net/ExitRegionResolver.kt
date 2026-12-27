package com.vapk.tv.net

import android.content.Context
import com.vapk.core.model.ProxyNode
import com.vapk.core.net.ExitRegionCached
import com.vapk.core.net.ExitRegionPersistence
import com.vapk.core.net.ExitRegionService
import com.vapk.core.net.ProbePoolRunner
import com.vapk.core.probe.LocalProbePorts
import com.vapk.core.probe.ProbeCoreMutex
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject

/**
 * Android adapter around the shared core ExitRegionService. Only the temporary Libv2ray core
 * runner and SharedPreferences cache persistence stay platform-specific.
 */
object ExitRegionResolver {
    private const val PREFS = "vapk_exit_geo_v1"
    private const val KEY_CACHE = "cache"

    @Volatile private var service: ExitRegionService? = null

    fun init(context: Context) {
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val persistence = object : ExitRegionPersistence {
            override fun load(): Map<String, ExitRegionCached> {
                val out = HashMap<String, ExitRegionCached>()
                runCatching {
                    val o = JSONObject(p.getString(KEY_CACHE, "{}") ?: "{}")
                    o.keys().forEach { k ->
                        val v = o.optJSONObject(k) ?: return@forEach
                        val label = v.optString("label")
                        if (label.isNotBlank()) {
                            out[k] = ExitRegionCached(label, v.optString("ip"), v.optLong("ts", 0L))
                        }
                    }
                }
                return out
            }

            override fun save(cache: Map<String, ExitRegionCached>) {
                val o = JSONObject()
                cache.forEach { (k, v) ->
                    runCatching {
                        o.put(k, JSONObject().put("label", v.label).put("ip", v.ip).put("ts", v.timestamp))
                    }
                }
                p.edit().putString(KEY_CACHE, o.toString()).apply()
            }
        }
        val runner = object : ProbePoolRunner {
            override fun <T> withProbePorts(nodes: List<ProxyNode>, block: (Map<String, Int>) -> T): T? {
                XrayNative.ensureInitialized(app)
                val basePort = LocalProbePorts.allocate(nodes.size)
                val pool = XrayConfigBuilderHolder.builder.buildProbePoolConfig(nodes, basePort)
                val core: CoreController = Libv2ray.newCoreController(XrayNative.noopCallback)
                var started = false
                try {
                    ProbeCoreMutex.withLock {
                        core.startLoop(pool.json, -1)
                        started = true
                        LocalProbePorts.awaitListening(pool.portsByNodeKey.values, 8_000) { core.isRunning }
                    }
                    return block(pool.portsByNodeKey)
                } finally {
                    if (started) ProbeCoreMutex.withLock { runCatching { core.stopLoop() } }
                }
            }
        }
        service = ExitRegionService(persistence, runner)
    }

    fun isRunning(): Boolean = service?.isRunning() == true

    fun key(node: ProxyNode): String = service?.key(node) ?: "${node.server}:${node.port}"

    fun cached(node: ProxyNode): ExitRegionCached? = service?.cached(node)

    fun needsRefresh(node: ProxyNode, now: Long = System.currentTimeMillis()): Boolean =
        service?.needsRefresh(node, now) ?: true

    fun detectAsync(
        nodes: List<ProxyNode>,
        forceRefresh: Boolean = false,
        onUpdated: (() -> Unit)? = null,
    ): Boolean = service?.detectAsync(nodes, forceRefresh, onUpdated) ?: false
}
