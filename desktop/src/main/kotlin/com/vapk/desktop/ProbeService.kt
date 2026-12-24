package com.vapk.desktop

import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.ProbeCalculator
import com.vapk.core.scoring.ScoringEngine
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

data class ProbeResult(
    val node: ProxyNode,
    val metrics: NodeTestMetrics,
    val score: NodeScore,
)

/**
 * Starts one temporary Xray process exposing a local SOCKS inbound per candidate node, then
 * measures latency and real downloads through those ports.
 */
class ProbeSession(
    nodes: List<ProxyNode>,
    private val prefs: DesktopPrefs,
) : Closeable {
    private val process: Process
    private val portsByKey: Map<String, Int>
    private val configFile: File
    private val logFile: File

    init {
        require(nodes.isNotEmpty()) { "没有可测试的节点" }
        val basePort = allocateBasePort(nodes.size)
        val config = XrayConfigBuilder().buildProbePoolConfig(nodes, basePort)
        portsByKey = config.portsByNodeKey
        val id = UUID.randomUUID().toString().take(8)
        configFile = File(DesktopStore.dataDir(), "probe-$id.json")
        logFile = File(DesktopStore.dataDir(), "probe-xray.log")
        logFile.writeText("")
        process = try {
            XrayProcess.start(config.json, configFile, logFile)
        } catch (e: Throwable) {
            configFile.delete()
            throw e
        }
        try {
            waitForPort(portsByKey.values.first(), 8000)
        } catch (e: Throwable) {
            XrayProcess.stop(process)
            configFile.delete()
            val tail = XrayProcess.logTail(logFile)
            throw IOException((e.message ?: "测速核心启动失败") + if (tail.isBlank()) "" else "\n$tail")
        }
    }

    fun probeQuick(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = QUICK_SPEED_URL,
        downloadBytes = QUICK_SPEED_BYTES,
        timeoutMs = 25_000,
    )

    fun probeSustained(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = prefs.speedTestUrl,
        downloadBytes = prefs.speedTestBytes.toLong(),
        timeoutMs = 35_000,
    )

    private fun probeWith(
        node: ProxyNode,
        speedUrl: String,
        downloadBytes: Long,
        timeoutMs: Int,
    ): ProbeResult {
        val port = portsByKey[node.uniqueKey()] ?: error("节点未在测速池中")
        val latencyMs = probeLatency(port)
        val metrics = if (latencyMs < 0) {
            ProbeCalculator.fromProbeResults(-1, -1, false, 0)
        } else {
            try {
                val res = SocksHttpClient.request(
                    socksPort = port,
                    url = speedUrl,
                    readBody = true,
                    maxBodyBytes = downloadBytes,
                    timeoutMs = timeoutMs,
                )
                if (res.status in 200..299 && res.bytesRead > 0) {
                    ProbeCalculator.fromProbeResults(latencyMs, res.totalMs, true, res.bytesRead)
                } else {
                    ProbeCalculator.fromProbeResults(latencyMs, -1, false, 0)
                }
            } catch (_: Throwable) {
                ProbeCalculator.fromProbeResults(latencyMs, -1, false, 0)
            }
        }
        return ProbeResult(node, metrics, ScoringEngine.score(metrics))
    }

    private fun probeLatency(port: Int): Long {
        return try {
            val res = SocksHttpClient.request(
                socksPort = port,
                url = prefs.latencyTestUrl,
                readBody = false,
                maxBodyBytes = 0,
                timeoutMs = 10_000,
            )
            if (res.status in 200..399) res.totalMs else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun waitForPort(port: Int, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) throw IOException("测速核心提前退出（exit=${process.exitValue()}）")
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 250)
                }
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        throw IOException("测速核心启动超时")
    }

    override fun close() {
        XrayProcess.stop(process)
        configFile.delete()
    }

    companion object {
        const val QUICK_SPEED_URL = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        const val QUICK_SPEED_BYTES = 65_324L

        private fun allocateBasePort(count: Int): Int {
            val start = 24000 + (System.nanoTime().toInt() and 0x7FF)
            for (attempt in 0..200) {
                val base = 24000 + ((start - 24000 + attempt * count) % 4000)
                if (base + count > 60000) continue
                var ok = true
                for (p in base until base + count) {
                    try {
                        ServerSocket(p).close()
                    } catch (_: Throwable) {
                        ok = false
                        break
                    }
                }
                if (ok) return base
            }
            throw IOException("找不到可用的本地测速端口")
        }
    }
}
