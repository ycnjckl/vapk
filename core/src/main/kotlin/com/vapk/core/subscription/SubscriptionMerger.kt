package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ClashSubscription
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.model.UserAgentMode
import com.vapk.core.parser.ClashYamlParser
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors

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
 * Loads a subscription using a configurable number of refreshes (default 1), then merges and
 * de-duplicates the results. Partial failures are tolerated if at least one refresh succeeded.
 * The persistent curated pool is re-tested together with each single new fetch, so repeated
 * hourly/manual rounds accumulate the best nodes without paying for 3 fetches per round.
 */
class SubscriptionRefreshService(
    private val fetcher: SubscriptionFetcher,
    private val parser: ClashYamlParser = ClashYamlParser(),
    private val clock: () -> Long = { Instant.now().toEpochMilli() },
) {
    fun refresh(
        config: SubscriptionConfig,
        attempts: Int = config.effectiveRefreshCount(),
    ): RefreshResult {
        val count = attempts.coerceIn(SubscriptionConfig.MIN_REFRESH_COUNT, SubscriptionConfig.MAX_REFRESH_COUNT)
        val ua = resolveUserAgent(config)
        if (count == 1) {
            val snapshot = try {
                parser.parse(fetcher.fetch(config.url, requestHeaders(ua, 1, 1, clock())))
            } catch (e: Exception) {
                throw SubscriptionRefreshException(
                    "All 1 subscription refreshes failed: refresh #1 failed: ${e.message ?: e.javaClass.simpleName}",
                )
            }
            val pool = SubscriptionMerger.merge(listOf(snapshot))
            if (pool.nodes.isEmpty()) throw SubscriptionRefreshException("Subscription returned no usable nodes")
            return RefreshResult(pool, 1, emptyList(), listOf(snapshot))
        }
        val snapshots = arrayOfNulls<ClashSubscription>(count)
        val failures = arrayOfNulls<String>(count)
        val fetchPool = Executors.newFixedThreadPool(minOf(count, 4)) { r ->
            Thread(r, "vapk-sub-fetch").apply { isDaemon = true }
        }
        try {
            val futures = (1..count).map { index ->
                fetchPool.submit(Callable {
                    try {
                        val body = fetcher.fetch(config.url, requestHeaders(ua, index, count, clock()))
                        snapshots[index - 1] = parser.parse(body)
                    } catch (e: Exception) {
                        failures[index - 1] = "refresh #$index failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                })
            }
            futures.forEach { runCatching { it.get() } }
        } finally {
            fetchPool.shutdownNow()
        }
        val successful = snapshots.filterNotNull()
        val failureMessages = failures.filterNotNull()
        if (successful.isEmpty()) {
            throw SubscriptionRefreshException("All $count subscription refreshes failed: ${failureMessages.joinToString("; ")}")
        }
        val pool = SubscriptionMerger.merge(successful)
        if (pool.nodes.isEmpty()) {
            throw SubscriptionRefreshException("Subscription returned no usable nodes")
        }
        return RefreshResult(pool, count, failureMessages, successful)
    }

    /**
     * Bootstrap fast path: races the configured refresh attempts in parallel and returns as soon
     * as the first attempt yields a valid snapshot. Flaky/slow providers no longer delay the
     * first usable node by the configured refresh count; a full merge runs on later refreshes.
     */
    fun refreshFastFirst(
        config: SubscriptionConfig,
        attempts: Int = config.effectiveRefreshCount(),
    ): RefreshResult {
        val count = attempts.coerceIn(SubscriptionConfig.MIN_REFRESH_COUNT, SubscriptionConfig.MAX_REFRESH_COUNT)
        if (count == 1) return refresh(config, 1)
        val ua = resolveUserAgent(config)
        val failures = ArrayList<String>()
        val fetchPool = Executors.newFixedThreadPool(minOf(count, 4)) { r ->
            Thread(r, "vapk-sub-fetch").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<ClashSubscription>(fetchPool)
        val futures = (1..count).map { index ->
            completion.submit(Callable {
                try {
                    val body = fetcher.fetch(config.url, requestHeaders(ua, index, count, clock()))
                    val snapshot = parser.parse(body)
                    if (snapshot.nodes.isEmpty()) error("subscription returned no usable nodes")
                    snapshot
                } catch (e: Exception) {
                    throw RuntimeException("refresh #$index failed: ${e.message ?: e.javaClass.simpleName}", e)
                }
            })
        }
        var snapshot: ClashSubscription? = null
        try {
            for (i in 0 until count) {
                val future = completion.take()
                try {
                    snapshot = future.get()
                } catch (e: ExecutionException) {
                    failures.add(e.cause?.message ?: "refresh failed")
                }
                if (snapshot != null) {
                    futures.forEach { it.cancel(true) }
                    break
                }
            }
        } finally {
            fetchPool.shutdownNow()
        }
        val first = snapshot ?: throw SubscriptionRefreshException(
            "All $count subscription refreshes failed: ${failures.joinToString("; ")}"
        )
        val pool = SubscriptionMerger.merge(listOf(first))
        if (pool.nodes.isEmpty()) {
            throw SubscriptionRefreshException("Subscription returned no usable nodes")
        }
        return RefreshResult(pool, 1, emptyList(), listOf(first))
    }

    private fun requestHeaders(ua: String, index: Int, count: Int, now: Long): Map<String, String> = linkedMapOf(
        "User-Agent" to ua,
        "Accept" to "*/*",
        "Cache-Control" to "no-cache, no-store, max-age=0",
        "Pragma" to "no-cache",
        "X-Vapk-Refresh" to "$index-$count-$now",
    )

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
