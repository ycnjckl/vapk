package com.vapk.tv.probe

import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.ProbeCalculator
import com.vapk.core.scoring.ScoringEngine
import com.vapk.core.model.NodeScore
import com.vapk.tv.data.AppPreferences
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative

/**
 * Measures a candidate through the actual Xray outbound using AndroidLibXrayLite's native probe.
 * Handshake/latency and sustained download throughput are measured separately.
 */
object NodeProbe {
    data class Result(val node: ProxyNode, val metrics: NodeTestMetrics, val score: NodeScore)

    fun probe(node: ProxyNode, prefs: AppPreferences): Result {
        val config = XrayConfigBuilderHolder.builder.buildProbeConfig(node)
        val latencyMs = XrayNative.measureOutboundDelay(config, prefs.latencyTestUrl)
        val totalDownloadMs = if (latencyMs < 0) -1L else XrayNative.measureOutboundDelay(config, prefs.speedTestUrl)
        val metrics = ProbeCalculator.fromProbeResults(
            latencyMs = latencyMs,
            speedTotalMs = totalDownloadMs,
            speedSuccess = totalDownloadMs > 0,
            downloadBytes = prefs.speedTestBytes.toLong(),
        )
        return Result(node, metrics, ScoringEngine.score(metrics))
    }
}
