package com.vapk.desktop

import com.vapk.core.net.ExitRegionCached
import com.vapk.core.net.ExitRegionPersistence
import com.vapk.core.net.ExitRegionService
import com.vapk.core.net.IpLocationPersistence
import com.vapk.core.net.IpLocationService
import com.vapk.core.net.ProbePoolRunner
import com.vapk.core.model.ProxyNode
import com.vapk.core.refresh.RefreshPreferences
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

private object DesktopIpLocationPersistence : IpLocationPersistence {
    private fun file() = File(DesktopStore.dataDir(), "ip-geo.properties")

    override fun load(): Map<String, String> {
        val out = HashMap<String, String>()
        val file = file()
        if (!file.isFile) return out
        val p = Properties()
        runCatching { FileInputStream(file).use { p.load(it) } }
        val count = p.getProperty("count")?.toIntOrNull() ?: 0
        for (i in 0 until count) {
            val key = p.getProperty("i$i.key") ?: continue
            val value = p.getProperty("i$i.value") ?: continue
            out[key] = value
        }
        return out
    }

    override fun save(cache: Map<String, String>) {
        val p = Properties()
        p.setProperty("count", cache.size.toString())
        cache.entries.forEachIndexed { i, (k, v) ->
            p.setProperty("i$i.key", k)
            p.setProperty("i$i.value", v)
        }
        val tmp = File(DesktopStore.dataDir(), "ip-geo.properties.tmp")
        FileOutputStream(tmp).use { p.store(it, "Vapk IP geo cache") }
        if (!tmp.renameTo(file())) {
            tmp.copyTo(file(), overwrite = true)
            tmp.delete()
        }
    }
}

private object DesktopExitRegionPersistence : ExitRegionPersistence {
    private fun file() = File(DesktopStore.dataDir(), "exit-geo.properties")

    override fun load(): Map<String, ExitRegionCached> {
        val out = HashMap<String, ExitRegionCached>()
        val file = file()
        if (!file.isFile) return out
        val p = Properties()
        runCatching { FileInputStream(file).use { p.load(it) } }
        val count = p.getProperty("count")?.toIntOrNull() ?: 0
        for (i in 0 until count) {
            val key = p.getProperty("i$i.key") ?: continue
            val label = p.getProperty("i$i.label") ?: continue
            out[key] = ExitRegionCached(
                label = label,
                ip = p.getProperty("i$i.ip").orEmpty(),
                timestamp = p.getProperty("i$i.ts")?.toLongOrNull() ?: 0L,
            )
        }
        return out
    }

    override fun save(cache: Map<String, ExitRegionCached>) {
        val p = Properties()
        p.setProperty("count", cache.size.toString())
        cache.entries.forEachIndexed { i, (k, v) ->
            p.setProperty("i$i.key", k)
            p.setProperty("i$i.label", v.label)
            p.setProperty("i$i.ip", v.ip)
            p.setProperty("i$i.ts", v.timestamp.toString())
        }
        val tmp = File(DesktopStore.dataDir(), "exit-geo.properties.tmp")
        FileOutputStream(tmp).use { p.store(it, "Vapk exit region cache") }
        if (!tmp.renameTo(file())) {
            tmp.copyTo(file(), overwrite = true)
            tmp.delete()
        }
    }
}

private object DesktopProbePoolRunner : ProbePoolRunner {
    override fun <T> withProbePorts(nodes: List<ProxyNode>, block: (Map<String, Int>) -> T): T? {
        if (nodes.isEmpty()) return null
        return DesktopProbeSession(nodes, RefreshPreferences(autoSelect = true)).use { session ->
            block(session.portsByKey)
        }
    }
}

/** Desktop adapters for shared IP location and exit-region services. */
object DesktopLocationServices {
    val ipLocation: IpLocationService by lazy { IpLocationService(DesktopIpLocationPersistence) }
    val exitRegion: ExitRegionService by lazy { ExitRegionService(DesktopExitRegionPersistence, DesktopProbePoolRunner) }
}
