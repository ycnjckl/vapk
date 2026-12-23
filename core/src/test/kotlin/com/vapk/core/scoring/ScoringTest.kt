package com.vapk.core.scoring

import com.vapk.core.model.Grade
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ScoringConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoringTest {

    private fun metrics(speedMbps: Double, latencyMs: Long, successes: Int = 2, failures: Int = 0): NodeTestMetrics {
        // 1 Mbps for 1 second == 125000 bytes.
        // speedMbps = bytes * 8 / (durationMs * 1000) -> bytes = speedMbps * 1000 * durationMs / 8
        val durationMs = 1000L
        val bytes = (speedMbps * 1000.0 * durationMs / 8.0).toLong()
        return NodeTestMetrics(
            handshakeMs = latencyMs / 2,
            ttfbMs = latencyMs,
            downloadBytes = bytes,
            downloadDurationMs = durationMs,
            successes = successes,
            failures = failures,
        )
    }

    @Test
    fun speedIsPrimaryWithinAcceptableLatency() {
        val fastSpeedSlowerHandshake = ScoringEngine.score(metrics(30.0, 700))
        val slowSpeedFastHandshake = ScoringEngine.score(metrics(10.0, 100))
        assertEquals(Grade.A, fastSpeedSlowerHandshake.speedGrade)
        assertEquals(Grade.B, fastSpeedSlowerHandshake.latencyGrade)
        assertEquals("AB", fastSpeedSlowerHandshake.label)
        assertEquals("BA", slowSpeedFastHandshake.label)
        assertTrue(fastSpeedSlowerHandshake.score > slowSpeedFastHandshake.score)
    }

    @Test
    fun gradeLabelsCoverMatrix() {
        assertEquals("AA", ScoringEngine.score(metrics(25.0, 100)).label)
        assertEquals("AB", ScoringEngine.score(metrics(25.0, 700)).label)
        assertEquals("AC", ScoringEngine.score(metrics(25.0, 1500)).label)
        assertEquals("BB", ScoringEngine.score(metrics(10.0, 700)).label)
        assertEquals("BC", ScoringEngine.score(metrics(10.0, 1500)).label)
        assertEquals("CC", ScoringEngine.score(metrics(3.0, 1500)).label)
    }

    @Test
    fun excessiveLatencyOrPoorSuccessRateIsIneligible() {
        val tooSlow = ScoringEngine.score(metrics(80.0, 2500))
        assertFalse(tooSlow.eligible)
        assertEquals(Grade.D, tooSlow.latencyGrade)
        assertEquals(0.0, tooSlow.score, 0.001)

        val unreliable = ScoringEngine.score(metrics(30.0, 200, successes = 1, failures = 2))
        assertFalse(unreliable.eligible)
        assertTrue(unreliable.reason.contains("success rate"))
    }

    @Test
    fun higherSpeedWithinSameGradeScoresHigher() {
        val twentyFive = ScoringEngine.score(metrics(25.0, 100))
        val hundred = ScoringEngine.score(metrics(100.0, 100))
        assertEquals("AA", twentyFive.label)
        assertEquals("AA", hundred.label)
        assertTrue(hundred.score > twentyFive.score)
    }

    @Test
    fun failurePenaltyLowersScore() {
        val clean = ScoringEngine.score(metrics(30.0, 200, 4, 0))
        val almost = ScoringEngine.score(metrics(30.0, 200, 4, 1))
        assertTrue(almost.score < clean.score)
        assertTrue(almost.eligible)
    }

    @Test
    fun selectorUsesHysteresisAndHealthOverride() {
        val config = ScoringConfig(switchMargin = 5.0)
        val current = ScoringEngine.score(metrics(12.0, 200), config) // B,A => 76
        val smallImprove = ScoringEngine.score(metrics(13.0, 200), config) // still B,A
        val bigImprove = ScoringEngine.score(metrics(22.0, 200), config) // A,A => 100

        assertFalse(NodeSelector.decide(current, smallImprove, currentHealthy = true, config = config).switchToCandidate)
        assertTrue(NodeSelector.decide(current, bigImprove, currentHealthy = true, config = config).switchToCandidate)
        assertTrue(NodeSelector.decide(current, smallImprove, currentHealthy = false, config = config).switchToCandidate)
        assertFalse(NodeSelector.decide(current, ScoringEngine.score(metrics(30.0, 3000)), true, config).switchToCandidate)
    }

    @Test
    fun rankPicksBestEligible() {
        val scores = listOf(
            ScoringEngine.score(metrics(3.0, 100)),
            ScoringEngine.score(metrics(30.0, 700)),
            ScoringEngine.score(metrics(10.0, 3000)), // ineligible
        )
        val best = ScoringEngine.pickBest(scores)
        assertNotNull(best)
        assertEquals("AB", best!!.label)
        assertEquals(listOf("AB", "CA", "BD"), ScoringEngine.rank(scores).map { it.label })
    }
}
