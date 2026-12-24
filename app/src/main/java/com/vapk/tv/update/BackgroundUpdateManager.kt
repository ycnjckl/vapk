package com.vapk.tv.update

import android.content.Context
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScore
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.ScoringConfig
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.scoring.NodeSelector
import com.vapk.core.scoring.ProbeRound
import com.vapk.core.scoring.ScoringEngine
import com.vapk.core.scoring.StabilityEvaluator
import com.vapk.core.scoring.StabilityPlanner
import com.vapk.core.scoring.StabilityResult
import com.vapk.core.subscription.HistoricalNodeScore
import com.vapk.core.subscription.HistoricalNodes
import com.vapk.core.subscription.NodePoolCurator
import com.vapk.core.subscription.QuotaGuard
import com.vapk.core.subscription.SubscriptionRefreshService
import com.vapk.tv.data.AppRepository
import com.vapk.tv.data.StoredScore
import com.vapk.tv.net.HttpSubscriptionFetcher
import com.vapk.tv.probe.NodeProbe
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

/**
 * Serializes subscription refreshes on a background thread so updates never block the UI or the
 * active VPN service. Testing is bounded by a small worker pool and quota guards.
 */
object BackgroundUpdateManager {
    private const val STABILITY_TOP_N = 3
    // A refresh round already probes each shortlisted node once; one extra sustained round gives
    // the two observations required by StabilityEvaluator without spending three full downloads.
    private const val STABILITY_EXTRA_ROUNDS = 1
    private const val SUSTAINED_TOP_N = 8
    // Quick probe only downloads 65KB; 4-way parallel is just a dead-node filter and does not
    // decide the final order. Sustained 1MB probes are limited to 2-3 way: real tests showed
    // 2-3 parallel keeps per-node speeds/ranking accurate, while 4-5 lowers each reading by
    // 15-35% and can reorder nodes. Stability retests stay at <=2-way to avoid score distortion.
    private const val QUICK_PROBE_CONCURRENCY = 4
    private const val SUSTAINED_PROBE_CONCURRENCY = 3
    private const val STABILITY_PROBE_CONCURRENCY = 2
    private val refreshQueued = AtomicBoolean(false)
    private const val REFRESH_INTERVAL_MIN_MINUTES = 30
    private const val REFRESH_INTERVAL_MAX_MINUTES = 1440

