package com.vapk.desktop

import com.vapk.core.config.DesktopXrayBuildRequest
import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScore
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RuleMode
import com.vapk.core.model.ScoringConfig
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.rules.GfwListParser
import com.vapk.core.scoring.NodeSelector
import com.vapk.core.scoring.ProbeRound
import com.vapk.core.scoring.StabilityEvaluator
import com.vapk.core.scoring.StabilityPlanner
import com.vapk.core.scoring.StabilityResult
import com.vapk.core.startup.CachedNodeEntry
import com.vapk.core.startup.StartupPlanner
import com.vapk.core.subscription.HistoricalNodeScore
import com.vapk.core.subscription.HistoricalNodes
import com.vapk.core.subscription.NodePoolCurator
import com.vapk.core.subscription.QuotaGuard
import com.vapk.core.subscription.SubscriptionFetcher
import com.vapk.core.subscription.SubscriptionRefreshService
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DesktopState(
    val running: Boolean = false,
    val statusText: String = "未连接",
    val subscriptionId: String? = null,
    val subscriptionName: String = "",
    val activeNodeKey: String? = null,
    val activeNodeName: String = "",
    val activeLabel: String = "--",
    val activeSpeedMbps: Double = 0.0,
    val activeLatencyMs: Long = -1,
    val updateRunning: Boolean = false,
    val updateStatus: String = "空闲",
    val lastError: String? = null,
    val activeServer: String = "",
    val activePort: Int = 0,
    val systemProxyEnabled: Boolean = false,
    val connecting: Boolean = false,
)

interface DesktopListener {
    fun onStateChanged(state: DesktopState)
}

object DesktopRuntime {
    @Volatile
    private var current = DesktopState()
    private val listeners = CopyOnWriteArrayList<DesktopListener>()

    fun state(): DesktopState = current

    fun addListener(l: DesktopListener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: DesktopListener) {
        listeners.remove(l)
    }

    fun update(transform: (DesktopState) -> DesktopState) {
        val snapshot: DesktopState
        synchronized(this) {
            current = transform(current)
            snapshot = current
        }
        listeners.forEach { runCatching { it.onStateChanged(snapshot) } }
    }

    fun setUpdateState(running: Boolean, status: String) {
        update { it.copy(updateRunning = running, updateStatus = status) }
    }

    fun setError(message: String?) {
        update { it.copy(lastError = message) }
    }
}

internal class DesktopSubscriptionFetcher : SubscriptionFetcher {
    override fun fetch(url: String, headers: Map<String, String>): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 25_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(300).orEmpty()
                throw IOException("HTTP $code $err")
            }
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 25 * 1024 * 1024) throw IOException("订阅内容超过 25MB")
                    out.write(buf, 0, n)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }
}

object DesktopController {
    private const val STABILITY_TOP_N = 3
    private const val STABILITY_EXTRA_ROUNDS = 1
    private const val SUSTAINED_TOP_N = 8
    // Quick 65KB filter is 4-way; sustained 1MB ranking uses 2-3 way (4-5 distorts speeds/order);
    // final stability retests are capped at 2-way.
    private const val QUICK_PROBE_CONCURRENCY = 4
    private const val SUSTAINED_PROBE_CONCURRENCY = 3
    private const val STABILITY_PROBE_CONCURRENCY = 2

    private val refreshExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vapk-refresh").apply { isDaemon = true } }
    private val controlExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vapk-control").apply { isDaemon = true } }
    private val refreshQueued = AtomicBoolean(false)
    @Volatile private var periodic: ScheduledExecutorService? = null
    @Volatile private var xrayProcess: Process? = null
    @Volatile private var activeNode: ProxyNode? = null
    @Volatile private var activePool: CandidatePool? = null
    @Volatile private var activeSubId: String? = null
    @Volatile private var pendingConnect = false
    @Volatile private var connecting = false
    @Volatile private var shuttingDown = false
    @Volatile private var healthFailures = 0
    private var initialized = false

    fun initialize() {
        if (initialized) return
        initialized = true
        DesktopStore.init()
        WindowsProxyManager.recoverStaleBackup()
        refreshSubscriptionInfo()
        val prefs = DesktopStore.loadPrefs()
        val sub = DesktopStore.activeSubscription()
        if (sub != null) {
            if (prefs.autoConnect) connect()
            else maybeRefreshIfStale(sub.id)
        }
    }

    private fun refreshSubscriptionInfo() {
        val sub = DesktopStore.activeSubscription()
        DesktopRuntime.update {
            it.copy(
                subscriptionId = sub?.id,
                subscriptionName = sub?.name ?: "未选择订阅",
            )
        }
    }

    fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        pendingConnect = false
        stopPeriodic()
        runCatching { if (DesktopRuntime.state().systemProxyEnabled) WindowsProxyManager.disable() }
        xrayProcess?.let { XrayProcess.stop(it) }
        xrayProcess = null
        refreshExecutor.shutdownNow()
        controlExecutor.shutdownNow()
    }

    fun connect() {
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            DesktopRuntime.setError("请先添加订阅")
            return
        }
        refreshSubscriptionInfo()
        if (DesktopRuntime.state().running || connecting) return
        val pool = DesktopStore.loadPool(sub.id)
        if (pool == null || pool.nodes.isEmpty()) {
            pendingConnect = true
            DesktopRuntime.update { it.copy(statusText = "等待可用节点...", lastError = null) }
            DesktopRuntime.setUpdateState(true, "正在刷新 ${sub.name}...")
            if (!refreshQueued.get()) refreshSubscription(sub.id)
            return
        }
        pendingConnect = false
        connecting = true
        DesktopRuntime.update { it.copy(statusText = "连接中...", lastError = null, connecting = true) }
        controlExecutor.execute {
            try {
                connectNow(sub, pool)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                stopCore()
                DesktopRuntime.update {
                    it.copy(running = false, statusText = "连接失败", lastError = msg, connecting = false)
                }
            } finally {
                connecting = false
                DesktopRuntime.update { it.copy(connecting = false) }
            }
        }
    }

    private fun connectNow(sub: SubscriptionConfig, pool: CandidatePool) {
        val prefs = DesktopStore.loadPrefs()
        val scores = DesktopStore.loadScores(sub.id)
        val history = scores.map { s ->
            CachedNodeEntry(
                nodeKey = s.nodeKey,
                nodeName = s.nodeName,
                eligible = s.eligible,
                stable = s.stable,
                score = s.score,
                speedMbps = s.speedMbps,
                latencyMs = if (s.latencyMs > 0) s.latencyMs else Long.MAX_VALUE,
                lastSuccessAt = s.timestamp,
            )
        }
        val plan = StartupPlanner.plan(
            nodes = pool.nodes,
            history = history,
            lastGoodKey = DesktopStore.getLastGoodNodeKey(sub.id),
            manualKey = DesktopStore.getManualNodeKey(sub.id),
        )
        val tried = LinkedHashSet<String>()
        var key = plan.primaryKey ?: pool.nodes.firstOrNull()?.uniqueKey()
        var lastError: String? = null
        var attempts = 0
        val maxAttempts = maxOf(4, pool.nodes.size)
        while (key != null && attempts < maxAttempts) {
            tried.add(key)
            attempts++
            val node = pool.nodes.firstOrNull { it.uniqueKey() == key }
            if (node == null) {
                key = StartupPlanner.nextFallback(plan, tried)
                continue
            }
            DesktopRuntime.update { it.copy(activeNodeName = node.name, activeServer = node.server, activePort = node.port) }
            try {
                startCore(sub, pool, node, prefs)
                if (healthCheck(prefs, 7000)) {
                    activeNode = node
                    activePool = pool
                    activeSubId = sub.id
                    DesktopStore.setLastGoodNodeKey(sub.id, key)
                    DesktopStore.setManualNodeKey(sub.id, key)
                    val score = scores.firstOrNull { it.nodeKey == key }
                    DesktopRuntime.update {
                        it.copy(
                            running = true,
                            statusText = "已连接",
                            subscriptionId = sub.id,
                            subscriptionName = sub.name,
                            activeNodeKey = key,
                            activeNodeName = node.name,
                            activeServer = node.server,
                            activePort = node.port,
                            activeLabel = score?.label ?: "--",
                            activeSpeedMbps = score?.speedMbps ?: 0.0,
                            activeLatencyMs = score?.latencyMs ?: -1,
                            lastError = null,
                            connecting = false,
                        )
                    }
                    startPeriodic(sub.id)
                    return
                }
                lastError = "节点 ${node.name} 连接检查失败"
                stopCore()
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                stopCore()
            }
            key = StartupPlanner.nextFallback(plan, tried)
        }
        DesktopRuntime.update {
            it.copy(
                running = false,
                statusText = "未连接",
                lastError = lastError ?: "没有可用节点",
                connecting = false,
            )
        }
    }

    fun disconnect() {
        pendingConnect = false
        stopPeriodic()
        val wasSystemProxy = DesktopRuntime.state().systemProxyEnabled
        if (wasSystemProxy) runCatching { WindowsProxyManager.disable() }
        controlExecutor.execute {
            stopCore()
            DesktopRuntime.update {
                it.copy(
                    running = false,
                    statusText = "未连接",
                    activeNodeKey = null,
                    activeNodeName = "",
                    activeServer = "",
                    activePort = 0,
                    activeLabel = "--",
                    activeSpeedMbps = 0.0,
                    activeLatencyMs = -1,
                    systemProxyEnabled = false,
                    lastError = null,
                )
            }
        }
    }

    fun toggleConnection() {
        if (DesktopRuntime.state().running) disconnect() else connect()
    }

    fun setSystemProxyEnabled(enabled: Boolean) {
        if (!WindowsProxyManager.isSupported()) {
            DesktopRuntime.setError("系统代理开关仅支持 Windows")
            return
        }
        if (enabled) {
            if (!DesktopRuntime.state().running) {
                DesktopRuntime.setError("请先连接本地代理，再打开系统代理开关")
                DesktopRuntime.update { it.copy(systemProxyEnabled = false) }
                return
            }
            val prefs = DesktopStore.loadPrefs()
            val result = WindowsProxyManager.enable(prefs.httpPort)
            if (result.isSuccess) {
                DesktopRuntime.update { it.copy(systemProxyEnabled = true, lastError = null) }
            } else {
                DesktopRuntime.update {
                    it.copy(systemProxyEnabled = false, lastError = "设置系统代理失败：${result.exceptionOrNull()?.message}")
                }
            }
        } else {
            val result = WindowsProxyManager.disable()
            if (result.isSuccess) {
                DesktopRuntime.update { it.copy(systemProxyEnabled = false) }
            } else {
                DesktopRuntime.update { it.copy(lastError = "还原系统代理失败：${result.exceptionOrNull()?.message}") }
            }
        }
    }

    private fun startCore(sub: SubscriptionConfig, pool: CandidatePool, node: ProxyNode, prefs: DesktopPrefs) {
        stopCore()
        val gfwRules = if (sub.ruleMode == RuleMode.GFWLIST_GEOSITE) {
            val f = File(DesktopStore.assetDir(), "gfwlist.txt")
            GfwListParser.parse(if (f.isFile) runCatching { f.readText() }.getOrDefault("") else "")
        } else emptyList()
        val build = XrayConfigBuilder().buildDesktop(
            DesktopXrayBuildRequest(
                node = node,
                ruleMode = sub.ruleMode,
                providerRules = if (sub.preserveProviderRules) pool.rules else emptyList(),
                gfwRules = gfwRules,
                preserveProviderRules = sub.preserveProviderRules,
                socksPort = prefs.socksPort,
                httpPort = prefs.httpPort,
                accessLogPath = File(DesktopStore.dataDir(), "xray-access.log").absolutePath,
                errorLogPath = File(DesktopStore.dataDir(), "xray-error.log").absolutePath,
            )
        )
        val configFile = File(DesktopStore.dataDir(), "runtime-config.json")
        val runLog = File(DesktopStore.dataDir(), "xray-run.log")
        runLog.writeText("")
        val process = XrayProcess.start(build.json, configFile, runLog)
        xrayProcess = process
        waitForPort(prefs.socksPort, 8000)
        waitForPort(prefs.httpPort, 4000)
    }

    private fun stopCore() {
        xrayProcess?.let { XrayProcess.stop(it) }
        xrayProcess = null
    }

    private fun waitForPort(port: Int, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val proc = xrayProcess
        while (System.currentTimeMillis() < deadline) {
            if (proc != null && !proc.isAlive) {
                val tail = XrayProcess.logTail(File(DesktopStore.dataDir(), "xray-run.log"))
                throw IOException("Xray 核心提前退出（exit=${proc.exitValue()}）" + if (tail.isBlank()) "" else "\n$tail")
            }
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
                return
            } catch (_: Throwable) {
                Thread.sleep(100)
            }
        }
        val tail = XrayProcess.logTail(File(DesktopStore.dataDir(), "xray-run.log"))
        throw IOException("Xray 核心启动超时（端口 $port）" + if (tail.isBlank()) "" else "\n$tail")
    }

    private fun healthCheck(prefs: DesktopPrefs, timeoutMs: Int = 5000): Boolean {
        return try {
            val res = SocksHttpClient.request(
                socksPort = prefs.socksPort,
                url = prefs.latencyTestUrl,
                readBody = false,
                maxBodyBytes = 0,
                timeoutMs = timeoutMs,
            )
            res.status in 200..399
        } catch (_: Throwable) {
            false
        }
    }

    private fun startPeriodic(subscriptionId: String) {
        stopPeriodic()
        val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vapk-periodic").apply { isDaemon = true } }
        periodic = ex
        ex.scheduleWithFixedDelay({
            try {
                if (shuttingDown || !DesktopRuntime.state().running) return@scheduleWithFixedDelay
                val prefs = DesktopStore.loadPrefs()
                if (healthCheck(prefs, 5000)) {
                    healthFailures = 0
                } else {
                    healthFailures++
                    if (healthFailures >= 2) {
                        healthFailures = 0
                        refreshSubscription(subscriptionId, notifyIfRunning = true)
                    }
                }
                maybeRefreshIfStale(subscriptionId)
            } catch (_: Throwable) {
            }
        }, 2, 5, TimeUnit.MINUTES)
    }

    private fun stopPeriodic() {
        periodic?.shutdownNow()
        periodic = null
    }

    fun maybeRefreshIfStale(subscriptionId: String) {
        val prefs = DesktopStore.loadPrefs()
        val last = DesktopStore.getLastUpdate(subscriptionId) ?: 0L
        val now = System.currentTimeMillis()
        val intervalMs = prefs.refreshIntervalMinutes * 60_000L
        if (last > 0L && now - last < intervalMs) return
        if (refreshQueued.get() || DesktopRuntime.state().updateRunning) return
        refreshSubscription(subscriptionId)
    }

    fun refreshActive() {
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            DesktopRuntime.setError("请先添加订阅")
            return
        }
        refreshSubscription(sub.id, notifyIfRunning = true)
    }

    fun refreshSubscription(subscriptionId: String, notifyIfRunning: Boolean = false) {
        if (!refreshQueued.compareAndSet(false, true)) return
        refreshExecutor.execute {
            val outcomeMessage = try {
                doRefresh(subscriptionId)
            } catch (t: Throwable) {
                val msg = "更新失败：${t.message ?: t.javaClass.simpleName}"
                DesktopRuntime.setError(msg)
                msg
            } finally {
                refreshQueued.set(false)
            }
            DesktopRuntime.setUpdateState(false, outcomeMessage)
            if (notifyIfRunning) DesktopRuntime.update { it.copy(lastError = if (outcomeMessage.startsWith("更新失败")) outcomeMessage else it.lastError) }
        }
    }

    private fun doRefresh(subscriptionId: String): String {
        val config = DesktopStore.loadSubscriptions().firstOrNull { it.id == subscriptionId }
            ?: error("订阅不存在")
        val prefs = DesktopStore.loadPrefs()
        val cachedPool = DesktopStore.loadPool(subscriptionId)
        val cachedScores = DesktopStore.loadScores(subscriptionId)
        val lastUpdate = DesktopStore.getLastUpdate(subscriptionId)
        val cachedKeys = cachedPool?.nodes?.map { it.uniqueKey() }?.toSet().orEmpty()
        val hasUsableCache = cachedKeys.isNotEmpty() && cachedScores.any { it.eligible && it.nodeKey in cachedKeys }
        val bootstrapFastPath = !hasUsableCache
        val attempts = QuotaGuard.effectiveRefreshCount(
            config = config,
            hasCachedNodes = cachedPool?.nodes?.isNotEmpty() == true,
            now = System.currentTimeMillis(),
            lastUpdatedAt = lastUpdate,
        )
        DesktopRuntime.setUpdateState(true, "正在刷新 ${config.name}（$attempts 组）...")
        val service = SubscriptionRefreshService(DesktopSubscriptionFetcher())
        val result = service.refresh(config, attempts)
        val fetchedPool = result.pool
        val activeSubBefore = DesktopStore.getActiveSubscriptionId()
        val runtimeActiveBefore = if (activeSubBefore == null || activeSubBefore == subscriptionId) {
            DesktopRuntime.state().activeNodeKey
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
                DesktopStore.getManualNodeKey(subscriptionId),
                DesktopStore.getLastGoodNodeKey(subscriptionId),
            ),
        )
        val pool = HistoricalNodes.merge(fetchedPool, historicalNodes)
        val retainedCount = pool.nodes.size - fetchedPool.nodes.size

        val plannedBytes = (pool.nodes.size.toLong() * ProbeSession.QUICK_SPEED_BYTES +
            (SUSTAINED_TOP_N.toLong() + 2L + STABILITY_TOP_N.toLong() * STABILITY_EXTRA_ROUNDS) *
            prefs.speedTestBytes.toLong()) * 2L
        val usedBytesToday = DesktopStore.getTestBytesUsedToday(subscriptionId)
        val canTest = QuotaGuard.canRunSpeedTest(config, usedBytesToday = usedBytesToday, plannedBytes = plannedBytes)
        if (!canTest) {
            val now = System.currentTimeMillis()
            DesktopStore.upsertSubscription(config.copy(lastUpdatedAt = now))
            DesktopStore.setLastUpdate(subscriptionId, now)
            DesktopStore.savePool(subscriptionId, pool)
            return "已刷新 ${fetchedPool.nodes.size} 个节点" +
                (if (retainedCount > 0) " + 保留 $retainedCount 个历史优选" else "") +
                "；省流量保护：今日测速预算不足，未测速"
        }

        val quickResults = ArrayList<ProbeResult>()
        val resultByKey = LinkedHashMap<String, ProbeResult>()
        val stabilityResults = LinkedHashMap<String, StabilityResult>()
        var consumedBytes = 0L
        var earlyPublished = false
        var earlyNodeName: String? = null
        val activeSub = DesktopStore.getActiveSubscriptionId()
        val isActiveSub = activeSub == null || activeSub == subscriptionId

        ProbeSession(pool.nodes, prefs).use { session ->
            val configuredConcurrency = prefs.testConcurrency.coerceIn(1, SUSTAINED_PROBE_CONCURRENCY)
            val sustainedConcurrency = configuredConcurrency.coerceIn(1, SUSTAINED_PROBE_CONCURRENCY)
            val stabilityConcurrency = configuredConcurrency.coerceIn(1, STABILITY_PROBE_CONCURRENCY)
            // Stage 1 quick pass only fetches 65KB per node; always 4-way parallel dead-node filter.
            val probePool = Executors.newFixedThreadPool(QUICK_PROBE_CONCURRENCY) { r -> Thread(r, "vapk-probe").apply { isDaemon = true } }
            try {
                val completion = ExecutorCompletionService<ProbeResult?>(probePool)
                pool.nodes.forEach { node -> completion.submit(Callable { runCatching { session.probeQuick(node) }.getOrNull() }) }
                val progress = AtomicInteger(0)
                repeat(pool.nodes.size) {
                    val r = runCatching { completion.take().get() }.getOrNull()
                    if (r != null) {
                        quickResults.add(r)
                        resultByKey[r.node.uniqueKey()] = r
                        if (bootstrapFastPath && !earlyPublished && r.score.eligible) {
                            earlyPublished = true
                            earlyNodeName = r.node.name
                            publishEarlyUsable(subscriptionId, pool, resultByKey.values.toList(), r)
                            if (isActiveSub && pendingConnect) connect()
                        }
                    }
                    val done = progress.incrementAndGet()
                    val status = if (earlyPublished) {
                        "已找到可用节点 ${earlyNodeName ?: "首个可用节点"}，正在先启动连接；后台继续测速 $done/${pool.nodes.size}"
                    } else {
                        "快速测速节点 $done/${pool.nodes.size}（后台）"
                    }
                    DesktopRuntime.setUpdateState(true, status)
                }
            } finally {
                probePool.shutdownNow()
            }
            consumedBytes += quickResults.size.toLong() * ProbeSession.QUICK_SPEED_BYTES * 2L

            // Stage 2: sustained download on the shortlist with 2-3 way parallelism so measured
            // speeds and resulting ranking stay accurate.
            val activeSubStage = DesktopStore.getActiveSubscriptionId()
            val runtimeKeyStage = if (activeSubStage == null || activeSubStage == subscriptionId) DesktopRuntime.state().activeNodeKey else null
            val shortlistKeys = LinkedHashSet<String>()
            runtimeKeyStage?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
            DesktopStore.getManualNodeKey(subscriptionId)?.takeIf { k -> pool.nodes.any { it.uniqueKey() == k } }?.let(shortlistKeys::add)
            quickResults.sortedWith(
                compareByDescending<ProbeResult> { it.score.eligible }
                    .thenByDescending { it.score.score }
                    .thenByDescending { it.score.speedMbps }
            ).map { it.node.uniqueKey() }.take(SUSTAINED_TOP_N).forEach(shortlistKeys::add)
            val shortlistNodes = shortlistKeys.mapNotNull { key -> pool.nodes.firstOrNull { it.uniqueKey() == key } }
            if (shortlistNodes.isNotEmpty()) {
                val sustainedPool = Executors.newFixedThreadPool(sustainedConcurrency) { r -> Thread(r, "vapk-probe-sustained").apply { isDaemon = true } }
                try {
                    val completion2 = ExecutorCompletionService<ProbeResult?>(sustainedPool)
                    shortlistNodes.forEach { node -> completion2.submit(Callable { runCatching { session.probeSustained(node) }.getOrNull() }) }
                    val progress2 = AtomicInteger(0)
                    var sustainedCount = 0
                    repeat(shortlistNodes.size) {
                        val r = runCatching { completion2.take().get() }.getOrNull()
                        if (r != null) {
                            resultByKey[r.node.uniqueKey()] = r
                            sustainedCount++
                        }
                        val done = progress2.incrementAndGet()
                        DesktopRuntime.setUpdateState(true, "持续测速 $done/${shortlistNodes.size}（${sustainedConcurrency} 路并行）")
                    }
                    consumedBytes += sustainedCount.toLong() * prefs.speedTestBytes.toLong() * 2L
                } finally {
                    sustainedPool.shutdownNow()
                }
            }

            val results = resultByKey.values.toList()
            val activeSubNow = DesktopStore.getActiveSubscriptionId()
            val isActiveNow = activeSubNow == null || activeSubNow == subscriptionId
            val runtimeActiveKey = if (isActiveNow) DesktopRuntime.state().activeNodeKey else null
            val selectedBefore = DesktopStore.getManualNodeKey(subscriptionId)
            val stabilityTargets = StabilityPlanner.selectForStability(
                scores = results.map { it.node.uniqueKey() to it.score },
                currentKey = runtimeActiveKey ?: selectedBefore,
                topN = STABILITY_TOP_N,
            )
            val stabilityTasks = ArrayList<Pair<String, ProxyNode>>()
            stabilityTargets.forEach { key ->
                val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: return@forEach
                repeat(STABILITY_EXTRA_ROUNDS) { stabilityTasks.add(key to node) }
            }
            val extraRoundsByKey = LinkedHashMap<String, MutableList<ProbeResult>>()
            var extraConsumedBytes = 0L
            if (stabilityTasks.isNotEmpty()) {
                val stabilityPool = Executors.newFixedThreadPool(stabilityConcurrency) { r -> Thread(r, "vapk-probe-stability").apply { isDaemon = true } }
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
                                extraConsumedBytes += prefs.speedTestBytes.toLong() * 2L
                            }
                        }
                        val done = progress.incrementAndGet()
                        DesktopRuntime.setUpdateState(true, "稳定性复测 $done/${stabilityTasks.size}（${stabilityConcurrency} 路并行）")
                    }
                } finally {
                    stabilityPool.shutdownNow()
                }
            }
            for (key in stabilityTargets) {
                val rounds = ArrayList<ProbeRound>()
                val first = results.firstOrNull { it.node.uniqueKey() == key }
                if (first != null) rounds.add(ProbeRound(first.metrics.latencyMs, first.metrics.speedMbps, first.score.eligible))
                extraRoundsByKey[key]?.forEach { r ->
                    rounds.add(ProbeRound(r.metrics.latencyMs, r.metrics.speedMbps, r.score.eligible))
                }
                stabilityResults[key] = StabilityEvaluator.evaluate(rounds)
            }
            consumedBytes += extraConsumedBytes
        }

        DesktopStore.addTestBytesUsedToday(subscriptionId, consumedBytes)
        val results = resultByKey.values.toList()
        val sortedResults = results.sortedWith(
            compareByDescending<ProbeResult> { it.score.eligible }
                .thenByDescending { it.score.score }
                .thenByDescending { it.score.speedMbps }
                .thenBy { it.score.latencyMs }
        )
        val eligibleResults = sortedResults.filter { it.score.eligible }
        val activeSubNow = DesktopStore.getActiveSubscriptionId()
        val isActiveNow = activeSubNow == null || activeSubNow == subscriptionId
        val runtimeActiveKey = if (isActiveNow) DesktopRuntime.state().activeNodeKey else null
        val selectedBefore = DesktopStore.getManualNodeKey(subscriptionId)
        if (eligibleResults.isEmpty() && !cachedPool?.nodes.isNullOrEmpty()) {
            val manualScore = cachedScores.firstOrNull { it.nodeKey == selectedBefore }
            return "本轮测速无可用节点，已保留原节点池（${cachedPool.nodes.size} 个）；请稍后重试" +
                (manualScore?.label?.let { "（当前 $it）" } ?: "")
        }
        val curated = NodePoolCurator.curate(
            pool = pool,
            rankedEligibleKeys = eligibleResults.map { it.node.uniqueKey() },
            pinnedEligibleKeys = setOfNotNull(runtimeActiveKey, selectedBefore),
        )
        val finalPool = if (eligibleResults.isNotEmpty()) curated.pool else pool
        val finalKeys = finalPool.nodes.map { it.uniqueKey() }.toSet()
        val stored = sortedResults
            .filter { eligibleResults.isEmpty() || it.node.uniqueKey() in finalKeys }
            .map { r -> toScoreRecord(r, stabilityResults[r.node.uniqueKey()]?.stable == true) }
        DesktopStore.saveScores(subscriptionId, stored)
        val doneNow = System.currentTimeMillis()
        DesktopStore.savePool(subscriptionId, finalPool)
        DesktopStore.setLastUpdate(subscriptionId, doneNow)
        DesktopStore.upsertSubscription(config.copy(lastUpdatedAt = doneNow))

        val bestStable = eligibleResults.firstOrNull { stabilityResults[it.node.uniqueKey()]?.stable == true }
        val bestOverall = eligibleResults.firstOrNull()
        var best = bestStable ?: bestOverall
        var selectedKey = DesktopStore.getManualNodeKey(subscriptionId)
        if (selectedKey != null && selectedKey !in finalKeys) {
            selectedKey = (bestStable ?: bestOverall)?.node?.uniqueKey()
            if (selectedKey != null) DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
        }
        var switchedMessage = ""

        if (isActiveNow) {
            val selectionPrefs = DesktopStore.loadPrefs()
            val latestManual = DesktopStore.getManualNodeKey(subscriptionId)
            if (!selectionPrefs.autoSelect && latestManual != null && latestManual in finalKeys) {
                selectedKey = latestManual
            } else if (selectionPrefs.autoSelect) {
                val runtimeNow = DesktopRuntime.state()
                val currentKey = runtimeNow.activeNodeKey ?: selectedKey
                val currentResult = results.firstOrNull { it.node.uniqueKey() == currentKey }
                val currentScore = currentResult?.score
                val currentHealthy = currentResult?.score?.eligible == true
                val currentStable = currentKey?.let { stabilityResults[it]?.stable } == true
                if (currentKey == null) {
                    val firstPick = bestStable ?: bestOverall
                    if (firstPick != null) {
                        best = firstPick
                        selectedKey = firstPick.node.uniqueKey()
                        DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
                        if (stabilityResults[selectedKey]?.stable == true) {
                            DesktopStore.setLastGoodNodeKey(subscriptionId, selectedKey)
                        }
                    }
                } else {
                    val candidates = listOfNotNull(bestOverall, bestStable).distinctBy { it.node.uniqueKey() }
                    var chosen: ProbeResult? = null
                    var chosenStable = false
                    for (candidate in candidates) {
                        val candidateStable = stabilityResults[candidate.node.uniqueKey()]?.stable == true
                        val decision = if (bootstrapFastPath && !candidateStable) {
                            NodeSelector.decide(currentScore, candidate.score, currentHealthy, ScoringConfig())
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
                        DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
                        if (chosenStable) DesktopStore.setLastGoodNodeKey(subscriptionId, selectedKey)
                        if (runtimeNow.running && runtimeNow.subscriptionId == subscriptionId) {
                            val ok = switchNodeBlocking(subscriptionId, finalPool, selectedKey!!)
                            switchedMessage = if (ok) "；已切换到更优节点 ${chosen.node.name}" else "；更优节点将在下次连接时生效"
                        }
                    } else {
                        selectedKey = currentKey
                        val currentDisplay = currentResult?.takeIf { it.score.eligible }
                        if (currentDisplay != null) best = currentDisplay
                        if (currentHealthy && currentStable) {
                            DesktopStore.setLastGoodNodeKey(subscriptionId, currentKey)
                        }
                    }
                }
            } else if (selectedKey == null) {
                val firstPick = bestStable ?: bestOverall
                if (firstPick != null) {
                    best = firstPick
                    selectedKey = firstPick.node.uniqueKey()
                    DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
                }
            }
        } else if (selectedKey == null && best != null) {
            selectedKey = best.node.uniqueKey()
            DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
            if (stabilityResults[selectedKey]?.stable == true) DesktopStore.setLastGoodNodeKey(subscriptionId, selectedKey)
        }

        val selectedStored = stored.firstOrNull { it.nodeKey == selectedKey }
        val runtimeNow = DesktopRuntime.state()
        if (runtimeNow.running && runtimeNow.subscriptionId == subscriptionId && runtimeNow.activeNodeKey == selectedKey && selectedStored != null) {
            DesktopRuntime.update {
                it.copy(activeLabel = selectedStored.label, activeSpeedMbps = selectedStored.speedMbps, activeLatencyMs = selectedStored.latencyMs)
            }
        }
        val bestName = best?.node?.name ?: selectedStored?.nodeName
        val bestLabel = best?.score?.label ?: selectedStored?.label
        return "刷新完成：${fetchedPool.nodes.size} 个新节点（去重 ${fetchedPool.duplicatesRemoved}）" +
            (if (retainedCount > 0) " + 复测 $retainedCount 个历史优选" else "") +
            "，可用 ${eligibleResults.size}；保留最优 ${finalPool.nodes.size} 个（逐出 ${curated.droppedCount} 个）；最佳 ${bestName ?: "-"} ${bestLabel ?: ""}$switchedMessage"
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
        ).map { toScoreRecord(it, false) }
        DesktopStore.saveScores(subscriptionId, stored)
        DesktopStore.savePool(subscriptionId, pool)
        val chosenKey = chosen.node.uniqueKey()
        val prefs = DesktopStore.loadPrefs()
        val manual = DesktopStore.getManualNodeKey(subscriptionId)
        val locked = manual?.takeIf { key -> pool.nodes.any { it.uniqueKey() == key } }
        val selectedKey = if (!prefs.autoSelect && locked != null) locked else chosenKey
        DesktopStore.setManualNodeKey(subscriptionId, selectedKey)
        DesktopStore.setLastGoodNodeKey(subscriptionId, chosenKey)
    }

    private fun toScoreRecord(r: ProbeResult, stable: Boolean): NodeScoreRecord = NodeScoreRecord(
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

    /** Restart main core with another node/pool; called from refresh or user action. */
    private fun switchNodeBlocking(subscriptionId: String, pool: CandidatePool, nodeKey: String): Boolean {
        val sub = DesktopStore.loadSubscriptions().firstOrNull { it.id == subscriptionId } ?: return false
        val node = pool.nodes.firstOrNull { it.uniqueKey() == nodeKey } ?: return false
        val prefs = DesktopStore.loadPrefs()
        val oldNode = activeNode
        val oldPool = activePool
        val oldSubId = activeSubId
        val oldKey = oldNode?.uniqueKey()
        return try {
            startCore(sub, pool, node, prefs)
            if (!healthCheck(prefs, 6000)) {
                stopCore()
                if (oldNode != null && oldPool != null && oldSubId != null) {
                    runCatching { startCore(sub, oldPool, oldNode, prefs) }
                    DesktopRuntime.update { it.copy(activeNodeKey = oldKey, activeNodeName = oldNode.name) }
                }
                false
            } else {
                activeNode = node
                activePool = pool
                activeSubId = sub.id
                DesktopStore.setManualNodeKey(subscriptionId, nodeKey)
                val score = DesktopStore.loadScores(subscriptionId).firstOrNull { it.nodeKey == nodeKey }
                DesktopRuntime.update {
                    it.copy(
                        activeNodeKey = nodeKey,
                        activeNodeName = node.name,
                        activeServer = node.server,
                        activePort = node.port,
                        activeLabel = score?.label ?: "--",
                        activeSpeedMbps = score?.speedMbps ?: 0.0,
                        activeLatencyMs = score?.latencyMs ?: -1,
                        lastError = null,
                    )
                }
                true
            }
        } catch (t: Throwable) {
            stopCore()
            runCatching {
                if (oldNode != null && oldPool != null && oldSubId != null) {
                    startCore(sub, oldPool, oldNode, prefs)
                    DesktopRuntime.update { it.copy(activeNodeKey = oldKey, activeNodeName = oldNode.name) }
                }
            }
            DesktopRuntime.setError("切换节点失败：${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    fun selectNode(nodeKey: String) {
        val sub = DesktopStore.activeSubscription() ?: return
        val pool = DesktopStore.loadPool(sub.id) ?: return
        val node = pool.nodes.firstOrNull { it.uniqueKey() == nodeKey } ?: return
        val prefs = DesktopStore.loadPrefs()
        if (prefs.autoSelect) DesktopStore.savePrefs(prefs.copy(autoSelect = false))
        DesktopStore.setManualNodeKey(sub.id, nodeKey)
        if (DesktopRuntime.state().running) {
            controlExecutor.execute {
                switchNodeBlocking(sub.id, pool, nodeKey)
            }
        } else {
            DesktopRuntime.update {
                it.copy(activeNodeKey = nodeKey, activeNodeName = node.name, activeServer = node.server, activePort = node.port)
            }
        }
    }

    fun setAutoSelect(enabled: Boolean) {
        val prefs = DesktopStore.loadPrefs()
        val sub = DesktopStore.activeSubscription()
        if (!enabled && sub != null) {
            val key = DesktopRuntime.state().activeNodeKey ?: DesktopStore.getManualNodeKey(sub.id)
            if (key != null) DesktopStore.setManualNodeKey(sub.id, key)
        }
        DesktopStore.savePrefs(prefs.copy(autoSelect = enabled))
        DesktopRuntime.update { it.copy(lastError = null) }
    }

    fun saveSubscription(config: SubscriptionConfig, isNew: Boolean) {
        val old = DesktopStore.loadSubscriptions().firstOrNull { it.id == config.id }
        val urlChanged = old != null && old.url != config.url
        DesktopStore.upsertSubscription(config)
        if (DesktopStore.getActiveSubscriptionId() == null) DesktopStore.setActiveSubscriptionId(config.id)
        refreshSubscriptionInfo()
        if (isNew || urlChanged) {
            if (config.enabled && (isNew || urlChanged) && DesktopStore.getActiveSubscriptionId() == config.id) {
                pendingConnect = DesktopStore.loadPrefs().autoConnect
            }
            refreshSubscription(config.id)
        }
    }

    fun deleteSubscription(id: String) {
        val activeId = DesktopStore.activeSubscription()?.id
        if (activeId == id) {
            if (DesktopRuntime.state().running || pendingConnect) disconnect()
            DesktopStore.setActiveSubscriptionId(null)
        }
        DesktopStore.deleteSubscription(id)
        if (DesktopStore.getActiveSubscriptionId() == null) {
            DesktopStore.setActiveSubscriptionId(DesktopStore.loadSubscriptions().firstOrNull { it.enabled }?.id)
        }
        refreshSubscriptionInfo()
    }

    fun setActiveSubscription(id: String) {
        val wasRunning = DesktopRuntime.state().running
        pendingConnect = wasRunning || pendingConnect
        if (wasRunning) {
            stopPeriodic()
            if (DesktopRuntime.state().systemProxyEnabled) runCatching { WindowsProxyManager.disable() }
            DesktopRuntime.update { it.copy(running = false, systemProxyEnabled = false, statusText = "切换订阅中...") }
        }
        DesktopStore.setActiveSubscriptionId(id)
        refreshSubscriptionInfo()
        controlExecutor.execute {
            stopCore()
            DesktopRuntime.update {
                it.copy(
                    running = false,
                    activeNodeKey = null,
                    activeNodeName = "",
                    activeServer = "",
                    activePort = 0,
                    activeLabel = "--",
                    activeSpeedMbps = 0.0,
                    activeLatencyMs = -1,
                )
            }
        }
        if (pendingConnect) connect()
    }

    fun setSubscriptionEnabled(config: SubscriptionConfig, enabled: Boolean) {
        val updated = config.copy(enabled = enabled)
        DesktopStore.upsertSubscription(updated)
        val activeId = DesktopStore.getActiveSubscriptionId()
        if (!enabled && activeId == config.id) {
            val next = DesktopStore.loadSubscriptions().firstOrNull { it.enabled && it.id != config.id }
            if (next != null) {
                setActiveSubscription(next.id)
            } else {
                pendingConnect = false
                if (DesktopRuntime.state().running || DesktopRuntime.state().systemProxyEnabled) disconnect()
                DesktopStore.setActiveSubscriptionId(null)
                refreshSubscriptionInfo()
            }
        } else {
            refreshSubscriptionInfo()
        }
    }

    fun savePreferences(newPrefs: DesktopPrefs) {
        val old = DesktopStore.loadPrefs()
        DesktopStore.savePrefs(newPrefs)
        val wasSystemProxy = DesktopRuntime.state().systemProxyEnabled
        val running = DesktopRuntime.state().running
        if (old.socksPort != newPrefs.socksPort || old.httpPort != newPrefs.httpPort) {
            if (wasSystemProxy) runCatching { WindowsProxyManager.disable() }
            if (running) {
                DesktopRuntime.update { it.copy(systemProxyEnabled = false, statusText = "应用新端口...") }
                controlExecutor.execute {
                    val sub = DesktopStore.activeSubscription()
                    val pool = sub?.let { DesktopStore.loadPool(it.id) }
                    val key = DesktopRuntime.state().activeNodeKey
                    if (sub != null && pool != null && key != null) {
                        val ok = switchNodeBlocking(sub.id, pool, key)
                        if (ok && wasSystemProxy) setSystemProxyEnabled(true)
                    }
                }
            }
        }
    }

    fun maskUrl(url: String): String {
        return runCatching {
            val uri = java.net.URI(url)
            val host = uri.host ?: ""
            val scheme = uri.scheme ?: "https"
            if (host.isBlank()) "$scheme://***" else "$scheme://$host/***"
        }.getOrElse { "订阅地址已隐藏" }
    }

    /** Download/update routing assets into the writable data dir, then restart the core if active. */
    fun updateRules() {
        val prefs = DesktopStore.loadPrefs()
        DesktopRuntime.setUpdateState(true, "正在更新分流规则...")
        refreshExecutor.execute {
            try {
                val assetDir = DesktopStore.assetDir()
                downloadTo(prefs.gfwlistUrl, File(assetDir, "gfwlist.txt"))
                downloadTo(prefs.geositeUrl, File(assetDir, "geosite.dat"))
                downloadTo(prefs.geoipUrl, File(assetDir, "geoip.dat"))
                if (DesktopRuntime.state().running) {
                    controlExecutor.execute {
                        val sub = DesktopStore.activeSubscription()
                        val pool = sub?.let { DesktopStore.loadPool(it.id) }
                        val key = DesktopRuntime.state().activeNodeKey
                        if (sub != null && pool != null && key != null) switchNodeBlocking(sub.id, pool, key)
                    }
                }
                DesktopRuntime.setUpdateState(false, "分流规则已更新")
            } catch (t: Throwable) {
                val msg = "规则更新失败：${t.message ?: t.javaClass.simpleName}"
                DesktopRuntime.setUpdateState(false, msg)
                DesktopRuntime.setError(msg)
            }
        }
    }

    private fun downloadTo(url: String, target: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 45_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Vapk/1.0")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code ($url)")
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            var total = 0L
            conn.inputStream.use { input -> tmp.outputStream().use { out ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 80L * 1024 * 1024) throw IOException("规则文件过大")
                    out.write(buf, 0, n)
                }
            } }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    fun activeExitNodeInfo(): Pair<String, String> {
        val state = DesktopRuntime.state()
        return state.activeNodeName to state.activeNodeKey.orEmpty()
    }
}
