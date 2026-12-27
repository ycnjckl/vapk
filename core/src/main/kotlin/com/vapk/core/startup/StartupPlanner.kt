package com.vapk.core.startup

import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.scheduler.NodeCandidateState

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
    val rankingSpeedMbps: Double = 0.0,
    val qualityUsable: Boolean = false,
    val degradedUsable: Boolean = false,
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
    /**
     * Shared mapping used by Android and Windows cold-start code: legacy score fields provide
     * absolute history while the persisted scheduler candidate supplies relative ranking/quality.
     */
    fun cachedEntries(
        scores: List<NodeScoreRecord>,
        candidates: Map<String, NodeCandidateState> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<CachedNodeEntry> = scores.map { s ->
        val c = candidates[s.nodeKey]
        val freshRoutine = c?.validSamples?.any {
            it.testKind == com.vapk.core.scheduler.SampleKind.ROUTINE && it.validSample &&
                nowMs - it.timestampMs in 0..com.vapk.core.config.AppDefaults.NODE_SAMPLE_TTL_MS
        } == true
        val admissionOk = c != null && c.quarantineUntilMs == 0L && freshRoutine
        CachedNodeEntry(
            nodeKey = s.nodeKey,
            nodeName = s.nodeName,
            eligible = s.eligible,
            stable = s.stable,
            score = s.score,
            speedMbps = s.speedMbps,
            latencyMs = if (s.latencyMs > 0) s.latencyMs else Long.MAX_VALUE,
            lastSuccessAt = s.timestamp,
            rankingSpeedMbps = c?.rankingSpeedMbps?.takeIf { it > 0.0 } ?: s.speedMbps,
            qualityUsable = admissionOk && c!!.qualityUsable,
            degradedUsable = admissionOk && c!!.degradedUsable,
        )
    }

    fun plan(
        nodes: List<ProxyNode>,
        history: List<CachedNodeEntry>,
        lastGoodKey: String?,
        manualKey: String? = null,
    ): StartupPlan {
        if (nodes.isEmpty()) return StartupPlan(null, emptyList(), "empty cached node pool")
        val validKeys = nodes.map { it.uniqueKey() }.toSet()
        val byKey = history.filter { it.nodeKey in validKeys }.associateBy { it.nodeKey }

        fun qualityLevel(entry: CachedNodeEntry?): Int = when {
            entry == null -> -1
            entry.qualityUsable -> 3
            entry.degradedUsable -> 2
            entry.eligible -> 1
            else -> 0
        }

        fun rankingSpeed(entry: CachedNodeEntry?): Double = when {
            entry == null -> 0.0
            entry.rankingSpeedMbps > 0.0 -> entry.rankingSpeedMbps
            else -> entry.speedMbps
        }

        val comparator = Comparator<CachedNodeEntry?> { a, b ->
            var cmp = qualityLevel(a).compareTo(qualityLevel(b))
            if (cmp != 0) return@Comparator cmp
            cmp = rankingSpeed(a).compareTo(rankingSpeed(b))
            if (cmp != 0) return@Comparator cmp
            cmp = (a?.score ?: -1.0).compareTo(b?.score ?: -1.0)
            if (cmp != 0) return@Comparator cmp
            cmp = (a?.stable == true).compareTo(b?.stable == true)
            if (cmp != 0) return@Comparator cmp
            cmp = -(a?.latencyMs ?: Long.MAX_VALUE).compareTo(-(b?.latencyMs ?: Long.MAX_VALUE))
            if (cmp != 0) return@Comparator cmp
            (a?.lastSuccessAt ?: 0L).compareTo(b?.lastSuccessAt ?: 0L)
        }

        val primaryKey: String? = when {
            manualKey != null && manualKey in validKeys -> manualKey
            lastGoodKey != null && lastGoodKey in validKeys -> lastGoodKey
            else -> nodes.map { it.uniqueKey() }
                .maxWithOrNull { left, right -> comparator.compare(byKey[left], byKey[right]) }
        }
        if (primaryKey == null) return StartupPlan(null, emptyList(), "no selectable cached node")

        val reason = when {
            manualKey == primaryKey -> "manual locked node"
            lastGoodKey == primaryKey -> "last good node from cache"
            byKey[primaryKey]?.qualityUsable == true -> "best cached quality node"
            byKey[primaryKey]?.degradedUsable == true -> "best cached degraded-mode node"
            byKey[primaryKey]?.eligible == true -> "best cached eligible node"
            else -> "first cached node (no verified score yet)"
        }

        // The persisted curated pool is already ordered best-first by the last refresh. Keep that
        // order for failover so cold-start fallback walks #2, #3, ... instead of re-sorting by an
        // older score snapshot that may disagree with the current pool order.
        val fallbacks = nodes.map { it.uniqueKey() }.filter { it != primaryKey }
        return StartupPlan(primaryKey, fallbacks, reason)
    }

    /** Returns the next untried fallback key, or null when all cached candidates were tried. */
    fun nextFallback(plan: StartupPlan, triedKeys: Set<String>): String? =
        plan.fallbackKeys.firstOrNull { it !in triedKeys && it != plan.primaryKey }

}
