package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyNode

/** Minimal historical score snapshot used when deciding which old nodes to re-test. */
data class HistoricalNodeScore(
    val nodeKey: String,
    val eligible: Boolean,
    val stable: Boolean = false,
    val score: Double = 0.0,
    val speedMbps: Double = 0.0,
    val latencyMs: Long = Long.MAX_VALUE,
    val timestamp: Long = 0L,
)

/**
 * Keeps a small set of previously successful nodes across subscription refreshes so a new
 * random CF endpoint batch cannot discard faster/stable nodes from an earlier batch. Retained
 * nodes are re-tested with the new batch on every refresh and only survive while they keep
 * scoring eligible.
 */
object HistoricalNodes {
    const val DEFAULT_KEEP_N = 4

    fun select(
        cachedNodes: List<ProxyNode>,
        scores: List<HistoricalNodeScore>,
        keep: Int = DEFAULT_KEEP_N,
        pinnedKeys: Set<String> = emptySet(),
    ): List<ProxyNode> {
        if (cachedNodes.isEmpty()) return emptyList()
        val nodeByKey = cachedNodes.associateBy { it.uniqueKey() }
        val picked = LinkedHashMap<String, ProxyNode>()
        val rankedEligible = scores
            .asSequence()
            .filter { it.eligible && it.nodeKey in nodeByKey }
            .sortedWith(
                compareByDescending<HistoricalNodeScore> { it.score }
                    .thenByDescending { it.speedMbps }
                    .thenByDescending { it.stable }
                    .thenBy { it.latencyMs }
                    .thenByDescending { it.timestamp }
            )
            .map { it.nodeKey }
            .distinct()
            .take(keep.coerceAtLeast(0))
        rankedEligible.forEach { key -> nodeByKey[key]?.let { picked[key] = it } }
        // Current active / manual / last-good nodes are useful even without a prior eligible score.
        pinnedKeys.forEach { key -> nodeByKey[key]?.let { picked.putIfAbsent(key, it) } }
        return picked.values.toList()
    }

    /** Merges retained old nodes with the freshly fetched pool, de-duplicating by node key. */
    fun merge(newPool: CandidatePool, historical: List<ProxyNode>): CandidatePool {
        if (historical.isEmpty()) return newPool
        val merged = LinkedHashMap<String, ProxyNode>()
        newPool.nodes.forEach { node -> merged.putIfAbsent(node.uniqueKey(), node) }
        // Prefer the fresh subscription node's metadata when the same endpoint appears again.
        historical.forEach { node -> merged.putIfAbsent(node.uniqueKey(), node) }
        if (merged.size == newPool.nodes.size) return newPool
        return newPool.copy(nodes = merged.values.toList())
    }
}
