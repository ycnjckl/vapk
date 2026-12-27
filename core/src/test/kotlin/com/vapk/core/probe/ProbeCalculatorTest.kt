package com.vapk.core.probe

import com.vapk.core.scoring.ScoringEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeCalculatorTest {
    @Test
    fun smallSamplesUseResponseDurationToAvoidBufferedBodyArtifact() {
        // 65,324-byte quick image: bodyMs can be 1-2 ms when headers+body arrive together.
        val duration = ProbeCalculator.transferDurationMs(
            bytesRead = 65_324,
            bodyDurationMs = 2,
            responseDurationMs = 500,
        )
        assertEquals(500, duration)
    }

    @Test
    fun largeSamplesUseBodyDurationWhenAvailable() {
        val duration = ProbeCalculator.transferDurationMs(
            bytesRead = 1_048_576,
            bodyDurationMs = 4_000,
            responseDurationMs = 4_500,
        )
        assertEquals(4_000, duration)
    }

    @Test
    fun largeSamplesAlwaysUseBodyDurationEvenWhenVeryShort() {
        // On fast links a 256KB body can finish in < 50ms; still use bodyDurationMs.
        val duration = ProbeCalculator.transferDurationMs(
            bytesRead = 256_000,
            bodyDurationMs = 5,
            responseDurationMs = 4_500,
        )
        assertEquals(5, duration)
    }

    @Test
    fun legacyQuickSamplesBelowThresholdStillUseResponseDuration() {
        val duration = ProbeCalculator.transferDurationMs(
            bytesRead = 255_999,
            bodyDurationMs = 5,
            responseDurationMs = 4_500,
        )
        assertEquals(4_500, duration)
    }

    @Test
    fun transferResultUsesMeasuredDurationWithoutLatencySubtraction() {
        // 125000 bytes in 500 ms = 2 Mbps.
        val metrics = ProbeCalculator.fromTransferResult(
            latencyMs = 1500,
            downloadDurationMs = 500,
            downloadSuccess = true,
            downloadBytes = 125_000,
        )
        assertEquals(1500, metrics.latencyMs)
        assertEquals(500, metrics.downloadDurationMs)
        assertEquals(2.0, metrics.speedMbps, 0.001)
        assertEquals(2, metrics.successes)
        assertEquals(0, metrics.failures)
        assertTrue(ScoringEngine.score(metrics).eligible)
    }

    @Test
    fun latencyFailureShortCircuitsSpeedProbe() {
        val metrics = ProbeCalculator.fromTransferResult(-1, 0, false, 0)
        assertEquals(0, metrics.successes)
        assertEquals(1, metrics.failures)
        assertEquals(0.0, metrics.speedMbps, 0.001)
        assertFalse(ScoringEngine.score(metrics).eligible)
    }

    @Test
    fun downloadFailureKeepsLatencyButIsIneligible() {
        val metrics = ProbeCalculator.fromTransferResult(200, 0, false, 0)
        assertEquals(200, metrics.latencyMs)
        assertEquals(1, metrics.successes)
        assertEquals(1, metrics.failures)
        assertFalse(ScoringEngine.score(metrics).eligible)
    }
}
