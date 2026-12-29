package com.vapk.tv.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.profile.ProfileRefreshCooldown
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshOutcome
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.refresh.SeedSnapshot
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.DiagnosticsFileWriter
import com.vapk.core.scheduler.DiagnosticsPrivacy
import com.vapk.core.scheduler.DiagnosticsSink
import com.vapk.core.scheduler.SchedulerCoordinator
import com.vapk.core.scheduler.SchedulerTickInput
import com.vapk.core.scheduler.SchedulerTickResult
import java.io.File
import com.vapk.core.subscription.HttpSubscriptionFetcher
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.SubscriptionRefreshService
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.NetworkProfileResolver
import com.vapk.tv.probe.AndroidProbeSession
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import com.vapk.tv.xray.ActivePathChecker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android adapter around the shared core incremental scheduler. Keeps only Android scheduling, storage,
 * native probe transport and runtime switching.
 */
object BackgroundUpdateManager {
    private const val PROFILE_REFRESH_COOLDOWN_MS = 5 * 60_000L
    private val refreshQueued = AtomicBoolean(false)
    private val refreshCooldown = ProfileRefreshCooldown(PROFILE_REFRESH_COOLDOWN_MS)

    private val single = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vapk-update").apply { isDaemon = true }
    }

    private val store = object : RefreshStore {
        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            AppRepository.loadSubscriptionById(subscriptionId)

        override fun currentProfileId(): String =
            NetworkProfileResolver.currentProfileId(VapkRuntime.context())

        override fun currentProfileResolution(): ProfileResolution =
            NetworkProfileResolver.resolveProfile(VapkRuntime.context())

        override fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool? =
            AppRepository.loadProfilePool(subscriptionId, profileId)

        override fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool) =
            AppRepository.saveProfilePool(subscriptionId, profileId, pool)

        override fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord> =
            AppRepository.loadProfileScores(subscriptionId, profileId)

        override fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>) =
            AppRepository.saveProfileScores(subscriptionId, profileId, scores)

        override fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long? =
            AppRepository.getProfileLastUpdate(subscriptionId, profileId)

        override fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?) =
            AppRepository.setProfileLastUpdate(subscriptionId, profileId, timestamp)

        override fun clearProfile(subscriptionId: String, profileId: String) =
            AppRepository.clearProfile(subscriptionId, profileId)

        override fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? =
            AppRepository.loadSeedSnapshot(subscriptionId, excludeProfileId)

        override fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot =
            AppRepository.loadNodeCatalog(subscriptionId)

        override fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot) =
            AppRepository.saveNodeCatalog(subscriptionId, snapshot)

        override fun getActiveSubscriptionId(): String? =
            AppRepository.getActiveSubscriptionId()

        override fun getManualNodeKey(subscriptionId: String): String? =
            AppRepository.getManualNodeKey(subscriptionId)

        override fun setManualNodeKey(subscriptionId: String, key: String?) =
            AppRepository.setManualNodeKey(subscriptionId, key)

        override fun getAutoSelectedNodeKey(subscriptionId: String): String? =
            AppRepository.getAutoSelectedNodeKey(subscriptionId)

        override fun setAutoSelectedNodeKey(subscriptionId: String, key: String?) =
            AppRepository.setAutoSelectedNodeKey(subscriptionId, key)

        override fun getLastGoodNodeKey(subscriptionId: String): String? =
            AppRepository.getLastGoodNodeKey(subscriptionId)

        override fun setLastGoodNodeKey(subscriptionId: String, key: String?) =
            AppRepository.setLastGoodNodeKey(subscriptionId, key)

        override fun loadAutoSelect(): Boolean =
            AppRepository.loadPreferences().autoSelect

        override fun getTestBytesUsedToday(subscriptionId: String): Long =
            AppRepository.getTestBytesUsedToday(subscriptionId)

        override fun addTestBytesUsedToday(subscriptionId: String, bytes: Long) =
            AppRepository.addTestBytesUsedToday(subscriptionId, bytes)

        override fun upsertSubscription(config: SubscriptionConfig) =
            AppRepository.upsertSubscription(config)
    }

    private val runtime = object : RefreshRuntime {
        override fun activeNodeKey(): String? = VapkRuntime.state().activeNodeKey

        override fun isConnectedTo(subscriptionId: String): Boolean {
            val state = VapkRuntime.state()
            return state.connected && state.subscriptionId == subscriptionId
        }

        override fun setUpdateState(running: Boolean, status: String) =
            VapkRuntime.setUpdateState(running, status)

        override fun updateTaskStatus(
            running: Boolean,
            current: String,
            previous: String,
            detail: String,
        ) = VapkRuntime.setTaskStatus(running, current, previous, detail)

        override fun switchToNode(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            nodeKey: String,
        ): Boolean {
            if (currentProfileId() != profileId) return false
            val previousKey = VapkRuntime.state().activeNodeKey
            val previousPool = AppRepository.loadProfilePool(subscriptionId, profileId)
            val ok = if (VapkVpnService.switchNode(nodeKey, profileId)) {
                true
            } else {
                VapkVpnService.reloadWithPool(subscriptionId, profileId, pool, nodeKey)
            }
            if (!ok) return false
            if (ActivePathChecker.check()) {
                VapkRuntime.update { it.copy(lastHealthHealthy = true) }
                return true
            }
            // New path failed health verification: restore the previous node/config and report
            // failure so the scheduler applies cooldown without overwriting scores/pool.
            if (previousKey != null) {
                val restored = VapkVpnService.switchNode(previousKey, profileId) ||
                    (previousPool != null && VapkVpnService.reloadWithPool(subscriptionId, profileId, previousPool, previousKey))
                if (restored) {
                    VapkRuntime.update { it.copy(activeNodeKey = previousKey, lastHealthHealthy = false) }
                } else {
                    VapkRuntime.update { it.copy(lastHealthHealthy = false) }
                }
            } else {
                VapkRuntime.update { it.copy(lastHealthHealthy = false) }
            }
            return false
        }

        override fun updateActiveScore(profileId: String, record: NodeScoreRecord) {
            if (currentProfileId() != profileId) return
            VapkVpnService.updateActiveScore(profileId, record)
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
            if (currentProfileId() != profileId) return
            VapkVpnService.updateActiveMetrics(
                profileId = profileId,
                record = record,
                rankingSpeedMbps = rankingSpeedMbps,
                rankingSampleCount = rankingSampleCount,
                activeRefSpeedMbps = activeRefSpeedMbps,
                activeRefMeasuredAtMs = activeRefMeasuredAtMs,
                activeRefSource = activeRefSource,
            )
        }

        override fun syncActivePool(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
        ) {
            if (currentProfileId() != profileId) return
            VapkVpnService.syncActivePool(subscriptionId, profileId, pool)
        }
    }

    private fun currentProfileId(): String = NetworkProfileResolver.currentProfileId(VapkRuntime.context())

    private fun ProfileResolution.lastKnownProfileId(): String =
        NetworkProfileResolver.lastConfirmedProfileId() ?: NetworkProfileResolver.currentProfileId(VapkRuntime.context())

    private val probeFactory = ProbeSessionFactory { nodes, preferences ->
        AndroidProbeSession(nodes, preferences)
    }

    private val schedulerStateStore = AppRepository.schedulerStateStore()
    private val schedulerQueued = AtomicBoolean(false)
    @Volatile
    private var schedulerActive = false
    private val schedulerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vapk-scheduler").apply { isDaemon = true }
    }
    private fun appVersion(): String = runCatching {
        val ctx = VapkRuntime.context()
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    private val diagnosticsWriterLazy = lazy {
        DiagnosticsFileWriter(
            dir = File(VapkRuntime.context().filesDir, "diagnostics"),
            enabled = { AppRepository.loadPreferences().diagnosticsEnabled },
            metaFields = mapOf(
                "platform" to "android",
                "appVersion" to appVersion(),
                "osApi" to "Android ${Build.VERSION.SDK_INT}",
                "deviceModel" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "deepWindowIncluded" to false,
                "xrayIncluded" to false,
            ),
        )
    }
    private val diagnosticsWriter: DiagnosticsFileWriter get() = diagnosticsWriterLazy.value
    private val diagnostics = DiagnosticsSink { schema, event, fields ->
        if (AppRepository.loadPreferences().diagnosticsEnabled) {
            DiagnosticsPrivacy.configureInstallSalt(AppRepository.installSalt())
            diagnosticsWriter.emit(schema, event, fields)
        }
    }
    private val schedulerCoordinator: SchedulerCoordinator by lazy {
        SchedulerCoordinator(
            store = store,
            stateStore = schedulerStateStore,
            runtime = runtime,
            probeFactory = probeFactory,
            preferencesProvider = ::refreshPreferences,
            subscriptionServiceFactory = { SubscriptionRefreshService(HttpSubscriptionFetcher()) },
            policy = AppRepository.loadPreferences().let { prefs ->
                com.vapk.core.scheduler.SchedulerPolicy(
                    relativeTop8Enabled = prefs.relativeTop8Enabled,
                    activeAutoCalibrationEnabled = prefs.activeAutoCalibrationEnabled,
                )
            },
            policyProvider = {
                AppRepository.loadPreferences().let { prefs ->
                    com.vapk.core.scheduler.SchedulerPolicy(
                        relativeTop8Enabled = prefs.relativeTop8Enabled,
                        activeAutoCalibrationEnabled = prefs.activeAutoCalibrationEnabled,
                    )
                }
            },
            diagnostics = diagnostics,
            allowActiveCalibrationProvider = { AppRepository.loadPreferences().allowActiveCalibration },
            diagnosticsEnabledProvider = { AppRepository.loadPreferences().diagnosticsEnabled },
            deepDiagnosticsAllowedProvider = {
                val prefs = AppRepository.loadPreferences()
                prefs.diagnosticsEnabled && prefs.diagnosticsDeepEnabled
            },
        )
    }

    private fun refreshPreferences() = AppRepository.loadPreferences().let { prefs ->
        RefreshPreferences(
            autoSelect = prefs.autoSelect,
            refreshIntervalMinutes = prefs.refreshIntervalMinutes,
            testConcurrency = prefs.testConcurrency,
            speedTestBytes = prefs.speedTestBytes,
            latencyTestUrl = prefs.latencyTestUrl,
            speedTestUrl = prefs.speedTestUrl,
        )
    }

    private fun networkMeteredRoaming(context: Context): Pair<Boolean, Boolean> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeCaps = runCatching { cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        // While our VPN is the default network its capabilities may not mirror the underlying
        // transport; inspect the first validated non-VPN network so metered detection stays accurate.
        val caps = if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            runCatching {
                cm?.allNetworks?.firstNotNullOfOrNull { network ->
                    val c = cm.getNetworkCapabilities(network)
                    if (c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ) c else null
                }
            }.getOrNull()
        } else {
            activeCaps
        }
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)?.let { !it } ?: false
        val roaming = if (Build.VERSION.SDK_INT >= 28) {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) == false
        } else false
        return metered to roaming
    }

    private fun buildTickInput(
        context: Context,
        subscriptionId: String,
        profileId: String,
        connected: Boolean,
        manualRefresh: Boolean,
    ): SchedulerTickInput {
        val (metered, roaming) = networkMeteredRoaming(context)
        val dayKey = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val bootId = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toString()
        }.getOrDefault("0")
        return SchedulerTickInput(
            subscriptionId = subscriptionId,
            profileId = profileId,
            connected = connected,
            isMetered = metered,
            isRoaming = roaming,
            nowWallMs = System.currentTimeMillis(),
            nowElapsedMs = SystemClock.elapsedRealtime(),
            localDayKey = dayKey,
            bootId = bootId,
            manualRefresh = manualRefresh,
            currentHealthy = VapkRuntime.state().lastHealthHealthy,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun refresh(
        context: Context,
        subscriptionId: String,
        profileIdOverride: String? = null,
        fullScan: Boolean = false,
        onDone: (RefreshOutcome) -> Unit = {},
    ): Boolean {
        if (!refreshQueued.compareAndSet(false, true)) return false
        cancelScheduler(if (fullScan) "manual_full_refresh" else "manual_refresh")
        single.execute {
            VapkRuntime.setUpdateState(
                true,
                if (fullScan) "正在全量刷新订阅（逐节点测速）..." else "正在更新订阅...",
            )
            val resolution = NetworkProfileResolver.resolveProfile(context)
            if (resolution !is ProfileResolution.Resolved) {
                val message = "当前无可用网络或无法确认网络环境，更新已取消"
                VapkRuntime.setUpdateState(false, message)
                onDone(
                    RefreshOutcome(
                        subscriptionId = subscriptionId,
                        profileId = profileIdOverride ?: resolution.lastKnownProfileId(),
                        nodeCount = 0,
                        duplicatesRemoved = 0,
                        tested = 0,
                        eligible = 0,
                        bestNodeKey = null,
                        bestNodeName = null,
                        bestLabel = null,
                        bestSpeedMbps = 0.0,
                        bestLatencyMs = -1,
                        message = message,
                        error = message,
                    ),
                )
                refreshQueued.set(false)
                return@execute
            }
            val profileId = profileIdOverride ?: resolution.profileId
            try {
                val state = VapkRuntime.state()
                val connected = state.connected && state.subscriptionId == subscriptionId
                val hasPool = AppRepository.loadProfilePool(subscriptionId, profileId)?.nodes?.isNotEmpty() == true ||
                    AppRepository.loadSeedSnapshot(subscriptionId, profileId)?.pool?.nodes?.isNotEmpty() == true
                val result = if (AppRepository.loadSubscriptionById(subscriptionId) == null) {
                    SchedulerTickResult("failed", message = "未找到订阅")
                } else if (fullScan) {
                    schedulerCoordinator.manualFullRefresh(
                        buildTickInput(context, subscriptionId, profileId, connected, manualRefresh = true),
                        hasUsablePool = hasPool,
                    )
                } else {
                    schedulerCoordinator.manualRefresh(
                        buildTickInput(context, subscriptionId, profileId, connected, manualRefresh = true),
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
                val pool = AppRepository.loadEffectivePool(subscriptionId)
                val bestKey = if (AppRepository.loadPreferences().autoSelect) {
                    AppRepository.getAutoSelectedNodeKey(subscriptionId)
                } else {
                    AppRepository.getManualNodeKey(subscriptionId)
                }
                val outcome = RefreshOutcome(
                    subscriptionId = subscriptionId,
                    profileId = profileId,
                    nodeCount = pool?.nodes?.size ?: 0,
                    duplicatesRemoved = 0,
                    tested = 0,
                    eligible = 0,
                    bestNodeKey = bestKey,
                    bestNodeName = pool?.nodes?.firstOrNull { it.uniqueKey() == bestKey }?.name,
                    bestLabel = bestKey?.let { key ->
                        AppRepository.loadProfileScores(subscriptionId, profileId)
                            .firstOrNull { it.nodeKey == key }?.label
                    },
                    bestSpeedMbps = bestKey?.let { key ->
                        AppRepository.loadProfileScores(subscriptionId, profileId)
                            .firstOrNull { it.nodeKey == key }?.speedMbps
                    } ?: 0.0,
                    bestLatencyMs = bestKey?.let { key ->
                        AppRepository.loadProfileScores(subscriptionId, profileId)
                            .firstOrNull { it.nodeKey == key }?.latencyMs
                    } ?: -1,
                    message = message,
                    error = if (failed) message else null,
                    cancelled = cancelled,
                )
                // Product summary is delivered through onDone/Toast; the persistent background
                // status returns to idle instead of looking like a stalled progress counter.
                VapkRuntime.setUpdateState(false, if (failed) "更新失败: $message" else "空闲")
                onDone(outcome)
            } catch (t: Throwable) {
                VapkRuntime.setUpdateState(false, "更新失败: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                if (VapkRuntime.state().updateRunning) {
                    VapkRuntime.setUpdateState(false, "更新失败")
                }
                refreshQueued.set(false)
            }
        }
        return true
    }

    /**
     * Shared per-profile cooldown entry used by profile-change, empty-pool and health-failure
     * scheduling. The first attempt for a profile proceeds immediately; retries within the
     * cooldown window are suppressed to avoid burning quota every periodic tick.
     */
    fun refreshWithCooldown(
        context: Context,
        subscriptionId: String,
        profileId: String = currentProfileId(),
    ): Boolean {
        val now = System.currentTimeMillis()
        if (refreshCooldown.isBlocked(subscriptionId, profileId, now)) return false
        val queued = refresh(context, subscriptionId, profileIdOverride = profileId)
        if (queued) refreshCooldown.record(subscriptionId, profileId, now)
        return queued
    }

    fun clearProfileCooldowns(subscriptionId: String) {
        refreshCooldown.clearSubscription(subscriptionId)
    }

    /**
     * Called after VpnService has established the fast startup path. Runs a background refresh
     * and stability test when the cached snapshot is stale (or never tested).
     */
    fun onServiceConnected(subscriptionId: String) {
        maybeRefreshIfStale(subscriptionId)
    }

    /**
     * Incremental scheduler tick: fetches/screens when due, runs at most one non-active
     * ROUTINE/CONFIRM slot per call, and hot-switches only when the core policy accepts.
     */
    fun schedulerTick(context: Context, subscriptionId: String) {
        if (refreshQueued.get()) return
        if (!schedulerQueued.compareAndSet(false, true)) return
        schedulerExecutor.execute {
            try {
                schedulerActive = true
                val resolution = NetworkProfileResolver.resolveProfile(context)
                val profileId = when (resolution) {
                    is ProfileResolution.Resolved -> resolution.profileId
                    else -> {
                        cancelScheduler("network_unresolved")
                        NetworkProfileResolver.lastConfirmedProfileId()
                            ?: com.vapk.core.profile.NetworkProfile.DEFAULT_PROFILE_ID
                    }
                }
                val state = VapkRuntime.state()
                val connected = state.connected && state.subscriptionId == subscriptionId
                // Core publishes the detailed current/previous/detail task status itself; keep
                // the previous summary instead of overwriting it with a shorter legacy message.
                schedulerCoordinator.tick(
                    buildTickInput(context, subscriptionId, profileId, connected, manualRefresh = false),
                )
            } catch (_: Throwable) {
            } finally {
                schedulerActive = false
                schedulerQueued.set(false)
            }
        }
    }

    fun diagnosticsDir(): File = File(VapkRuntime.context().filesDir, "diagnostics")

    fun flushDiagnostics() {
        if (diagnosticsDir().exists()) {
            runCatching {
                DiagnosticsPrivacy.configureInstallSalt(AppRepository.installSalt())
            }
        }
        if (diagnosticsWriterLazy.isInitialized()) runCatching { diagnosticsWriter.flushPending() }
    }

    fun clearDiagnostics(): Boolean {
        val ok = if (diagnosticsWriterLazy.isInitialized()) {
            diagnosticsWriter.clearAll()
        } else {
            com.vapk.core.scheduler.DiagnosticsExporter.clearAll(diagnosticsDir())
        }
        emitDiagnostic("scheduler-events/1", "diagnostics_cleared", mapOf("cleared" to ok))
        return ok
    }

    /** Structured local diagnostics (no-op unless the user enabled diagnostics). */
    fun emitDiagnostic(schema: String, event: String, fields: Map<String, Any?>) {
        runCatching { diagnostics.emit(schema, event, fields) }
    }

    fun isSchedulerActive(): Boolean = schedulerActive

    fun isRefreshActive(): Boolean = refreshQueued.get() || schedulerActive || VapkRuntime.state().updateRunning

    fun startDeepDiagnostics(): String {
        val prefs = AppRepository.loadPreferences()
        if (!prefs.diagnosticsEnabled || !prefs.diagnosticsDeepEnabled) {
            return "请先在高级设置中开启“诊断日志”和“深度诊断抓取”"
        }
        val state = VapkRuntime.state()
        if (!state.connected) return "请先连接 Vapk 后再开始深度诊断"
        val subId = state.subscriptionId ?: AppRepository.getActiveSubscriptionId() ?: return "当前没有活动订阅"
        val nodeKey = state.activeNodeKey
        val (metered, roaming) = networkMeteredRoaming(VapkRuntime.context())
        val started = runCatching {
            schedulerCoordinator.startDeepWindow(
                nowMs = System.currentTimeMillis(),
                nodeKey = nodeKey,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                trigger = "manual",
                isMetered = metered,
                isRoaming = roaming,
            )
        }.getOrDefault(false)
        if (!started) return "无法开始深度诊断：请确认诊断开关已开启，且当前非计量/漫游或测试预算充足"
        schedulerTick(VapkRuntime.context(), subId)
        return "已开始 15 分钟深度诊断（每 2 分钟采样当前节点，自动停止）"
    }

    fun stopDeepDiagnostics(reason: String = "manual") {
        schedulerExecutor.execute {
            runCatching { schedulerCoordinator.stopDeepWindow(reason) }
        }
    }

    fun cancelScheduler(reason: String) {
        runCatching { schedulerCoordinator.cancelCurrent(reason) }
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

    fun recordManualSwitch(subscriptionId: String, nodeKey: String) {
        runCatching {
            schedulerCoordinator.recordManualSwitch(
                subscriptionId = subscriptionId,
                profileId = currentProfileId(),
                nodeKey = nodeKey,
                nowMs = System.currentTimeMillis(),
            )
        }
    }

    /**
     * User-initiated hot switch from the node list: cancels any in-flight scheduler slot,
     * verifies the new active path and rolls back when verification fails.
     */
    fun switchManualNode(nodeKey: String, profileId: String = currentProfileId()): Boolean {
        cancelScheduler("manual_switch")
        val previousKey = VapkRuntime.state().activeNodeKey
        val previousPool = VapkRuntime.state().subscriptionId?.let { subId ->
            AppRepository.loadProfilePool(subId, profileId)
        }
        val ok = VapkVpnService.switchNode(nodeKey, profileId)
        if (!ok) return false
        if (ActivePathChecker.check()) {
            VapkRuntime.update { it.copy(lastHealthHealthy = true) }
            return true
        }
        if (previousKey != null) {
            val restored = VapkVpnService.switchNode(previousKey, profileId) ||
                (previousPool != null && VapkRuntime.state().subscriptionId?.let { subId ->
                    VapkVpnService.reloadWithPool(subId, profileId, previousPool, previousKey)
                } == true)
            if (restored) {
                VapkRuntime.update { it.copy(activeNodeKey = previousKey, lastHealthHealthy = false) }
            } else {
                VapkRuntime.update { it.copy(lastHealthHealthy = false) }
            }
        } else {
            VapkRuntime.update { it.copy(lastHealthHealthy = false) }
        }
        return false
    }

    /** Shared tick entry used by connection startup, app foreground and the periodic timer. */
    fun maybeRefreshIfStale(subscriptionId: String) {
        val context = VapkRuntime.context()
        val state = VapkRuntime.state()
        val resolution = NetworkProfileResolver.resolveProfile(context)
        if (resolution !is ProfileResolution.Resolved) return
        val profileId = resolution.profileId
        if (!state.connected || state.subscriptionId != subscriptionId) {
            val ownPool = AppRepository.loadProfilePool(subscriptionId, profileId)
            val last = AppRepository.getProfileLastUpdate(subscriptionId, profileId) ?: 0L
            val now = System.currentTimeMillis()
            val intervalMs = AppRepository.loadPreferences().refreshIntervalMinutes * 60_000L
            if (ownPool != null && ownPool.nodes.isNotEmpty() && last > 0L && now - last < intervalMs) return
            if (refreshQueued.get() || state.updateRunning) return
            refreshWithCooldown(context, subscriptionId, profileId)
            return
        }
        schedulerTick(context, subscriptionId)
    }

    fun updateRules(context: Context, onDone: (RuleUpdateResult) -> Unit = {}) {
        single.execute {
            VapkRuntime.setUpdateState(true, "正在更新规则...")
            val result = RuleUpdater.update(context)
            VapkRuntime.setUpdateState(false, result.message)
            onDone(result)
        }
    }
}
