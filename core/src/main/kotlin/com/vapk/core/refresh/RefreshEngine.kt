package com.vapk.core.refresh

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.probe.ProbeResult
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scoring.ProbeRound
import com.vapk.core.scoring.StabilityEvaluator
import com.vapk.core.scoring.StabilityPlanner
import com.vapk.core.scoring.StabilityResult
import com.vapk.core.subscription.HistoricalNodeScore
import com.vapk.core.subscription.HistoricalNodes
import com.vapk.core.subscription.HttpSubscriptionFetcher
import com.vapk.core.subscription.NodeCatalog
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.NodePoolCurator
import com.vapk.core.subscription.QuotaGuard
import com.vapk.core.subscription.SubscriptionRefreshService
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Platform-neutral snapshot of the user's probe/selection settings for one refresh round. */
data class RefreshPreferences(
    val autoSelect: Boolean,
    val refreshIntervalMinutes: Int = AppDefaults.REFRESH_INTERVAL_MINUTES,
    val testConcurrency: Int = AppDefaults.TEST_CONCURRENCY,
    val speedTestBytes: Int = AppDefaults.SPEED_TEST_BYTES,
    val latencyTestUrl: String = AppDefaults.LATENCY_TEST_URL,
    val speedTestUrl: String = AppDefaults.SPEED_TEST_URL,
    // Scheduler probe parameters are filled from SchedulerPolicy by the coordinator so custom
    // policies/tests are not silently overridden by hardcoded AppDefaults constants.
    val latencySlotTimeoutMs: Long = AppDefaults.LATENCY_SLOT_TIMEOUT_MS,
    val routineSampleBytes: Long = AppDefaults.ROUTINE_SAMPLE_BYTES,
    val routineTimeoutMs: Long = AppDefaults.ROUTINE_TIMEOUT_MS,
    val routineRetryTimeoutMs: Long = AppDefaults.ROUTINE_RETRY_TIMEOUT_MS,
    val confirmSampleBytes: Long = AppDefaults.CONFIRM_SAMPLE_BYTES,
    val confirmTimeoutMs: Long = AppDefaults.CONFIRM_TIMEOUT_MS,
    val deepSampleBytes: Long = AppDefaults.DEEP_SAMPLE_BYTES,
    val deepSampleTimeoutMs: Long = AppDefaults.DEEP_SAMPLE_TIMEOUT_MS,
)

/** Another profile's pool/scores (or legacy/catalog) used to seed a brand-new network profile. */
data class SeedSnapshot(
    val pool: CandidatePool,
    val scores: List<NodeScoreRecord> = emptyList(),
    val sourceProfileId: String? = null,
    val sourceType: String = "other_profile",
    val lastUpdatedAt: Long? = null,
)

data class RefreshOutcome(
    val subscriptionId: String,
    val profileId: String = NetworkProfile.DEFAULT_PROFILE_ID,
    val nodeCount: Int,
    val duplicatesRemoved: Int,
    val tested: Int,
    val eligible: Int,
    val bestNodeKey: String?,
    val bestNodeName: String?,
    val bestLabel: String?,
    val bestSpeedMbps: Double,
    val bestLatencyMs: Long,
    val message: String,
    val error: String? = null,
    val cancelled: Boolean = false,
)

/** Persistence boundary implemented by Android AppRepository and Windows DesktopStore. */
interface RefreshStore {
    fun loadSubscription(subscriptionId: String): SubscriptionConfig?
    fun currentProfileId(): String

    /**
     * Structured resolution used by the incremental scheduler. Legacy stores default to treating
     * their string profile as resolved; Android/Windows override this with real resolver results.
     */
    fun currentProfileResolution(): ProfileResolution =
        ProfileResolution.Resolved(currentProfileId())

    fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool?
    fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool)
    fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord>
    fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>)
    fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long?
    fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?)
    fun clearProfile(subscriptionId: String, profileId: String)

    fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot?
    fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot
    fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot)

    fun getActiveSubscriptionId(): String?
    fun getManualNodeKey(subscriptionId: String): String?
    fun setManualNodeKey(subscriptionId: String, key: String?)
    /** Auto-selected node is persisted separately from the user's manual lock. */
    fun getAutoSelectedNodeKey(subscriptionId: String): String? = null
    fun setAutoSelectedNodeKey(subscriptionId: String, key: String?) {}
    fun getLastGoodNodeKey(subscriptionId: String): String?
    fun setLastGoodNodeKey(subscriptionId: String, key: String?)
    /** Read fresh selection mode after probes, so a manual toggle during refresh is respected. */
    fun loadAutoSelect(): Boolean
    fun getTestBytesUsedToday(subscriptionId: String): Long
    fun addTestBytesUsedToday(subscriptionId: String, bytes: Long)
    fun upsertSubscription(config: SubscriptionConfig)
}

