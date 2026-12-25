package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord

data class PoolDemotionResult(
    val pool: CandidatePool?,
    val scores: List<NodeScoreRecord>,
)

/**
 * Removes nodes that failed a live health check from the curated pool and marks their scores
 * ineligible. Shared by Android VpnService and Windows controller failover.
 */
object NodePoolMaintenance {
    const val DEFAULT_FAILURE_REASON = "健康检查失败，已移出优选池"

    fun demoteNodes(
        pool: CandidatePool?,
        scores: List<NodeScoreRecord>,
        failedKeys: Set<String>,
        now: Long,
        reason: String = DEFAULT_FAILURE_REASON,
    ): PoolDemotionResult {
        if (failedKeys.isEmpty()) return PoolDemotionResult(pool, scores)
        val updatedScores = if (scores.isEmpty()) {
            scores
        } else {
            scores.map { s ->
                if (s.nodeKey in failedKeys) {
                    s.copy(eligible = false, score = 0.0, stable = false, reason = reason, timestamp = now)
                } else {
                    s
                }
            }
        }
        val updatedPool = if (pool == null) {
            null
        } else {
            val remaining = pool.nodes.filterNot { it.uniqueKey() in failedKeys }
            if (remaining.isNotEmpty() && remaining.size != pool.nodes.size) {
                pool.copy(nodes = remaining)
            } else {
                pool
            }
        }
        return PoolDemotionResult(updatedPool, updatedScores)
    }
}
