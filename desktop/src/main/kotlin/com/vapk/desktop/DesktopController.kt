package com.vapk.desktop

import com.vapk.core.config.DesktopXrayBuildRequest
import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshEngine
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.rules.GfwListParser
import com.vapk.core.rules.RuleAssetUpdater
import com.vapk.core.startup.CachedNodeEntry
import com.vapk.core.startup.StartupPlanner
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

object DesktopController {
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

    private val refreshStore = object : RefreshStore {
        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            DesktopStore.loadSubscriptions().firstOrNull { it.id == subscriptionId }

        override fun loadPool(subscriptionId: String): CandidatePool? =
            DesktopStore.loadPool(subscriptionId)

        override fun loadScores(subscriptionId: String): List<NodeScoreRecord> =
            DesktopStore.loadScores(subscriptionId)

        override fun getLastUpdate(subscriptionId: String): Long? =
            DesktopStore.getLastUpdate(subscriptionId)

        override fun getActiveSubscriptionId(): String? =
            DesktopStore.getActiveSubscriptionId()

        override fun getManualNodeKey(subscriptionId: String): String? =
            DesktopStore.getManualNodeKey(subscriptionId)

        override fun setManualNodeKey(subscriptionId: String, key: String?) =
            DesktopStore.setManualNodeKey(subscriptionId, key)

        override fun getLastGoodNodeKey(subscriptionId: String): String? =
            DesktopStore.getLastGoodNodeKey(subscriptionId)

        override fun setLastGoodNodeKey(subscriptionId: String, key: String?) =
            DesktopStore.setLastGoodNodeKey(subscriptionId, key)

        override fun loadAutoSelect(): Boolean = DesktopStore.loadPrefs().autoSelect

        override fun getTestBytesUsedToday(subscriptionId: String): Long =
            DesktopStore.getTestBytesUsedToday(subscriptionId)

        override fun addTestBytesUsedToday(subscriptionId: String, bytes: Long) =
            DesktopStore.addTestBytesUsedToday(subscriptionId, bytes)

        override fun savePool(subscriptionId: String, pool: CandidatePool) =
            DesktopStore.savePool(subscriptionId, pool)

        override fun saveScores(subscriptionId: String, scores: List<NodeScoreRecord>) =
            DesktopStore.saveScores(subscriptionId, scores)

        override fun setLastUpdate(subscriptionId: String, timestamp: Long) =
            DesktopStore.setLastUpdate(subscriptionId, timestamp)

        override fun upsertSubscription(config: SubscriptionConfig) =
            DesktopStore.upsertSubscription(config)
    }

    private val refreshRuntime = object : RefreshRuntime {
        override fun activeNodeKey(): String? = DesktopRuntime.state().activeNodeKey

        override fun isConnectedTo(subscriptionId: String): Boolean {
            val state = DesktopRuntime.state()
            return state.running && state.subscriptionId == subscriptionId
        }

        override fun setUpdateState(running: Boolean, status: String) =
            DesktopRuntime.setUpdateState(running, status)

        override fun switchToNode(subscriptionId: String, pool: CandidatePool, nodeKey: String): Boolean =
            switchNodeBlocking(subscriptionId, pool, nodeKey)

        override fun updateActiveScore(record: NodeScoreRecord) {
            DesktopRuntime.update {
                it.copy(
                    activeLabel = record.label,
                    activeSpeedMbps = record.speedMbps,
                    activeLatencyMs = record.latencyMs,
                )
            }
        }

        override fun onEarlyUsable(subscriptionId: String, nodeKey: String) {
            if (pendingConnect && DesktopStore.getActiveSubscriptionId() == subscriptionId) connect()
        }

        override fun syncActivePool(subscriptionId: String, pool: CandidatePool) {
            if (activeSubId == subscriptionId) activePool = pool
        }
    }

    private val refreshEngine = RefreshEngine(
        store = refreshStore,
        runtime = refreshRuntime,
        probeFactory = ProbeSessionFactory { nodes, preferences ->
            DesktopProbeSession(nodes, preferences)
        },
    )