/** Runtime/UI/switch boundary implemented by Android VapkRuntime/VapkVpnService and Windows Desktop. */
interface RefreshRuntime {
    fun activeNodeKey(): String?
    fun isConnectedTo(subscriptionId: String): Boolean
    fun setUpdateState(running: Boolean, status: String)

    /**
     * Rich three-line background status used by Android TV and Windows desktop:
     * current executing step, previous completed step, and scheduler/queue summary.
     * Default keeps legacy/test runtimes working through [setUpdateState].
     */
    fun updateTaskStatus(
        running: Boolean,
        current: String,
        previous: String,
        detail: String,
    ) {
        val text = if (running) current else previous.ifBlank { "空闲" }
        setUpdateState(running, text)
    }

    fun switchToNode(subscriptionId: String, profileId: String, pool: CandidatePool, nodeKey: String): Boolean
    fun updateActiveScore(profileId: String, record: NodeScoreRecord)

    /**
     * Atomically publish the active node's score together with scheduler ranking metrics and the
     * current active reference. Defaults to [updateActiveScore] so existing test/legacy runtimes
     * that only implement the score callback keep working unchanged.
     */
    fun updateActiveMetrics(
        profileId: String,
        record: NodeScoreRecord,
        rankingSpeedMbps: Double,
        rankingSampleCount: Int,
        activeRefSpeedMbps: Double?,
        activeRefMeasuredAtMs: Long,
        activeRefSource: ActiveRefSource?,
    ) {
        updateActiveScore(profileId, record)
    }

    /** Called after the early first-usable publish; Desktop uses it to start a pending connect. */
    fun onEarlyUsable(subscriptionId: String, profileId: String, nodeKey: String) {}

    /** Keep the running core's fallback pool aligned with the newly curated persistent pool. */
    fun syncActivePool(subscriptionId: String, profileId: String, pool: CandidatePool) {}
}

/** One temporary probe session over the candidate nodes. Platform decides how probes are routed. */
interface ProbeSession : Closeable {
    fun probeQuick(node: ProxyNode): ProbeResult
    fun probeSustained(node: ProxyNode): ProbeResult
    fun probeRoutine(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal? = null): ProbeResult = probeQuick(node)
    /** Bootstrap sample: one 256KB attempt with the configured bootstrap timeout, no retry. */
    fun probeRoutineBootstrap(
        node: ProxyNode,
        signal: com.vapk.core.probe.CancellationSignal? = null,
        timeoutMs: Long,
    ): ProbeResult = probeRoutine(node, signal)
    fun probeConfirm(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal? = null): ProbeResult = probeSustained(node)
    /** DEEP diagnostic sample: fixed 256KB, 10s single attempt without retry. */
    fun probeDeep(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal? = null): ProbeResult = probeRoutine(node, signal)
    fun probeLatency(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal? = null): Long = -1L
    /** Latency screen probe with an explicit per-request timeout (defaults to [probeLatency]). */
    fun probeLatencyForScreen(
        node: ProxyNode,
        signal: com.vapk.core.probe.CancellationSignal? = null,
        timeoutMs: Long,
    ): Long = probeLatency(node, signal)
    override fun close() {}
}

fun interface ProbeSessionFactory {
    fun open(nodes: List<ProxyNode>, preferences: RefreshPreferences): ProbeSession
}

private class ProfileChangedException : RuntimeException("profile changed")

/**
 * Single shared refresh pipeline: fetch/merge subscription groups, re-test historical best nodes,
 * run quick/sustained/stability probes, curate the persistent pool, select the active node and
 * request a hot switch. Platform layers only provide storage, probe transport and runtime control.
 *
 * Every profile write is explicitly bound to the [profileId] passed to [refresh]. Commit points
 * are guarded by [RefreshStore.currentProfileId]; if the network changes mid-refresh, the round
 * is cancelled and any early-published snapshot is rolled back.
 */
