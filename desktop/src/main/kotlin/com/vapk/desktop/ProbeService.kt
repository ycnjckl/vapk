package com.vapk.desktop

import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.LocalProbePorts
import com.vapk.core.probe.ProbeCoreMutex
import com.vapk.core.probe.ProbeDiagnostic
import com.vapk.core.probe.ProbeResult
import com.vapk.core.probe.SharedProbeSession
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.RefreshPreferences
import java.io.File
import java.io.IOException

/**
 * Starts one temporary Xray process exposing a local SOCKS inbound per candidate node. The
 * actual latency/download probing and diagnostics are shared with Android in [SharedProbeSession];
 * this class only owns the temporary process lifecycle and the Windows log file.
 */
class DesktopProbeSession(
    nodes: List<ProxyNode>,
    preferences: RefreshPreferences,
) : ProbeSession {
    private val process: Process
    val portsByKey: Map<String, Int>
    private val configFile: File
    private val logFile: File
    private val resultLogFile: File
    private val delegate: SharedProbeSession

    @Volatile private var lockHeld = false

    init {
        require(nodes.isNotEmpty()) { "没有可测试的节点" }
        ProbeCoreMutex.acquire()
        lockHeld = true
        try {
            val basePort = LocalProbePorts.allocate(nodes.size)
            val config = XrayConfigBuilder().buildProbePoolConfig(nodes, basePort)
            portsByKey = config.portsByNodeKey
            val id = java.util.UUID.randomUUID().toString().take(8)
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
                LocalProbePorts.awaitListening(portsByKey.values, 8_000) { process.isAlive }
            } catch (e: Throwable) {
                XrayProcess.stop(process)
                configFile.delete()
                val tail = XrayProcess.logTail(logFile)
                val reason = if (!process.isAlive) {
                    "测速核心提前退出（exit=${runCatching { process.exitValue() }.getOrDefault(-1)}）"
                } else {
                    e.message ?: "测速核心启动失败"
                }
                throw IOException(reason + if (tail.isBlank()) "" else "\n$tail")
            }
            delegate = SharedProbeSession(
                portsByKey = portsByKey,
                preferences = preferences,
                onDiagnostic = ::logProbeDiagnostic,
            )
        } catch (t: Throwable) {
            if (lockHeld) {
                lockHeld = false
                ProbeCoreMutex.release()
            }
            throw t
        }
    }

    override fun probeQuick(node: ProxyNode): ProbeResult = delegate.probeQuick(node)

    override fun probeSustained(node: ProxyNode): ProbeResult = delegate.probeSustained(node)

    override fun probeRoutine(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): ProbeResult =
        delegate.probeRoutine(node, signal)

    override fun probeRoutineBootstrap(
        node: ProxyNode,
        signal: com.vapk.core.probe.CancellationSignal?,
        timeoutMs: Long,
    ): ProbeResult = delegate.probeRoutineBootstrap(node, signal, timeoutMs)

    override fun probeConfirm(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): ProbeResult =
        delegate.probeConfirm(node, signal)

    override fun probeDeep(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): ProbeResult =
        delegate.probeDeep(node, signal)

    override fun probeLatency(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): Long =
        delegate.probeLatency(node, signal)

    override fun probeLatencyForScreen(
        node: ProxyNode,
        signal: com.vapk.core.probe.CancellationSignal?,
        timeoutMs: Long,
    ): Long = delegate.probeLatencyForScreen(node, signal, timeoutMs)

    private fun logProbeDiagnostic(diagnostic: ProbeDiagnostic) {
        runCatching {
            synchronized(DesktopProbeSession::class.java) {
                resultLogFile.appendText(diagnostic.formatLine() + "\n")
            }
        }
    }

    override fun close() {
        runCatching { XrayProcess.stop(process) }
        runCatching { configFile.delete() }
        if (lockHeld) {
            lockHeld = false
            ProbeCoreMutex.release()
        }
    }
}
