package com.vapk.core.probe

import com.vapk.core.model.NodeTestMetrics

/**
 * Pure computation for converting measured request/transfer timings into scoring metrics.
 * Kept in core so Android and Windows use exactly the same definition:
 *  - latency is the HTTP response duration (request sent -> headers received, excluding
 *    connect/SOCKS/TLS setup);
 *  - throughput is measured from the real downloaded body, never by subtracting a latency
 *    probe measured against a different URL;
 *  - legacy quick samples (< 256000 bytes) use request->complete response duration because
 *    buffered headers/body make body-only timing collapse to 1-2 ms and explode the computed speed;
 *  - routine (256KB) and confirm (1MiB) samples always use bodyDurationMs, even on very fast
 *    links where the body completes in < 50ms.
 */
object ProbeCalculator {
    const val SMALL_SAMPLE_THRESHOLD_BYTES = 256_000L

    /** Duration used to turn downloaded bytes into sustained throughput. */
    fun transferDurationMs(bytesRead: Long, bodyDurationMs: Long, responseDurationMs: Long): Long {
        return if (bytesRead < SMALL_SAMPLE_THRESHOLD_BYTES) {
            responseDurationMs.coerceAtLeast(1L)
        } else {
            bodyDurationMs.coerceAtLeast(1L)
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
