package com.vapk.core.probe

import com.vapk.core.model.NodeTestMetrics

/**
 * Pure computation for converting measured request/transfer timings into scoring metrics.
 * Kept in core so Android and Windows use exactly the same definition:
 *  - latency is the HTTP response duration (request sent -> headers received, excluding
 *    connect/SOCKS/TLS setup);
 *  - throughput is measured from the real downloaded body, never by subtracting a latency
 *    probe measured against a different URL;
 *  - small responses use request->complete time because buffered headers/body make body-only
 *    timing collapse to 1-2 ms and explode the computed speed.
 */
object ProbeCalculator {
    const val SMALL_SAMPLE_THRESHOLD_BYTES = 256_000L
    const val MIN_BODY_DURATION_MS = 50L

    /** Duration used to turn downloaded bytes into sustained throughput. */
    fun transferDurationMs(bytesRead: Long, bodyDurationMs: Long, responseDurationMs: Long): Long {
        return when {
            bytesRead < SMALL_SAMPLE_THRESHOLD_BYTES -> responseDurationMs.coerceAtLeast(1L)
            bodyDurationMs >= MIN_BODY_DURATION_MS -> bodyDurationMs
            else -> responseDurationMs.coerceAtLeast(1L)
        }
    }

    /**
     * Builds metrics from a measured transfer duration that already excludes connect/TLS/TTFB
     * (or uses request->complete for small samples).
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
