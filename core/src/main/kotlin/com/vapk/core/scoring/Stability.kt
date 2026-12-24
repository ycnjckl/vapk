package com.vapk.core.scoring

import com.vapk.core.model.NodeScore
import kotlin.math.max

data class ProbeRound(
    val latencyMs: Long,
    val speedMbps: Double,
    val success: Boolean = true,
)

data class StabilityConfig(
    val minRounds: Int = 2,
    // Allow one transient timeout among three probe rounds while still rejecting flaky nodes.
    val minSuccessRate: Double = 0.60,
    val maxLatencyMs: Long = 2000,
    val maxLatencyJitterRatio: Double = 0.80,
    // Worker/proxy throughput naturally fluctuates; reject only clearly unstable throughput.
    val minSpeedRetention: Double = 0.40,
)

data class StabilityResult(
    val rounds: Int,
    val successfulRounds: Int,
    val successRate: Double,
    val medianLatencyMs: Long,
    val medianSpeedMbps: Double,
    val latencyJitterRatio: Double,
    val speedRetention: Double,
    val stable: Boolean,
    val stabilityScore: Double,
    val reason: String,
)

/**
 * Evaluates multi-round probe evidence. A fast single sample is not enough to be considered stable.
 */
object StabilityEvaluator {
    fun evaluate(rounds: List<ProbeRound>, config: StabilityConfig = StabilityConfig()): StabilityResult {
        val successful = rounds.filter { it.success && it.latencyMs > 0 && it.speedMbps > 0.0 }
        val successRate = if (rounds.isEmpty()) 0.0 else successful.size.toDouble() / rounds.size
        if (successful.isEmpty()) {
            return StabilityResult(
                rounds = rounds.size,
                successfulRounds = 0,
                successRate = 0.0,
                medianLatencyMs = Long.MAX_VALUE,
                medianSpeedMbps = 0.0,
                latencyJitterRatio = 1.0,
                speedRetention = 0.0,
                stable = false,
                stabilityScore = 0.0,
                reason = "no successful probe rounds",
            )
        }
        val latencies = successful.map { it.latencyMs }.sorted()
        val speeds = successful.map { it.speedMbps }.sorted()
        val medianLatency = latencies[latencies.size / 2]
        val medianSpeed = speeds[speeds.size / 2]
        val maxLatency = latencies.last()
        val minLatency = latencies.first()
        val maxSpeed = speeds.last()
        val minSpeed = speeds.first()
        val latencyJitterRatio = (maxLatency - minLatency).toDouble() / max(1L, medianLatency).toDouble()
        val speedRetention = if (maxSpeed <= 0.0) 0.0 else minSpeed / maxSpeed

        val reasons = ArrayList<String>()
        if (rounds.size < config.minRounds) reasons.add("not enough probe rounds")
        if (successRate < config.minSuccessRate) reasons.add("success rate below minimum")
        if (medianLatency > config.maxLatencyMs) reasons.add("median latency exceeds limit")
        if (latencyJitterRatio > config.maxLatencyJitterRatio) reasons.add("latency jitter too high")
        if (speedRetention < config.minSpeedRetention) reasons.add("throughput unstable")
        val stable = reasons.isEmpty()
        val score = 100.0 * (
            0.55 * successRate.coerceIn(0.0, 1.0) +
                0.20 * (1.0 - latencyJitterRatio.coerceIn(0.0, 1.0)) +
                0.25 * speedRetention.coerceIn(0.0, 1.0)
            )
        return StabilityResult(
            rounds = rounds.size,
            successfulRounds = successful.size,
            successRate = successRate,
            medianLatencyMs = medianLatency,
            medianSpeedMbps = medianSpeed,
            latencyJitterRatio = latencyJitterRatio,
            speedRetention = speedRetention,
            stable = stable,
            stabilityScore = score.coerceIn(0.0, 100.0),
            reason = reasons.joinToString("; ").ifEmpty { "ok" },
        )
    }
}

/**
 * Chooses which nodes deserve additional stability rounds after the first broad pass.
 * Always includes the active node (to detect degradation) and the highest-scoring eligible nodes.
 */
object StabilityPlanner {
    fun selectForStability(
        scores: List<Pair<String, NodeScore>>,
        currentKey: String?,
        topN: Int = 3,
    ): List<String> {
        val topEligible = scores.filter { it.second.eligible }
            .sortedWith(compareByDescending<Pair<String, NodeScore>> { it.second.score }
                .thenByDescending { it.second.speedMbps }
                .thenBy { it.second.latencyMs })
            .map { it.first }
        val order = ArrayList<String>()
        if (currentKey != null) order.add(currentKey)
        topEligible.forEach { if (!order.contains(it)) order.add(it) }
        return order.take(max(1, topN))
    }
}
