package com.vapk.desktop

import com.vapk.core.config.DesktopXrayBuildRequest
import com.vapk.core.config.HealthDefaults
import com.vapk.core.config.XrayConfigBuilder
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileRefreshCooldown
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.probe.ProbeCoreMutex
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshOutcome
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.refresh.SeedSnapshot
import com.vapk.core.rules.GfwListParser
import com.vapk.core.rules.RuleAssetUpdater
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.DiagnosticsFileWriter
import com.vapk.core.scheduler.DiagnosticsPrivacy
import com.vapk.core.scheduler.DiagnosticsSink
import com.vapk.core.scheduler.SchedulerCoordinator
import com.vapk.core.scheduler.SchedulerTickInput
import com.vapk.core.scheduler.SchedulerTickResult
import com.vapk.core.startup.CachedNodeEntry
import com.vapk.core.startup.StartupPlan
import com.vapk.core.startup.StartupPlanner
import com.vapk.core.subscription.HttpSubscriptionFetcher
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.SubscriptionRefreshService
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    val activeRankingSpeedMbps: Double = 0.0,
    val activeRankingSampleCount: Int = 0,
    val activeRefSpeedMbps: Double? = null,
    val activeRefMeasuredAtMs: Long = 0L,
    val activeRefSource: ActiveRefSource? = null,
    val updateRunning: Boolean = false,
    val updateStatus: String = "空闲",
    val updateCurrent: String = "空闲",
    val updatePrevious: String = "暂无已完成任务",
    val updateDetail: String = "调度：等待任务",
    val lastError: String? = null,
    val activeServer: String = "",
    val activePort: Int = 0,
    val systemProxyEnabled: Boolean = false,
    val connecting: Boolean = false,
    /** Result of the latest active-path health check; used to gate scheduler switching. */
    val lastHealthHealthy: Boolean = true,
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
        update {
            if (running) {
                val current = status.ifBlank { "正在执行任务..." }
                it.copy(
                    updateRunning = true,
                    updateStatus = current,
                    updateCurrent = current,
                )
            } else {
                it.copy(
                    updateRunning = false,
                    updateStatus = "空闲",
                    updateCurrent = "空闲",
                    updatePrevious = if (status.isNotBlank() && status != "空闲") status else it.updatePrevious,
                )
            }
        }
    }

    fun setTaskStatus(
        running: Boolean,
        current: String,
        previous: String,
        detail: String,
    ) {
        update {
            it.copy(
                updateRunning = running,
                updateStatus = current,
                updateCurrent = current,
                updatePrevious = previous.ifBlank { it.updatePrevious },
                updateDetail = detail.ifBlank { it.updateDetail },
            )
        }
    }

    fun setError(message: String?) {
        update { it.copy(lastError = message) }
    }
}

