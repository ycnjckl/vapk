package com.vapk.core.probe

import com.vapk.core.scoring.ScoringEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeCalculatorTest {
    @Test
    fun subtractsHandshakeLatencyFromDownloadDuration() {
        val metrics = ProbeCalculator.fromProbeResults(
            latencyMs = 500,
            speedTotalMs = 2500,
            speedSuccess = true,
            downloadBytes = 2_000_000,
        )
        assertEquals(500, metrics.handshakeMs)
        assertEquals(2000, metrics.downloadDurationMs)
        assertEquals(8.0, metrics.speedMbps, 0.001)
        assertEquals(2, metrics.successes)
        assertEquals(0, metrics.failures)
        assertTrue(ScoringEngine.score(metrics).eligible)
    }

    @Test
    fun slowerHandshakeDoesNotLowerThroughputWhenDownloadTimeIsEqual() {
        // Both nodes spend 2000 ms transferring data; one has a 100 ms handshake, the other 700 ms.
        val fastHandshake = ProbeCalculator.fromProbeResults(100, 2100, true, 2_000_000)
        val slowHandshake = ProbeCalculator.fromProbeResults(700, 2700, true, 2_000_000)
        assertEquals(fastHandshake.speedMbps, slowHandshake.speedMbps, 0.001)
        assertTrue(ScoringEngine.score(slowHandshake).score < ScoringEngine.score(fastHandshake).score)
    }

    @Test
    fun doesNotInflateSpeedWhenSpeedProbeIsShorterThanLatencyProbe() {
        val metrics = ProbeCalculator.fromProbeResults(
            latencyMs = 600,
            speedTotalMs = 500,
            speedSuccess = true,
            downloadBytes = 1_000_000,
        )
        assertEquals(500, metrics.downloadDurationMs)
        assertEquals(16.0, metrics.speedMbps, 0.001)
    }

    @Test
    fun transferResultUsesMeasuredBodyDurationWithoutLatencySubtraction() {
        // 125000 bytes in 500 ms = 2 Mbps? 125000*8/0.5s = 2,000,000 bps = 2 Mbps.
        val metrics = ProbeCalculator.fromTransferResult(
            latencyMs = 1500,
            downloadDurationMs = 500,
            downloadSuccess = true,
            downloadBytes = 125_000,
        )
        assertEquals(1500, metrics.latencyMs)
        assertEquals(500, metrics.downloadDurationMs)
        assertEquals(2.0, metrics.speedMbps, 0.001)
    }

    @Test
    fun latencyFailureShortCircuitsSpeedProbe() {
        val metrics = ProbeCalculator.fromProbeResults(-1, -1, false, 2_000_000)
        assertEquals(0, metrics.successes)
        assertEquals(1, metrics.failures)
        assertEquals(0.0, metrics.speedMbps, 0.001)
        assertFalse(ScoringEngine.score(metrics).eligible)
    }

    @Test
    fun downloadFailureKeepsLatencyButIsIneligible() {
        val metrics = ProbeCalculator.fromProbeResults(200, -1, false, 2_000_000)
        assertEquals(200, metrics.latencyMs)
        assertEquals(1, metrics.successes)
        assertEquals(1, metrics.failures)
        assertFalse(ScoringEngine.score(metrics).eligible)
    }
}
