package com.vapk.tv.probe

import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.ProbeCalculator
import com.vapk.core.scoring.ScoringEngine
import com.vapk.tv.data.AppPreferences
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative

/**
 * Measures a candidate through the actual Xray outbound using AndroidLibXrayLite's native probe.
 * Handshake/latency and download throughput are measured separately.
 *
 * Refresh runs two stages:
 *  1. quickProbe on every node (latency + small real download) to shortlist candidates cheaply;
 *  2. sustainedProbe on the shortlist with the configured larger download to measure real
 *     throughput suitable for video playback.
 */
object NodeProbe {
    data class Result(val node: ProxyNode, val metrics: NodeTestMetrics, val score: NodeScore)

    // Small reliable file used only for the quick first-pass filter. 65,324 bytes is the actual
    // size. cp.cloudflare.com / speed.cloudflare.com are Worker-local 204 shortcuts and return no
    // body, so they cannot be used for download throughput.
    const val QUICK_SPEED_URL = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
    const val QUICK_SPEED_BYTES = 65_324L

    fun probeQuick(node: ProxyNode, prefs: AppPreferences): Result =
        probeWith(node, prefs, QUICK_SPEED_URL, QUICK_SPEED_BYTES)

    fun probeSustained(node: ProxyNode, prefs: AppPreferences): Result =
        probeWith(node, prefs, prefs.speedTestUrl, prefs.speedTestBytes.toLong())

    private fun probeWith(node: ProxyNode, prefs: AppPreferences, speedUrl: String, downloadBytes: Long): Result {
        val config = XrayConfigBuilderHolder.builder.buildProbeConfig(node)
        val latencyMs = XrayNative.measureOutboundDelay(config, prefs.latencyTestUrl)
        val totalDownloadMs = if (latencyMs < 0) -1L else XrayNative.measureOutboundDelay(config, speedUrl)
        val metrics = ProbeCalculator.fromProbeResults(
            latencyMs = latencyMs,
            speedTotalMs = totalDownloadMs,
            speedSuccess = totalDownloadMs > 0,
            downloadBytes = downloadBytes,
        )
        return Result(node, metrics, ScoringEngine.score(metrics))
    }
}
