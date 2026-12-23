package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ClashSubscription
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.model.UserAgentMode
import com.vapk.core.parser.ClashYamlParser
import java.time.Instant

interface SubscriptionFetcher {
    /** Returns the subscription body for the URL. Implementations should honour User-Agent/headers. */
    fun fetch(url: String, headers: Map<String, String>): String
}

data class RefreshResult(
    val pool: CandidatePool,
    val attempts: Int,
    val failures: List<String>,
    val snapshots: List<ClashSubscription>,
)

/**
 * Collects several subscription refreshes, merges them and removes duplicate nodes.
 */
object SubscriptionMerger {
    fun merge(snapshots: List<ClashSubscription>): CandidatePool {
        val unique = LinkedHashMap<String, ProxyNode>()
        var duplicates = 0
        val warnings = ArrayList<String>()
        snapshots.forEachIndexed { index, snapshot ->
            snapshot.warnings.forEach { warnings.add("refresh #${index + 1}: $it") }
            snapshot.nodes.forEach { node ->
                val key = node.uniqueKey()
                if (unique.containsKey(key)) duplicates++ else unique[key] = node
            }
        }
        val bestGroups = snapshots.maxByOrNull { it.groups.size }?.groups.orEmpty()
        val bestRules = selectRules(snapshots)
        return CandidatePool(
            nodes = unique.values.toList(),
            groups = bestGroups,
            rules = bestRules,
            duplicatesRemoved = duplicates,
            warnings = warnings,
        )
    }

    private fun selectRules(snapshots: List<ClashSubscription>): List<RoutingRule> {
        val withRules = snapshots.filter { it.rules.isNotEmpty() }
        if (withRules.isEmpty()) return emptyList()
        // Prefer the richest rule set. If equal, keep the most recent snapshot's rules.
        return withRules.maxWithOrNull(compareBy<ClashSubscription> { it.rules.size }
            .thenBy { snapshots.indexOf(it) })?.rules.orEmpty()
    }
}

/**
 * Loads a subscription using a configurable number of refreshes (default 3), then merges and
 * de-duplicates the results. Partial failures are tolerated if at least one refresh succeeded.
 */
class SubscriptionRefreshService(
    private val fetcher: SubscriptionFetcher,
    private val parser: ClashYamlParser = ClashYamlParser(),
    private val clock: () -> Long = { Instant.now().toEpochMilli() },
) {
    fun refresh(config: SubscriptionConfig, attempts: Int = config.effectiveRefreshCount()): RefreshResult {
        val count = attempts.coerceIn(SubscriptionConfig.MIN_REFRESH_COUNT, SubscriptionConfig.MAX_REFRESH_COUNT)
        val snapshots = ArrayList<ClashSubscription>()
        val failures = ArrayList<String>()
        val ua = resolveUserAgent(config)
        for (i in 1..count) {
            val headers = linkedMapOf(
                "User-Agent" to ua,
                "Accept" to "*/*",
                "Cache-Control" to "no-cache, no-store, max-age=0",
                "Pragma" to "no-cache",
                "X-Vapk-Refresh" to "$i-$count-${clock()}",
            )
            try {
                val body = fetcher.fetch(config.url, headers)
                snapshots.add(parser.parse(body))
            } catch (e: Exception) {
                failures.add("refresh #$i failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        if (snapshots.isEmpty()) {
            throw SubscriptionRefreshException("All $count subscription refreshes failed: ${failures.joinToString("; ")}")
        }
        val pool = SubscriptionMerger.merge(snapshots)
        if (pool.nodes.isEmpty()) {
            throw SubscriptionRefreshException("Subscription returned no usable nodes")
        }
        return RefreshResult(pool, count, failures, snapshots)
    }

    private fun resolveUserAgent(config: SubscriptionConfig): String = when (config.userAgentMode) {
        UserAgentMode.AUTO, UserAgentMode.MIHOMO -> SubscriptionConfig.DEFAULT_CLASH_USER_AGENT
        UserAgentMode.CUSTOM -> config.customUserAgent?.takeIf { it.isNotBlank() }
            ?: SubscriptionConfig.DEFAULT_CLASH_USER_AGENT
    }
}

class SubscriptionRefreshException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Protects quota-limited subscriptions from excessive refreshes and speed-test traffic.
 */
object QuotaGuard {
    fun effectiveRefreshCount(config: SubscriptionConfig, hasCachedNodes: Boolean, now: Long, lastUpdatedAt: Long?): Int {
        if (!config.quotaLimited) return config.effectiveRefreshCount()
        if (!hasCachedNodes) return config.effectiveRefreshCount()
        val intervalMs = config.updateIntervalHours.coerceAtLeast(1) * 3_600_000L
        // While cached nodes are still fresh, perform only one lightweight refresh to conserve quota.
        if (lastUpdatedAt != null && now - lastUpdatedAt < intervalMs) return 1
        return config.effectiveRefreshCount()
    }

    fun canRunSpeedTest(config: SubscriptionConfig, usedBytesToday: Long, plannedBytes: Long): Boolean {
        // Daily speed-test budget is a quota-protection feature; normal subscriptions should
        // still be fully tested even when a large refreshed pool exceeds the default budget.
        if (!config.quotaLimited) return true
        if (usedBytesToday + plannedBytes <= 0) return true
        val budget = config.dailyTestBudgetMb.coerceAtLeast(0).toLong() * 1024L * 1024L
        if (budget == 0L) return false
        return usedBytesToday + plannedBytes <= budget
    }
}
