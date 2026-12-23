package com.vapk.core.startup

import com.vapk.core.model.ProxyNode

/**
 * Cached information used for the TV cold-start fast path. This is intentionally independent of
 * the live probe pipeline: startup must be able to select a node using only persisted data.
 */
data class CachedNodeEntry(
    val nodeKey: String,
    val nodeName: String = "",
    val eligible: Boolean = false,
    val stable: Boolean = false,
    val score: Double = 0.0,
    val speedMbps: Double = 0.0,
    val latencyMs: Long = Long.MAX_VALUE,
    val lastSuccessAt: Long = 0L,
)

data class StartupPlan(
    val primaryKey: String?,
    val fallbackKeys: List<String>,
    val reason: String,
)

/**
 * Picks the first node to dial immediately on TV startup and an ordered fallback list.
 *
 * Priority:
 *  1. explicit manual lock (if still exists in cached pool);
 *  2. last known good node (lastGoodKey);
 *  3. cached best eligible/stable node;
 *  4. any cached node.
 * No network I/O is performed here.
 */
object StartupPlanner {
    fun plan(
        nodes: List<ProxyNode>,
        history: List<CachedNodeEntry>,
        lastGoodKey: String?,
        manualKey: String? = null,
    ): StartupPlan {
        if (nodes.isEmpty()) return StartupPlan(null, emptyList(), "empty cached node pool")
        val validKeys = nodes.map { it.uniqueKey() }.toSet()
        val byKey = history.filter { it.nodeKey in validKeys }.associateBy { it.nodeKey }

        fun rank(entry: CachedNodeEntry?): List<Any> = listOf(
            entry?.stable == true,
            entry?.eligible == true,
            entry?.score ?: -1.0,
            entry?.speedMbps ?: 0.0,
            -(entry?.latencyMs ?: Long.MAX_VALUE),
            entry?.lastSuccessAt ?: 0L,
        )

        val primaryKey: String? = when {
            manualKey != null && manualKey in validKeys -> manualKey
            lastGoodKey != null && lastGoodKey in validKeys -> lastGoodKey
            else -> nodes.map { it.uniqueKey() }
                .maxByOrNull { key -> compareRank(rank(byKey[key])) }
        }
        if (primaryKey == null) return StartupPlan(null, emptyList(), "no selectable cached node")

        val reason = when {
            manualKey == primaryKey -> "manual locked node"
            lastGoodKey == primaryKey -> "last good node from cache"
            byKey[primaryKey]?.eligible == true -> "best cached eligible node"
            else -> "first cached node (no verified score yet)"
        }

        val fallbacks = nodes.map { it.uniqueKey() }
            .filter { it != primaryKey }
            .sortedWith(compareByDescending<String> { byKey[it]?.stable == true }
                .thenByDescending { byKey[it]?.eligible == true }
                .thenByDescending { byKey[it]?.score ?: -1.0 }
                .thenByDescending { byKey[it]?.speedMbps ?: 0.0 }
                .thenBy { byKey[it]?.latencyMs ?: Long.MAX_VALUE })
        return StartupPlan(primaryKey, fallbacks, reason)
    }

    /** Returns the next untried fallback key, or null when all cached candidates were tried. */
    fun nextFallback(plan: StartupPlan, triedKeys: Set<String>): String? =
        plan.fallbackKeys.firstOrNull { it !in triedKeys && it != plan.primaryKey }

    private fun compareRank(rank: List<Any>): Double {
        // Convert the tuple to a single comparable numeric value so maxByOrNull works reliably
        // across Kotlin versions.
        val stable = if (rank[0] as Boolean) 1.0 else 0.0
        val eligible = if (rank[1] as Boolean) 1.0 else 0.0
        val score = (rank[2] as Double).coerceAtLeast(0.0)
        val speed = (rank[3] as Double).coerceAtLeast(0.0)
        val latency = (rank[4] as Long).coerceAtLeast(-2_000_000L)
        val success = (rank[5] as Long).coerceAtLeast(0L)
        return stable * 1_000_000_000.0 +
            eligible * 100_000_000.0 +
            score * 1_000_000.0 +
            speed * 1_000.0 +
            latency + success / 1_000_000_000_000.0
    }
}
