package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool

/** Result of pruning a pool down to the best currently usable nodes. */
data class CuratedPool(
    val pool: CandidatePool,
    val keptKeys: Set<String>,
    val droppedCount: Int,
)

/**
 * Keeps only the best eligible nodes after each refresh so unusable or slow nodes drop out of
 * the persisted pool. The active and manually locked nodes are kept only when they also passed
 * the current test, preventing a dead manual lock from surviving indefinitely.
 */
object NodePoolCurator {
    const val DEFAULT_MAX_BEST = 8

    fun curate(
        pool: CandidatePool,
        rankedEligibleKeys: List<String>,
        pinnedEligibleKeys: Set<String> = emptySet(),
        maxBest: Int = DEFAULT_MAX_BEST,
    ): CuratedPool {
        val nodeByKey = pool.nodes.associateBy { it.uniqueKey() }
        val ranked = rankedEligibleKeys.filter { it in nodeByKey }.distinct()
        val eligibleSet = ranked.toSet()
        val keep = LinkedHashSet<String>()
        ranked.take(maxBest.coerceAtLeast(1)).forEach(keep::add)
        pinnedEligibleKeys.filter { it in eligibleSet }.forEach(keep::add)
        val nodes = keep.mapNotNull { nodeByKey[it] }
        return CuratedPool(
            pool = pool.copy(nodes = nodes),
            keptKeys = keep,
            droppedCount = pool.nodes.size - nodes.size,
        )
    }
}
