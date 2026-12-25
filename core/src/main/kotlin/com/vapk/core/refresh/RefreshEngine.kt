package com.vapk.core.refresh

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.probe.ProbeResult
import com.vapk.core.scoring.ProbeRound
import com.vapk.core.scoring.StabilityEvaluator
import com.vapk.core.scoring.StabilityPlanner
import com.vapk.core.scoring.StabilityResult
import com.vapk.core.subscription.HistoricalNodeScore
import com.vapk.core.subscription.HistoricalNodes
import com.vapk.core.subscription.HttpSubscriptionFetcher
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
)

data class RefreshOutcome(
    val subscriptionId: String,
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
)

/** Persistence boundary implemented by Android AppRepository and Windows DesktopStore. */
interface RefreshStore {
    fun loadSubscription(subscriptionId: String): SubscriptionConfig?
    fun loadPool(subscriptionId: String): CandidatePool?
    fun loadScores(subscriptionId: String): List<NodeScoreRecord>
    fun getLastUpdate(subscriptionId: String): Long?
    fun getActiveSubscriptionId(): String?
    fun getManualNodeKey(subscriptionId: String): String?
    fun setManualNodeKey(subscriptionId: String, key: String?)
    fun getLastGoodNodeKey(subscriptionId: String): String?
    fun setLastGoodNodeKey(subscriptionId: String, key: String?)
    /** Read fresh selection mode after probes, so a manual toggle during refresh is respected. */
    fun loadAutoSelect(): Boolean
    fun getTestBytesUsedToday(subscriptionId: String): Long
    fun addTestBytesUsedToday(subscriptionId: String, bytes: Long)
    fun savePool(subscriptionId: String, pool: CandidatePool)
    fun saveScores(subscriptionId: String, scores: List<NodeScoreRecord>)
    fun setLastUpdate(subscriptionId: String, timestamp: Long)
    fun upsertSubscription(config: SubscriptionConfig)
}

/** Runtime/UI/switch boundary implemented by Android VapkRuntime/VapkVpnService and Windows Desktop. */
interface RefreshRuntime {
    fun activeNodeKey(): String?
    fun isConnectedTo(subscriptionId: String): Boolean
    fun setUpdateState(running: Boolean, status: String)
    fun switchToNode(subscriptionId: String, pool: CandidatePool, nodeKey: String): Boolean
    fun updateActiveScore(record: NodeScoreRecord)

    /** Called after the early first-usable publish; Desktop uses it to start a pending connect. */
    fun onEarlyUsable(subscriptionId: String, nodeKey: String) {}

    /** Keep the running core's fallback pool aligned with the newly curated persistent pool. */
    fun syncActivePool(subscriptionId: String, pool: CandidatePool) {}
}

/** One temporary probe session over the candidate nodes. Platform decides how probes are routed. */
interface ProbeSession : Closeable {
    fun probeQuick(node: ProxyNode): ProbeResult
    fun probeSustained(node: ProxyNode): ProbeResult
    override fun close() {}
}

fun interface ProbeSessionFactory {
    fun open(nodes: List<ProxyNode>, preferences: RefreshPreferences): ProbeSession
}

