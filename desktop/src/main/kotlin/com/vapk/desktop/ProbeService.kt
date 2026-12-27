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
    private data class Started(val process: Process, val portsByKey: Map<String, Int>, val configFile: File)

    private val process: Process
    val portsByKey: Map<String, Int>
    private val configFile: File
    private val logFile: File = File(DesktopStore.dataDir(), "probe-xray.log")
    private val resultLogFile: File = File(DesktopStore.dataDir(), "probe-results.log")
    private val delegate: SharedProbeSession

    @Volatile private var lockHeld = false

    init {
        require(nodes.isNotEmpty()) { "没有可测试的节点" }
        ProbeCoreMutex.acquire()
        lockHeld = true
        var startedSession: Started? = null
        try {
            logFile.writeText("")
            resultLogFile.appendText("--- probe session ${System.currentTimeMillis()} (${nodes.size} nodes) ---\n")
            val started = startWithRetry(nodes)
            startedSession = started
            process = started.process
            portsByKey = started.portsByKey
            configFile = started.configFile
            delegate = SharedProbeSession(
                portsByKey = portsByKey,
                preferences = preferences,
                onDiagnostic = ::logProbeDiagnostic,
            )
        } catch (t: Throwable) {
            startedSession?.let { s ->
                XrayProcess.stop(s.process)
                deleteConfigFile(s.configFile)
            }
            if (lockHeld) {
                lockHeld = false
                ProbeCoreMutex.release()
            }
            throw t
        }
    }

    private fun deleteConfigFile(file: File) {
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (!deleted && file.exists()) {
            runCatching { file.deleteOnExit() }
        }
    }

    private fun startWithRetry(nodes: List<ProxyNode>): Started {
        var lastError: Throwable? = null
        val usedBases = HashSet<Int>()
        for (attempt in 1..2) {
            var basePort = -1
            var configFile: File? = null
            var process: Process? = null
            try {
                basePort = LocalProbePorts.allocate(nodes.size, excludeBases = usedBases)
                usedBases.add(basePort)
                val config = XrayConfigBuilder().buildProbePoolConfig(nodes, basePort)
                val id = java.util.UUID.randomUUID().toString().take(8)
                val cfgFile = File(DesktopStore.dataDir(), "probe-$id.json")
                configFile = cfgFile
                // Truncate per attempt so a failed attempt's tail reflects only the current process.
                logFile.writeText("--- probe attempt $attempt basePort=$basePort ---\n")
                val startedProcess = XrayProcess.start(config.json, cfgFile, logFile)
                process = startedProcess
                LocalProbePorts.awaitListening(
                    config.portsByNodeKey.values,
                    if (attempt == 1) 8_000L else 10_000L,
                ) { startedProcess.isAlive }
                return Started(startedProcess, config.portsByNodeKey, cfgFile)
            } catch (e: Throwable) {
                val proc = process
                var reason = e.message ?: "测速核心启动失败"
                if (proc != null) {
                    val wasAlive = runCatching { proc.isAlive }.getOrDefault(false)
                    val exitCode = if (!wasAlive) runCatching { proc.exitValue() }.getOrDefault(-1) else -1
                    XrayProcess.stop(proc)
                    if (!wasAlive) reason = "测速核心提前退出（exit=$exitCode）"
                }
                val tail = if (proc != null) XrayProcess.logTail(logFile) else ""
                configFile?.let(::deleteConfigFile)
                val portText = if (basePort > 0) " basePort=$basePort" else ""
                lastError = IOException(
                    "测速核心启动失败(attempt=$attempt$portText): $reason" +
                        if (tail.isBlank()) "" else "\n$tail",
                    e,
                )
            }
        }
        throw lastError ?: IOException("测速核心启动失败")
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
        deleteConfigFile(configFile)
        if (lockHeld) {
            lockHeld = false
            ProbeCoreMutex.release()
        }
    }
}
