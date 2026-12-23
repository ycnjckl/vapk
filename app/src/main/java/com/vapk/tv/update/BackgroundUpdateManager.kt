package com.vapk.tv.update

import android.content.Context
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScore
import com.vapk.core.model.ScoringConfig
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.scoring.NodeSelector
import com.vapk.core.scoring.ScoringEngine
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
    private val single = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vapk-update").apply { isDaemon = true }
    }

    fun refresh(
        context: Context,
        subscriptionId: String,
        onDone: (RefreshOutcome) -> Unit = {},
    ) {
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
            }
            VapkRuntime.setUpdateState(false, if (outcome.error == null) outcome.message else "更新失败: ${outcome.error}")
            onDone(outcome)
        }
    }

    fun updateRules(context: Context, onDone: (RuleUpdateResult) -> Unit = {}) {
        single.execute {
            VapkRuntime.setUpdateState(true, "正在更新规则...")
            val result = RuleUpdater.update(context)
            VapkRuntime.setUpdateState(false, result.message)
            onDone(result)
        }
    }

    private fun doRefresh(context: Context, subscriptionId: String): RefreshOutcome {
        val all = AppRepository.loadSubscriptions()
        val config = all.firstOrNull { it.id == subscriptionId }
            ?: error("订阅不存在")
        val prefs = AppRepository.loadPreferences()
        val cachedPool = AppRepository.loadPool(subscriptionId)
        val lastUpdate = AppRepository.getLastUpdate(subscriptionId)
        val attempts = QuotaGuard.effectiveRefreshCount(
            config = config,
            hasCachedNodes = cachedPool?.nodes?.isNotEmpty() == true,
            now = System.currentTimeMillis(),
            lastUpdatedAt = lastUpdate,
        )
        VapkRuntime.setUpdateState(true, "正在刷新 ${config.name}（$attempts 组）...")
        val fetcher = HttpSubscriptionFetcher()
        val service = SubscriptionRefreshService(fetcher)
        val result = service.refresh(config, attempts)
        val now = System.currentTimeMillis()
        AppRepository.upsertSubscription(config.copy(lastUpdatedAt = now))
        AppRepository.setLastUpdate(subscriptionId, now)
        AppRepository.savePool(subscriptionId, result.pool)

        val pool = result.pool
        // Native probe performs two HTTP attempts for each URL, so account for both download passes.
        val plannedBytes = pool.nodes.size.toLong() * prefs.speedTestBytes.toLong() * 2L
        val usedBytesToday = AppRepository.getTestBytesUsedToday(subscriptionId)
        val canTest = QuotaGuard.canRunSpeedTest(config, usedBytesToday = usedBytesToday, plannedBytes = plannedBytes)
        if (!canTest) {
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
                message = "已刷新 ${pool.nodes.size} 个唯一节点；限额保护：今日测速预算不足，未测速",
            )
        }

        val results = ArrayList<NodeProbe.Result>()
        val concurrency = prefs.testConcurrency.coerceIn(1, 6)
        val testPool = Executors.newFixedThreadPool(concurrency) { r ->
            Thread(r, "vapk-probe").apply { isDaemon = true }
        }
        try {
            val completion = ExecutorCompletionService<NodeProbe.Result>(testPool)
            pool.nodes.forEach { node ->
                completion.submit(Callable { NodeProbe.probe(node, prefs) })
            }
            val progress = AtomicInteger(0)
            repeat(pool.nodes.size) {
                val future = completion.take()
                val r = runCatching { future.get() }.getOrNull()
                if (r != null) results.add(r)
                val done = progress.incrementAndGet()
                VapkRuntime.setUpdateState(true, "正在测试节点 $done/${pool.nodes.size}（后台）")
            }
        } finally {
            testPool.shutdownNow()
        }

        val consumedBytes = results.size.toLong() * prefs.speedTestBytes.toLong() * 2L
        AppRepository.addTestBytesUsedToday(subscriptionId, consumedBytes)

        val sortedResults = results.sortedWith(
            compareByDescending<NodeProbe.Result> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        )
        val stored = sortedResults.map { r ->
            StoredScore(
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
            )
        }
        AppRepository.saveScores(subscriptionId, stored)

        val activeSubId = AppRepository.getActiveSubscriptionId()
        val isActiveSubscription = activeSubId == null || activeSubId == subscriptionId
        var best = sortedResults.firstOrNull { it.score.eligible }
        var selectedKey = AppRepository.getManualNodeKey(subscriptionId)
        var switchedMessage = ""

        if (isActiveSubscription) {
            val currentKey = VapkRuntime.state().activeNodeKey ?: selectedKey
            val currentResult = results.firstOrNull { it.node.uniqueKey() == currentKey }
            val currentScore = currentResult?.score
            val currentHealthy = currentResult != null && currentResult.score.eligible
            if (best != null) {
                if (prefs.autoSelect) {
                    val decision = NodeSelector.decide(
                        current = currentScore,
                        candidate = best.score,
                        currentHealthy = currentHealthy,
                        config = ScoringConfig(),
                    )
                    if (currentKey == null || decision.switchToCandidate) {
                        selectedKey = best.node.uniqueKey()
                        AppRepository.setManualNodeKey(subscriptionId, selectedKey)
                        if (VapkRuntime.state().connected && VapkRuntime.state().subscriptionId == subscriptionId) {
                            val key = selectedKey!!
                            var ok = VapkVpnService.switchNode(key)
                            if (!ok) {
                                // Newly discovered outbound: perform a controlled core reload on the
                                // existing VPN interface instead of waiting for the next connect.
                                ok = VapkVpnService.reloadWithPool(subscriptionId, pool, key)
                                switchedMessage = if (ok) "；已热重载并切换到更优节点" else "；更优节点将在下次连接时生效"
                            } else {
                                switchedMessage = "；已热切换到更优节点"
                            }
                        }
                    } else {
                        selectedKey = currentKey
                    }
                } else if (selectedKey == null) {
                    selectedKey = best.node.uniqueKey()
                    AppRepository.setManualNodeKey(subscriptionId, selectedKey)
                }
            }
        } else if (selectedKey == null && best != null) {
            selectedKey = best.node.uniqueKey()
            AppRepository.setManualNodeKey(subscriptionId, selectedKey)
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
            nodeCount = pool.nodes.size,
            duplicatesRemoved = pool.duplicatesRemoved,
            tested = sortedResults.size,
            eligible = sortedResults.count { it.score.eligible },
            bestNodeKey = selectedKey ?: best?.node?.uniqueKey(),
            bestNodeName = bestName,
            bestLabel = bestLabel,
            bestSpeedMbps = best?.score?.speedMbps ?: selectedStored?.speedMbps ?: 0.0,
            bestLatencyMs = best?.score?.latencyMs ?: selectedStored?.latencyMs ?: -1,
            message = "刷新完成：${pool.nodes.size} 节点（去重 ${pool.duplicatesRemoved}），可用 ${sortedResults.count { it.score.eligible }}；最佳 ${bestName ?: "-"} ${bestLabel ?: ""}$switchedMessage",
        )
    }
}
