package com.vapk.desktop

import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.config.AppDefaults
import com.vapk.core.model.ProxyNode
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.probe.ProbeCalculator
import com.vapk.core.probe.ProbeResult
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.scoring.ScoringEngine
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Starts one temporary Xray process exposing a local SOCKS inbound per candidate node, then
 * measures latency and real downloads through those ports.
 */
class DesktopProbeSession(
    nodes: List<ProxyNode>,
    private val preferences: RefreshPreferences,
) : ProbeSession {
    private val process: Process
    val portsByKey: Map<String, Int>
    private val configFile: File
    private val logFile: File
    private val resultLogFile: File

    init {
        require(nodes.isNotEmpty()) { "没有可测试的节点" }
        val basePort = allocateBasePort(nodes.size)
        val config = XrayConfigBuilder().buildProbePoolConfig(nodes, basePort)
        portsByKey = config.portsByNodeKey
        val id = UUID.randomUUID().toString().take(8)
        configFile = File(DesktopStore.dataDir(), "probe-$id.json")
        logFile = File(DesktopStore.dataDir(), "probe-xray.log")
        logFile.writeText("")
        resultLogFile = File(DesktopStore.dataDir(), "probe-results.log")
        resultLogFile.appendText("--- probe session ${System.currentTimeMillis()} (${nodes.size} nodes) ---\n")
        process = try {
            XrayProcess.start(config.json, configFile, logFile)
        } catch (e: Throwable) {
            configFile.delete()
            throw e
        }
        try {
            val deadline = System.currentTimeMillis() + 8000
            portsByKey.values.forEach { waitForPort(it, deadline) }
        } catch (e: Throwable) {
            XrayProcess.stop(process)
            configFile.delete()
            val tail = XrayProcess.logTail(logFile)
            throw IOException((e.message ?: "测速核心启动失败") + if (tail.isBlank()) "" else "\n$tail")
        }
    }

    override fun probeQuick(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = AppDefaults.QUICK_SPEED_URL,
        downloadBytes = AppDefaults.QUICK_SPEED_BYTES,
        timeoutMs = 25_000,
    )

    override fun probeSustained(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.speedTestBytes.toLong(),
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
        var status = -1
        var bytesRead = 0L
        var totalMs = 0L
        var bodyMs = 0L
        var responseMs = 0L
        var error: String? = null
        val metrics = if (latencyMs < 0) {
            error = "latency timeout"
            ProbeCalculator.fromProbeResults(-1, -1, false, 0)
        } else {
            var speedOk = false
            var measuredDurationMs = 0L
            for (attempt in 0..1) {
                try {
                    val res = SocksHttpClient.request(
                        socksPort = port,
                        url = speedUrl,
                        readBody = true,
                        maxBodyBytes = downloadBytes,
                        timeoutMs = if (attempt == 0) timeoutMs else timeoutMs.coerceAtMost(15_000),
                    )
                    status = res.status
                    bytesRead = res.bytesRead
                    totalMs = res.totalMs
                    bodyMs = res.bodyDurationMs
                    responseMs = res.responseDurationMs
                    if (res.status in 200..299 && res.bytesRead > 0) {
                        // Small responses can already be buffered by the time headers are parsed
                        // (bodyMs becomes 1-2ms and speed explodes to hundreds of Mbps). Use the
                        // request->response duration for small samples and body time for large ones.
                        measuredDurationMs = if (res.bytesRead < 256_000L) {
                            res.responseDurationMs.coerceAtLeast(1L)
                        } else if (res.bodyDurationMs >= 50L) {
                            res.bodyDurationMs
                        } else {
                            res.responseDurationMs.coerceAtLeast(1L)
                        }
                        speedOk = true
                        error = null
                        break
                    }
                    error = "speed status=$status bytes=$bytesRead bodyMs=$bodyMs responseMs=$responseMs"
                } catch (t: Throwable) {
                    status = -1
                    bytesRead = 0
                    totalMs = 0
                    bodyMs = 0
                    responseMs = 0
                    error = "${t.javaClass.simpleName}: ${t.message ?: ""}"
                    // A true socket timeout will usually repeat; avoid doubling the wait.
                    if (t is java.net.SocketTimeoutException) break
                }
            }
            if (speedOk) {
                ProbeCalculator.fromTransferResult(latencyMs, measuredDurationMs, true, bytesRead)
            } else {
                ProbeCalculator.fromProbeResults(latencyMs, -1, false, 0)
            }
        }
        val score = ScoringEngine.score(metrics)
        logProbeResult(
            node, latencyMs, status, bytesRead, totalMs, bodyMs, responseMs,
            error, score.label, score.eligible, score.speedMbps,
        )
        return ProbeResult(node, metrics, score)
    }

    private fun probeLatency(port: Int): Long {
        return try {
            val res = SocksHttpClient.request(
                socksPort = port,
                url = preferences.latencyTestUrl,
                readBody = false,
                maxBodyBytes = 0,
                timeoutMs = 15_000,
            )
            if (res.status in 200..399) res.totalMs else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun logProbeResult(
        node: ProxyNode,
        latencyMs: Long,
        status: Int,
        bytesRead: Long,
        totalMs: Long,
        bodyMs: Long,
        responseMs: Long,
        error: String?,
        label: String,
        eligible: Boolean,
        speedMbps: Double,
    ) {
        val line = "${System.currentTimeMillis()} node=${node.name} server=${node.server}:${node.port} " +
            "latencyMs=$latencyMs status=$status bytes=$bytesRead totalMs=$totalMs bodyMs=$bodyMs responseMs=$responseMs " +
            "label=$label eligible=$eligible speedMbps=${"%.2f".format(java.util.Locale.US, speedMbps)}" +
            (error?.let { " error=$it" } ?: "") + "\n"
        runCatching {
            synchronized(DesktopProbeSession::class.java) {
                resultLogFile.appendText(line)
            }
        }
    }

    private fun waitForPort(port: Int, deadlineMs: Long) {
        while (System.currentTimeMillis() < deadlineMs) {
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