    private val single = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vapk-update").apply { isDaemon = true }
    }

    fun refresh(
        context: Context,
        subscriptionId: String,
        onDone: (RefreshOutcome) -> Unit = {},
    ) {
        if (!refreshQueued.compareAndSet(false, true)) return
        single.execute {
            val outcome = try {
                doRefresh(context, subscriptionId)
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
            } finally {
                refreshQueued.set(false)
            }
            VapkRuntime.setUpdateState(false, if (outcome.error == null) outcome.message else "更新失败: ${outcome.error}")
            onDone(outcome)
        }
    }

    /**
     * Called after VpnService has established the fast startup path. Runs a background refresh
     * and stability test when the cached snapshot is stale (or never tested).
     */
    fun onServiceConnected(subscriptionId: String) {
        maybeRefreshIfStale(subscriptionId)
    }

    /** Shared stale check used by connection startup, app foreground and the periodic timer. */
    fun maybeRefreshIfStale(subscriptionId: String) {
        val last = AppRepository.getLastUpdate(subscriptionId) ?: 0L
        val now = System.currentTimeMillis()
        val prefs = AppRepository.loadPreferences()
        val intervalMinutes = prefs.refreshIntervalMinutes.coerceIn(
            REFRESH_INTERVAL_MIN_MINUTES,
            REFRESH_INTERVAL_MAX_MINUTES,
        )
        val intervalMs = intervalMinutes * 60_000L
        if (last > 0L && now - last < intervalMs) return
        if (refreshQueued.get() || VapkRuntime.state().updateRunning) return
        refresh(VapkRuntime.context(), subscriptionId)
    }

    fun updateRules(context: Context, onDone: (RuleUpdateResult) -> Unit = {}) {
        single.execute {
            VapkRuntime.setUpdateState(true, "正在更新规则...")
            val result = RuleUpdater.update(context)
            VapkRuntime.setUpdateState(false, result.message)
            onDone(result)
        }
    }

    private fun publishEarlyUsable(
        subscriptionId: String,
        pool: CandidatePool,
        results: List<NodeProbe.Result>,
        chosen: NodeProbe.Result,
    ) {
        val stored = results.sortedWith(
            compareByDescending<NodeProbe.Result> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        ).map { toStoredScore(it, stable = false) }
        AppRepository.saveScores(subscriptionId, stored)
        AppRepository.savePool(subscriptionId, pool)
        val chosenKey = chosen.node.uniqueKey()
        val prefs = AppRepository.loadPreferences()
        val manualKey = AppRepository.getManualNodeKey(subscriptionId)
        val lockedKey = manualKey?.takeIf { key -> pool.nodes.any { it.uniqueKey() == key } }
        val selectedKey = if (!prefs.autoSelect && lockedKey != null) lockedKey else chosenKey
        AppRepository.setManualNodeKey(subscriptionId, selectedKey)
        AppRepository.setLastGoodNodeKey(subscriptionId, chosenKey)
    }

    private fun toStoredScore(r: NodeProbe.Result, stable: Boolean): StoredScore = StoredScore(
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
        timestamp = System.currentTimeMillis(),
        stable = stable,
    )

    private fun doRefresh(context: Context, subscriptionId: String): RefreshOutcome {
        val all = AppRepository.loadSubscriptions()
        val config = all.firstOrNull { it.id == subscriptionId }
            ?: error("订阅不存在")
        val prefs = AppRepository.loadPreferences()
        val cachedPool = AppRepository.loadPool(subscriptionId)
        val cachedScores = AppRepository.loadScores(subscriptionId)
        val lastUpdate = AppRepository.getLastUpdate(subscriptionId)
        // No cached usable node (first install, cleared data, or all cached nodes failed):
        // publish the first working node immediately so the VPN can start, then keep testing.
        val cachedKeys = cachedPool?.nodes?.map { it.uniqueKey() }?.toSet().orEmpty()
        val hasUsableCache = cachedKeys.isNotEmpty() && cachedScores.any { it.eligible && it.nodeKey in cachedKeys }
        val bootstrapFastPath = !hasUsableCache
        val attempts = QuotaGuard.effectiveRefreshCount(
            config = config,
            hasCachedNodes = cachedPool?.nodes?.isNotEmpty() == true,
            now = System.currentTimeMillis(),
            lastUpdatedAt = lastUpdate,
        )
        VapkRuntime.setUpdateState(true, "正在刷新 ${config.name}（$attempts 组）...")
        val fetcher = HttpSubscriptionFetcher()
        val service = SubscriptionRefreshService(fetcher)
        // Always merge all configured refresh groups (e.g. 3 x 16 = 48 CF endpoints), even on
        // first-install bootstrap. Fetches run concurrently, so waiting for all groups is still fast.
        val result = service.refresh(config, attempts)
        val fetchedPool = result.pool
        // Bring back the best previously proven nodes (plus current/manual/last-good) and re-test
        // them together with the fresh batch. A new random CF batch may have a weaker top end than
        // an earlier one; only nodes that stay eligible after re-testing remain selected next time.
        val activeSubBefore = AppRepository.getActiveSubscriptionId()
        val runtimeActiveBefore = if (activeSubBefore == null || activeSubBefore == subscriptionId) {
            VapkRuntime.state().activeNodeKey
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
            pinnedKeys = listOfNotNull(
                runtimeActiveBefore,
                AppRepository.getManualNodeKey(subscriptionId),
                AppRepository.getLastGoodNodeKey(subscriptionId),
            ).toSet(),
        )
        val pool = HistoricalNodes.merge(fetchedPool, historicalNodes)
        val retainedCount = pool.nodes.size - fetchedPool.nodes.size
        // Native probe performs two HTTP attempts for each URL, so account for both download passes.
        // Quick pass runs the 65KB sample on every node; sustained pass + stability rounds run only
        // on shortlisted candidates with the configured larger download.
        // Include up to two pinned shortlist entries (active + manual) in addition to the top N.
        val plannedBytes = (pool.nodes.size.toLong() * NodeProbe.QUICK_SPEED_BYTES +
            (SUSTAINED_TOP_N.toLong() + 2L + STABILITY_TOP_N.toLong() * STABILITY_EXTRA_ROUNDS) *
            prefs.speedTestBytes.toLong()) * 2L
        val usedBytesToday = AppRepository.getTestBytesUsedToday(subscriptionId)
        val canTest = QuotaGuard.canRunSpeedTest(config, usedBytesToday = usedBytesToday, plannedBytes = plannedBytes)
        if (!canTest) {
            val skippedNow = System.currentTimeMillis()
            AppRepository.upsertSubscription(config.copy(lastUpdatedAt = skippedNow))
            AppRepository.setLastUpdate(subscriptionId, skippedNow)
            AppRepository.savePool(subscriptionId, pool)
            return RefreshOutcome(
                subscriptionId = subscriptionId,
                nodeCount = pool.nodes.size,
                duplicatesRemoved = pool.duplicatesRemoved,
                tested = 0,
                eligible = 0,
                bestNodeKey = AppRepository.getManualNodeKey(subscriptionId),
                bestNodeName = pool.nodes.firstOrNull { it.uniqueKey() == AppRepository.getManualNodeKey(subscriptionId) }?.name,
                bestLabel = null,
                bestSpeedMbps = 0.0,
                bestLatencyMs = -1,
                message = "已刷新 ${fetchedPool.nodes.size} 个新节点" +
                    (if (retainedCount > 0) " + 保留 $retainedCount 个历史优选（共 ${pool.nodes.size} 个）" else "") +
                    "；限额保护：今日测速预算不足，未测速",
            )
        }

        val quickResults = ArrayList<NodeProbe.Result>()
        val configuredConcurrency = prefs.testConcurrency.coerceIn(1, SUSTAINED_PROBE_CONCURRENCY)
        val sustainedConcurrency = configuredConcurrency.coerceIn(1, SUSTAINED_PROBE_CONCURRENCY)
        val stabilityConcurrency = configuredConcurrency.coerceIn(1, STABILITY_PROBE_CONCURRENCY)
        // The quick pass only transfers 65KB per node; always run it 4-way in parallel so a
        // background refresh does not spend 12s sequentially on every dead endpoint.
        val quickPool = Executors.newFixedThreadPool(QUICK_PROBE_CONCURRENCY) { r ->
            Thread(r, "vapk-probe").apply { isDaemon = true }
        }
        val resultByKey = LinkedHashMap<String, NodeProbe.Result>()
        var consumedBytes = 0L
        var earlyPublished = false
        var earlyNodeName: String? = null
        try {
            // Stage 1: cheap latency + small real-download pass over every candidate.
            val completion = ExecutorCompletionService<NodeProbe.Result>(quickPool)
            pool.nodes.forEach { node ->
                completion.submit(Callable { NodeProbe.probeQuick(node, prefs) })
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
                    }
                }
                val done = progress.incrementAndGet()
                val status = if (earlyPublished) {
                    "已找到可用节点 ${earlyNodeName ?: "首个可用节点"}，正在先启动连接；后台继续测速 $done/${pool.nodes.size}"
                } else {
                    "快速测速节点 $done/${pool.nodes.size}（后台）"
                }
                VapkRuntime.setUpdateState(true, status)
            }
        } finally {
            quickPool.shutdownNow()
        }
        consumedBytes += quickResults.size.toLong() * NodeProbe.QUICK_SPEED_BYTES * 2L

        // Stage 2: sustained 1MB-style download on the shortlist so bursty nodes don't win.
        // Use the configured (conservative) concurrency here to avoid competing with TV playback.
        val activeSubIdStage = AppRepository.getActiveSubscriptionId()
        val runtimeKeyStage = if (activeSubIdStage == null || activeSubIdStage == subscriptionId) {
            VapkRuntime.state().activeNodeKey
        } else null
        val shortlistKeys = LinkedHashSet<String>()
        runtimeKeyStage?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
        AppRepository.getManualNodeKey(subscriptionId)
            ?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
        quickResults.sortedWith(
            compareByDescending<NodeProbe.Result> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
        ).map { it.node.uniqueKey() }.take(SUSTAINED_TOP_N).forEach(shortlistKeys::add)
        val shortlistNodes = shortlistKeys.mapNotNull { key -> pool.nodes.firstOrNull { it.uniqueKey() == key } }
        if (shortlistNodes.isNotEmpty()) {
            val sustainedPool = Executors.newFixedThreadPool(sustainedConcurrency) { r ->
                Thread(r, "vapk-probe-sustained").apply { isDaemon = true }
            }
            try {
                val completion2 = ExecutorCompletionService<NodeProbe.Result>(sustainedPool)
                shortlistNodes.forEach { node ->
                    completion2.submit(Callable { NodeProbe.probeSustained(node, prefs) })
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
                    VapkRuntime.setUpdateState(true, "持续测速 $done/${shortlistNodes.size}（${sustainedConcurrency} 路并行）")
                }
                consumedBytes += sustainedCount.toLong() * prefs.speedTestBytes.toLong() * 2L
            } finally {
                sustainedPool.shutdownNow()
            }
        }
        val results = resultByKey.values.toList()
        AppRepository.addTestBytesUsedToday(subscriptionId, consumedBytes)

        val activeSubId = AppRepository.getActiveSubscriptionId()
        val isActiveSubscription = activeSubId == null || activeSubId == subscriptionId
        val runtimeActiveKey = if (isActiveSubscription) VapkRuntime.state().activeNodeKey else null
        val initialSelectedKey = AppRepository.getManualNodeKey(subscriptionId)
        val stabilityTargets = StabilityPlanner.selectForStability(
            scores = results.map { it.node.uniqueKey() to it.score },
            currentKey = runtimeActiveKey ?: initialSelectedKey,
            topN = STABILITY_TOP_N,
        )
        val stabilityResults = LinkedHashMap<String, StabilityResult>()
        var extraConsumedBytes = 0L
        val stabilityTasks = ArrayList<Pair<String, ProxyNode>>()
        stabilityTargets.forEach { key ->
            val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: return@forEach
            repeat(STABILITY_EXTRA_ROUNDS) { stabilityTasks.add(key to node) }
        }
        val extraRoundsByKey = LinkedHashMap<String, MutableList<NodeProbe.Result>>()
        if (stabilityTasks.isNotEmpty()) {
            val stabilityPool = Executors.newFixedThreadPool(stabilityConcurrency) { r ->
                Thread(r, "vapk-probe-stability").apply { isDaemon = true }
            }
            try {
                val completion = ExecutorCompletionService<Pair<String, NodeProbe.Result?>>(stabilityPool)
                stabilityTasks.forEach { (key, node) ->
                    completion.submit(Callable {
                        key to runCatching { NodeProbe.probeSustained(node, prefs) }.getOrNull()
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
                            extraConsumedBytes += prefs.speedTestBytes.toLong() * 2L
                        }
                    }
                    val done = progress.incrementAndGet()
                    VapkRuntime.setUpdateState(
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
        if (extraConsumedBytes > 0) AppRepository.addTestBytesUsedToday(subscriptionId, extraConsumedBytes)

        val sortedResults = results.sortedWith(
            compareByDescending<NodeProbe.Result> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        )
        val eligibleResults = sortedResults.filter { it.score.eligible }
        if (eligibleResults.isEmpty() && !cachedPool?.nodes.isNullOrEmpty()) {
            // Never wipe a previously working pool because one test round hit a transient outage.
            val manualKey = AppRepository.getManualNodeKey(subscriptionId)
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
        val stored = sortedResults
            .filter { eligibleResults.isEmpty() || it.node.uniqueKey() in finalKeys }
            .map { r -> toStoredScore(r, stabilityResults[r.node.uniqueKey()]?.stable == true) }
        AppRepository.saveScores(subscriptionId, stored)
        // Persist only the curated best working pool (plus eligible manual/active nodes). Dead,
        // slow or superseded nodes leave the pool here, so the cached pool always holds the best
        // currently usable nodes instead of accumulating every fetched endpoint forever.
        val doneNow = System.currentTimeMillis()
        AppRepository.savePool(subscriptionId, finalPool)
        AppRepository.setLastUpdate(subscriptionId, doneNow)
        AppRepository.upsertSubscription(config.copy(lastUpdatedAt = doneNow))
        // Keep the running service's fallback list aligned with the newly curated pool. Without
        // this, a hot-switch can succeed while later failover still walks the old pre-refresh pool.
        VapkVpnService.syncActivePool(subscriptionId, finalPool)

        val bestStable = eligibleResults.firstOrNull {
            stabilityResults[it.node.uniqueKey()]?.stable == true
        }
        val bestOverall = eligibleResults.firstOrNull()
        var best = bestStable ?: bestOverall
        var selectedKey = initialSelectedKey
        var switchedMessage = ""
        // Re-read selection mode/manual lock after slow probing so a manual lock chosen while
        // this refresh was running is never overwritten by auto-selection.
        val selectionPrefs = AppRepository.loadPreferences()
        val latestManualKey = AppRepository.getManualNodeKey(subscriptionId)
        if (!selectionPrefs.autoSelect && latestManualKey != null && latestManualKey in finalKeys) {
            selectedKey = latestManualKey
        } else if (selectedKey != null && selectedKey !in finalKeys) {
            // Manually locked node was dropped as unusable; fall back to the best working node.
            selectedKey = (bestStable ?: bestOverall)?.node?.uniqueKey()
            if (selectedKey != null) AppRepository.setManualNodeKey(subscriptionId, selectedKey)
        }

        if (isActiveSubscription) {
            val currentKey = runtimeActiveKey ?: selectedKey
            val currentResult = results.firstOrNull { it.node.uniqueKey() == currentKey }
            val currentScore = currentResult?.score
            val currentHealthy = currentResult != null && currentResult.score.eligible
            val currentStable = currentKey?.let { stabilityResults[it]?.stable } ?: false
            if (selectionPrefs.autoSelect) {
                if (currentKey == null) {
                    val firstPick = bestStable ?: bestOverall
                    if (firstPick != null) {
                        best = firstPick
                        selectedKey = firstPick.node.uniqueKey()
                        AppRepository.setManualNodeKey(subscriptionId, selectedKey)
                        if (stabilityResults[selectedKey]?.stable == true) {
                            AppRepository.setLastGoodNodeKey(subscriptionId, selectedKey)
                        }
                    }
                } else {
                    // Try the highest-scoring eligible node first (it may be allowed through if
                    // clearly faster), then the best stable node as fallback.
                    val candidates = listOfNotNull(bestOverall, bestStable).distinctBy { it.node.uniqueKey() }
                    var chosen: NodeProbe.Result? = null
                    var chosenStable = false
                    for (candidate in candidates) {
                        val candidateStable = stabilityResults[candidate.node.uniqueKey()]?.stable == true
                        val decision = if (bootstrapFastPath && !candidateStable) {
                            NodeSelector.decide(
                                current = currentScore,
                                candidate = candidate.score,
                                currentHealthy = currentHealthy,
                                config = ScoringConfig(),
                            )
                        } else {
                            NodeSelector.decideWithStability(
                                current = currentScore,
                                candidate = candidate.score,
                                currentHealthy = currentHealthy,
                                currentStable = currentStable,
                                candidateStable = candidateStable,
                                config = ScoringConfig(),
                            )
                        }
                        if (decision.switchToCandidate) {
                            chosen = candidate
                            chosenStable = candidateStable
                            break
                        }
                    }
                    if (chosen != null) {
                        best = chosen
                        selectedKey = chosen.node.uniqueKey()
                        AppRepository.setManualNodeKey(subscriptionId, selectedKey)
                        if (chosenStable) {
                            AppRepository.setLastGoodNodeKey(subscriptionId, selectedKey)
                        }
                        if (VapkRuntime.state().connected && VapkRuntime.state().subscriptionId == subscriptionId) {
                            val key = selectedKey!!
                            var ok = VapkVpnService.switchNode(key)
                            if (!ok) {
                                ok = VapkVpnService.reloadWithPool(subscriptionId, finalPool, key)
                                switchedMessage = if (ok) "；已热重载并切换到更优节点" else "；更优节点将在下次连接时生效"
                            } else {
                                switchedMessage = "；已热切换到更优节点"
                            }
                        }
                    } else {
                        selectedKey = currentKey
                        val currentDisplay = currentResult?.takeIf { it.score.eligible }
                        if (currentDisplay != null) best = currentDisplay
                        if (currentHealthy && currentStable) {
                            AppRepository.setLastGoodNodeKey(subscriptionId, currentKey)
                        }
                    }
                }
            } else if (selectedKey == null) {
                val firstPick = bestStable ?: bestOverall
                if (firstPick != null) {
                    best = firstPick
                    selectedKey = firstPick.node.uniqueKey()
                    AppRepository.setManualNodeKey(subscriptionId, selectedKey)
                }
            }
        } else if (selectedKey == null && best != null) {
            selectedKey = best.node.uniqueKey()
            AppRepository.setManualNodeKey(subscriptionId, selectedKey)
            if (stabilityResults[selectedKey]?.stable == true) {
                AppRepository.setLastGoodNodeKey(subscriptionId, selectedKey)
            }
        }

        val selectedStored = stored.firstOrNull { it.nodeKey == selectedKey }
        if (selectedKey != null && isActiveSubscription) {
            val runtimeNow = VapkRuntime.state()
            if (runtimeNow.connected && runtimeNow.activeNodeKey == selectedKey && selectedStored != null) {
                // Only update displayed score when the runtime's active node really matches the
                // selected node. If hot-switch failed (e.g. newly discovered outbound), keep the
                // old node's score visible instead of showing mismatched data.
                VapkRuntime.update {
                    it.copy(
                        activeLabel = selectedStored.label,
                        activeSpeedMbps = selectedStored.speedMbps,
                        activeLatencyMs = selectedStored.latencyMs,
                    )
                }
            }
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