class RefreshEngine(
    private val store: RefreshStore,
    private val runtime: RefreshRuntime,
    private val probeFactory: ProbeSessionFactory,
    private val subscriptionServiceFactory: () -> SubscriptionRefreshService = {
        SubscriptionRefreshService(HttpSubscriptionFetcher())
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val commitLock = Any()

    fun refresh(
        subscriptionId: String,
        preferences: RefreshPreferences,
        profileId: String = NetworkProfile.DEFAULT_PROFILE_ID,
    ): RefreshOutcome {
        return try {
            doRefresh(subscriptionId, preferences, profileId)
        } catch (_: ProfileChangedException) {
            RefreshOutcome(
                subscriptionId = subscriptionId,
                profileId = profileId,
                nodeCount = 0,
                duplicatesRemoved = 0,
                tested = 0,
                eligible = 0,
                bestNodeKey = null,
                bestNodeName = null,
                bestLabel = null,
                bestSpeedMbps = 0.0,
                bestLatencyMs = -1,
                message = "网络已切换，本轮刷新已取消",
                cancelled = true,
            )
        } catch (t: Throwable) {
            RefreshOutcome(
                subscriptionId = subscriptionId,
                profileId = profileId,
                nodeCount = 0,
                duplicatesRemoved = 0,
                tested = 0,
                eligible = 0,
                bestNodeKey = null,
                bestNodeName = null,
                bestLabel = null,
                bestSpeedMbps = 0.0,
                bestLatencyMs = -1,
                message = "更新失败",
                error = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    private fun ensureCurrent(profileId: String) {
        if (store.currentProfileId() != profileId) throw ProfileChangedException()
    }

    private fun doRefresh(subscriptionId: String, preferences: RefreshPreferences, profileId: String): RefreshOutcome {
        ensureCurrent(profileId)
        val config = store.loadSubscription(subscriptionId) ?: error("订阅不存在")
        val previousPool = store.loadProfilePool(subscriptionId, profileId)
        val previousScores = store.loadProfileScores(subscriptionId, profileId)
        val previousLastUpdate = store.getProfileLastUpdate(subscriptionId, profileId)
        val previousManual = store.getManualNodeKey(subscriptionId)
        val previousLastGood = store.getLastGoodNodeKey(subscriptionId)
        val previousCatalog = store.loadNodeCatalog(subscriptionId)
        val cachedPool = previousPool
        val cachedScores = previousScores
        // An empty pool is an "attempted, no usable nodes" marker: only a missing snapshot
        // (previousPool == null) may reuse another profile's seed.
        val seed = if (previousPool == null) {
            store.loadSeedSnapshot(subscriptionId, profileId)?.takeIf { it.pool.nodes.isNotEmpty() }
        } else {
            null
        }
        val catalog = previousCatalog
        var snapshotDirty = false
        var earlyPublished = false

        fun restorePublishedSnapshot() {
            if (!snapshotDirty) return
            synchronized(commitLock) {
                if (previousPool != null) {
                    store.saveProfilePool(subscriptionId, profileId, previousPool)
                    store.saveProfileScores(subscriptionId, profileId, previousScores)
                    store.setProfileLastUpdate(subscriptionId, profileId, previousLastUpdate)
                } else {
                    // No snapshot existed before this refresh: leave an attempted empty marker
                    // (never clear back to "missing", which would reuse the dead seed forever).
                    store.saveProfilePool(
                        subscriptionId,
                        profileId,
                        CandidatePool(
                            nodes = emptyList(),
                            groups = previousCatalog.groups,
                            rules = previousCatalog.rules,
                        ),
                    )
                    store.saveProfileScores(subscriptionId, profileId, emptyList())
                    store.setProfileLastUpdate(subscriptionId, profileId, clock())
                }
                store.setManualNodeKey(subscriptionId, previousManual)
                store.setLastGoodNodeKey(subscriptionId, previousLastGood)
            }
            snapshotDirty = false
            earlyPublished = false
        }

        try {
            // No cached usable node (first install, cleared data, or all cached nodes failed):
            // publish the first working node immediately so the VPN can start, then keep testing.
            val cachedKeys = cachedPool?.nodes?.map { it.uniqueKey() }?.toSet().orEmpty()
            val hasUsableCache = cachedKeys.isNotEmpty() &&
                cachedScores.any { it.eligible && it.nodeKey in cachedKeys }
            val bootstrapFastPath = !hasUsableCache
            val attempts = QuotaGuard.effectiveRefreshCount(
                config = config,
                hasCachedNodes = !cachedPool?.nodes.isNullOrEmpty() || seed != null,
                now = clock(),
                // Subscription-level global timestamp: quota refresh-group throttling must not
                // reset just because the user entered a brand-new network profile.
                lastUpdatedAt = config.lastUpdatedAt,
            )
            runtime.setUpdateState(true, "正在刷新 ${config.name}（$attempts 组）...")
            // Always merge all configured refresh groups, even on first-install bootstrap.
            val result = subscriptionServiceFactory().refresh(config, attempts)
            val fetchedPool = result.pool

            val activeSubBefore = store.getActiveSubscriptionId()
            val runtimeActiveBefore = if (activeSubBefore == null || activeSubBefore == subscriptionId) {
                runtime.activeNodeKey()
            } else null
            val latestManual = store.getManualNodeKey(subscriptionId)
            val latestLastGood = store.getLastGoodNodeKey(subscriptionId)
            val pinnedKeys = setOfNotNull(runtimeActiveBefore, latestManual, latestLastGood)

            val historicalNodes = when {
                cachedPool != null && cachedPool.nodes.isNotEmpty() -> {
                    HistoricalNodes.select(
                        cachedNodes = cachedPool.nodes,
                        scores = cachedScores.map {
                            HistoricalNodeScore(
                                nodeKey = it.nodeKey,
                                eligible = it.eligible,
                                stable = it.stable,
                                score = it.score,
                                speedMbps = it.speedMbps,
                                latencyMs = it.latencyMs,
                                timestamp = it.timestamp,
                            )
                        },
                        keep = HistoricalNodes.DEFAULT_KEEP_N,
                        pinnedKeys = pinnedKeys,
                    )
                }
                seed != null -> {
                    val selected = HistoricalNodes.select(
                        cachedNodes = seed.pool.nodes,
                        scores = seed.scores.map {
                            HistoricalNodeScore(
                                nodeKey = it.nodeKey,
                                eligible = it.eligible,
                                stable = it.stable,
                                score = it.score,
                                speedMbps = it.speedMbps,
                                latencyMs = it.latencyMs,
                                timestamp = it.timestamp,
                            )
                        },
                        keep = HistoricalNodes.DEFAULT_KEEP_N,
                        pinnedKeys = pinnedKeys,
                    )
                    // A seed with no scores must still contribute candidates for re-testing.
                    if (selected.isEmpty()) seed.pool.nodes.take(AppDefaults.SUSTAINED_TOP_N) else selected
                }
                catalog.nodes.isNotEmpty() -> catalog.nodes.take(AppDefaults.SUSTAINED_TOP_N)
                else -> emptyList()
            }
            val pinnedFromCatalog = pinnedKeys.mapNotNull { key ->
                catalog.nodes.firstOrNull { it.uniqueKey() == key }
                    ?: cachedPool?.nodes?.firstOrNull { it.uniqueKey() == key }
                    ?: seed?.pool?.nodes?.firstOrNull { it.uniqueKey() == key }
            }
            val baseFetched = fetchedPool.copy(
                groups = if (fetchedPool.groups.isNotEmpty()) fetchedPool.groups else catalog.groups,
                rules = if (fetchedPool.rules.isNotEmpty()) fetchedPool.rules else catalog.rules,
            )
            val mergedFetched = HistoricalNodes.merge(baseFetched, historicalNodes)
            val pool = HistoricalNodes.merge(mergedFetched, pinnedFromCatalog)
            val retainedCount = pool.nodes.size - fetchedPool.nodes.size

            // Merge catalog with seed/cached legacy nodes plus the fresh subscription.
            var catalogBase = catalog
            if (cachedPool != null && cachedPool.nodes.isNotEmpty()) {
                catalogBase = NodeCatalog.merge(catalogBase, cachedPool, protectKeys = pinnedKeys)
            }
            if (seed != null) {
                catalogBase = NodeCatalog.merge(catalogBase, seed.pool, protectKeys = pinnedKeys)
            }
            val updatedCatalog = NodeCatalog.merge(catalogBase, fetchedPool, protectKeys = pinnedKeys)
            ensureCurrent(profileId)
            synchronized(commitLock) {
                ensureCurrent(profileId)
                // Catalog is long-lived: once the fresh subscription was fetched, keep its nodes
                // even if probing later fails or the profile changes mid-refresh.
                store.saveNodeCatalog(subscriptionId, updatedCatalog)
            }

            // Platform probes may perform two HTTP attempts per URL; account for both.
            val plannedBytes = (pool.nodes.size.toLong() * AppDefaults.QUICK_SPEED_BYTES +
                (AppDefaults.SUSTAINED_TOP_N.toLong() + 2L +
                    AppDefaults.STABILITY_TOP_N.toLong() * AppDefaults.STABILITY_EXTRA_ROUNDS) *
                preferences.speedTestBytes.toLong()) * 2L
            val usedBytesToday = store.getTestBytesUsedToday(subscriptionId)
            val canTest = QuotaGuard.canRunSpeedTest(config, usedBytesToday = usedBytesToday, plannedBytes = plannedBytes)
            if (!canTest) {
                val skippedNow = clock()
                ensureCurrent(profileId)
                synchronized(commitLock) {
                    ensureCurrent(profileId)
                    snapshotDirty = true
                    store.upsertSubscription(config.copy(lastUpdatedAt = skippedNow))
                    store.setProfileLastUpdate(subscriptionId, profileId, skippedNow)
                    store.saveProfilePool(subscriptionId, profileId, pool)
                    snapshotDirty = false
                }
                val manualKey = store.getManualNodeKey(subscriptionId)
                return RefreshOutcome(
                    subscriptionId = subscriptionId,
                    profileId = profileId,
                    nodeCount = pool.nodes.size,
                    duplicatesRemoved = pool.duplicatesRemoved,
                    tested = 0,
                    eligible = 0,
                    bestNodeKey = manualKey,
                    bestNodeName = pool.nodes.firstOrNull { it.uniqueKey() == manualKey }?.name,
                    bestLabel = null,
                    bestSpeedMbps = 0.0,
                    bestLatencyMs = -1,
                    message = "已刷新 ${fetchedPool.nodes.size} 个新节点" +
                        (if (retainedCount > 0) " + 保留 $retainedCount 个历史优选（共 ${pool.nodes.size} 个）" else "") +
                        "；限额保护：今日测速预算不足，未测速",
                )
            }

            val quickResults = ArrayList<ProbeResult>()
            val configuredConcurrency = preferences.testConcurrency.coerceIn(
                AppDefaults.TEST_CONCURRENCY_MIN,
                AppDefaults.SUSTAINED_PROBE_CONCURRENCY,
            )
            val sustainedConcurrency = configuredConcurrency.coerceIn(
                AppDefaults.TEST_CONCURRENCY_MIN,
                AppDefaults.SUSTAINED_PROBE_CONCURRENCY,
            )
            val stabilityConcurrency = configuredConcurrency.coerceIn(
                AppDefaults.TEST_CONCURRENCY_MIN,
                AppDefaults.STABILITY_PROBE_CONCURRENCY,
            )
            val resultByKey = LinkedHashMap<String, ProbeResult>()
            var consumedBytes = 0L
            var extraConsumedBytes = 0L

            probeFactory.open(pool.nodes, preferences).use { session ->
                // Stage 1: cheap latency + small real-download pass over every candidate.
                val quickPool = Executors.newFixedThreadPool(AppDefaults.QUICK_PROBE_CONCURRENCY) { r ->
                    Thread(r, "vapk-probe").apply { isDaemon = true }
                }
                var earlyNodeName: String? = null
                try {
                    val completion = ExecutorCompletionService<ProbeResult>(quickPool)
                    pool.nodes.forEach { node ->
                        completion.submit(Callable { session.probeQuick(node) })
                    }
                    val progress = AtomicInteger(0)
                    repeat(pool.nodes.size) {
                        val future = completion.take()
                        val r = runCatching { future.get() }.getOrNull()
                        if (r != null) {
                            quickResults.add(r)
                            resultByKey[r.node.uniqueKey()] = r
                            if (bootstrapFastPath && !earlyPublished &&
                                (r.score.eligible || isReachableProbe(r))
                            ) {
                                val publishedKey = synchronized(commitLock) {
                                    ensureCurrent(profileId)
                                    snapshotDirty = true
                                    earlyPublished = true
                                    val key = publishEarlyUsable(
                                        subscriptionId,
                                        profileId,
                                        pool,
                                        resultByKey.values.toList(),
                                        r,
                                    )
                                    ensureCurrent(profileId)
                                    runtime.onEarlyUsable(subscriptionId, profileId, key)
                                    key
                                }
                                earlyPublished = true
                                earlyNodeName = pool.nodes.firstOrNull { it.uniqueKey() == publishedKey }?.name
                                    ?: r.node.name
                            }
                        }
                        val done = progress.incrementAndGet()
                        val status = if (earlyPublished) {
                            "已找到可用节点 ${earlyNodeName ?: "首个可用节点"}，正在先启动连接；后台继续测速 $done/${pool.nodes.size}"
                        } else {
                            "快速测速节点 $done/${pool.nodes.size}（后台）"
                        }
                        runtime.setUpdateState(true, status)
                    }
                } finally {
                    quickPool.shutdownNow()
                }
                consumedBytes += quickResults.size.toLong() * AppDefaults.QUICK_SPEED_BYTES * 2L

                // Stage 2: sustained download on the shortlist so bursty nodes don't win.
                val activeSubIdStage = store.getActiveSubscriptionId()
                val runtimeKeyStage = if (activeSubIdStage == null || activeSubIdStage == subscriptionId) {
                    runtime.activeNodeKey()
                } else null
                val shortlistKeys = LinkedHashSet<String>()
                runtimeKeyStage?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
                store.getManualNodeKey(subscriptionId)
                    ?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
                quickResults.sortedWith(
                    compareByDescending<ProbeResult> { it.score.eligible }
                        .thenByDescending { it.score.score }
                        .thenByDescending { it.score.speedMbps }
                ).map { it.node.uniqueKey() }.take(AppDefaults.SUSTAINED_TOP_N).forEach(shortlistKeys::add)
                val shortlistNodes = shortlistKeys.mapNotNull { key -> pool.nodes.firstOrNull { it.uniqueKey() == key } }
                if (shortlistNodes.isNotEmpty()) {
                    val sustainedPool = Executors.newFixedThreadPool(sustainedConcurrency) { r ->
                        Thread(r, "vapk-probe-sustained").apply { isDaemon = true }
                    }
                    try {
                        val completion2 = ExecutorCompletionService<ProbeResult>(sustainedPool)
                        shortlistNodes.forEach { node ->
                            completion2.submit(Callable { session.probeSustained(node) })
                        }
                        val progress2 = AtomicInteger(0)
                        var sustainedCount = 0
                        repeat(shortlistNodes.size) {
                            val future = completion2.take()
                            val r = runCatching { future.get() }.getOrNull()
                            if (r != null) {
                                resultByKey[r.node.uniqueKey()] = r
                                sustainedCount++
                            }
                            val done = progress2.incrementAndGet()
                            runtime.setUpdateState(
                                true,
                                "持续测速 $done/${shortlistNodes.size}（${sustainedConcurrency} 路并行）",
                            )
                        }
                        consumedBytes += sustainedCount.toLong() * preferences.speedTestBytes.toLong() * 2L
                    } finally {
                        sustainedPool.shutdownNow()
                    }
                }

                val results = resultByKey.values.toList()
                store.addTestBytesUsedToday(subscriptionId, consumedBytes)

                val activeSubId = store.getActiveSubscriptionId()
                val isActiveSubscription = activeSubId == null || activeSubId == subscriptionId
                val runtimeActiveKey = if (isActiveSubscription) runtime.activeNodeKey() else null
                val initialSelectedKey = store.getManualNodeKey(subscriptionId)
                val stabilityTargets = StabilityPlanner.selectForStability(
                    scores = results.map { it.node.uniqueKey() to it.score },
                    currentKey = runtimeActiveKey ?: initialSelectedKey,
                    topN = AppDefaults.STABILITY_TOP_N,
                )
                val stabilityResults = LinkedHashMap<String, StabilityResult>()
                val stabilityTasks = ArrayList<Pair<String, ProxyNode>>()
                stabilityTargets.forEach { key ->
                    val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: return@forEach
                    repeat(AppDefaults.STABILITY_EXTRA_ROUNDS) { stabilityTasks.add(key to node) }
                }
                val extraRoundsByKey = LinkedHashMap<String, MutableList<ProbeResult>>()
                if (stabilityTasks.isNotEmpty()) {
                    val stabilityPool = Executors.newFixedThreadPool(stabilityConcurrency) { r ->
                        Thread(r, "vapk-probe-stability").apply { isDaemon = true }
                    }
                    try {
                        val completion = ExecutorCompletionService<Pair<String, ProbeResult?>>(stabilityPool)
                        stabilityTasks.forEach { (key, node) ->
                            completion.submit(Callable {
                                key to runCatching { session.probeSustained(node) }.getOrNull()
                            })
                        }
                        val progress = AtomicInteger(0)
                        repeat(stabilityTasks.size) {
                            val future = completion.take()
                            val pair = runCatching { future.get() }.getOrNull()
                            if (pair != null) {
                                val (key, r) = pair
                                if (r != null) {
                                    extraRoundsByKey.getOrPut(key) { ArrayList() }.add(r)
                                    extraConsumedBytes += preferences.speedTestBytes.toLong() * 2L
                                }
                            }
                            val done = progress.incrementAndGet()
                            runtime.setUpdateState(
                                true,
                                "稳定性复测 $done/${stabilityTasks.size}（${stabilityConcurrency} 路并行）",
                            )
                        }
                    } finally {
                        stabilityPool.shutdownNow()
                    }
                }
                for (key in stabilityTargets) {
                    val rounds = ArrayList<ProbeRound>()
                    val first = results.firstOrNull { it.node.uniqueKey() == key }
                    if (first != null) {
                        rounds.add(ProbeRound(first.metrics.latencyMs, first.metrics.speedMbps, first.score.eligible))
                    }
                    extraRoundsByKey[key]?.forEach { r ->
                        rounds.add(ProbeRound(r.metrics.latencyMs, r.metrics.speedMbps, r.score.eligible))
                    }
                    stabilityResults[key] = StabilityEvaluator.evaluate(rounds)
                }
                if (extraConsumedBytes > 0) store.addTestBytesUsedToday(subscriptionId, extraConsumedBytes)

                val sortedResults = results.sortedWith(
                    compareByDescending<ProbeResult> { it.score.eligible }
                        .thenByDescending { it.score.score }
                        .thenByDescending { it.score.speedMbps }
                        .thenBy { it.score.latencyMs }
                )
                val strictEligibleResults = sortedResults.filter { it.score.eligible }
                // Slow networks can leave every node below the strict speed C threshold
                // (2 Mbps). Keep strictly eligible nodes first, then append reachable downloads
                // as low-speed fallback so a slow-but-working node is never discarded just
                // because another node barely passed the threshold.
                val slowFallbackResults = sortedResults
                    .filter { !it.score.eligible && isReachableProbe(it) }
                    .map { r ->
                        r.copy(
                            score = r.score.copy(
                                eligible = true,
                                reason = "低速可达兜底（原：${r.score.reason}）",
                            ),
                        )
                    }
                val usableResults = strictEligibleResults + slowFallbackResults
                val fallbackUsed = slowFallbackResults.isNotEmpty()
                if (usableResults.isEmpty()) {
                    restorePublishedSnapshot()
                    ensureCurrent(profileId)
                    val manualKey = store.getManualNodeKey(subscriptionId)
                    if (!cachedPool?.nodes.isNullOrEmpty()) {
                        // Never wipe a previously working profile pool because one round failed.
                        val manualScore = cachedScores.firstOrNull { it.nodeKey == manualKey }
                        return RefreshOutcome(
                            subscriptionId = subscriptionId,
                            profileId = profileId,
                            nodeCount = cachedPool.nodes.size,
                            duplicatesRemoved = fetchedPool.duplicatesRemoved,
                            tested = sortedResults.size,
                            eligible = 0,
                            bestNodeKey = manualKey,
                            bestNodeName = cachedPool.nodes.firstOrNull { it.uniqueKey() == manualKey }?.name,
                            bestLabel = manualScore?.label,
                            bestSpeedMbps = manualScore?.speedMbps ?: 0.0,
                            bestLatencyMs = manualScore?.latencyMs ?: -1,
                            message = "本轮测速无可用节点，已保留原节点池（${cachedPool.nodes.size} 个）；请稍后重试",
                        )
                    }
                    // No previous pool for this profile: persist an empty marker so the next
                    // startup does not keep reusing a dead seed forever.
                    val failedAt = clock()
                    ensureCurrent(profileId)
                    synchronized(commitLock) {
                        ensureCurrent(profileId)
                        snapshotDirty = true
                        store.saveProfilePool(
                            subscriptionId,
                            profileId,
                            CandidatePool(nodes = emptyList(), groups = baseFetched.groups, rules = baseFetched.rules),
                        )
                        store.saveProfileScores(subscriptionId, profileId, emptyList())
                        store.setProfileLastUpdate(subscriptionId, profileId, failedAt)
                        snapshotDirty = false
                    }
                    return RefreshOutcome(
                        subscriptionId = subscriptionId,
                        profileId = profileId,
                        nodeCount = 0,
                        duplicatesRemoved = fetchedPool.duplicatesRemoved,
                        tested = sortedResults.size,
                        eligible = 0,
                        bestNodeKey = null,
                        bestNodeName = null,
                        bestLabel = null,
                        bestSpeedMbps = 0.0,
                        bestLatencyMs = -1,
                        message = "本轮测速无可用节点，当前网络画像暂无可用节点池",
                    )
                }

                val usableByKey = usableResults.associateBy { it.node.uniqueKey() }
                val curated = NodePoolCurator.curate(
                    pool = pool,
                    rankedEligibleKeys = usableResults.map { it.node.uniqueKey() },
                    pinnedEligibleKeys = setOfNotNull(runtimeActiveKey, initialSelectedKey),
                )
                val finalPool = curated.pool
                val finalKeys = finalPool.nodes.map { it.uniqueKey() }.toSet()
                val now = clock()
                val stored = sortedResults
                    .map { r ->
                        val adjusted = usableByKey[r.node.uniqueKey()] ?: r
                        toScoreRecord(adjusted, stabilityResults[r.node.uniqueKey()]?.stable == true, now)
                    }
                    .filter { it.nodeKey in finalKeys }
                ensureCurrent(profileId)
                synchronized(commitLock) {
                    ensureCurrent(profileId)
                    snapshotDirty = true
                    store.saveProfileScores(subscriptionId, profileId, stored)
                    ensureCurrent(profileId)
                    store.saveProfilePool(subscriptionId, profileId, finalPool)
                    ensureCurrent(profileId)
                    store.setProfileLastUpdate(subscriptionId, profileId, now)
                    ensureCurrent(profileId)
                    store.upsertSubscription(config.copy(lastUpdatedAt = now))
                    ensureCurrent(profileId)
                    runtime.syncActivePool(subscriptionId, profileId, finalPool)
                    // Final snapshot committed for this profile; later selection/switch failures
                    // must not roll the successful refresh back.
                    snapshotDirty = false
                    earlyPublished = false
                }

                // Curated pool is ordered by score; in auto mode active node must be rank #1.
                val bestOverall = usableResults.firstOrNull()
                var best = bestOverall
                var selectedKey = initialSelectedKey
                var switchedMessage = ""
                val autoSelect = store.loadAutoSelect()
                val latestManualKey = store.getManualNodeKey(subscriptionId)
                if (autoSelect && bestOverall != null) {
                    selectedKey = bestOverall.node.uniqueKey()
                    ensureCurrent(profileId)
                    synchronized(commitLock) {
                        ensureCurrent(profileId)
                        store.setManualNodeKey(subscriptionId, selectedKey)
                        store.setLastGoodNodeKey(subscriptionId, selectedKey)
                    }
                } else if (!autoSelect && latestManualKey != null && latestManualKey in finalKeys) {
                    selectedKey = latestManualKey
                    best = usableResults.firstOrNull { it.node.uniqueKey() == selectedKey } ?: bestOverall
                } else if (!autoSelect && latestManualKey == null && bestOverall != null) {
                    selectedKey = bestOverall.node.uniqueKey()
                    best = bestOverall
                } else if (selectedKey != null && selectedKey !in finalKeys) {
                    // Never overwrite the user's global manual lock when it is simply absent
                    // from this network profile; use best candidate for this round only.
                    selectedKey = bestOverall?.node?.uniqueKey()
                }
                if (selectedKey == null && bestOverall != null) {
                    selectedKey = bestOverall.node.uniqueKey()
                    best = bestOverall
                }

                if (isActiveSubscription) {
                    val currentKey = runtimeActiveKey ?: initialSelectedKey
                    if (autoSelect && bestOverall != null) {
                        if (currentKey != selectedKey && runtime.isConnectedTo(subscriptionId)) {
                            ensureCurrent(profileId)
                            val ok = synchronized(commitLock) {
                                ensureCurrent(profileId)
                                runtime.switchToNode(subscriptionId, profileId, finalPool, selectedKey!!)
                            }
                            switchedMessage = if (ok) "；已切换到优选池第 1 名" else "；第 1 名将在下次连接时生效"
                        }
                    }
                }

                val selectedStored = stored.firstOrNull { it.nodeKey == selectedKey }
                if (selectedKey != null && isActiveSubscription &&
                    runtime.isConnectedTo(subscriptionId) &&
                    runtime.activeNodeKey() == selectedKey &&
                    selectedStored != null
                ) {
                    synchronized(commitLock) {
                        ensureCurrent(profileId)
                        runtime.updateActiveScore(profileId, selectedStored)
                    }
                }

                val bestName = best?.node?.name ?: selectedStored?.nodeName
                val bestLabel = best?.score?.label ?: selectedStored?.label
                val fallbackNote = if (fallbackUsed) {
                    if (strictEligibleResults.isEmpty()) {
                        "（网络较慢，按低速可达节点兜底 ${slowFallbackResults.size} 个）"
                    } else {
                        "（另保留低速可达节点 ${slowFallbackResults.size} 个）"
                    }
                } else ""
                return RefreshOutcome(
                    subscriptionId = subscriptionId,
                    profileId = profileId,
                    nodeCount = finalPool.nodes.size,
                    duplicatesRemoved = fetchedPool.duplicatesRemoved,
                    tested = sortedResults.size,
                    eligible = usableResults.size,
                    bestNodeKey = selectedKey ?: best?.node?.uniqueKey(),
                    bestNodeName = bestName,
                    bestLabel = bestLabel,
                    bestSpeedMbps = best?.score?.speedMbps ?: selectedStored?.speedMbps ?: 0.0,
                    bestLatencyMs = best?.score?.latencyMs ?: selectedStored?.latencyMs ?: -1,
                    message = "刷新完成：${fetchedPool.nodes.size} 个新节点（去重 ${fetchedPool.duplicatesRemoved}）" +
                        (if (retainedCount > 0) " + 复测 $retainedCount 个历史优选" else "") +
                        "，可用 ${usableResults.size}$fallbackNote；保留最优 ${finalPool.nodes.size} 个（逐出 ${curated.droppedCount} 个）；最佳 ${bestName ?: "-"} ${bestLabel ?: ""}$switchedMessage",
                )
            }
        } catch (t: Throwable) {
            restorePublishedSnapshot()
            throw t
        }
    }

    private fun publishEarlyUsable(
        subscriptionId: String,
        profileId: String,
        pool: CandidatePool,
        results: List<ProbeResult>,
        chosen: ProbeResult,
    ): String {
        val stored = results.sortedWith(
            compareByDescending<ProbeResult> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        ).map { toScoreRecord(it, stable = false, timestamp = clock()) }
        store.saveProfileScores(subscriptionId, profileId, stored)
        store.saveProfilePool(subscriptionId, profileId, pool)
        val chosenKey = chosen.node.uniqueKey()
        val manual = store.getManualNodeKey(subscriptionId)
        val autoSelect = store.loadAutoSelect()
        val locked = manual?.takeIf { key -> pool.nodes.any { it.uniqueKey() == key } }
        // Only automatic selection updates the global manual/last-good keys. Manual mode
        // keeps the user's lock untouched and only connects to the locked node if usable.
        return if (autoSelect) {
            store.setManualNodeKey(subscriptionId, chosenKey)
            store.setLastGoodNodeKey(subscriptionId, chosenKey)
            chosenKey
        } else {
            locked ?: chosenKey
        }
    }

    private fun isReachableProbe(r: ProbeResult): Boolean {
        val metrics = r.metrics
        return metrics.downloadBytes > 0L &&
            metrics.downloadDurationMs > 0L &&
            metrics.speedMbps > 0.0 &&
            metrics.latencyMs in 1..5000 &&
            metrics.successRate >= 0.8
    }

    private fun toScoreRecord(r: ProbeResult, stable: Boolean, timestamp: Long): NodeScoreRecord = NodeScoreRecord(
        nodeKey = r.node.uniqueKey(),
        nodeName = r.node.name,
        speedMbps = r.score.speedMbps,
        latencyMs = r.score.latencyMs,
        successRate = r.score.successRate,
        score = r.score.score,
        label = r.score.label,
        speedGrade = r.score.speedGrade.name,
        latencyGrade = r.score.latencyGrade.name,
        eligible = r.score.eligible,
        reason = r.score.reason,
        timestamp = timestamp,
        stable = stable,
    )
}
