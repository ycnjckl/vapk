package com.vapk.core.scoring

import com.vapk.core.model.Grade
import com.vapk.core.model.NodeScore
import com.vapk.core.model.ScoringConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityTest {
    @Test
    fun requiresAtLeastTwoRoundsToBeStable() {
        val one = StabilityEvaluator.evaluate(listOf(ProbeRound(200, 20.0)))
        assertFalse(one.stable)
        assertTrue(one.reason.contains("not enough"))

        val two = StabilityEvaluator.evaluate(listOf(ProbeRound(200, 20.0), ProbeRound(230, 19.0)))
        assertTrue(two.stable)
        assertTrue(two.stabilityScore > 80.0)
    }

    @Test
    fun rejectsFlakyOrHighlyVariableNodes() {
        val flaky = StabilityEvaluator.evaluate(listOf(
            ProbeRound(200, 20.0, success = true),
            ProbeRound(0, 0.0, success = false),
            ProbeRound(210, 18.0, success = true),
            ProbeRound(0, 0.0, success = false),
        ))
        assertFalse(flaky.stable)
        assertEquals(0.5, flaky.successRate, 0.001)

        val variableSpeed = StabilityEvaluator.evaluate(listOf(
            ProbeRound(200, 25.0),
            ProbeRound(210, 5.0),
        ))
        assertFalse(variableSpeed.stable)
        assertEquals(0.2, variableSpeed.speedRetention, 0.001)
        assertTrue(variableSpeed.reason.contains("throughput"))

        val jittery = StabilityEvaluator.evaluate(listOf(
            ProbeRound(100, 20.0),
            ProbeRound(900, 20.0),
        ))
        assertFalse(jittery.stable)
        assertTrue(jittery.reason.contains("jitter"))
    }

    @Test
    fun selectsCurrentNodeAndTopEligibleNodesForRetest() {
        fun score(value: Double, speed: Double, eligible: Boolean = true): NodeScore = NodeScore(
            speedMbps = speed,
            latencyMs = 200,
            successRate = 1.0,
            speedGrade = Grade.A,
            latencyGrade = Grade.A,
            score = value,
            eligible = eligible,
            reason = if (eligible) "ok" else "bad",
        )
        val scores = listOf(
            "a" to score(60.0, 10.0),
            "b" to score(95.0, 30.0),
            "c" to score(80.0, 20.0),
            "bad" to score(99.0, 50.0, eligible = false),
        )
        assertEquals(listOf("current", "b", "c"), StabilityPlanner.selectForStability(scores, "current", 3))
        assertEquals(listOf("b", "c", "a"), StabilityPlanner.selectForStability(scores, null, 3))
    }

    @Test
    fun stableSwitchRequiresCandidateStabilityAndHysteresis() {
        val config = ScoringConfig(switchMargin = 5.0)
        val current = NodeScore(12.0, 200, 1.0, Grade.B, Grade.A, 70.0, true, "ok")
        val small = NodeScore(13.0, 200, 1.0, Grade.B, Grade.A, 71.0, true, "ok")
        val big = NodeScore(35.0, 200, 1.0, Grade.A, Grade.A, 92.0, true, "ok")

        // An unstable candidate is normally rejected, but a clearly faster node (>20% faster and
        // above switch margin) may replace a stable node despite a transient stability miss.
        assertTrue(
            NodeSelector.decideWithStability(current, big, true, true, candidateStable = false, config).switchToCandidate
        )
        val slightlyFasterUnstable = NodeScore(13.0, 200, 1.0, Grade.B, Grade.A, 71.0, true, "ok")
        assertFalse(
            NodeSelector.decideWithStability(current, slightlyFasterUnstable, true, true, candidateStable = false, config).switchToCandidate
        )
        assertFalse(
            NodeSelector.decideWithStability(current, small, true, true, candidateStable = true, config).switchToCandidate
        )
        assertTrue(
            NodeSelector.decideWithStability(current, big, true, true, candidateStable = true, config).switchToCandidate
        )
        assertTrue(
            NodeSelector.decideWithStability(current, small, true, currentStable = false, candidateStable = true, config).switchToCandidate
        )
        assertTrue(
            NodeSelector.decideWithStability(current, big, currentHealthy = false, currentStable = false, candidateStable = false, config).switchToCandidate
        )
        val bad = NodeScore(0.0, 0, 0.0, Grade.D, Grade.D, 0.0, false, "bad")
        assertFalse(
            NodeSelector.decideWithStability(current, bad, currentHealthy = false, currentStable = false, candidateStable = false, config).switchToCandidate
        )
    }
}
