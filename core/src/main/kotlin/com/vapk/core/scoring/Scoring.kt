package com.vapk.core.scoring

import com.vapk.core.model.Grade
import com.vapk.core.model.NodeScore
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ScoringConfig

/**
 * Scores nodes with sustained download speed as the primary factor.
 *
 * Latency only acts as a graded modifier while within an acceptable range; excessive latency or
 * failed measurements make a node ineligible regardless of raw throughput.
 *
 * Absolute score/grade semantics are intentionally unchanged for history/UI compatibility. Relative
 * Top 8 scheduling is decoupled from [NodeScore.eligible] and uses valid sample / quality /
 * rankingSpeed rules in `core.scheduler`; this engine remains the absolute reference only.
 */
object ScoringEngine {

    fun score(metrics: NodeTestMetrics, config: ScoringConfig = ScoringConfig()): NodeScore {
        val speed = metrics.speedMbps
        val latency = metrics.latencyMs
        val successRate = metrics.successRate

        val speedGrade = when {
            speed >= config.speedAMbps -> Grade.A
            speed >= config.speedBMbps -> Grade.B
            speed >= config.speedCMbps -> Grade.C
            else -> Grade.D
        }
        val latencyGrade = when {
            latency <= 0 -> Grade.D
            latency <= config.latencyAms -> Grade.A
            latency <= config.latencyBms -> Grade.B
            latency <= config.latencyCms -> Grade.C
            else -> Grade.D
        }

        val reasons = ArrayList<String>()
        if (metrics.downloadBytes <= 0 || metrics.downloadDurationMs <= 0) {
            reasons.add("no download sample")
        }
        if (speedGrade == Grade.D) reasons.add("speed below minimum")
        if (latencyGrade == Grade.D) reasons.add("latency exceeds limit or missing")
        if (successRate < config.minSuccessRate) reasons.add("success rate below minimum")

        val eligible = reasons.isEmpty()
        val speedPoints = speedPoints(speed, speedGrade, config)
        val latencyPoints = points(latencyGrade, speed = false)
        val weightSum = config.speedWeight + config.latencyWeight
        val base = if (weightSum <= 0.0) 0.0
        else (speedPoints * config.speedWeight + latencyPoints * config.latencyWeight) / weightSum
        val penalty = (1.0 - successRate.coerceIn(0.0, 1.0)) * config.failurePenalty
        val finalScore = if (eligible) (base - penalty).coerceIn(0.0, 100.0) else 0.0

        return NodeScore(
            speedMbps = speed,
            latencyMs = latency,
            successRate = successRate,
            speedGrade = speedGrade,
            latencyGrade = latencyGrade,
            score = finalScore,
            eligible = eligible,
            reason = reasons.joinToString("; ").ifEmpty { "ok" },
        )
    }

    private fun points(grade: Grade, speed: Boolean): Double = when (grade) {
        Grade.A -> 100.0
        Grade.B -> if (speed) 70.0 else 75.0
        Grade.C -> if (speed) 40.0 else 45.0
        Grade.D -> 0.0
    }

    /**
     * Continuous speed points prevent all "fast enough" nodes (>= speedA) from receiving the same
     * score: e.g. 25 Mbps and 100 Mbps remain distinguishable while still staying in grade A.
     */
    private fun speedPoints(speedMbps: Double, grade: Grade, config: ScoringConfig): Double = when (grade) {
        Grade.A -> {
            val targetTop = kotlin.math.max(config.speedAMbps * 5.0, config.speedAMbps + 1.0)
            val fraction = ((speedMbps - config.speedAMbps) / (targetTop - config.speedAMbps)).coerceIn(0.0, 1.0)
            75.0 + 25.0 * fraction
        }
        Grade.B -> {
            val span = (config.speedAMbps - config.speedBMbps).coerceAtLeast(0.001)
            50.0 + 25.0 * ((speedMbps - config.speedBMbps) / span).coerceIn(0.0, 1.0)
        }
        Grade.C -> {
            val span = (config.speedBMbps - config.speedCMbps).coerceAtLeast(0.001)
            20.0 + 30.0 * ((speedMbps - config.speedCMbps) / span).coerceIn(0.0, 1.0)
        }
        Grade.D -> {
            val span = config.speedCMbps.coerceAtLeast(0.001)
            20.0 * (speedMbps / span).coerceIn(0.0, 1.0)
        }
    }

    fun rank(scores: List<NodeScore>): List<NodeScore> = scores.sortedWith(
        compareByDescending<NodeScore> { it.eligible }
            .thenByDescending { it.score }
            .thenByDescending { it.speedMbps }
            .thenBy { it.latencyMs }
    )

    fun pickBest(scores: List<NodeScore>): NodeScore? = rank(scores).firstOrNull { it.eligible }
}

data class SelectionDecision(
    val switchToCandidate: Boolean,
    val reason: String,
)

/**
 * Decides whether to promote a candidate over the active node. A hysteresis margin prevents
 * flapping between similarly-scored nodes, while a failed active node is replaced immediately.
 */
object NodeSelector {
    fun decide(
        current: NodeScore?,
        candidate: NodeScore,
        currentHealthy: Boolean,
        config: ScoringConfig = ScoringConfig(),
    ): SelectionDecision {
        if (!candidate.eligible) {
            return SelectionDecision(false, "candidate ineligible: ${candidate.reason}")
        }
        if (current == null) {
            return SelectionDecision(true, "no active node")
        }
        if (!currentHealthy || !current.eligible) {
            return SelectionDecision(true, "active node unhealthy")
        }
        val threshold = current.score + config.switchMargin
        return if (candidate.score >= threshold) {
            SelectionDecision(true, "candidate ${candidate.label} ${fmt(candidate.score)} >= ${fmt(threshold)}")
        } else {
            SelectionDecision(false, "improvement below hysteresis margin ${fmt(config.switchMargin)}")
        }
    }

    /**
     * TV background switch rule: the candidate must be proven stable by multi-round probing,
     * and the active node is replaced immediately when it is unhealthy or unstable.
     */
    fun decideWithStability(
        current: NodeScore?,
        candidate: NodeScore,
        currentHealthy: Boolean,
        currentStable: Boolean,
        candidateStable: Boolean,
        config: ScoringConfig = ScoringConfig(),
    ): SelectionDecision {
        if (!candidate.eligible) {
            return SelectionDecision(false, "candidate ineligible: ${candidate.reason}")
        }
        // Never keep an unhealthy/ineligible active node when any eligible candidate exists. This
        // is the only case where an unproven candidate can be promoted; otherwise stability is
        // required to avoid flapping between fast but bursty nodes.
        if (current == null || !currentHealthy || !current.eligible) {
            return SelectionDecision(true, "active node unhealthy; switching to best eligible candidate")
        }
        if (!candidateStable) {
            // Stability is normally required before replacing a stable active node. However a
            // transient stability miss must not permanently block a node that is clearly much
            // faster and still above the normal switching margin.
            if (current != null && currentHealthy && current.eligible && currentStable) {
                val speedRatio = if (current.speedMbps > 0.0) candidate.speedMbps / current.speedMbps else 0.0
                if (speedRatio >= 1.20 && candidate.score >= current.score + config.switchMargin) {
                    return SelectionDecision(
                        true,
                        "candidate not marked stable but clearly faster (${fmt(speedRatio)}x) and above switch margin",
                    )
                }
            }
            return SelectionDecision(false, "candidate not proven stable")
        }
        if (!currentStable) {
            return SelectionDecision(true, "active node unstable; switching to stable candidate")
        }
        return decide(current, candidate, currentHealthy = true, config = config)
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)
}