/**
 * Single shared refresh pipeline: fetch/merge subscription groups, re-test historical best nodes,
 * run quick/sustained/stability probes, curate the persistent pool, select the active node and
 * request a hot switch. Platform layers only provide storage, probe transport and runtime control.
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
    fun refresh(subscriptionId: String, preferences: RefreshPreferences): RefreshOutcome {
        return try {
            doRefresh(subscriptionId, preferences)
        } catch (t: Throwable) {
            RefreshOutcome(
                subscriptionId = subscriptionId,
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

    private fun doRefresh(subscriptionId: String, preferences: RefreshPreferences): RefreshOutcome {
        val config = store.loadSubscription(subscriptionId) ?: error("订阅不存在")
        val cachedPool = store.loadPool(subscriptionId)
        val cachedScores = store.loadScores(subscriptionId)
        val lastUpdate = store.getLastUpdate(subscriptionId)
        // No cached usable node (first install, cleared data, or all cached nodes failed):
        // publish the first working node immediately so the VPN can start, then keep testing.
        val cachedKeys = cachedPool?.nodes?.map { it.uniqueKey() }?.toSet().orEmpty()
        val hasUsableCache = cachedKeys.isNotEmpty() && cachedScores.any { it.eligible && it.nodeKey in cachedKeys }
        val bootstrapFastPath = !hasUsableCache
        val attempts = QuotaGuard.effectiveRefreshCount(
            config = config,
            hasCachedNodes = cachedPool?.nodes?.isNotEmpty() == true,
            now = clock(),
            lastUpdatedAt = lastUpdate,
        )
        runtime.setUpdateState(true, "正在刷新 ${config.name}（$attempts 组）...")
        // Always merge all configured refresh groups (e.g. 3 x 16 = 48 CF endpoints), even on
        // first-install bootstrap. Fetches run concurrently, so waiting for all groups is still fast.
        val result = subscriptionServiceFactory().refresh(config, attempts)
        val fetchedPool = result.pool

        // Bring back the best previously proven nodes (plus current/manual/last-good) and re-test
        // them together with the fresh batch.
        val activeSubBefore = store.getActiveSubscriptionId()
        val runtimeActiveBefore = if (activeSubBefore == null || activeSubBefore == subscriptionId) {
            runtime.activeNodeKey()
        } else null
        val historicalNodes = HistoricalNodes.select(
            cachedNodes = cachedPool?.nodes.orEmpty(),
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
            pinnedKeys = setOfNotNull(
                runtimeActiveBefore,
                store.getManualNodeKey(subscriptionId),
                store.getLastGoodNodeKey(subscriptionId),
            ),
        )
        val pool = HistoricalNodes.merge(fetchedPool, historicalNodes)
        val retainedCount = pool.nodes.size - fetchedPool.nodes.size

        // Platform probes may perform two HTTP attempts per URL; account for both.
        // Quick pass runs the 65KB sample on every node; sustained pass + stability rounds run only
        // on shortlisted candidates with the configured larger download.
        val plannedBytes = (pool.nodes.size.toLong() * AppDefaults.QUICK_SPEED_BYTES +
            (AppDefaults.SUSTAINED_TOP_N.toLong() + 2L +
                AppDefaults.STABILITY_TOP_N.toLong() * AppDefaults.STABILITY_EXTRA_ROUNDS) *
            preferences.speedTestBytes.toLong()) * 2L
        val usedBytesToday = store.getTestBytesUsedToday(subscriptionId)
        val canTest = QuotaGuard.canRunSpeedTest(config, usedBytesToday = usedBytesToday, plannedBytes = plannedBytes)
        if (!canTest) {
            val skippedNow = clock()
            store.upsertSubscription(config.copy(lastUpdatedAt = skippedNow))
            store.setLastUpdate(subscriptionId, skippedNow)
            store.savePool(subscriptionId, pool)
            val manualKey = store.getManualNodeKey(subscriptionId)
            return RefreshOutcome(
                subscriptionId = subscriptionId,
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
            var earlyPublished = false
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
                        if (bootstrapFastPath && !earlyPublished && r.score.eligible) {
                            earlyPublished = true
                            earlyNodeName = r.node.name
                            publishEarlyUsable(subscriptionId, pool, resultByKey.values.toList(), r)
                            runtime.onEarlyUsable(subscriptionId, r.node.uniqueKey())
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

            // Stage 2: sustained 1MB-style download on the shortlist so bursty nodes don't win.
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
            val eligibleResults = sortedResults.filter { it.score.eligible }
            if (eligibleResults.isEmpty() && !cachedPool?.nodes.isNullOrEmpty()) {
                // Never wipe a previously working pool because one test round hit a transient outage.
                val manualKey = store.getManualNodeKey(subscriptionId)
                val manualScore = cachedScores.firstOrNull { it.nodeKey == manualKey }
                return RefreshOutcome(
                    subscriptionId = subscriptionId,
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
            val curated = NodePoolCurator.curate(
                pool = pool,
                rankedEligibleKeys = eligibleResults.map { it.node.uniqueKey() },
                pinnedEligibleKeys = setOfNotNull(runtimeActiveKey, initialSelectedKey),
            )
            val finalPool = if (eligibleResults.isNotEmpty()) curated.pool else pool
            val finalKeys = finalPool.nodes.map { it.uniqueKey() }.toSet()
            val now = clock()
            val stored = sortedResults
                .filter { eligibleResults.isEmpty() || it.node.uniqueKey() in finalKeys }
                .map { r -> toScoreRecord(r, stabilityResults[r.node.uniqueKey()]?.stable == true, now) }
            store.saveScores(subscriptionId, stored)
            // Persist only the curated best working pool (plus eligible manual/active nodes).
            store.savePool(subscriptionId, finalPool)
            runtime.syncActivePool(subscriptionId, finalPool)
            store.setLastUpdate(subscriptionId, now)
            store.upsertSubscription(config.copy(lastUpdatedAt = now))

            // Curated pool is ordered by score; in auto mode active node must be rank #1.
            val bestOverall = eligibleResults.firstOrNull()
            var best = bestOverall
            var selectedKey = initialSelectedKey
            var switchedMessage = ""
            // Re-read selection mode/manual lock after slow probing so a user's manual lock chosen
            // while this refresh was running is never overwritten by auto-selection.
            val autoSelect = store.loadAutoSelect()
            val latestManualKey = store.getManualNodeKey(subscriptionId)
            if (autoSelect && bestOverall != null) {
                selectedKey = bestOverall.node.uniqueKey()
                store.setManualNodeKey(subscriptionId, selectedKey)
                store.setLastGoodNodeKey(subscriptionId, selectedKey)
            } else if (!autoSelect && latestManualKey != null && latestManualKey in finalKeys) {
                selectedKey = latestManualKey
                best = eligibleResults.firstOrNull { it.node.uniqueKey() == selectedKey } ?: bestOverall
            } else if (selectedKey != null && selectedKey !in finalKeys) {
                selectedKey = bestOverall?.node?.uniqueKey()
                if (selectedKey != null) store.setManualNodeKey(subscriptionId, selectedKey)
            }

            if (isActiveSubscription) {
                val currentKey = runtimeActiveKey ?: initialSelectedKey
                if (autoSelect && bestOverall != null) {
                    if (currentKey != selectedKey && runtime.isConnectedTo(subscriptionId)) {
                        val ok = runtime.switchToNode(subscriptionId, finalPool, selectedKey!!)
                        switchedMessage = if (ok) "；已切换到优选池第 1 名" else "；第 1 名将在下次连接时生效"
                    }
                } else if (!autoSelect && selectedKey == null && bestOverall != null) {
                    selectedKey = bestOverall.node.uniqueKey()
                    best = bestOverall
                    store.setManualNodeKey(subscriptionId, selectedKey)
                }
            } else if (selectedKey == null && bestOverall != null) {
                selectedKey = bestOverall.node.uniqueKey()
                best = bestOverall
                store.setManualNodeKey(subscriptionId, selectedKey)
            }

            val selectedStored = stored.firstOrNull { it.nodeKey == selectedKey }
            if (selectedKey != null && isActiveSubscription &&
                runtime.isConnectedTo(subscriptionId) &&
                runtime.activeNodeKey() == selectedKey &&
                selectedStored != null
            ) {
                runtime.updateActiveScore(selectedStored)
            }

            val bestName = best?.node?.name ?: selectedStored?.nodeName
            val bestLabel = best?.score?.label ?: selectedStored?.label
            return RefreshOutcome(
                subscriptionId = subscriptionId,
                nodeCount = finalPool.nodes.size,
                duplicatesRemoved = fetchedPool.duplicatesRemoved,
                tested = sortedResults.size,
                eligible = eligibleResults.size,
                bestNodeKey = selectedKey ?: best?.node?.uniqueKey(),
                bestNodeName = bestName,
                bestLabel = bestLabel,
                bestSpeedMbps = best?.score?.speedMbps ?: selectedStored?.speedMbps ?: 0.0,
                bestLatencyMs = best?.score?.latencyMs ?: selectedStored?.latencyMs ?: -1,
                message = "刷新完成：${fetchedPool.nodes.size} 个新节点（去重 ${fetchedPool.duplicatesRemoved}）" +
                    (if (retainedCount > 0) " + 复测 $retainedCount 个历史优选" else "") +
                    "，可用 ${eligibleResults.size}；保留最优 ${finalPool.nodes.size} 个（逐出 ${curated.droppedCount} 个）；最佳 ${bestName ?: "-"} ${bestLabel ?: ""}$switchedMessage",
            )
        }
    }

    private fun publishEarlyUsable(
        subscriptionId: String,
        pool: CandidatePool,
        results: List<ProbeResult>,
        chosen: ProbeResult,
    ) {
        val stored = results.sortedWith(
            compareByDescending<ProbeResult> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        ).map { toScoreRecord(it, stable = false, timestamp = clock()) }
        store.saveScores(subscriptionId, stored)
        store.savePool(subscriptionId, pool)
        val chosenKey = chosen.node.uniqueKey()
        val manual = store.getManualNodeKey(subscriptionId)
        val locked = manual?.takeIf { key -> pool.nodes.any { it.uniqueKey() == key } }
        val selectedKey = if (!store.loadAutoSelect() && locked != null) locked else chosenKey
        store.setManualNodeKey(subscriptionId, selectedKey)
        store.setLastGoodNodeKey(subscriptionId, chosenKey)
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