object DesktopController {
    private val refreshExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vapk-refresh").apply { isDaemon = true } }
    private val controlExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vapk-control").apply { isDaemon = true } }
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vapk-retry").apply { isDaemon = true }
    }
    private val refreshQueued = AtomicBoolean(false)
    @Volatile private var periodic: ScheduledExecutorService? = null
    @Volatile private var xrayProcess: Process? = null
    @Volatile private var activeNode: ProxyNode? = null
    @Volatile private var activePool: CandidatePool? = null
    @Volatile private var activeSubId: String? = null
    @Volatile private var activeProfileId: String? = null
    @Volatile private var activePoolProfileId: String? = null
    @Volatile private var pendingConnect = false
    @Volatile private var connecting = false
    @Volatile private var shuttingDown = false
    @Volatile private var healthFailures = 0
    private val retryLock = Any()
    private var retryGeneration = 0L
    private var retryFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private var initialized = false
    private val desktopBootId: String =
        "desktop-" + runCatching { ProcessHandle.current().pid() }.getOrDefault(0L) + "-" + System.currentTimeMillis()
    private const val PROFILE_REFRESH_COOLDOWN_MS = 5 * 60_000L
    private val refreshCooldown = ProfileRefreshCooldown(PROFILE_REFRESH_COOLDOWN_MS)

    private val refreshStore = object : RefreshStore {
        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            DesktopStore.loadSubscriptions().firstOrNull { it.id == subscriptionId }

        override fun currentProfileId(): String = DesktopNetworkProfile.currentProfileId()

        override fun currentProfileResolution(): ProfileResolution = DesktopNetworkProfile.resolveProfile()

        override fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool? =
            DesktopStore.loadProfilePool(subscriptionId, profileId)

        override fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool) =
            DesktopStore.saveProfilePool(subscriptionId, profileId, pool)

        override fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord> =
            DesktopStore.loadProfileScores(subscriptionId, profileId)

        override fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>) =
            DesktopStore.saveProfileScores(subscriptionId, profileId, scores)

        override fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long? =
            DesktopStore.getProfileLastUpdate(subscriptionId, profileId)

        override fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?) =
            DesktopStore.setProfileLastUpdate(subscriptionId, profileId, timestamp)

        override fun clearProfile(subscriptionId: String, profileId: String) =
            DesktopStore.clearProfile(subscriptionId, profileId)

        override fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? =
            DesktopStore.loadSeedSnapshot(subscriptionId, excludeProfileId)

        override fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot =
            DesktopStore.loadNodeCatalog(subscriptionId)

        override fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot) =
            DesktopStore.saveNodeCatalog(subscriptionId, snapshot)

        override fun getActiveSubscriptionId(): String? =
            DesktopStore.getActiveSubscriptionId()

        override fun getManualNodeKey(subscriptionId: String): String? =
            DesktopStore.getManualNodeKey(subscriptionId)

        override fun setManualNodeKey(subscriptionId: String, key: String?) =
            DesktopStore.setManualNodeKey(subscriptionId, key)

        override fun getAutoSelectedNodeKey(subscriptionId: String): String? =
            DesktopStore.getAutoSelectedNodeKey(subscriptionId)

        override fun setAutoSelectedNodeKey(subscriptionId: String, key: String?) =
            DesktopStore.setAutoSelectedNodeKey(subscriptionId, key)

        override fun getLastGoodNodeKey(subscriptionId: String): String? =
            DesktopStore.getLastGoodNodeKey(subscriptionId)

        override fun setLastGoodNodeKey(subscriptionId: String, key: String?) =
            DesktopStore.setLastGoodNodeKey(subscriptionId, key)

        override fun loadAutoSelect(): Boolean = DesktopStore.loadPrefs().autoSelect

        override fun getTestBytesUsedToday(subscriptionId: String): Long =
            DesktopStore.getTestBytesUsedToday(subscriptionId)

        override fun addTestBytesUsedToday(subscriptionId: String, bytes: Long) =
            DesktopStore.addTestBytesUsedToday(subscriptionId, bytes)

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

        override fun updateTaskStatus(
            running: Boolean,
            current: String,
            previous: String,
            detail: String,
        ) = DesktopRuntime.setTaskStatus(running, current, previous, detail)

        override fun switchToNode(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            nodeKey: String,
        ): Boolean {
            if (!profileMatches(profileId)) return false
            val current = activeProfileId
            if (current != null && current != profileId) return false
            return switchNodeBlocking(subscriptionId, profileId, pool, nodeKey, updateManualKey = true)
        }

        override fun updateActiveScore(profileId: String, record: NodeScoreRecord) {
            if (!profileMatches(profileId)) return
            val current = activeProfileId
            if (current != null && current != profileId) return
            if (DesktopRuntime.state().activeNodeKey != record.nodeKey) return
            DesktopRuntime.update {
                it.copy(
                    activeLabel = record.label,
                    activeSpeedMbps = record.speedMbps,
                    activeLatencyMs = record.latencyMs,
                )
            }
        }

        override fun updateActiveMetrics(
            profileId: String,
            record: NodeScoreRecord,
            rankingSpeedMbps: Double,
            rankingSampleCount: Int,
            activeRefSpeedMbps: Double?,
            activeRefMeasuredAtMs: Long,
            activeRefSource: ActiveRefSource?,
        ) {
            if (!profileMatches(profileId)) return
            val current = activeProfileId
            if (current != null && current != profileId) return
            if (DesktopRuntime.state().activeNodeKey != record.nodeKey) return
            DesktopRuntime.update {
                it.copy(
                    activeLabel = record.label,
                    activeSpeedMbps = record.speedMbps,
                    activeLatencyMs = record.latencyMs,
                    activeRankingSpeedMbps = rankingSpeedMbps,
                    activeRankingSampleCount = rankingSampleCount,
                    activeRefSpeedMbps = activeRefSpeedMbps,
                    activeRefMeasuredAtMs = activeRefMeasuredAtMs,
                    activeRefSource = activeRefSource,
                )
            }
        }

        override fun onEarlyUsable(subscriptionId: String, profileId: String, nodeKey: String) {
            if (!profileMatches(profileId)) return
            if (DesktopStore.getActiveSubscriptionId() != subscriptionId) return
            resumePendingConnectIfValid(subscriptionId, lifecycleGeneration.get())
        }

        override fun syncActivePool(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
        ) {
            if (!profileMatches(profileId)) return
            val current = activeProfileId
            if (current != null && current != profileId) return
            if (activeSubId == subscriptionId) {
                activePoolProfileId = profileId
                activePool = pool
            }
        }
    }

    private val schedulerStateStore = DesktopStore.schedulerStateStore()
    private val schedulerQueued = AtomicBoolean(false)
    @Volatile
    private var schedulerActive = false
    private val lifecycleLock = Any()
    private val lifecycleGeneration = AtomicLong(0L)
    private val recentHealthLatencies = java.util.ArrayDeque<Long>()
    private val schedulerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vapk-scheduler").apply { isDaemon = true }
    }
    private val diagnosticsWriterLazy = lazy {
        DiagnosticsFileWriter(
            dir = File(DesktopStore.dataDir(), "diagnostics"),
            enabled = { DesktopStore.loadPrefs().diagnosticsEnabled },
            metaFields = mapOf(
                "platform" to "windows",
                "appVersion" to DesktopStore.APP_VERSION,
                "osApi" to "${System.getProperty("os.name").orEmpty()} ${System.getProperty("os.version").orEmpty()}",
                "deviceModel" to "desktop",
                "deepWindowIncluded" to false,
                "xrayIncluded" to false,
            ),
        )
    }
    private val diagnosticsWriter: DiagnosticsFileWriter get() = diagnosticsWriterLazy.value
    private val diagnostics = DiagnosticsSink { schema, event, fields ->
        if (DesktopStore.loadPrefs().diagnosticsEnabled) {
            DiagnosticsPrivacy.configureInstallSalt(DesktopStore.installSalt())
            diagnosticsWriter.emit(schema, event, fields)
        }
    }
    private val schedulerCoordinator: SchedulerCoordinator by lazy {
        SchedulerCoordinator(
            store = refreshStore,
            stateStore = schedulerStateStore,
            runtime = refreshRuntime,
            probeFactory = ProbeSessionFactory { nodes, preferences -> DesktopProbeSession(nodes, preferences) },
            preferencesProvider = ::refreshPreferences,
            subscriptionServiceFactory = { SubscriptionRefreshService(HttpSubscriptionFetcher()) },
            policy = DesktopStore.loadPrefs().let { prefs ->
                com.vapk.core.scheduler.SchedulerPolicy(
                    relativeTop8Enabled = prefs.relativeTop8Enabled,
                    activeAutoCalibrationEnabled = prefs.activeAutoCalibrationEnabled,
                )
            },
            policyProvider = {
                DesktopStore.loadPrefs().let { prefs ->
                    com.vapk.core.scheduler.SchedulerPolicy(
                        relativeTop8Enabled = prefs.relativeTop8Enabled,
                        activeAutoCalibrationEnabled = prefs.activeAutoCalibrationEnabled,
                    )
                }
            },
            diagnostics = diagnostics,
            allowActiveCalibrationProvider = { DesktopStore.loadPrefs().allowActiveCalibration },
            diagnosticsEnabledProvider = { DesktopStore.loadPrefs().diagnosticsEnabled },
            deepDiagnosticsAllowedProvider = {
                val prefs = DesktopStore.loadPrefs()
                prefs.diagnosticsEnabled && prefs.diagnosticsDeepEnabled
            },
        )
    }

    private fun buildTickInput(
        subscriptionId: String,
        profileId: String,
        connected: Boolean,
        manualRefresh: Boolean,
    ): SchedulerTickInput = WindowsNetworkStatus.current().let { net ->
        SchedulerTickInput(
        subscriptionId = subscriptionId,
        profileId = profileId,
        connected = connected,
        isMetered = net.metered,
        isRoaming = net.roaming,
        nowWallMs = System.currentTimeMillis(),
        nowElapsedMs = System.nanoTime() / 1_000_000L,
        localDayKey = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()),
        bootId = desktopBootId,
        manualRefresh = manualRefresh,
        currentHealthy = DesktopRuntime.state().lastHealthHealthy,
        )
    }

    fun flushDiagnostics() {
        if (File(DesktopStore.dataDir(), "diagnostics").exists()) {
            runCatching {
                DiagnosticsPrivacy.configureInstallSalt(DesktopStore.installSalt())
            }
        }
        if (diagnosticsWriterLazy.isInitialized()) runCatching { diagnosticsWriter.flushPending() }
    }

    fun clearDiagnostics(): Boolean {
        val ok = if (diagnosticsWriterLazy.isInitialized()) {
            diagnosticsWriter.clearAll()
        } else {
            com.vapk.core.scheduler.DiagnosticsExporter.clearAll(File(DesktopStore.dataDir(), "diagnostics"))
        }
        emitDiagnostic("scheduler-events/1", "diagnostics_cleared", mapOf("cleared" to ok))
        return ok
    }

    /** Structured local diagnostics (no-op unless the user enabled diagnostics). */
    fun emitDiagnostic(schema: String, event: String, fields: Map<String, Any?>) {
        runCatching { diagnostics.emit(schema, event, fields) }
    }

    fun schedulerTick(subscriptionId: String, expectedGeneration: Long = lifecycleGeneration.get()) {
        if (!isLifecycleGeneration(expectedGeneration)) return
        if (refreshQueued.get()) return
        if (!schedulerQueued.compareAndSet(false, true)) return
        val accepted = runCatching {
            schedulerExecutor.execute {
                try {
                    if (!isLifecycleGeneration(expectedGeneration)) return@execute
                    schedulerActive = true
                    val resolution = DesktopNetworkProfile.resolveProfile()
                    val profileId = when (resolution) {
                        is ProfileResolution.Resolved -> resolution.profileId
                        else -> {
                            cancelScheduler("network_unresolved")
                            DesktopNetworkProfile.lastConfirmedProfileId()
                                ?: com.vapk.core.profile.NetworkProfile.DEFAULT_PROFILE_ID
                        }
                    }
                    val state = DesktopRuntime.state()
                    if (!isLifecycleGeneration(expectedGeneration)) return@execute
                    // Core publishes the detailed current/previous/detail task status itself; keep
                    // the previous summary instead of overwriting it with a shorter legacy message.
                    schedulerCoordinator.tick(
                        buildTickInput(
                            subscriptionId = subscriptionId,
                            profileId = profileId,
                            connected = state.running && state.subscriptionId == subscriptionId,
                            manualRefresh = false,
                        ),
                    )
                } catch (_: Throwable) {
                } finally {
                    schedulerActive = false
                    schedulerQueued.set(false)
                }
            }
        }.isSuccess
        if (!accepted) schedulerQueued.set(false)
    }

    fun startDeepDiagnostics(): String {
        val prefs = DesktopStore.loadPrefs()
        if (!prefs.diagnosticsEnabled || !prefs.diagnosticsDeepEnabled) {
            return "请先在高级设置中开启“诊断日志”和“深度诊断抓取”"
        }
        val state = DesktopRuntime.state()
        if (!state.running) return "请先连接 Vapk 后再开始深度诊断"
        val nodeKey = state.activeNodeKey ?: return "当前没有活动节点"
        val started = runCatching {
            schedulerCoordinator.startDeepWindow(
                nowMs = System.currentTimeMillis(),
                nodeKey = nodeKey,
                nowElapsedMs = System.nanoTime() / 1_000_000L,
                trigger = "manual",
            )
        }.getOrDefault(false)
        if (!started) return "无法开始深度诊断：请确认诊断开关已开启，且测试预算充足"
        val sub = DesktopStore.activeSubscription()
        if (sub != null) schedulerTick(sub.id)
        return "已开始 15 分钟深度诊断（每 2 分钟采样当前节点，自动停止）"
    }

    fun stopDeepDiagnostics() {
        runCatching {
            schedulerExecutor.execute {
                runCatching { schedulerCoordinator.stopDeepWindow("manual") }
            }
        }
    }

    private fun stopDeepDiagnosticsNow(reason: String) {
        runCatching { schedulerCoordinator.stopDeepWindow(reason) }
    }

    fun cancelScheduler(reason: String) {
        runCatching { schedulerCoordinator.cancelCurrent(reason) }
    }

    fun recordManualSwitch(subscriptionId: String, profileId: String, nodeKey: String) {
        runCatching {
            schedulerCoordinator.recordManualSwitch(
                subscriptionId = subscriptionId,
                profileId = profileId,
                nodeKey = nodeKey,
                nowMs = System.currentTimeMillis(),
            )
        }
    }

    fun recordHealthFailover(
        subscriptionId: String,
        profileId: String,
        failedKey: String?,
        successKey: String,
        failedKeys: List<String> = emptyList(),
    ): Boolean = runCatching {
        schedulerCoordinator.recordHealthFailover(
            subscriptionId = subscriptionId,
            profileId = profileId,
            failedKey = failedKey,
            successKey = successKey,
            nowMs = System.currentTimeMillis(),
            failedKeys = failedKeys,
        )
    }.getOrDefault(false)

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
        emitDiagnostic(
            "scheduler-events/1", "lifecycle_event",
            mapOf("action" to "desktop_initialized", "sessionId" to desktopBootId),
        )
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
        synchronized(lifecycleLock) {
            if (shuttingDown) return
            shuttingDown = true
            lifecycleGeneration.incrementAndGet()
            pendingConnect = false
            activeProfileId = null
            activePoolProfileId = null
        }
        runCatching { schedulerCoordinator.cancelCurrent("shutdown") }
        runCatching { schedulerCoordinator.stopDeepWindow("shutdown") }
        emitDiagnostic(
            "scheduler-events/1", "lifecycle_event",
            mapOf("action" to "desktop_shutdown", "sessionId" to desktopBootId),
        )
        cancelPendingRetry()
        stopPeriodic()
        runCatching { if (DesktopRuntime.state().systemProxyEnabled) WindowsProxyManager.disable() }
        runCatching { stopCore() }
        DesktopRuntime.update { it.copy(running = false, connecting = false, updateRunning = false) }
        if (diagnosticsWriterLazy.isInitialized()) runCatching { diagnosticsWriter.close() }
        schedulerQueued.set(false)
        refreshExecutor.shutdownNow()
        controlExecutor.shutdownNow()
        retryScheduler.shutdownNow()
        schedulerExecutor.shutdownNow()
    }

    private fun isLifecycleGeneration(generation: Long): Boolean =
        !shuttingDown && lifecycleGeneration.get() == generation

    private fun isLifecycleAlive(generation: Long): Boolean =
        isLifecycleGeneration(generation) && DesktopRuntime.state().running

    private fun profileMatches(profileId: String): Boolean {
        val resolution = DesktopNetworkProfile.resolveProfile()
        return resolution is ProfileResolution.Resolved && resolution.profileId == profileId
    }

    fun connect() {
        connectInternal(lifecycleGeneration.get())
    }

    private fun connectInternal(expectedGeneration: Long) {
        if (!isLifecycleGeneration(expectedGeneration)) return
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            DesktopRuntime.setError("请先添加订阅")
            DesktopRuntime.update { it.copy(lastHealthHealthy = false) }
            return
        }
        refreshSubscriptionInfo()
        if (DesktopRuntime.state().running || connecting) return
        val resolution = DesktopNetworkProfile.resolveProfile()
        if (resolution !is ProfileResolution.Resolved) {
            DesktopRuntime.setError("当前无可用网络或无法确认网络环境")
            DesktopRuntime.update { it.copy(lastHealthHealthy = false) }
            return
        }
        val profileId = resolution.profileId
        val ownPool = DesktopStore.loadProfilePool(sub.id, profileId)
        val seed = if (ownPool == null) DesktopStore.loadSeedSnapshot(sub.id, profileId) else null
        val pool = ownPool ?: seed?.pool
        if (pool == null || pool.nodes.isEmpty()) {
            val accepted = synchronized(lifecycleLock) {
                if (!isLifecycleGeneration(expectedGeneration)) {
                    false
                } else {
                    pendingConnect = true
                    DesktopRuntime.update {
                        it.copy(statusText = "等待可用节点...", lastError = null, lastHealthHealthy = false)
                    }
                    true
                }
            }
            if (!accepted) return
            if (!isLifecycleGeneration(expectedGeneration)) return
            DesktopRuntime.setUpdateState(true, "正在刷新 ${sub.name}...")
            if (!refreshQueued.get()) refreshSubscription(sub.id, expectedGeneration = expectedGeneration)
            return
        }
        val accepted = synchronized(lifecycleLock) {
            if (!isLifecycleGeneration(expectedGeneration) ||
                DesktopRuntime.state().running || connecting
            ) {
                false
            } else {
                pendingConnect = false
                connecting = true
                activeProfileId = profileId
                synchronized(recentHealthLatencies) { recentHealthLatencies.clear() }
                DesktopRuntime.update { it.copy(statusText = "连接中...", lastError = null, connecting = true) }
                true
            }
        }
        if (!accepted) return
        val seedScores = if (ownPool == null) seed?.scores.orEmpty() else emptyList()
        val queued = runCatching {
            controlExecutor.execute {
                try {
                    connectNow(sub, profileId, pool, seedScores, expectedGeneration)
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    stopCore()
                    if (isLifecycleGeneration(expectedGeneration)) {
                        activeProfileId = null
                        activePoolProfileId = null
                        if (refreshQueued.get() || DesktopRuntime.state().updateRunning) {
                            pendingConnect = true
                        }
                        DesktopRuntime.update {
                            it.copy(
                                running = false,
                                statusText = "连接失败",
                                lastError = msg,
                                connecting = false,
                                lastHealthHealthy = false,
                            )
                        }
                    }
                } finally {
                    if (isLifecycleGeneration(expectedGeneration)) {
                        connecting = false
                        DesktopRuntime.update { it.copy(connecting = false) }
                    }
                }
            }
        }.isSuccess
        if (!queued) {
            connecting = false
            DesktopRuntime.update { it.copy(connecting = false, lastHealthHealthy = false) }
        }
    }

    private fun resumePendingConnectIfValid(subscriptionId: String, expectedGeneration: Long) {
        val accepted = synchronized(lifecycleLock) {
            isLifecycleGeneration(expectedGeneration) &&
                pendingConnect &&
                DesktopStore.activeSubscription()?.id == subscriptionId
        }
        if (accepted) connectInternal(expectedGeneration)
    }

    private fun connectNow(
        sub: SubscriptionConfig,
        profileId: String,
        pool: CandidatePool,
        seedScores: List<NodeScoreRecord> = emptyList(),
        expectedGeneration: Long = lifecycleGeneration.get(),
    ) {
        val prefs = DesktopStore.loadPrefs()
        val ownScores = DesktopStore.loadProfileScores(sub.id, profileId)
        val scores = ownScores.ifEmpty { seedScores }
        val ownSnapshot = DesktopStore.schedulerStateStore().loadSchedulerSnapshot(sub.id, profileId)
        val snapshotCandidates = ownSnapshot?.candidates ?: run {
            val seedProfileId = DesktopStore.loadSeedSnapshot(sub.id, profileId)?.sourceProfileId
            if (seedProfileId != null) {
                DesktopStore.schedulerStateStore().loadSchedulerSnapshot(sub.id, seedProfileId)?.candidates
            } else null
        }.orEmpty()
        val history = StartupPlanner.cachedEntries(scores, snapshotCandidates)
        val topCachedKey = pool.nodes.firstOrNull()?.uniqueKey()
        val manualKey = if (prefs.autoSelect) null else DesktopStore.getManualNodeKey(sub.id)
        val manualInPool = manualKey != null && pool.nodes.any { it.uniqueKey() == manualKey }
        val plan = if (!prefs.autoSelect && !manualInPool) {
            val firstKey = pool.nodes.first().uniqueKey()
            StartupPlan(
                primaryKey = firstKey,
                fallbackKeys = pool.nodes.map { it.uniqueKey() }.filter { it != firstKey },
                reason = "temporary first node (manual lock not in this profile pool)",
            )
        } else {
            StartupPlanner.plan(
                nodes = pool.nodes,
                history = history,
                lastGoodKey = if (prefs.autoSelect) topCachedKey else manualKey,
                manualKey = manualKey,
            )
        }
        val tried = LinkedHashSet<String>()
        val failedKeys = LinkedHashSet<String>()
        var key = plan.primaryKey ?: pool.nodes.firstOrNull()?.uniqueKey()
        var lastError: String? = null
        var attempts = 0
        var profileChanged = false
        val maxAttempts = maxOf(4, pool.nodes.size)
        while (key != null && attempts < maxAttempts) {
            if (!isLifecycleGeneration(expectedGeneration)) {
                stopCore()
                return
            }
            if (!profileMatches(profileId)) {
                profileChanged = true
                break
            }
            tried.add(key)
            attempts++
            val node = pool.nodes.firstOrNull { it.uniqueKey() == key }
            if (node == null) {
                key = StartupPlanner.nextFallback(plan, tried)
                continue
            }
            val announced = synchronized(lifecycleLock) {
                if (!isLifecycleGeneration(expectedGeneration)) {
                    false
                } else {
                    DesktopRuntime.update {
                        it.copy(
                            activeNodeName = node.name,
                            activeServer = node.server,
                            activePort = node.port,
                            activeLabel = "--",
                            activeSpeedMbps = 0.0,
                            activeLatencyMs = -1,
                            activeRankingSpeedMbps = 0.0,
                            activeRankingSampleCount = 0,
                            activeRefSpeedMbps = null,
                            activeRefMeasuredAtMs = 0L,
                            activeRefSource = null,
                        )
                    }
                    true
                }
            }
            if (!announced) {
                stopCore()
                return
            }
            try {
                startCore(sub, pool, node, prefs)
                if (!isLifecycleGeneration(expectedGeneration)) {
                    stopCore()
                    return
                }
                if (healthCheck(prefs, 7000)) {
                    if (!isLifecycleGeneration(expectedGeneration)) {
                        stopCore()
                        return
                    }
                    if (!profileMatches(profileId)) {
                        profileChanged = true
                        stopCore()
                        break
                    }
                    val accepted = synchronized(lifecycleLock) {
                        if (!isLifecycleGeneration(expectedGeneration) || shuttingDown) {
                            false
                        } else {
                            if (failedKeys.isNotEmpty()) DesktopStore.demoteNodes(sub.id, profileId, failedKeys)
                            val syncedPool = if (failedKeys.isNotEmpty()) {
                                DesktopStore.loadProfilePool(sub.id, profileId) ?: pool
                            } else pool
                            activeNode = node
                            activePool = syncedPool
                            activeSubId = sub.id
                            activeProfileId = profileId
                            activePoolProfileId = profileId
                            if (profileMatches(profileId) && prefs.autoSelect) {
                                DesktopStore.setAutoSelectedNodeKey(sub.id, key)
                                DesktopStore.setLastGoodNodeKey(sub.id, key)
                            }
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
                                    activeRankingSpeedMbps = 0.0,
                                    activeRankingSampleCount = 0,
                                    activeRefSpeedMbps = null,
                                    activeRefMeasuredAtMs = 0L,
                                    activeRefSource = null,
                                    lastHealthHealthy = true,
                                    lastError = null,
                                    connecting = false,
                                )
                            }
                            true
                        }
                    }
                    if (!accepted) {
                        stopCore()
                        return
                    }
                    startPeriodic(sub.id)
                    // Enter the scheduler immediately after connect regardless of whether this
                    // profile already has a cached pool (Windows previously waited 2 minutes).
                    maybeRefreshIfStale(sub.id, expectedGeneration)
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
        if (!isLifecycleGeneration(expectedGeneration)) {
            stopCore()
            return
        }
        if (profileChanged) {
            activeProfileId = null
            activePoolProfileId = null
            DesktopRuntime.update {
                it.copy(
                    running = false,
                    statusText = "未连接",
                    lastError = "网络已切换，连接已取消",
                    connecting = false,
                    lastHealthHealthy = false,
                )
            }
            return
        }
        activeProfileId = null
        activePoolProfileId = null
        if (refreshQueued.get() || DesktopRuntime.state().updateRunning) {
            // An early-publish connect attempt failed while probing is still running: wait for
            // the final curated pool and retry automatically.
            if (isLifecycleGeneration(expectedGeneration)) pendingConnect = true
            DesktopRuntime.update {
                it.copy(
                    running = false,
                    statusText = "等待可用节点...",
                    lastError = lastError,
                    connecting = false,
                    lastHealthHealthy = false,
                )
            }
            return
        }
        DesktopRuntime.update {
            it.copy(
                running = false,
                statusText = "未连接",
                lastError = lastError ?: "没有可用节点",
                connecting = false,
                lastHealthHealthy = false,
            )
        }
    }

    fun disconnect() {
        val wasSystemProxy = DesktopRuntime.state().systemProxyEnabled
        synchronized(lifecycleLock) {
            lifecycleGeneration.incrementAndGet()
            pendingConnect = false
            activeProfileId = null
            activePoolProfileId = null
            activePool = null
            activeNode = null
            activeSubId = null
            synchronized(recentHealthLatencies) { recentHealthLatencies.clear() }
            // Mark disconnected synchronously under the lifecycle lock so no concurrent async
            // continuation can observe running=true after disconnect returns.
            DesktopRuntime.update {
                it.copy(
                    running = false,
                    connecting = false,
                    statusText = "未连接",
                    activeNodeKey = null,
                    activeNodeName = "",
                    activeServer = "",
                    activePort = 0,
                    activeLabel = "--",
                    activeSpeedMbps = 0.0,
                    activeLatencyMs = -1,
                    activeRankingSpeedMbps = 0.0,
                    activeRankingSampleCount = 0,
                    activeRefSpeedMbps = null,
                    activeRefMeasuredAtMs = 0L,
                    activeRefSource = null,
                    systemProxyEnabled = false,
                    lastHealthHealthy = false,
                    lastError = null,
                )
            }
        }
        runCatching { schedulerCoordinator.cancelCurrent("vpn_disconnected") }
        runCatching { schedulerCoordinator.stopDeepWindow("vpn_disconnected") }
        cancelPendingRetry()
        stopPeriodic()
        if (wasSystemProxy) runCatching { WindowsProxyManager.disable() }
        val accepted = runCatching {
            controlExecutor.execute { stopCore() }
        }.isSuccess
        if (!accepted) stopCore()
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

    private fun startCore(sub: SubscriptionConfig, pool: CandidatePool, node: ProxyNode, prefs: DesktopPrefs) =
        ProbeCoreMutex.withLock {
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
                directDomains = prefs.directDomains,
                directDnsServer = prefs.directDnsServer,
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
        ProbeCoreMutex.withLock {
            xrayProcess?.let { XrayProcess.stop(it) }
            xrayProcess = null
        }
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

    private fun healthCheck(prefs: DesktopPrefs, timeoutMs: Int = HealthDefaults.TIMEOUT_MS.toInt()): Boolean {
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
        fun scheduleNext(delayMs: Long) {
            if (periodic !== ex || ex.isShutdown) return
            runCatching {
                ex.schedule({
                    val taskGeneration = lifecycleGeneration.get()
                    var nextDelayMs = HealthDefaults.PERIOD_MS
                    try {
                        // Never health-failover while a refresh is probing; probes can make the active
                        // path look temporarily dead and used to switch nodes mid-refresh.
                        if (isLifecycleAlive(taskGeneration) &&
                            !(DesktopRuntime.state().updateRunning || schedulerActive || refreshQueued.get())
                        ) {
                            val resolution = DesktopNetworkProfile.resolveProfile()
                            val profileId = (resolution as? ProfileResolution.Resolved)?.profileId
                            if (profileId != null) {
                                if (profileId != activeProfileId) {
                                    val previousProfileId = activeProfileId
                                    val accepted = synchronized(lifecycleLock) {
                                        if (!isLifecycleAlive(taskGeneration)) {
                                            false
                                        } else {
                                            // Drop the old profile's pool before switching: its nodes must never be
                                            // used for failover or demotion under the new profile.
                                            activeProfileId = profileId
                                            activePool = null
                                            activePoolProfileId = null
                                            healthFailures = 0
                                            synchronized(recentHealthLatencies) { recentHealthLatencies.clear() }
                                            true
                                        }
                                    }
                                    if (accepted) {
                                        emitDiagnostic(
                                            "network-events/1", "network_event",
                                            mapOf(
                                                "source" to "desktop_poll",
                                                "resolutionStatus" to "RESOLVED",
                                                "profileIdBefore" to (previousProfileId ?: ""),
                                                "profileIdAfter" to profileId,
                                                "callbackKind" to "profile_changed",
                                            ),
                                        )
                                        val hasOwnPool = DesktopStore.loadProfilePool(subscriptionId, profileId)
                                            ?.nodes?.isNotEmpty() == true
                                        handleProfileChange(subscriptionId, profileId, taskGeneration)
                                        if (hasOwnPool && isLifecycleAlive(taskGeneration)) {
                                            maybeRefreshIfStale(subscriptionId, taskGeneration)
                                        }
                                    }
                                } else {
                                    val prefs = DesktopStore.loadPrefs()
                                    val activeKeyBefore = DesktopRuntime.state().activeNodeKey
                                    val activeNameBefore = DesktopRuntime.state().activeNodeName
                                    val healthStarted = System.currentTimeMillis()
                                    val healthy = healthCheck(prefs)
                                    if (isLifecycleAlive(taskGeneration)) {
                                        DesktopRuntime.update { it.copy(lastHealthHealthy = healthy) }
                                        val healthMs = (System.currentTimeMillis() - healthStarted).coerceAtLeast(0L)
                                        if (healthy) healthFailures = 0 else healthFailures += 1
                                        val failuresForEvent = healthFailures
                                        var healthAction = "none"
                                        if (!healthy) {
                                            if (healthFailures < 2) {
                                                // Require consecutive failures before a disruptive pool failover;
                                                // retry quickly after the first failure instead of waiting 60s.
                                                healthAction = "retry_pending"
                                                nextDelayMs = HealthDefaults.RETRY_AFTER_FIRST_FAILURE_MS
                                            } else {
                                                val failedKey = DesktopRuntime.state().activeNodeKey
                                                val fallback = tryOrderedPoolFailover(subscriptionId, profileId, failedKey, taskGeneration)
                                                if (fallback) {
                                                    healthAction = "failover_started"
                                                } else {
                                                    healthAction = "refresh_requested"
                                                    if (isLifecycleAlive(taskGeneration)) {
                                                        requestProfileRefresh(subscriptionId, profileId, taskGeneration)
                                                    }
                                                }
                                            }
                                        }
                                        val sortedRecent = synchronized(recentHealthLatencies) { recentHealthLatencies.sorted() }
                                        val baselineMedianMs = when {
                                            sortedRecent.isEmpty() -> 0L
                                            sortedRecent.size % 2 == 1 -> sortedRecent[sortedRecent.size / 2]
                                            else -> (sortedRecent[sortedRecent.size / 2 - 1] + sortedRecent[sortedRecent.size / 2]) / 2L
                                        }
                                        emitDiagnostic(
                                            "health/1", "active_health",
                                            mapOf(
                                                "healthy" to healthy,
                                                "latencyMs" to healthMs,
                                                "timeoutMs" to HealthDefaults.TIMEOUT_MS.toInt(),
                                                "consecutiveFailures" to failuresForEvent,
                                                "action" to healthAction,
                                                "activeNodeId" to (activeKeyBefore?.let {
                                                    DiagnosticsPrivacy.stableShortHash(it)
                                                } ?: ""),
                                                "activeNodeName" to activeNameBefore,
                                                "errorClass" to if (healthy) "NONE" else "HEALTH_FAILED",
                                                "baselineMedianMs" to baselineMedianMs,
                                                "duringProbeWindow" to false,
                                            ),
                                        )
                                        synchronized(recentHealthLatencies) {
                                            recentHealthLatencies.addLast(healthMs.coerceAtMost(HealthDefaults.BASELINE_SAMPLE_CAP_MS))
                                            while (recentHealthLatencies.size > 20) recentHealthLatencies.removeFirst()
                                        }
                                        if (!healthy && failuresForEvent >= 2 &&
                                            (healthAction == "failover_started" || healthAction == "refresh_requested")
                                        ) {
                                            healthFailures = 0
                                        }
                                        if (isLifecycleAlive(taskGeneration)) maybeRefreshIfStale(subscriptionId, taskGeneration)
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        nextDelayMs = HealthDefaults.PERIOD_MS
                    } finally {
                        if (periodic === ex && !ex.isShutdown) scheduleNext(nextDelayMs)
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        }
        scheduleNext(HealthDefaults.WINDOWS_INITIAL_DELAY_MS)
    }

    private fun handleProfileChange(
        subscriptionId: String,
        profileId: String,
        expectedGeneration: Long = lifecycleGeneration.get(),
    ) {
        if (!isLifecycleAlive(expectedGeneration)) return
        val ownPool = DesktopStore.loadProfilePool(subscriptionId, profileId)
        val seed = if (ownPool == null) DesktopStore.loadSeedSnapshot(subscriptionId, profileId) else null
        val effective = when {
            ownPool != null && ownPool.nodes.isNotEmpty() -> ownPool
            ownPool == null -> seed?.pool?.takeIf { it.nodes.isNotEmpty() }
            else -> null
        }
        if (effective == null) {
            val accepted = synchronized(lifecycleLock) {
                if (!isLifecycleAlive(expectedGeneration)) {
                    false
                } else {
                    activePool = null
                    activePoolProfileId = null
                    pendingConnect = true
                    true
                }
            }
            if (!accepted) return
            markDisconnectedAfterSwitchFailure("网络已切换，等待节点池...")
            if (isLifecycleGeneration(expectedGeneration)) {
                scheduleProfileRefreshOrRetry(subscriptionId, profileId, expectedGeneration)
            }
            return
        }
        val prefs = DesktopStore.loadPrefs()
        val manualKey = DesktopStore.getManualNodeKey(subscriptionId)
        val targetKey = if (prefs.autoSelect) {
            effective.nodes.first().uniqueKey()
        } else {
            manualKey?.takeIf { key -> effective.nodes.any { it.uniqueKey() == key } }
                ?: effective.nodes.first().uniqueKey()
        }
        val switched = switchNodeBlocking(
            subscriptionId = subscriptionId,
            profileId = profileId,
            pool = effective,
            nodeKey = targetKey,
            updateManualKey = prefs.autoSelect,
            restoreOnFailure = false,
            scoresOverride = if (ownPool == null) seed?.scores else null,
            expectedGeneration = expectedGeneration,
        )
        if (!switched) {
            // switchNodeBlocking marks the runtime disconnected (running=false) on failure while
            // keeping the same lifecycle generation; use generation equality here, not alive.
            val accepted = synchronized(lifecycleLock) {
                if (!isLifecycleGeneration(expectedGeneration)) {
                    false
                } else {
                    activePool = null
                    activePoolProfileId = null
                    // Keep waiting for the new profile's refresh instead of retrying old-profile nodes.
                    pendingConnect = true
                    true
                }
            }
            if (accepted) scheduleProfileRefreshOrRetry(subscriptionId, profileId, expectedGeneration)
        } else if (ownPool == null && isLifecycleGeneration(expectedGeneration)) {
            // Seed/catalog pools are only a temporary bridge: schedule building this profile's own pool.
            scheduleProfileRefreshOrRetry(subscriptionId, profileId, expectedGeneration)
        }
    }

    private fun cancelPendingRetry() {
        synchronized(retryLock) {
            retryGeneration++
            retryFuture?.cancel(false)
            retryFuture = null
        }
    }

    private fun scheduleRetry(delayMs: Long, block: () -> Unit) {
        if (shuttingDown) return
        synchronized(retryLock) {
            retryFuture?.cancel(false)
            retryGeneration++
            val generation = retryGeneration
            retryFuture = runCatching {
                retryScheduler.schedule({
                    val run = synchronized(retryLock) {
                        if (generation != retryGeneration) {
                            false
                        } else {
                            retryFuture = null
                            true
                        }
                    }
                    if (run && !shuttingDown) block()
                }, delayMs, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun runProfileRetry(
        subscriptionId: String,
        profileId: String,
        expectedGeneration: Long,
    ) {
        if (!isLifecycleGeneration(expectedGeneration)) return
        if (DesktopStore.activeSubscription()?.id != subscriptionId) return
        val currentProfile = DesktopNetworkProfile.currentProfileId()
        if (currentProfile != profileId) {
            // Network changed again before the cooldown expired: schedule for the new current
            // profile instead of silently dropping the pending connect.
            if (isLifecycleGeneration(expectedGeneration) &&
                (pendingConnect || DesktopRuntime.state().running)
            ) {
                scheduleProfileRefreshOrRetry(subscriptionId, currentProfile, expectedGeneration)
            }
            return
        }
        if (pendingConnect) {
            val effective = DesktopStore.loadEffectivePool(subscriptionId)
            if (!effective?.nodes.isNullOrEmpty()) {
                resumePendingConnectIfValid(subscriptionId, expectedGeneration)
                return
            }
        }
        if (isLifecycleGeneration(expectedGeneration)) maybeRefreshIfStale(subscriptionId, expectedGeneration)
    }

    private fun scheduleProfileRefreshOrRetry(
        subscriptionId: String,
        profileId: String,
        expectedGeneration: Long,
    ) {
        if (!isLifecycleGeneration(expectedGeneration)) return
        cancelPendingRetry()
        val now = System.currentTimeMillis()
        val remaining = refreshCooldown.remainingMs(subscriptionId, profileId, now)
        if (remaining > 0L) {
            scheduleRetry(remaining + 100L) {
                if (isLifecycleGeneration(expectedGeneration)) {
                    runProfileRetry(subscriptionId, profileId, expectedGeneration)
                }
            }
        } else if (!requestProfileRefresh(subscriptionId, profileId, expectedGeneration)) {
            // Another subscription may currently occupy the single refresh executor; retry
            // shortly instead of leaving a pendingConnect with no future scheduling.
            if (pendingConnect || DesktopRuntime.state().running) {
                scheduleRetry(10_000L) {
                    if (isLifecycleGeneration(expectedGeneration) &&
                        (pendingConnect || DesktopRuntime.state().running)
                    ) {
                        scheduleProfileRefreshOrRetry(
                            subscriptionId,
                            DesktopNetworkProfile.currentProfileId(),
                            expectedGeneration,
                        )
                    }
                }
            }
        }
    }

    private fun recoverAfterProfileChange(
        subscriptionId: String,
        reason: String?,
        expectedGeneration: Long,
    ) {
        val accepted = synchronized(lifecycleLock) {
            if (!isLifecycleAlive(expectedGeneration)) {
                false
            } else {
                pendingConnect = true
                true
            }
        }
        if (!accepted) return
        markDisconnectedAfterSwitchFailure(reason)
        val current = DesktopNetworkProfile.currentProfileId()
        if (isLifecycleGeneration(expectedGeneration)) {
            scheduleProfileRefreshOrRetry(subscriptionId, current, expectedGeneration)
        }
    }

    private fun requestProfileRefresh(
        subscriptionId: String,
        profileId: String,
        expectedGeneration: Long = lifecycleGeneration.get(),
    ): Boolean {
        if (!isLifecycleGeneration(expectedGeneration)) return false
        val now = System.currentTimeMillis()
        if (refreshCooldown.isBlocked(subscriptionId, profileId, now)) return false
        // Only record the cooldown once the refresh was actually queued.
        if (!refreshSubscription(
                subscriptionId,
                notifyIfRunning = true,
                expectedGeneration = expectedGeneration,
            )
        ) return false
        cancelPendingRetry()
        refreshCooldown.record(subscriptionId, profileId, now)
        return true
    }

    private fun recordAutoSelection(subscriptionId: String, key: String) {
        if (!DesktopStore.loadPrefs().autoSelect) return
        DesktopStore.setAutoSelectedNodeKey(subscriptionId, key)
        DesktopStore.setLastGoodNodeKey(subscriptionId, key)
    }

    /**
     * Tries the persisted pool in curated best-first order, skipping the failed node, and demotes
     * failed nodes after a healthy fallback is found so the fallback becomes rank #1.
     */
    private fun tryOrderedPoolFailover(
        subscriptionId: String,
        profileId: String,
        failedKey: String?,
        expectedGeneration: Long = lifecycleGeneration.get(),
    ): Boolean {
        if (!isLifecycleAlive(expectedGeneration)) return false
        if (!profileMatches(profileId)) {
            recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", expectedGeneration)
            return false
        }
        val pool = (if (activeProfileId == profileId && activePoolProfileId == profileId) activePool else null)
            ?: DesktopStore.loadProfilePool(subscriptionId, profileId)
            ?: return false
        val originalKey = DesktopRuntime.state().activeNodeKey ?: failedKey
        emitDiagnostic(
            "scheduler-events/1", "failover_attempt",
            mapOf(
                "fromNodeId" to (originalKey?.let { DiagnosticsPrivacy.stableShortHash(it) } ?: ""),
                "poolSize" to pool.nodes.size,
            ),
        )
        val candidates = pool.nodes.map { it.uniqueKey() }.filter { it != originalKey }
        val failedKeys = LinkedHashSet<String>()
        originalKey?.let { failedKeys.add(it) }
        var updateFlagged = false
        try {
            for (key in candidates) {
                if (!isLifecycleAlive(expectedGeneration)) return false
                if (!profileMatches(profileId)) {
                    recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", expectedGeneration)
                    return false
                }
                // Ignore our own updateRunning flag; only an external refresh should abort.
                if (refreshQueued.get()) return false
                if (DesktopRuntime.state().updateRunning && !updateFlagged) return false
                val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: continue
                DesktopRuntime.setUpdateState(true, "当前节点不可用，尝试备用节点 ${node.name}...")
                updateFlagged = true
                if (!switchNodeBlocking(
                        subscriptionId, profileId, pool, key,
                        updateManualKey = false,
                        expectedGeneration = expectedGeneration,
                    )
                ) {
                    if (!isLifecycleAlive(expectedGeneration)) return false
                    if (!profileMatches(profileId)) {
                        recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", expectedGeneration)
                        return false
                    }
                    failedKeys.add(key)
                    continue
                }
                if (!isLifecycleAlive(expectedGeneration)) return false
                if (!profileMatches(profileId)) {
                    recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", expectedGeneration)
                    return false
                }
                recordAutoSelection(subscriptionId, key)
                if (!isLifecycleAlive(expectedGeneration)) return false
                if (!profileMatches(profileId)) {
                    recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", expectedGeneration)
                    return false
                }
                if (!isLifecycleAlive(expectedGeneration)) return false
                // Call coordinator outside lifecycleLock: the scheduler thread may hold the
                // Coordinator lock and call back into switchNodeBlocking (which takes
                // lifecycleLock), so nesting them in reverse order would deadlock.
                val recordOk = recordHealthFailover(
                    subscriptionId = subscriptionId,
                    profileId = profileId,
                    failedKey = originalKey,
                    successKey = key,
                    failedKeys = failedKeys.toList(),
                )
                val committed = synchronized(lifecycleLock) {
                    if (!isLifecycleAlive(expectedGeneration)) {
                        false
                    } else {
                        DesktopStore.demoteNodes(subscriptionId, profileId, failedKeys)
                        activePool = DesktopStore.loadProfilePool(subscriptionId, profileId) ?: pool
                        activePoolProfileId = profileId
                        true
                    }
                }
                if (!committed) return false
                if (!recordOk) {
                    emitDiagnostic(
                        "health/1", "health_failover_record_failed",
                        mapOf(
                            "failedCount" to failedKeys.size,
                            "successNodeId" to DiagnosticsPrivacy.stableShortHash(key),
                        ),
                    )
                }
                updateFlagged = false
                DesktopRuntime.setUpdateState(false, "当前节点不可用，已切换到优选池新的第 1 名 ${node.name}")
                return true
            }
            updateFlagged = false
            DesktopRuntime.setUpdateState(false, "备用节点均不可用，准备刷新")
            return false
        } finally {
            if (updateFlagged && !refreshQueued.get()) {
                DesktopRuntime.setUpdateState(false, "已取消备用节点切换")
            }
        }
    }

    private fun stopPeriodic() {
        periodic?.shutdownNow()
        periodic = null
    }

    fun maybeRefreshIfStale(subscriptionId: String, expectedGeneration: Long = lifecycleGeneration.get()) {
        if (!isLifecycleGeneration(expectedGeneration)) return
        val resolution = DesktopNetworkProfile.resolveProfile()
        if (resolution !is ProfileResolution.Resolved) return
        val profileId = resolution.profileId
        if (!DesktopRuntime.state().running) {
            val ownPool = DesktopStore.loadProfilePool(subscriptionId, profileId)
            val last = DesktopStore.getProfileLastUpdate(subscriptionId, profileId) ?: 0L
            val now = System.currentTimeMillis()
            val prefs = DesktopStore.loadPrefs()
            val intervalMs = prefs.refreshIntervalMinutes * 60_000L
            if (ownPool != null && ownPool.nodes.isNotEmpty() && last > 0L && now - last < intervalMs) return
            if (refreshQueued.get() || DesktopRuntime.state().updateRunning) return
            requestProfileRefresh(subscriptionId, profileId, expectedGeneration)
            return
        }
        schedulerTick(subscriptionId, expectedGeneration)
    }

    fun refreshActive() {
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            DesktopRuntime.setError("请先添加订阅")
            return
        }
        if (!DesktopRuntime.state().running) pendingConnect = true
        DesktopRuntime.update { it.copy(lastError = null) }
        refreshSubscription(sub.id, notifyIfRunning = true)
    }

    @Suppress("UNUSED_PARAMETER")
    fun refreshSubscription(
        subscriptionId: String,
        notifyIfRunning: Boolean = false,
        fullScan: Boolean = false,
        expectedGeneration: Long = lifecycleGeneration.get(),
    ): Boolean {
        if (!isLifecycleGeneration(expectedGeneration)) return false
        if (!refreshQueued.compareAndSet(false, true)) return false
        val refreshGeneration = expectedGeneration
        cancelScheduler(if (fullScan) "manual_full_refresh" else "manual_refresh")
        DesktopRuntime.update { it.copy(lastError = null) }
        val queued = runCatching {
            refreshExecutor.execute {
            if (!isLifecycleGeneration(refreshGeneration)) {
                refreshQueued.set(false)
                return@execute
            }
            DesktopRuntime.setUpdateState(
                true,
                if (fullScan) "正在全量刷新订阅（逐节点测速）..." else "正在更新订阅...",
            )
            val resolution = DesktopNetworkProfile.resolveProfile()
            if (resolution !is ProfileResolution.Resolved) {
                val message = "当前无可用网络或无法确认网络环境，更新已取消"
                if (isLifecycleGeneration(refreshGeneration)) {
                    DesktopRuntime.setUpdateState(false, message)
                    pendingConnect = false
                    DesktopRuntime.update {
                        it.copy(lastError = message, statusText = if (!it.running && it.statusText == "等待可用节点...") "未连接" else it.statusText)
                    }
                }
                refreshQueued.set(false)
                return@execute
            }
            val profileId = resolution.profileId
            if (!isLifecycleGeneration(refreshGeneration)) {
                refreshQueued.set(false)
                return@execute
            }
            val outcome = try {
                val state = DesktopRuntime.state()
                val connected = state.running && state.subscriptionId == subscriptionId
                val ownPool = DesktopStore.loadProfilePool(subscriptionId, profileId)
                val seed = if (ownPool == null) DesktopStore.loadSeedSnapshot(subscriptionId, profileId) else null
                val hasPool = (ownPool ?: seed?.pool)?.nodes?.isNotEmpty() == true
                val result = if (DesktopStore.loadSubscriptions().none { it.id == subscriptionId }) {
                    SchedulerTickResult("failed", message = "未找到订阅")
                } else if (fullScan) {
                    schedulerCoordinator.manualFullRefresh(
                        buildTickInput(
                            subscriptionId = subscriptionId,
                            profileId = profileId,
                            connected = connected,
                            manualRefresh = true,
                        ),
                        hasUsablePool = hasPool,
                    )
                } else {
                    schedulerCoordinator.manualRefresh(
                        buildTickInput(
                            subscriptionId = subscriptionId,
                            profileId = profileId,
                            connected = connected,
                            manualRefresh = true,
                        ),
                        hasUsablePool = hasPool,
                    )
                }
                val cancelled = result.action == "cancelled" ||
                    result.action == "profile_mismatch" ||
                    result.action == "subscription_changed"
                val failed = !cancelled && result.action in setOf(
                    "failed", "no_subscription", "fetch_failed", "screen_core_failed",
                    "subscription_deleted", "hold_network",
                )
                val message = result.message.ifBlank {
                    when {
                        cancelled -> "网络已切换，更新已取消"
                        result.switched -> "已更新"
                        else -> "未找到可用节点"
                    }
                }
                val pool = DesktopStore.loadEffectivePool(subscriptionId)
                val bestKey = if (DesktopStore.loadPrefs().autoSelect) {
                    DesktopStore.getAutoSelectedNodeKey(subscriptionId)
                } else {
                    DesktopStore.getManualNodeKey(subscriptionId)
                }
                val bestScore = bestKey?.let { key ->
                    DesktopStore.loadProfileScores(subscriptionId, profileId).firstOrNull { it.nodeKey == key }
                }
                RefreshOutcome(
                    subscriptionId = subscriptionId,
                    profileId = profileId,
                    nodeCount = pool?.nodes?.size ?: 0,
                    duplicatesRemoved = 0,
                    tested = 0,
                    eligible = 0,
                    bestNodeKey = bestKey,
                    bestNodeName = pool?.nodes?.firstOrNull { it.uniqueKey() == bestKey }?.name,
                    bestLabel = bestScore?.label,
                    bestSpeedMbps = bestScore?.speedMbps ?: 0.0,
                    bestLatencyMs = bestScore?.latencyMs ?: -1,
                    message = message,
                    error = if (failed) message else null,
                    cancelled = cancelled,
                )
            } catch (t: Throwable) {
                if (isLifecycleGeneration(refreshGeneration)) {
                    DesktopRuntime.setUpdateState(false, "更新失败：${t.message ?: t.javaClass.simpleName}")
                    DesktopRuntime.update {
                        it.copy(
                            lastError = "更新失败：${t.message ?: t.javaClass.simpleName}",
                            statusText = if (!it.running && it.statusText == "等待可用节点...") "未连接" else it.statusText,
                        )
                    }
                    pendingConnect = false
                }
                refreshQueued.set(false)
                return@execute
            } finally {
                refreshQueued.set(false)
            }
            val outcomeMessage = if (outcome.error == null) {
                // Return the persistent background label to idle; detailed summary is in outcome.
                "空闲"
            } else {
                "更新失败：${outcome.error}"
            }
            DesktopRuntime.setUpdateState(false, outcomeMessage)
            if (!isLifecycleGeneration(refreshGeneration)) return@execute
            if (outcome.error != null) {
                val wasWaiting = pendingConnect
                pendingConnect = false
                DesktopRuntime.update { state ->
                    state.copy(
                        lastError = outcomeMessage,
                        statusText = if (!state.running &&
                            (wasWaiting || state.statusText == "等待可用节点...")
                        ) "未连接" else state.statusText,
                    )
                }
                return@execute
            }
            DesktopRuntime.update { it.copy(lastError = null) }
            val activeId = DesktopStore.getActiveSubscriptionId()
            if (activeId != null && activeId != subscriptionId) return@execute
            if (outcome.cancelled) {
                // Profile changed mid-refresh. If waiting to connect, continue on the new current
                // profile; otherwise the periodic profile-change flow will switch pools/core.
                if (pendingConnect && isLifecycleGeneration(refreshGeneration)) {
                    val effective = DesktopStore.loadEffectivePool(subscriptionId)
                    if (!effective?.nodes.isNullOrEmpty()) {
                        resumePendingConnectIfValid(subscriptionId, refreshGeneration)
                    } else {
                        val current = DesktopStore.currentProfileId()
                        scheduleProfileRefreshOrRetry(subscriptionId, current, refreshGeneration)
                    }
                }
                return@execute
            }
            val running = DesktopRuntime.state().running
            val tracked = activeProfileId
            if (running && tracked != null && tracked != outcome.profileId) {
                // The refresh committed a profile different from the core's active profile; go
                // through the profile-change path instead of just changing activeProfileId.
                runCatching {
                    controlExecutor.execute {
                        val current = DesktopNetworkProfile.currentProfileId()
                        val accepted = synchronized(lifecycleLock) {
                            if (!isLifecycleAlive(refreshGeneration) ||
                                !DesktopRuntime.state().running || activeProfileId == current
                            ) {
                                false
                            } else {
                                activeProfileId = current
                                activePool = null
                                activePoolProfileId = null
                                healthFailures = 0
                                synchronized(recentHealthLatencies) { recentHealthLatencies.clear() }
                                true
                            }
                        }
                        if (accepted) {
                            val hasOwn = DesktopStore.loadProfilePool(subscriptionId, current)
                                ?.nodes?.isNotEmpty() == true
                            handleProfileChange(subscriptionId, current, refreshGeneration)
                            if (hasOwn && isLifecycleAlive(refreshGeneration)) {
                                maybeRefreshIfStale(subscriptionId, refreshGeneration)
                            }
                        }
                    }
                }
            } else {
                synchronized(lifecycleLock) {
                    if (isLifecycleGeneration(refreshGeneration)) activeProfileId = outcome.profileId
                }
            }
            if (pendingConnect && isLifecycleGeneration(refreshGeneration)) {
                val effective = DesktopStore.loadEffectivePool(subscriptionId)
                if (!effective?.nodes.isNullOrEmpty()) {
                    resumePendingConnectIfValid(subscriptionId, refreshGeneration)
                } else if (outcome.profileId != DesktopStore.currentProfileId()) {
                    // Refresh finished for an old profile; retry on the current one.
                    scheduleProfileRefreshOrRetry(subscriptionId, DesktopStore.currentProfileId(), refreshGeneration)
                } else {
                    // Refresh succeeded but current profile has no usable nodes; don't remain
                    // stuck with pendingConnect waiting indefinitely.
                    pendingConnect = false
                    DesktopRuntime.update { state ->
                        if (!state.running && state.statusText == "等待可用节点...") {
                            state.copy(statusText = "未连接")
                        } else state
                    }
                }
            }
            }
        }.isSuccess
        if (!queued) {
            refreshQueued.set(false)
        }
        return true
    }

    private fun markDisconnectedAfterSwitchFailure(message: String?) {
        stopCore()
        if (DesktopRuntime.state().systemProxyEnabled) {
            runCatching { WindowsProxyManager.disable() }
        }
        activeNode = null
        activePool = null
        activePoolProfileId = null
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
                activeRankingSpeedMbps = 0.0,
                activeRankingSampleCount = 0,
                activeRefSpeedMbps = null,
                activeRefMeasuredAtMs = 0L,
                activeRefSource = null,
                systemProxyEnabled = false,
                lastError = message,
            )
        }
    }

    private fun switchContextAlive(generation: Long, profileId: String): Boolean =
        lifecycleGeneration.get() == generation &&
            !shuttingDown &&
            activeProfileId == profileId &&
            DesktopRuntime.state().running

    private fun restoreOldNode(
        generation: Long,
        profileId: String,
        sub: SubscriptionConfig,
        oldPool: CandidatePool,
        oldNode: ProxyNode,
        oldPoolProfileId: String?,
        oldKey: String?,
        prefs: DesktopPrefs,
    ): Boolean {
        if (!switchContextAlive(generation, profileId)) return false
        val started = runCatching { startCore(sub, oldPool, oldNode, prefs) }.isSuccess
        if (!started || !switchContextAlive(generation, profileId)) {
            stopCore()
            return false
        }
        val committed = synchronized(lifecycleLock) {
            if (!switchContextAlive(generation, profileId)) {
                false
            } else {
                activePoolProfileId = oldPoolProfileId
                DesktopRuntime.update {
                    it.copy(
                        activeNodeKey = oldKey,
                        activeNodeName = oldNode.name,
                        activeServer = oldNode.server,
                        activePort = oldNode.port,
                        activeLabel = "--",
                        activeSpeedMbps = 0.0,
                        activeLatencyMs = -1,
                        activeRankingSpeedMbps = 0.0,
                        activeRankingSampleCount = 0,
                        activeRefSpeedMbps = null,
                        activeRefMeasuredAtMs = 0L,
                        activeRefSource = null,
                    )
                }
                true
            }
        }
        if (!committed) {
            stopCore()
        }
        return committed
    }

    /** Restart main core with another node/pool; called from refresh or user action. */
    @Synchronized
    private fun switchNodeBlocking(
        subscriptionId: String,
        profileId: String,
        pool: CandidatePool,
        nodeKey: String,
        updateManualKey: Boolean = true,
        restoreOnFailure: Boolean = true,
        scoresOverride: List<NodeScoreRecord>? = null,
        expectedGeneration: Long = lifecycleGeneration.get(),
    ): Boolean {
        val generationAtStart = expectedGeneration
        if (generationAtStart != lifecycleGeneration.get()) return false
        if (shuttingDown || !DesktopRuntime.state().running) return false
        // activeProfileId is cleared synchronously by disconnect(); requiring equality closes
        // the window where the scheduler thread could resurrect Xray after disconnection.
        if (activeProfileId != profileId) return false
        if (!profileMatches(profileId)) return false
        if (lifecycleGeneration.get() != generationAtStart) return false
        val sub = DesktopStore.loadSubscriptions().firstOrNull { it.id == subscriptionId } ?: return false
        val node = pool.nodes.firstOrNull { it.uniqueKey() == nodeKey } ?: return false
        val prefs = DesktopStore.loadPrefs()
        val oldNode = activeNode
        val oldPool = activePool
        val oldPoolProfileId = activePoolProfileId
        val oldSubId = activeSubId
        val oldKey = oldNode?.uniqueKey()
        return try {
            startCore(sub, pool, node, prefs)
            if (!switchContextAlive(generationAtStart, profileId)) {
                stopCore()
                return false
            }
            if (!healthCheck(prefs, 6000)) {
                stopCore()
                val disconnected = !switchContextAlive(generationAtStart, profileId)
                if (disconnected) {
                    // disconnect()/shutdown() happened while the probe was running.
                    false
                } else {
                    if (restoreOnFailure && oldNode != null && oldPool != null && oldSubId != null) {
                        restoreOldNode(
                            generationAtStart, profileId, sub, oldPool, oldNode,
                            oldPoolProfileId, oldKey, prefs,
                        )
                    } else if (!restoreOnFailure) {
                        markDisconnectedAfterSwitchFailure("节点 ${node.name} 连接检查失败")
                    }
                    false
                }
            } else if (!switchContextAlive(generationAtStart, profileId)) {
                stopCore()
                false
            } else if (!profileMatches(profileId)) {
                stopCore()
                recoverAfterProfileChange(subscriptionId, "网络已切换，连接已取消", generationAtStart)
                false
            } else {
                val committed = synchronized(lifecycleLock) {
                    if (!switchContextAlive(generationAtStart, profileId)) {
                        false
                    } else {
                        activeNode = node
                        activePool = pool
                        activePoolProfileId = profileId
                        activeSubId = sub.id
                        activeProfileId = profileId
                        if (updateManualKey) {
                            if (DesktopStore.loadPrefs().autoSelect) {
                                DesktopStore.setAutoSelectedNodeKey(subscriptionId, nodeKey)
                                DesktopStore.setLastGoodNodeKey(subscriptionId, nodeKey)
                            } else {
                                DesktopStore.setManualNodeKey(subscriptionId, nodeKey)
                            }
                        }
                        val score = (scoresOverride ?: DesktopStore.loadProfileScores(subscriptionId, profileId))
                            .firstOrNull { it.nodeKey == nodeKey }
                        DesktopRuntime.update {
                            it.copy(
                                activeNodeKey = nodeKey,
                                activeNodeName = node.name,
                                activeServer = node.server,
                                activePort = node.port,
                                activeLabel = score?.label ?: "--",
                                activeSpeedMbps = score?.speedMbps ?: 0.0,
                                activeLatencyMs = score?.latencyMs ?: -1,
                                activeRankingSpeedMbps = 0.0,
                                activeRankingSampleCount = 0,
                                activeRefSpeedMbps = null,
                                activeRefMeasuredAtMs = 0L,
                                activeRefSource = null,
                                lastHealthHealthy = true,
                                lastError = null,
                            )
                        }
                        true
                    }
                }
                if (!committed) {
                    stopCore()
                    false
                } else {
                    true
                }
            }
        } catch (t: Throwable) {
            stopCore()
            val message = "切换节点失败：${t.message ?: t.javaClass.simpleName}"
            if (restoreOnFailure) {
                val restored = if (oldNode != null && oldPool != null && oldSubId != null) {
                    restoreOldNode(
                        generationAtStart, profileId, sub, oldPool, oldNode,
                        oldPoolProfileId, oldKey, prefs,
                    )
                } else {
                    false
                }
                if (restored || switchContextAlive(generationAtStart, profileId)) {
                    DesktopRuntime.setError(message)
                }
            } else if (switchContextAlive(generationAtStart, profileId)) {
                markDisconnectedAfterSwitchFailure(message)
            }
            false
        }
    }

    fun selectNode(nodeKey: String) {
        val sub = DesktopStore.activeSubscription() ?: return
        val profileId = DesktopStore.currentProfileId()
        val pool = DesktopStore.loadEffectivePool(sub.id) ?: return
        val node = pool.nodes.firstOrNull { it.uniqueKey() == nodeKey } ?: return
        val prefs = DesktopStore.loadPrefs()
        if (prefs.autoSelect) DesktopStore.savePrefs(prefs.copy(autoSelect = false))
        DesktopStore.setManualNodeKey(sub.id, nodeKey)
        cancelScheduler("manual_switch")
        if (DesktopRuntime.state().running) {
            controlExecutor.execute {
                if (switchNodeBlocking(sub.id, profileId, pool, nodeKey, updateManualKey = true)) {
                    recordManualSwitch(sub.id, profileId, nodeKey)
                }
            }
        } else {
            DesktopRuntime.update {
                it.copy(
                    activeNodeKey = nodeKey,
                    activeNodeName = node.name,
                    activeServer = node.server,
                    activePort = node.port,
                    activeLabel = "--",
                    activeSpeedMbps = 0.0,
                    activeLatencyMs = -1,
                    activeRankingSpeedMbps = 0.0,
                    activeRankingSampleCount = 0,
                    activeRefSpeedMbps = null,
                    activeRefMeasuredAtMs = 0L,
                    activeRefSource = null,
                )
            }
            recordManualSwitch(sub.id, profileId, nodeKey)
        }
    }

    fun setAutoSelect(enabled: Boolean) {
        val prefs = DesktopStore.loadPrefs()
        val sub = DesktopStore.activeSubscription()
        if (!enabled && sub != null) {
            val key = DesktopRuntime.state().activeNodeKey
                ?: DesktopStore.getAutoSelectedNodeKey(sub.id)
                ?: DesktopStore.getManualNodeKey(sub.id)
            if (key != null) {
                DesktopStore.setManualNodeKey(sub.id, key)
                recordManualSwitch(sub.id, DesktopStore.currentProfileId(), key)
            }
        } else if (enabled && sub != null) {
            DesktopStore.setManualNodeKey(sub.id, null)
        }
        DesktopStore.savePrefs(prefs.copy(autoSelect = enabled))
        DesktopRuntime.update { it.copy(lastError = null) }
    }

    fun saveSubscription(config: SubscriptionConfig, isNew: Boolean) {
        val old = DesktopStore.loadSubscriptions().firstOrNull { it.id == config.id }
        val urlChanged = old != null && old.url != config.url
        if (urlChanged) {
            cancelScheduler("subscription_url_changed")
            DesktopStore.resetSubscriptionSources(config.id)
        }
        DesktopStore.upsertSubscription(config)
        emitDiagnostic(
            "scheduler-events/1",
            if (isNew) "subscription_created" else "subscription_updated",
            mapOf(
                "subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(config.id),
                "urlChanged" to urlChanged,
            ),
        )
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
        stopDeepDiagnosticsNow("subscription_deleted")
        cancelScheduler("subscription_deleted")
        emitDiagnostic(
            "scheduler-events/1", "subscription_deleted",
            mapOf("subscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(id)),
        )
        val activeId = DesktopStore.activeSubscription()?.id
        if (activeId == id) {
            if (DesktopRuntime.state().running || pendingConnect) disconnect()
            DesktopStore.setActiveSubscriptionId(null)
        }
        DesktopStore.deleteSubscription(id)
        refreshCooldown.clearSubscription(id)
        if (DesktopStore.getActiveSubscriptionId() == null) {
            DesktopStore.setActiveSubscriptionId(DesktopStore.loadSubscriptions().firstOrNull { it.enabled }?.id)
        }
        refreshSubscriptionInfo()
    }

    fun setActiveSubscription(id: String) {
        val previousId = DesktopStore.getActiveSubscriptionId()
        stopDeepDiagnosticsNow("subscription_switch")
        cancelScheduler("subscription_switch")
        emitDiagnostic(
            "scheduler-events/1", "subscription_switch",
            mapOf(
                "fromSubscriptionIdHash" to (previousId?.let { DiagnosticsPrivacy.stableShortHash(it) } ?: ""),
                "toSubscriptionIdHash" to DiagnosticsPrivacy.stableShortHash(id),
            ),
        )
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
            activeProfileId = null
            activePool = null
            activePoolProfileId = null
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
                    activeRankingSpeedMbps = 0.0,
                    activeRankingSampleCount = 0,
                    activeRefSpeedMbps = null,
                    activeRefMeasuredAtMs = 0L,
                    activeRefSource = null,
                )
            }
        }
        if (pendingConnect) resumePendingConnectIfValid(id, lifecycleGeneration.get())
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
        val activeSub = DesktopStore.activeSubscription()
        if (activeSub != null && old.autoSelect != newPrefs.autoSelect) {
            if (newPrefs.autoSelect) {
                DesktopStore.setManualNodeKey(activeSub.id, null)
            } else {
                val key = DesktopRuntime.state().activeNodeKey ?: DesktopStore.getAutoSelectedNodeKey(activeSub.id)
                if (key != null) DesktopStore.setManualNodeKey(activeSub.id, key)
            }
        }
        val changedKeys = ArrayList<String>()
        if (old.autoConnect != newPrefs.autoConnect) changedKeys.add("autoConnect")
        if (old.autoSelect != newPrefs.autoSelect) changedKeys.add("autoSelect")
        if (old.minimizeToTray != newPrefs.minimizeToTray) changedKeys.add("minimizeToTray")
        if (old.socksPort != newPrefs.socksPort) changedKeys.add("socksPort")
        if (old.httpPort != newPrefs.httpPort) changedKeys.add("httpPort")
        if (old.refreshIntervalMinutes != newPrefs.refreshIntervalMinutes) changedKeys.add("refreshIntervalMinutes")
        if (old.testConcurrency != newPrefs.testConcurrency) changedKeys.add("testConcurrency")
        if (old.speedTestBytes != newPrefs.speedTestBytes) changedKeys.add("speedTestBytes")
        if (old.latencyTestUrl != newPrefs.latencyTestUrl) changedKeys.add("latencyTestUrl")
        if (old.speedTestUrl != newPrefs.speedTestUrl) changedKeys.add("speedTestUrl")
        if (old.gfwlistUrl != newPrefs.gfwlistUrl) changedKeys.add("gfwlistUrl")
        if (old.geositeUrl != newPrefs.geositeUrl) changedKeys.add("geositeUrl")
        if (old.geoipUrl != newPrefs.geoipUrl) changedKeys.add("geoipUrl")
        if (old.directDomains != newPrefs.directDomains) changedKeys.add("directDomains")
        if (old.directDnsServer != newPrefs.directDnsServer) changedKeys.add("directDnsServer")
        if (old.diagnosticsEnabled != newPrefs.diagnosticsEnabled) changedKeys.add("diagnosticsEnabled")
        if (old.diagnosticsDeepEnabled != newPrefs.diagnosticsDeepEnabled) changedKeys.add("diagnosticsDeepEnabled")
        if (old.allowActiveCalibration != newPrefs.allowActiveCalibration) changedKeys.add("allowActiveCalibration")
        emitDiagnostic(
            "scheduler-events/1", "settings_changed",
            mapOf(
                "changedKeys" to changedKeys,
                "diagnosticsEnabled" to newPrefs.diagnosticsEnabled,
                "diagnosticsDeepEnabled" to newPrefs.diagnosticsDeepEnabled,
                "allowActiveCalibration" to newPrefs.allowActiveCalibration,
            ),
        )
        if (!newPrefs.diagnosticsEnabled) stopDeepDiagnostics()
        if (newPrefs.diagnosticsEnabled) {
            runCatching { DiagnosticsPrivacy.configureInstallSalt(DesktopStore.installSalt()) }
        }
        val wasSystemProxy = DesktopRuntime.state().systemProxyEnabled
        val running = DesktopRuntime.state().running
        val portsChanged = old.socksPort != newPrefs.socksPort || old.httpPort != newPrefs.httpPort
        val directRulesChanged = old.directDomains != newPrefs.directDomains ||
            old.directDnsServer != newPrefs.directDnsServer
        if (portsChanged || directRulesChanged) {
            if (portsChanged && wasSystemProxy) runCatching { WindowsProxyManager.disable() }
            if (running) {
                DesktopRuntime.update {
                    it.copy(
                        systemProxyEnabled = if (portsChanged) false else it.systemProxyEnabled,
                        statusText = if (portsChanged) "应用新端口..." else "应用新分流设置...",
                    )
                }
                controlExecutor.execute {
                    val sub = DesktopStore.activeSubscription()
                    val profileId = DesktopStore.currentProfileId()
                    val pool = sub?.let { DesktopStore.loadEffectivePool(it.id) }
                    val key = DesktopRuntime.state().activeNodeKey
                    if (sub != null && pool != null && key != null) {
                        val ok = switchNodeBlocking(
                            sub.id,
                            profileId,
                            pool,
                            key,
                            updateManualKey = false,
                        )
                        if (ok && wasSystemProxy && portsChanged) setSystemProxyEnabled(true)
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
                if (!DesktopRuntime.state().running) {
                    DesktopRuntime.setUpdateState(false, "请先连接后再通过代理更新分流规则（当前继续使用内置规则）")
                    return@execute
                }
                val assetDir = DesktopStore.assetDir()
                val result = RuleAssetUpdater.update(
                    gfwlistUrl = prefs.gfwlistUrl,
                    geositeUrl = prefs.geositeUrl,
                    gfwlistFile = File(assetDir, "gfwlist.txt"),
                    geositeFile = File(assetDir, "geosite.dat"),
                    socksPort = prefs.socksPort,
                )
                val messages = ArrayList<String>()
                if (result.message.isNotBlank()) messages.add(result.message)
                val geoipResult = runCatching {
                    RuleAssetUpdater.downloadDatFile(
                        prefs.geoipUrl,
                        File(assetDir, "geoip.dat"),
                        socksPort = prefs.socksPort,
                    )
                }
                geoipResult.onSuccess { size -> messages.add("geoip: ${size / 1024} KB") }
                    .onFailure { messages.add("geoip update failed: ${it.message ?: it.javaClass.simpleName}") }
                if (result.gfwlistUpdated || result.geositeUpdated || geoipResult.isSuccess) {
                    DesktopStore.setRuleUpdatedAt(System.currentTimeMillis())
                }
                if (DesktopRuntime.state().running) {
                    controlExecutor.execute {
                        val sub = DesktopStore.activeSubscription()
                        val profileId = DesktopStore.currentProfileId()
                        val pool = sub?.let { DesktopStore.loadEffectivePool(it.id) }
                        val key = DesktopRuntime.state().activeNodeKey
                        if (sub != null && pool != null && key != null) {
                            switchNodeBlocking(
                                sub.id,
                                profileId,
                                pool,
                                key,
                                updateManualKey = false,
                            )
                        }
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
