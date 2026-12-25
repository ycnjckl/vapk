package com.vapk.tv.probe

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.ProxyNode
import com.vapk.core.probe.ProbeCalculator
import com.vapk.core.probe.ProbeResult
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.scoring.ScoringEngine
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
    fun probeQuick(node: ProxyNode, prefs: RefreshPreferences): ProbeResult =
        probeWith(node, prefs, AppDefaults.QUICK_SPEED_URL, AppDefaults.QUICK_SPEED_BYTES)

    fun probeSustained(node: ProxyNode, prefs: RefreshPreferences): ProbeResult =
        probeWith(node, prefs, prefs.speedTestUrl, prefs.speedTestBytes.toLong())

    private fun probeWith(node: ProxyNode, prefs: RefreshPreferences, speedUrl: String, downloadBytes: Long): ProbeResult {
        val config = XrayConfigBuilderHolder.builder.buildProbeConfig(node)
        val latencyMs = XrayNative.measureOutboundDelay(config, prefs.latencyTestUrl)
        val totalDownloadMs = if (latencyMs < 0) -1L else XrayNative.measureOutboundDelay(config, speedUrl)
        val metrics = ProbeCalculator.fromProbeResults(
            latencyMs = latencyMs,
            speedTotalMs = totalDownloadMs,
            speedSuccess = totalDownloadMs > 0,
            downloadBytes = downloadBytes,
        )
        return ProbeResult(node, metrics, ScoringEngine.score(metrics))
    }
}