    private fun refreshPreferences(): RefreshPreferences = DesktopStore.loadPrefs().let { prefs ->
        RefreshPreferences(
            autoSelect = prefs.autoSelect,
            refreshIntervalMinutes = prefs.refreshIntervalMinutes,
            testConcurrency = prefs.testConcurrency,
            speedTestBytes = prefs.speedTestBytes,
            latencyTestUrl = prefs.latencyTestUrl,
            speedTestUrl = prefs.speedTestUrl,
        )
    }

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
        val topCachedKey = pool.nodes.firstOrNull()?.uniqueKey()
        val plan = StartupPlanner.plan(
            nodes = pool.nodes,
            history = history,
            lastGoodKey = if (prefs.autoSelect) topCachedKey else DesktopStore.getLastGoodNodeKey(sub.id),
            manualKey = if (prefs.autoSelect) null else DesktopStore.getManualNodeKey(sub.id),
        )
        val tried = LinkedHashSet<String>()
        val failedKeys = LinkedHashSet<String>()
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
                    if (failedKeys.isNotEmpty()) DesktopStore.demoteNodes(sub.id, failedKeys)
                    val syncedPool = if (failedKeys.isNotEmpty()) DesktopStore.loadPool(sub.id) ?: pool else pool
                    activeNode = node
                    activePool = syncedPool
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
                failedKeys.add(key)
                stopCore()
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                failedKeys.add(key)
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
                // Never health-failover while a refresh is probing; probes can make the active
                // path look temporarily dead and used to switch nodes mid-refresh.
                if (shuttingDown || !DesktopRuntime.state().running || DesktopRuntime.state().updateRunning) {
                    return@scheduleWithFixedDelay
                }
                val prefs = DesktopStore.loadPrefs()
                if (healthCheck(prefs, 5000)) {
                    healthFailures = 0
                } else {
                    val failedKey = DesktopRuntime.state().activeNodeKey
                    val fallback = tryOrderedPoolFailover(subscriptionId, failedKey)
                    if (fallback) {
                        healthFailures = 0
                    } else {
                        healthFailures += 1
                        if (healthFailures >= 2) {
                            healthFailures = 0
                            refreshSubscription(subscriptionId, notifyIfRunning = true)
                        }
                    }
                }
                maybeRefreshIfStale(subscriptionId)
            } catch (_: Throwable) {
            }
        }, 2, 2, TimeUnit.MINUTES)
    }

    /**
     * Tries the persisted pool in curated best-first order, skipping the failed node, and demotes
     * failed nodes after a healthy fallback is found so the fallback becomes rank #1.
     */
    private fun tryOrderedPoolFailover(subscriptionId: String, failedKey: String?): Boolean {
        val pool = activePool ?: DesktopStore.loadPool(subscriptionId) ?: return false
        val originalKey = DesktopRuntime.state().activeNodeKey ?: failedKey
        val candidates = pool.nodes.map { it.uniqueKey() }.filter { it != originalKey }
        val failedKeys = LinkedHashSet<String>()
        originalKey?.let { failedKeys.add(it) }
        for (key in candidates) {
            if (shuttingDown || !DesktopRuntime.state().running) return false
            if (DesktopRuntime.state().updateRunning) return false
            val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: continue
            DesktopRuntime.setUpdateState(true, "当前节点不可用，尝试备用节点 ${node.name}...")
            if (!switchNodeBlocking(subscriptionId, pool, key)) {
                failedKeys.add(key)
                continue
            }
            DesktopStore.setManualNodeKey(subscriptionId, key)
            DesktopStore.setLastGoodNodeKey(subscriptionId, key)
            DesktopStore.demoteNodes(subscriptionId, failedKeys)
            activePool = DesktopStore.loadPool(subscriptionId) ?: pool
            DesktopRuntime.setUpdateState(false, "当前节点不可用，已切换到优选池新的第 1 名 ${node.name}")
            return true
        }
        DesktopRuntime.setUpdateState(false, "备用节点均不可用，准备刷新")
        return false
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

    @Suppress("UNUSED_PARAMETER")
    fun refreshSubscription(subscriptionId: String, notifyIfRunning: Boolean = false) {
        if (!refreshQueued.compareAndSet(false, true)) return
        refreshExecutor.execute {
            val outcome = try {
                refreshEngine.refresh(subscriptionId, refreshPreferences())
            } finally {
                refreshQueued.set(false)
            }
            val outcomeMessage = if (outcome.error == null) {
                outcome.message
            } else {
                "更新失败：${outcome.error}"
            }
            DesktopRuntime.setUpdateState(false, outcomeMessage)
            if (outcome.error != null) {
                DesktopRuntime.setError(outcomeMessage)
            } else if (pendingConnect) {
                val activeId = DesktopStore.getActiveSubscriptionId()
                if ((activeId == null || activeId == subscriptionId) &&
                    !DesktopStore.loadPool(subscriptionId)?.nodes.isNullOrEmpty()
                ) {
                    connect()
                }
            }
        }
    }

    /** Restart main core with another node/pool; called from refresh or user action. */
    @Synchronized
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
                val result = RuleAssetUpdater.update(
                    gfwlistUrl = prefs.gfwlistUrl,
                    geositeUrl = prefs.geositeUrl,
                    gfwlistFile = File(assetDir, "gfwlist.txt"),
                    geositeFile = File(assetDir, "geosite.dat"),
                )
                val messages = ArrayList<String>()
                if (result.message.isNotBlank()) messages.add(result.message)
                val geoipResult = runCatching {
                    RuleAssetUpdater.downloadDatFile(prefs.geoipUrl, File(assetDir, "geoip.dat"))
                }
                geoipResult.onSuccess { size -> messages.add("geoip: ${size / 1024} KB") }
                    .onFailure { messages.add("geoip update failed: ${it.message ?: it.javaClass.simpleName}") }
                if (result.gfwlistUpdated || result.geositeUpdated || geoipResult.isSuccess) {
                    DesktopStore.setRuleUpdatedAt(System.currentTimeMillis())
                }
                if (DesktopRuntime.state().running) {
                    controlExecutor.execute {
                        val sub = DesktopStore.activeSubscription()
                        val pool = sub?.let { DesktopStore.loadPool(it.id) }
                        val key = DesktopRuntime.state().activeNodeKey
                        if (sub != null && pool != null && key != null) switchNodeBlocking(sub.id, pool, key)
                    }
                }
                DesktopRuntime.setUpdateState(false, "分流规则已更新：${messages.joinToString("; ")}")
            } catch (t: Throwable) {
                val msg = "规则更新失败：${t.message ?: t.javaClass.simpleName}"
                DesktopRuntime.setUpdateState(false, msg)
                DesktopRuntime.setError(msg)
            }
        }
    }

    fun activeExitNodeInfo(): Pair<String, String> {
        val state = DesktopRuntime.state()
        return state.activeNodeName to state.activeNodeKey.orEmpty()
    }
}
