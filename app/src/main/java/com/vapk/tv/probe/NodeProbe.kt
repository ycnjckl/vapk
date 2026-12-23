package com.vapk.tv.probe

import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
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
        if (latencyMs < 0) {
            val metrics = NodeTestMetrics(0, 0, 0, 0, successes = 0, failures = 1)
            return Result(node, metrics, ScoringEngine.score(metrics))
        }
        val totalDownloadMs = XrayNative.measureOutboundDelay(config, prefs.speedTestUrl)
        if (totalDownloadMs <= 0) {
            val metrics = NodeTestMetrics(latencyMs, latencyMs, 0, 0, successes = 1, failures = 1)
            return Result(node, metrics, ScoringEngine.score(metrics))
        }
        // measureOutboundDelay includes connection setup in the total duration. Subtract the
        // separately measured latency so a slower handshake does not falsely reduce throughput;
        // the user requirement explicitly allows a slower handshake to be compensated by speed.
        val effectiveDownloadMs = (totalDownloadMs - latencyMs).coerceAtLeast(1L)
        val bytes = prefs.speedTestBytes.toLong()
        val metrics = NodeTestMetrics(
            handshakeMs = latencyMs,
            ttfbMs = latencyMs,
            downloadBytes = bytes,
            downloadDurationMs = effectiveDownloadMs,
            successes = 2,
            failures = 0,
        )
        return Result(node, metrics, ScoringEngine.score(metrics))
    }
}
