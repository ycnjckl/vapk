package com.vapk.core.probe

import com.vapk.core.model.NodeTestMetrics

/**
 * Pure computation for converting native probe timings into scoring metrics.
 * Kept in core so handshake/throughput separation has deterministic unit tests.
 */
object ProbeCalculator {
    fun fromProbeResults(
        latencyMs: Long,
        speedTotalMs: Long,
        speedSuccess: Boolean,
        downloadBytes: Long,
    ): NodeTestMetrics {
        if (latencyMs < 0) {
            return NodeTestMetrics(0, 0, 0, 0, successes = 0, failures = 1)
        }
        if (!speedSuccess || speedTotalMs <= 0 || downloadBytes <= 0) {
            return NodeTestMetrics(
                handshakeMs = latencyMs,
                ttfbMs = latencyMs,
                downloadBytes = 0,
                downloadDurationMs = 0,
                successes = 1,
                failures = 1,
            )
        }
        // Connection setup is included in measureOutboundDelay's total time for the speed URL.
        // Subtract the separately measured latency so slow handshakes do not reduce throughput.
        // If jitter makes the speed probe shorter than the latency probe, never inflate speed by
        // subtracting below the observed total; fall back to the observed speed total.
        val effectiveDownloadMs = if (speedTotalMs > latencyMs) speedTotalMs - latencyMs else speedTotalMs
        return NodeTestMetrics(
            handshakeMs = latencyMs,
            ttfbMs = latencyMs,
            downloadBytes = downloadBytes,
            downloadDurationMs = effectiveDownloadMs,
            successes = 2,
            failures = 0,
        )
    }

    /**
     * Builds metrics from a measured body-transfer duration (connect/SOCKS/TLS/TTFB already
     * excluded), avoiding noisy subtraction of a separately measured latency request.
     */
    fun fromTransferResult(
        latencyMs: Long,
        downloadDurationMs: Long,
        downloadSuccess: Boolean,
        downloadBytes: Long,
    ): NodeTestMetrics {
        if (latencyMs < 0) {
            return NodeTestMetrics(0, 0, 0, 0, successes = 0, failures = 1)
        }
        if (!downloadSuccess || downloadDurationMs <= 0 || downloadBytes <= 0) {
            return NodeTestMetrics(
                handshakeMs = latencyMs,
                ttfbMs = latencyMs,
                downloadBytes = 0,
                downloadDurationMs = 0,
                successes = 1,
                failures = 1,
            )
        }
        return NodeTestMetrics(
            handshakeMs = latencyMs,
            ttfbMs = latencyMs,
            downloadBytes = downloadBytes,
            downloadDurationMs = downloadDurationMs,
            successes = 2,
            failures = 0,
        )
    }
}
