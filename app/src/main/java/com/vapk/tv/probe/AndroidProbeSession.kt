package com.vapk.tv.probe

import android.util.Log
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.LocalProbePorts
import com.vapk.core.probe.ProbeCoreMutex
import com.vapk.core.probe.ProbeDiagnostic
import com.vapk.core.probe.ProbeResult
import com.vapk.core.probe.SharedProbeSession
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.IOException

/**
 * Android adapter for the shared probe session. Starts a temporary Libv2ray core with one local
 * SOCKS inbound per candidate node; latency/download measurement and retries are delegated to
 * core [SharedProbeSession], exactly like the Windows implementation.
 */
class AndroidProbeSession(
    nodes: List<ProxyNode>,
    preferences: RefreshPreferences,
) : ProbeSession {
    private val core: CoreController
    private val delegate: SharedProbeSession
    @Volatile private var lockHeld = false

    init {
        require(nodes.isNotEmpty()) { "没有可测试的节点" }
        ProbeCoreMutex.acquire()
        lockHeld = true
        try {
            XrayNative.ensureInitialized(VapkRuntime.context())
            val basePort = LocalProbePorts.allocate(nodes.size)
            val pool = XrayConfigBuilderHolder.builder.buildProbePoolConfig(nodes, basePort)
            val controller = Libv2ray.newCoreController(XrayNative.noopCallback)
            try {
                controller.startLoop(pool.json, -1)
                LocalProbePorts.awaitListening(pool.portsByNodeKey.values, 8_000) { controller.isRunning }
            } catch (e: Throwable) {
                runCatching { controller.stopLoop() }
                throw IOException("测速核心启动失败：${e.message ?: e.javaClass.simpleName}", e)
            }
            core = controller
            delegate = SharedProbeSession(
                portsByKey = pool.portsByNodeKey,
                preferences = preferences,
                onDiagnostic = { diag -> logDiagnostic(diag) },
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

    private fun logDiagnostic(diagnostic: ProbeDiagnostic) {
        runCatching { Log.d("VapkProbe", diagnostic.formatLine()) }
    }

    override fun close() {
        runCatching { core.stopLoop() }
        if (lockHeld) {
            lockHeld = false
            ProbeCoreMutex.release()
        }
    }
}
