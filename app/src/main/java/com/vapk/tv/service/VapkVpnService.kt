package com.vapk.tv.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.vapk.core.config.HealthDefaults
import com.vapk.core.config.XrayBuildRequest
import com.vapk.core.config.XrayBuildResult
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.rules.GfwListParser
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.SchedulerSnapshot
import com.vapk.core.startup.CachedNodeEntry
import com.vapk.core.startup.StartupPlan
import com.vapk.core.startup.StartupPlanner
import com.vapk.tv.R
import com.vapk.tv.data.AppPreferences
import com.vapk.tv.data.AppRepository
import com.vapk.tv.data.VpnAppMode
import com.vapk.tv.net.NetworkProfileResolver
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.probe.ProbeCoreMutex
import com.vapk.tv.ui.MainActivity
import com.vapk.tv.update.BackgroundUpdateManager
import com.vapk.tv.xray.ActivePathChecker
import com.vapk.tv.xray.XrayApiClient
import com.vapk.tv.xray.XrayAssets
import com.vapk.tv.xray.XrayConfigBuilderHolder
import com.vapk.tv.xray.XrayNative
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private data class ActiveMetricsSnapshot(
    val rankingSpeedMbps: Double = 0.0,
    val rankingSampleCount: Int = 0,
    val activeRefSpeedMbps: Double? = null,
    val activeRefMeasuredAtMs: Long = 0L,
    val activeRefSource: ActiveRefSource? = null,
)

private fun activeMetricsFromSnapshot(snapshot: SchedulerSnapshot?, nodeKey: String): ActiveMetricsSnapshot {
    val candidate = snapshot?.candidates?.get(nodeKey)
    val refSpeed = snapshot?.activeRefSpeedMbps
    // activeRef belongs to the snapshot's active node; never attach the previous active node's
    // baseline to a different node being switched in.
    val refApplies = refSpeed != null && snapshot?.activeNodeKey == nodeKey
    return ActiveMetricsSnapshot(
        rankingSpeedMbps = candidate?.rankingSpeedMbps ?: 0.0,
        rankingSampleCount = candidate?.rankingSampleCount ?: 0,
        activeRefSpeedMbps = if (refApplies) refSpeed else null,
        activeRefMeasuredAtMs = if (refApplies) snapshot?.activeRefMeasuredAtMs ?: 0L else 0L,
        activeRefSource = if (refApplies) snapshot?.activeRefSource else null,
    )
}

class VapkVpnService : VpnService() {
    @Volatile private var vpnInterface: ParcelFileDescriptor? = null
    @Volatile private var controller: CoreController? = null
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vapk-service").apply { isDaemon = true }
    }
    @Volatile private var periodicScheduler: ScheduledExecutorService? = null
    @Volatile private var activeTagsByKey: Map<String, String> = emptyMap()
    @Volatile private var activeNodeKey: String? = null
    @Volatile private var activeTag: String? = null
    @Volatile private var activeSubscriptionId: String? = null
    @Volatile private var activeProfileId: String? = null
    @Volatile private var activePoolProfileId: String? = null
    @Volatile private var activePool: CandidatePool? = null
    private var activeBuildResult: XrayBuildResult? = null
    @Volatile private var stopping = false
    private val networkCallbackRegistered = AtomicBoolean(false)
    @Volatile private var lastNetworkFingerprint: Int? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            notifyNetworkChanged(network, capabilitiesOrNull(network))
        }

        override fun onLost(network: Network) {
            notifyNetworkLost()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            notifyNetworkChanged(network, networkCapabilities)
        }
    }

    private fun capabilitiesOrNull(network: Network): NetworkCapabilities? {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        return runCatching { cm?.getNetworkCapabilities(network) }.getOrNull()
    }

    private fun notifyNetworkChanged(network: Network, caps: NetworkCapabilities?) {
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        // Only a validated, non-VPN default network should schedule probes. Unvalidated flapping
        // cancels the in-flight slot instead of burning quota on a dead network.
        if (caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            BackgroundUpdateManager.cancelScheduler("network_unvalidated")
            return
        }
        if (caps != null) {
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val roaming = if (Build.VERSION.SDK_INT >= 28) {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            } else false
            val fingerprint = (metered.hashCode() shl 1) xor roaming.hashCode()
            if (fingerprint == lastNetworkFingerprint) return
            lastNetworkFingerprint = fingerprint
            BackgroundUpdateManager.emitDiagnostic(
                "network-events/1", "network_event",
                mapOf(
                    "source" to "android_callback",
                    "transport" to (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) "cellular" else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) "ethernet" else "other"),
                    "validated" to true,
                    "metered" to metered,
                    "roaming" to roaming,
                    "resolutionStatus" to "RESOLVED",
                    "callbackKind" to "capabilities_changed",
                ),
            )
            if (metered || roaming) BackgroundUpdateManager.cancelScheduler("network_changed")
        }
        val subId = activeSubscriptionId ?: AppRepository.getActiveSubscriptionId() ?: return
        if (stopping || !isConnected()) return
        BackgroundUpdateManager.schedulerTick(applicationContext, subId)
    }

    private fun notifyNetworkLost() {
        lastNetworkFingerprint = null
        if (stopping || !isConnected()) return
        BackgroundUpdateManager.emitDiagnostic(
            "network-events/1", "network_event",
            mapOf(
                "source" to "android_callback",
                "callbackKind" to "lost",
                "resolutionStatus" to "NO_NETWORK",
                "validated" to false,
            ),
        )
        BackgroundUpdateManager.cancelScheduler("network_lost")
    }

    private fun registerNetworkCallback() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        lastNetworkFingerprint = null
        runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(networkCallback)
        }.onFailure {
            networkCallbackRegistered.set(false)
            lastNetworkFingerprint = null
        }
    }

    private fun unregisterNetworkCallback() {
        lastNetworkFingerprint = null
        if (!networkCallbackRegistered.compareAndSet(true, false)) return
        runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        }
    }

    private val callback = object : CoreCallbackHandler {
        override fun startup(): Long = 0L
        override fun shutdown(): Long = 0L
        override fun onEmitStatus(code: Long, message: String?): Long = 0L
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        XrayNative.ensureInitialized(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_START, null, SERVICE_INTERFACE -> {
                ensureForeground()
                if (isConnected()) return START_STICKY
                stopping = false
                worker.execute { startVpnInternal() }
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        instance = null
        unregisterNetworkCallback()
        stopPeriodicTasks()
        stopping = true
        releaseCore()
        worker.shutdownNow()
        super.onDestroy()
    }

    @Synchronized
    private fun isConnected(): Boolean = vpnInterface != null && controller?.isRunning == true

    private fun startVpnInternal() {
        if (stopping || isConnected()) return
        try {
            // Ensure the VPN package is prepared for this boot; on first launch without consent
            // this returns an Intent, while an already authorized app gets null.
            val consent = prepare(applicationContext)
            if (consent != null) error("VPN 授权未完成，请打开 Vapk 完成授权")
            XrayAssets.ensure(applicationContext)
            val sub = AppRepository.activeSubscription() ?: error("没有可用订阅，请先添加订阅")
            val resolution = NetworkProfileResolver.resolveProfile(applicationContext)
            val profileId = (resolution as? ProfileResolution.Resolved)?.profileId
                ?: error("当前无可用网络或无法确认网络环境")
            val ownPool = AppRepository.loadProfilePool(sub.id, profileId)
            val seed = if (ownPool == null) AppRepository.loadSeedSnapshot(sub.id, profileId) else null
            val pool = ownPool ?: seed?.pool ?: error("订阅尚未刷新，请先刷新并测试节点")
            if (pool.nodes.isEmpty()) error("订阅中没有可用节点")
            val scores = if (ownPool != null) {
                AppRepository.loadProfileScores(sub.id, profileId)
            } else {
                seed?.scores.orEmpty()
            }
            val scoreByKey = scores.associateBy { it.nodeKey }
            val activeSnapshot = AppRepository.schedulerStateStore()
                .loadSchedulerSnapshot(sub.id, profileId)
                ?: seed?.sourceProfileId?.let { seedProfileId ->
                    AppRepository.schedulerStateStore()
                        .loadSchedulerSnapshot(sub.id, seedProfileId)
                }
            val snapshotCandidates = activeSnapshot?.candidates.orEmpty()
            val cachedHistory = StartupPlanner.cachedEntries(scores, snapshotCandidates)
            val startupPrefs = AppRepository.loadPreferences()
            val topCachedKey = pool.nodes.firstOrNull()?.uniqueKey()
            // In auto mode rank #1 of the curated pool is always the active node, so cold start
            // dials that same first row shown in "节点与评分". In manual mode use the explicit
            // lock when it exists in this profile's pool; otherwise use rank #1 temporarily
            // without overwriting the global manual lock.
            val startupManual = if (startupPrefs.autoSelect) null else AppRepository.getManualNodeKey(sub.id)
            val manualInPool = startupManual != null && pool.nodes.any { it.uniqueKey() == startupManual }
            val startupPlan = if (!startupPrefs.autoSelect && !manualInPool) {
                val firstKey = pool.nodes.first().uniqueKey()
                StartupPlan(
                    primaryKey = firstKey,
                    fallbackKeys = pool.nodes.map { it.uniqueKey() }.filter { it != firstKey },
                    reason = "temporary first node (manual lock not in this profile pool)",
                )
            } else {
                StartupPlanner.plan(
                    nodes = pool.nodes,
                    history = cachedHistory,
                    lastGoodKey = if (startupPrefs.autoSelect) topCachedKey else startupManual,
                    manualKey = startupManual,
                )
            }
            val selectedKey = startupPlan.primaryKey ?: pool.nodes.first().uniqueKey()

            val build = buildConfig(sub, pool, selectedKey)

            val builder = Builder()
                .setMtu(1500)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd00::1", 126)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .setSession("Vapk")
            applyVpnAppSelection(builder, startupPrefs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { builder.setMetered(false) }
            }
            val fd = builder.establish() ?: error("无法建立 VPN 接口，请重新授权 VPN 权限")
            vpnInterface = fd

            java.io.File(filesDir, "xray-access.log").delete()
            java.io.File(filesDir, "xray-error.log").delete()
            val core = controller ?: Libv2ray.newCoreController(callback).also { controller = it }
            ProbeCoreMutex.withLock { core.startLoop(build.json, fd.fd) }

            activeTagsByKey = build.tagsByNodeKey
            activeNodeKey = selectedKey
            activeTag = build.tagsByNodeKey[selectedKey] ?: build.activeTag
            activeSubscriptionId = sub.id
            activeProfileId = profileId
            activePoolProfileId = profileId
            activePool = pool
            activeBuildResult = build

            val activeScore = scoreByKey[selectedKey]
            val activeMetrics = activeMetricsFromSnapshot(activeSnapshot, selectedKey)
            val activeNode = pool.nodes.firstOrNull { it.uniqueKey() == selectedKey }
            val overrideOk = activeTag?.let { XrayApiClient.overrideBalancerTarget(API_PORT, BALANCER_TAG, it) } ?: false
            val warning = if (!overrideOk) "核心已启动，但初始节点热切换接口未响应" else null

            VapkRuntime.update {
                it.copy(
                    serviceRunning = true,
                    connected = true,
                    statusText = "已连接",
                    subscriptionId = sub.id,
                    subscriptionName = sub.name,
                    activeNodeKey = selectedKey,
                    activeNodeTag = activeTag,
                    activeNodeName = activeNode?.name ?: "未知节点",
                    activeLabel = activeScore?.label ?: "--",
                    activeSpeedMbps = activeScore?.speedMbps ?: 0.0,
                    activeLatencyMs = activeScore?.latencyMs ?: -1L,
                    activeRankingSpeedMbps = activeMetrics.rankingSpeedMbps,
                    activeRankingSampleCount = activeMetrics.rankingSampleCount,
                    activeRefSpeedMbps = activeMetrics.activeRefSpeedMbps,
                    activeRefMeasuredAtMs = activeMetrics.activeRefMeasuredAtMs,
                    activeRefSource = activeMetrics.activeRefSource,
                    tagsByNodeKey = activeTagsByKey,
                    nodeKeyByTag = activeTagsByKey.entries.associate { (k, v) -> v to k },
                    activePool = pool,
                    lastHealthHealthy = true,
                    lastError = warning,
                )
            }
            updateNotification("已连接 · ${activeNode?.name ?: ""}")
            startStartupHealthTask(sub.id, profileId, pool, selectedKey, startupPlan, activeNode?.name ?: "")
            startPeriodicTasks(sub.id)
            registerNetworkCallback()
            BackgroundUpdateManager.emitDiagnostic(
                "scheduler-events/1", "lifecycle_event",
                mapOf("action" to "vpn_started"),
            )
        } catch (e: Throwable) {
            Log.e(TAG, "startVpnInternal failed: ${e.message}", e)
            releaseCore()
            val msg = e.message ?: e.javaClass.simpleName
            VapkRuntime.update {
                it.copy(
                    serviceRunning = false,
                    connected = false,
                    statusText = "连接失败",
                    lastHealthHealthy = false,
                    lastError = msg,
                )
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun startStartupHealthTask(
        subscriptionId: String,
        profileId: String,
        pool: CandidatePool,
        selectedKey: String,
        plan: StartupPlan,
        selectedName: String,
    ) {
        Thread(Runnable {
            var updateStateRaised = false
            try {
            var healthy = ActivePathChecker.check()
            var effectiveKey = selectedKey
            var abortedForProfileChange = false
            if (healthy) {
                if (profileMatches(profileId)) {
                    recordAutoSelection(subscriptionId, selectedKey)
                }
            } else {
                val tried = LinkedHashSet<String>()
                tried.add(selectedKey)
                val failedKeys = LinkedHashSet<String>()
                failedKeys.add(selectedKey)
                var attempts = 0
                // Walk the entire persisted pool in its best-first order instead of stopping after
                // three dead endpoints; this is the ordered fallback (#2, #3, ...) the TV relies on.
                val maxFallbackAttempts = plan.fallbackKeys.size
                while (!healthy && attempts < maxFallbackAttempts && isConnected()) {
                    if (!profileMatches(profileId)) {
                        abortedForProfileChange = true
                        break
                    }
                    val next = StartupPlanner.nextFallback(plan, tried)
                    if (next == null) break
                    tried.add(next)
                    attempts++
                    if (activeTagsByKey[next] == null) continue
                    val fallbackNode = pool.nodes.firstOrNull { it.uniqueKey() == next }
                    if (!profileMatches(profileId)) {
                        abortedForProfileChange = true
                        break
                    }
                    VapkRuntime.setUpdateState(true, "缓存节点不可用，快速回退中...")
                    updateStateRaised = true
                    val switched = switchToNodeKey(next, profileId)
                    if (switched) {
                        Thread.sleep(300)
                        if (ActivePathChecker.check()) {
                            if (!profileMatches(profileId)) {
                                abortedForProfileChange = true
                                break
                            }
                            healthy = true
                            effectiveKey = next
                            recordAutoSelection(subscriptionId, next)
                            // Keep the scheduler snapshot/quarantine/challenger state aligned with
                            // the startup fallback, exactly like the periodic health path. Pass all
                            // failed intermediate nodes so buildPool cannot re-add one of them.
                            val recorded = BackgroundUpdateManager.recordHealthFailover(
                                subscriptionId = subscriptionId,
                                profileId = profileId,
                                failedKey = selectedKey,
                                successKey = next,
                                failedKeys = failedKeys.toList(),
                            )
                            if (!recorded) {
                                BackgroundUpdateManager.emitDiagnostic(
                                    "health/1", "health_failover_record_failed",
                                    mapOf(
                                        "failedCount" to failedKeys.size,
                                        "successNodeId" to com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(next),
                                    ),
                                )
                            }
                            // Failed earlier nodes leave the pool so the healthy fallback becomes
                            // rank #1 in both the active state and "节点与评分".
                            AppRepository.demoteNodes(subscriptionId, profileId, failedKeys)
                            AppRepository.loadProfilePool(subscriptionId, profileId)?.let { remaining ->
                                syncActivePool(subscriptionId, profileId, remaining)
                            }
                            VapkRuntime.setUpdateState(
                                false,
                                if (fallbackNode != null) "已快速回退到优选池第 1 名 ${fallbackNode.name}" else "已快速回退到可用节点",
                            )
                            updateStateRaised = false
                        } else {
                            failedKeys.add(next)
                        }
                    } else {
                        if (!profileMatches(profileId)) {
                            abortedForProfileChange = true
                            break
                        }
                        failedKeys.add(next)
                    }
                }
                if (healthy) {
                    if (effectiveKey == selectedKey) {
                        VapkRuntime.setUpdateState(false, "已快速回退到可用节点")
                    }
                } else if (!abortedForProfileChange) {
                    VapkRuntime.setError("缓存节点暂不可用，正在后台重新测试")
                }
            }
            if (healthy && profileMatches(profileId)) {
                val node = pool.nodes.firstOrNull { it.uniqueKey() == effectiveKey }
                VapkRuntime.update {
                    // Correcting key/name without a matched score publish must not leave the previous
                    // node's score/ranking/activeRef displayed under the new node name.
                    val keyChanged = it.activeNodeKey != effectiveKey
                    it.copy(
                        activeNodeKey = effectiveKey,
                        activeNodeName = node?.name ?: selectedName,
                        lastHealthHealthy = true,
                        lastError = null,
                        activeLabel = if (keyChanged) "--" else it.activeLabel,
                        activeSpeedMbps = if (keyChanged) 0.0 else it.activeSpeedMbps,
                        activeLatencyMs = if (keyChanged) -1L else it.activeLatencyMs,
                        activeRankingSpeedMbps = if (keyChanged) 0.0 else it.activeRankingSpeedMbps,
                        activeRankingSampleCount = if (keyChanged) 0 else it.activeRankingSampleCount,
                        activeRefSpeedMbps = if (keyChanged) null else it.activeRefSpeedMbps,
                        activeRefMeasuredAtMs = if (keyChanged) 0L else it.activeRefMeasuredAtMs,
                        activeRefSource = if (keyChanged) null else it.activeRefSource,
                    )
                }
            } else if (!healthy && !stopping && profileMatches(profileId)) {
                VapkRuntime.update { it.copy(lastHealthHealthy = false) }
            }
            // After the fast path is established (or failed), start background refresh/stability tests.
            BackgroundUpdateManager.onServiceConnected(subscriptionId)
            } finally {
                if (updateStateRaised) {
                    VapkRuntime.setUpdateState(
                        false,
                        if (isConnected()) "空闲" else "缓存节点暂不可用，正在后台重新测试",
                    )
                }
            }
        }, "vapk-startup-health").start()
    }

    /**
     * Applies the selected per-app routing mode before Builder.establish().
     *
     * - ALL_APPS_EXCEPT_BYPASS: Vapk itself and the bypass list are excluded from the VPN.
     *   Disallowed apps are removed from the VPN's UID ranges, so their listening sockets bind
     *   to the physical network and replies to LAN clients no longer enter the TUN device.
     * - ONLY_SELECTED: only packages in the proxy list use the VPN; Vapk itself must never be
     *   added to the allowed list (its core traffic has to stay on the underlying network).
     *   System/shared-UID packages (uid < 10000) are skipped to avoid excluding system services
     *   or letting a single package pull in uid 1000.
     */
    private fun applyVpnAppSelection(builder: Builder, prefs: AppPreferences) {
        val pm = packageManager
        fun isSelectableUserApp(pkg: String): Boolean {
            if (pkg.isBlank() || pkg == packageName) return false
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return false
            return info.uid >= Process.FIRST_APPLICATION_UID
        }
        when (prefs.vpnAppMode) {
            VpnAppMode.ALL_APPS_EXCEPT_BYPASS -> {
                val disallowed = buildList {
                    add(packageName)
                    prefs.vpnBypassPackages.filterTo(this) { isSelectableUserApp(it) }
                }.distinct()
                var skipped = 0
                for (pkg in disallowed) {
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure {
                            skipped++
                            Log.w(TAG, "skip VPN bypass package $pkg: ${it.message}")
                        }
                }
                Log.i(TAG, "VPN app selection: all_except_bypass, disallowed=${disallowed.size - skipped}, skipped=$skipped")
            }
            VpnAppMode.ONLY_SELECTED -> {
                val allowed = prefs.vpnProxyPackages.filter { isSelectableUserApp(it) }.distinct()
                if (allowed.isEmpty()) {
                    error("仅代理所选应用模式下至少需要一个已安装的已选应用，请到设置中选择")
                }
                var added = 0
                var skipped = 0
                for (pkg in allowed) {
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onSuccess { added++ }
                        .onFailure {
                            skipped++
                            Log.w(TAG, "skip VPN proxy package $pkg: ${it.message}")
                        }
                }
                if (added == 0) {
                    error("无法应用“走代理的应用”列表，请重新选择")
                }
                Log.i(TAG, "VPN app selection: only_selected, allowed=$added, skipped=$skipped")
            }
        }
    }

    private fun buildConfig(sub: SubscriptionConfig, pool: CandidatePool, selectedKey: String): XrayBuildResult {
        val gfwRules = if (sub.ruleMode == RuleMode.GFWLIST_GEOSITE) {
            GfwListParser.parse(AppRepository.readGfwlist())
        } else emptyList()
        val prefs = AppRepository.loadPreferences()
        return XrayConfigBuilderHolder.builder.build(
            XrayBuildRequest(
                nodes = pool.nodes,
                activeNodeKey = selectedKey,
                ruleMode = sub.ruleMode,
                providerRules = if (sub.preserveProviderRules) pool.rules else emptyList(),
                gfwRules = gfwRules,
                preserveProviderRules = sub.preserveProviderRules,
                tunEnabled = true,
                apiEnabled = true,
                socksPort = SOCKS_PORT,
                apiPort = API_PORT,
                logLevel = "info",
                accessLogPath = java.io.File(filesDir, "xray-access.log").absolutePath,
                errorLogPath = java.io.File(filesDir, "xray-error.log").absolutePath,
                directDomains = prefs.directDomains,
                directDnsServer = prefs.directDnsServer,
            )
        )
    }

    private fun profileMatches(profileId: String): Boolean {
        if (profileId.isBlank()) return false
        val tracked = activeProfileId
        if (tracked != null && tracked != profileId) return false
        val resolution = NetworkProfileResolver.resolveProfile(applicationContext)
        return resolution is ProfileResolution.Resolved && resolution.profileId == profileId
    }

    /** Only automatic selection may update the global manual lock / last-good keys. */
    private fun recordAutoSelection(subscriptionId: String, key: String) {
        if (!AppRepository.loadPreferences().autoSelect) return
        AppRepository.setAutoSelectedNodeKey(subscriptionId, key)
        AppRepository.setLastGoodNodeKey(subscriptionId, key)
    }

    private fun loadActiveMetrics(
        subscriptionId: String?,
        profileId: String,
        nodeKey: String,
    ): ActiveMetricsSnapshot {
        if (subscriptionId == null) return ActiveMetricsSnapshot()
        val snapshot = runCatching {
            AppRepository.schedulerStateStore().loadSchedulerSnapshot(subscriptionId, profileId)
        }.getOrNull()
        return activeMetricsFromSnapshot(snapshot, nodeKey)
    }

    @Synchronized
    fun switchToNodeKey(nodeKey: String, profileId: String? = null): Boolean {
        val expectedProfile = profileId
            ?: activeProfileId
            ?: (NetworkProfileResolver.resolveProfile(applicationContext) as? ProfileResolution.Resolved)?.profileId
            ?: return false
        if (!profileMatches(expectedProfile)) return false
        val tag = activeTagsByKey[nodeKey]
        if (tag == null) {
            // Newly discovered node is not in the running core. Keep it selected for a follow-up
            // controlled reload rather than pretending the active node changed.
            activeSubscriptionId?.let { subId ->
                if (profileMatches(expectedProfile)) recordAutoSelection(subId, nodeKey)
            }
            return false
        }
        val ok = XrayApiClient.overrideBalancerTarget(API_PORT, BALANCER_TAG, tag)
        if (ok) {
            activeNodeKey = nodeKey
            activeTag = tag
            activeSubscriptionId?.let { subId ->
                if (profileMatches(expectedProfile)) recordAutoSelection(subId, nodeKey)
            }
            val subId = activeSubscriptionId
            val score = subId?.let {
                AppRepository.loadProfileScores(it, expectedProfile).firstOrNull { s -> s.nodeKey == nodeKey }
            }
            val metrics = loadActiveMetrics(subId, expectedProfile, nodeKey)
            val node = activePool?.nodes?.firstOrNull { it.uniqueKey() == nodeKey }
            VapkRuntime.update {
                it.copy(
                    activeNodeKey = nodeKey,
                    activeNodeTag = tag,
                    activeNodeName = node?.name ?: "未知节点",
                    activeLabel = score?.label ?: "--",
                    activeSpeedMbps = score?.speedMbps ?: 0.0,
                    activeLatencyMs = score?.latencyMs ?: -1L,
                    activeRankingSpeedMbps = metrics.rankingSpeedMbps,
                    activeRankingSampleCount = metrics.rankingSampleCount,
                    activeRefSpeedMbps = metrics.activeRefSpeedMbps,
                    activeRefMeasuredAtMs = metrics.activeRefMeasuredAtMs,
                    activeRefSource = metrics.activeRefSource,
                    lastError = null,
                )
            }
            updateNotification("已连接 · ${node?.name ?: ""}")
        }
        return ok
    }

    @Synchronized
    fun updateActiveScoreForProfile(profileId: String, record: NodeScoreRecord): Boolean {
        if (!profileMatches(profileId)) return false
        if (activeNodeKey != record.nodeKey) return false
        VapkRuntime.update {
            it.copy(
                activeLabel = record.label,
                activeSpeedMbps = record.speedMbps,
                activeLatencyMs = record.latencyMs,
            )
        }
        return true
    }

    @Synchronized
    fun updateActiveMetricsForProfile(
        profileId: String,
        record: NodeScoreRecord,
        rankingSpeedMbps: Double,
        rankingSampleCount: Int,
        activeRefSpeedMbps: Double?,
        activeRefMeasuredAtMs: Long,
        activeRefSource: ActiveRefSource?,
    ): Boolean {
        if (!profileMatches(profileId)) return false
        if (activeNodeKey != record.nodeKey) return false
        VapkRuntime.update {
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
        return true
    }

    /**
     * Rebuilds the Xray config with a freshly refreshed pool while keeping the same VPN interface
     * (TUN fd) alive. Existing TCP sessions will reconnect, but VpnService itself is not torn down.
     * Used when a newly discovered node is not present in the running core's outbound list.
     */
    @Synchronized
    fun reloadCoreWithPool(
        subscriptionId: String,
        profileId: String,
        pool: CandidatePool,
        selectedKey: String,
    ): Boolean {
        if (!isConnected()) return false
        if (!profileMatches(profileId)) return false
        val sub = AppRepository.loadSubscriptionById(subscriptionId) ?: return false
        val fd = vpnInterface ?: return false
        val core = controller ?: return false
        val oldBuild = activeBuildResult
        return try {
            val newBuild = buildConfig(sub, pool, selectedKey)
            ProbeCoreMutex.withLock {
                core.stopLoop()
                try {
                    core.startLoop(newBuild.json, fd.fd)
                } catch (e: Throwable) {
                    // Try to restore the previous configuration on the same VPN interface.
                    if (oldBuild != null) runCatching { core.startLoop(oldBuild.json, fd.fd) }
                    throw e
                }
            }
            activeBuildResult = newBuild
            activeTagsByKey = newBuild.tagsByNodeKey
            activeNodeKey = selectedKey
            activeTag = newBuild.tagsByNodeKey[selectedKey] ?: newBuild.activeTag
            activeSubscriptionId = sub.id
            activeProfileId = profileId
            activePoolProfileId = profileId
            activePool = pool
            val score = AppRepository.loadProfileScores(subscriptionId, profileId)
                .firstOrNull { it.nodeKey == selectedKey }
            val metrics = loadActiveMetrics(subscriptionId, profileId, selectedKey)
            val node = pool.nodes.firstOrNull { it.uniqueKey() == selectedKey }
            activeTag?.let { XrayApiClient.overrideBalancerTarget(API_PORT, BALANCER_TAG, it) }
            VapkRuntime.update {
                it.copy(
                    connected = true,
                    statusText = "已连接",
                    subscriptionId = sub.id,
                    subscriptionName = sub.name,
                    activeNodeKey = selectedKey,
                    activeNodeTag = activeTag,
                    activeNodeName = node?.name ?: "未知节点",
                    activeLabel = score?.label ?: "--",
                    activeSpeedMbps = score?.speedMbps ?: 0.0,
                    activeLatencyMs = score?.latencyMs ?: -1L,
                    activeRankingSpeedMbps = metrics.rankingSpeedMbps,
                    activeRankingSampleCount = metrics.rankingSampleCount,
                    activeRefSpeedMbps = metrics.activeRefSpeedMbps,
                    activeRefMeasuredAtMs = metrics.activeRefMeasuredAtMs,
                    activeRefSource = metrics.activeRefSource,
                    tagsByNodeKey = activeTagsByKey,
                    nodeKeyByTag = activeTagsByKey.entries.associate { (k, v) -> v to k },
                    activePool = pool,
                    lastError = null,
                )
            }
            updateNotification("已连接 · ${node?.name ?: ""}")
            true
        } catch (e: Throwable) {
            VapkRuntime.setError("核心热重载失败：${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    @Synchronized
    fun syncActivePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
        if (activeSubscriptionId != subscriptionId) return
        if (!profileMatches(profileId)) return
        activePoolProfileId = profileId
        activePool = pool
        VapkRuntime.update { it.copy(activePool = pool) }
    }

    @Synchronized
    private fun releaseCore() {
        val ctrl = controller
        if (ctrl != null) {
            val ran = ProbeCoreMutex.tryWithLock {
                runCatching { ctrl.stopLoop() }
            }
            if (!ran) {
                Thread({
                    ProbeCoreMutex.withLock { runCatching { ctrl.stopLoop() } }
                }, "vapk-core-release").apply { isDaemon = true }.start()
            }
        }
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        controller = null
        activeTagsByKey = emptyMap()
        activePool = null
        activePoolProfileId = null
        activeProfileId = null
        activeBuildResult = null
    }

    private fun stopPeriodicTasks() {
        val s = periodicScheduler
        periodicScheduler = null
        runCatching { s?.shutdownNow() }
    }

    /**
     * While VPN is connected: tick every minute so 5-minute probe slots land promptly; check the
     * active path and fail over through the ordered pool when no scheduler probe is running.
     */
    private fun startPeriodicTasks(subscriptionId: String) {
        stopPeriodicTasks()
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "vapk-periodic").apply { isDaemon = true }
        }
        periodicScheduler = executor
        var healthFailures = 0
        val recentHealthLatencies = java.util.ArrayDeque<Long>()
        fun scheduleNext(delayMs: Long) {
            if (stopping || periodicScheduler !== executor || executor.isShutdown) return
            runCatching {
                executor.schedule({
                    var nextDelayMs = HealthDefaults.PERIOD_MS
                    try {
                        if (!stopping && isConnected()) {
                            val resolution = NetworkProfileResolver.resolveProfile(applicationContext)
                            val profileId = (resolution as? ProfileResolution.Resolved)?.profileId
                            if (profileId != null) {
                                if (profileId != activeProfileId) {
                                    activeProfileId = profileId
                                    activePool = null
                                    activePoolProfileId = null
                                    activeTagsByKey = emptyMap()
                                    VapkRuntime.update {
                                        it.copy(
                                            activePool = null,
                                            tagsByNodeKey = emptyMap(),
                                            nodeKeyByTag = emptyMap(),
                                        )
                                    }
                                    healthFailures = 0
                                    recentHealthLatencies.clear()
                                    val hasOwnPool = AppRepository.loadProfilePool(subscriptionId, profileId)
                                        ?.nodes?.isNotEmpty() == true
                                    handleProfileChange(subscriptionId, profileId)
                                    if (hasOwnPool) BackgroundUpdateManager.maybeRefreshIfStale(subscriptionId)
                                } else if (!(VapkRuntime.state().updateRunning || BackgroundUpdateManager.isRefreshActive())) {
                                    // Never run health failover while a full refresh is probing nodes:
                                    // probes can make the active path look temporarily dead.
                                    val healthStarted = SystemClock.elapsedRealtime()
                                    val activeKeyBefore = activeNodeKey
                                    val activeNameBefore = VapkRuntime.state().activeNodeName
                                    val healthy = ActivePathChecker.check()
                                    val healthDurationMs = (SystemClock.elapsedRealtime() - healthStarted).coerceAtLeast(0L)
                                    VapkRuntime.update { it.copy(lastHealthHealthy = healthy) }
                                    if (healthy) healthFailures = 0 else healthFailures += 1
                                    val failuresForEvent = healthFailures
                                    var healthAction = "none"
                                    if (!healthy) {
                                        if (healthFailures < 2) {
                                            // First failure is often transient: retry quickly instead of
                                            // leaving a broken path until the next 60s check.
                                            healthAction = "retry_pending"
                                            nextDelayMs = HealthDefaults.RETRY_AFTER_FIRST_FAILURE_MS
                                        } else {
                                            // Confirmed consecutive failures: try the next nodes in the
                                            // persisted ordered pool immediately.
                                            val fallbackKey = tryOrderedPoolFailover(subscriptionId, profileId, activeNodeKey)
                                            if (fallbackKey != null) {
                                                healthAction = "failover_started"
                                            } else {
                                                healthAction = "refresh_requested"
                                                BackgroundUpdateManager.refreshWithCooldown(
                                                    applicationContext,
                                                    subscriptionId,
                                                    profileId,
                                                )
                                            }
                                        }
                                    }
                                    val sortedRecent = recentHealthLatencies.sorted()
                                    val baselineMedianMs = when {
                                        sortedRecent.isEmpty() -> 0L
                                        sortedRecent.size % 2 == 1 -> sortedRecent[sortedRecent.size / 2]
                                        else -> (sortedRecent[sortedRecent.size / 2 - 1] + sortedRecent[sortedRecent.size / 2]) / 2L
                                    }
                                    BackgroundUpdateManager.emitDiagnostic(
                                        "health/1", "active_health",
                                        mapOf(
                                            "healthy" to healthy,
                                            "latencyMs" to healthDurationMs,
                                            "timeoutMs" to HealthDefaults.TIMEOUT_MS.toInt(),
                                            "consecutiveFailures" to failuresForEvent,
                                            "action" to healthAction,
                                            "activeNodeId" to (activeKeyBefore?.let {
                                                com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(it)
                                            } ?: ""),
                                            "activeNodeName" to activeNameBefore,
                                            "errorClass" to if (healthy) "NONE" else "HEALTH_FAILED",
                                            "baselineMedianMs" to baselineMedianMs,
                                            "duringProbeWindow" to false,
                                        ),
                                    )
                                    recentHealthLatencies.addLast(healthDurationMs.coerceAtMost(HealthDefaults.BASELINE_SAMPLE_CAP_MS))
                                    while (recentHealthLatencies.size > 20) recentHealthLatencies.removeFirst()
                                    if (!healthy && failuresForEvent >= 2 &&
                                        (healthAction == "failover_started" || healthAction == "refresh_requested")
                                    ) {
                                        healthFailures = 0
                                    }
                                    BackgroundUpdateManager.maybeRefreshIfStale(subscriptionId)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        nextDelayMs = HealthDefaults.PERIOD_MS
                    } finally {
                        if (!stopping && periodicScheduler === executor && !executor.isShutdown) {
                            scheduleNext(nextDelayMs)
                        }
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        }
        scheduleNext(HealthDefaults.ANDROID_INITIAL_DELAY_MS)
    }

    /**
     * Reacts to a network-profile change while connected: reuse the new profile's own cached
     * pool when present; otherwise use a seed for immediate connectivity and schedule a refresh
     * (with per-profile cooldown) so the new profile builds its own pool.
     */
    private fun handleProfileChange(subscriptionId: String, profileId: String) {
        val ownPool = AppRepository.loadProfilePool(subscriptionId, profileId)
        val seed = if (ownPool == null) AppRepository.loadSeedSnapshot(subscriptionId, profileId) else null
        val effective = when {
            ownPool != null && ownPool.nodes.isNotEmpty() -> ownPool
            ownPool == null -> seed?.pool?.takeIf { it.nodes.isNotEmpty() }
            else -> null
        }
        if (effective == null) {
            activePool = null
            activePoolProfileId = null
            VapkRuntime.update {
                it.copy(
                    activePool = null,
                    statusText = "网络已切换，等待节点池...",
                    activeLabel = "--",
                    activeSpeedMbps = 0.0,
                    activeLatencyMs = -1L,
                    activeRankingSpeedMbps = 0.0,
                    activeRankingSampleCount = 0,
                    activeRefSpeedMbps = null,
                    activeRefMeasuredAtMs = 0L,
                    activeRefSource = null,
                )
            }
            requestProfileRefresh(subscriptionId, profileId)
            return
        }
        val prefs = AppRepository.loadPreferences()
        val manualKey = AppRepository.getManualNodeKey(subscriptionId)
        val targetKey = if (prefs.autoSelect) {
            effective.nodes.first().uniqueKey()
        } else {
            manualKey?.takeIf { key -> effective.nodes.any { it.uniqueKey() == key } }
                ?: effective.nodes.first().uniqueKey()
        }
        val reloaded = reloadCoreWithPool(subscriptionId, profileId, effective, targetKey)
        // Seed/catalog pools are only a temporary bridge: always schedule a refresh for the new
        // profile even when the seed reload succeeded.
        if (ownPool == null || !reloaded) {
            requestProfileRefresh(subscriptionId, profileId)
        }
    }

    private fun requestProfileRefresh(subscriptionId: String, profileId: String) {
        BackgroundUpdateManager.refreshWithCooldown(applicationContext, subscriptionId, profileId)
    }

    /**
     * Tries the persisted pool in its curated best-first order, excluding the node that just
     * failed. Restores the original selection if every fallback is also unreachable.
     */
    private fun tryOrderedPoolFailover(
        subscriptionId: String,
        profileId: String,
        failedKey: String?,
    ): String? {
        if (!profileMatches(profileId)) return null
        val pool = (if (activeProfileId == profileId && activePoolProfileId == profileId) activePool else null)
            ?: AppRepository.loadProfilePool(subscriptionId, profileId)
            ?: return null
        val originalKey = activeNodeKey ?: failedKey
        BackgroundUpdateManager.emitDiagnostic(
            "scheduler-events/1", "failover_attempt",
            mapOf(
                "fromNodeId" to (originalKey?.let {
                    com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(it)
                } ?: ""),
                "poolSize" to pool.nodes.size,
            ),
        )
        val candidates = pool.nodes.map { it.uniqueKey() }.filter { it != originalKey }
        val failedKeys = LinkedHashSet<String>()
        originalKey?.let { failedKeys.add(it) }
        var updateFlagged = false
        try {
            for (key in candidates) {
                if (stopping || !isConnected()) return null
                if (!profileMatches(profileId)) return null
                // A refresh may have started between the periodic check and this failover attempt.
                if (VapkRuntime.state().updateRunning && !updateFlagged) return null
                if (activeTagsByKey[key] == null) continue
                val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: continue
                VapkRuntime.setUpdateState(true, "当前节点不可用，尝试备用节点 ${node.name}...")
                updateFlagged = true
                if (!switchToNodeKey(key, profileId)) {
                    if (!profileMatches(profileId)) return null
                    failedKeys.add(key)
                    continue
                }
                Thread.sleep(300)
                if (!profileMatches(profileId)) return null
                if (ActivePathChecker.check()) {
                    if (!profileMatches(profileId)) return null
                    recordAutoSelection(subscriptionId, key)
                    // Remove failed nodes so the healthy fallback is now rank #1 of the persisted pool
                    // and the "节点与评分" first row matches the active node.
                    AppRepository.demoteNodes(subscriptionId, profileId, failedKeys)
                    val recorded = BackgroundUpdateManager.recordHealthFailover(
                        subscriptionId = subscriptionId,
                        profileId = profileId,
                        failedKey = originalKey,
                        successKey = key,
                        failedKeys = failedKeys.toList(),
                    )
                    if (!recorded) {
                        BackgroundUpdateManager.emitDiagnostic(
                            "health/1", "health_failover_record_failed",
                            mapOf(
                                "failedCount" to failedKeys.size,
                                "successNodeId" to com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(key),
                            ),
                        )
                    }
                    AppRepository.loadProfilePool(subscriptionId, profileId)?.let { remaining ->
                        syncActivePool(subscriptionId, profileId, remaining)
                    }
                    VapkRuntime.update { it.copy(lastHealthHealthy = true) }
                    updateFlagged = false
                    VapkRuntime.setUpdateState(false, "当前节点不可用，已切换到优选池新的第 1 名 ${node.name}")
                    return key
                }
                failedKeys.add(key)
            }
            if (stopping || !isConnected() || !profileMatches(profileId)) return null
            if (originalKey != null && activeNodeKey != originalKey && activeTagsByKey[originalKey] != null) {
                switchToNodeKey(originalKey, profileId)
            }
            // All fallbacks failed: restore lastHealthHealthy=false so scheduler decisions stay gated.
            VapkRuntime.update { it.copy(lastHealthHealthy = false) }
            updateFlagged = false
            VapkRuntime.setUpdateState(false, "备用节点均不可用，准备刷新")
            return null
        } finally {
            if (updateFlagged) {
                VapkRuntime.setUpdateState(false, "已取消备用节点切换")
            }
        }
    }

    private fun stopVpn() {
        unregisterNetworkCallback()
        BackgroundUpdateManager.emitDiagnostic(
            "scheduler-events/1", "lifecycle_event",
            mapOf("action" to "vpn_stopped"),
        )
        BackgroundUpdateManager.stopDeepDiagnostics("vpn_stop")
        BackgroundUpdateManager.cancelScheduler("vpn_stop")
        stopPeriodicTasks()
        stopping = true
        VapkRuntime.update {
            it.copy(
                serviceRunning = false,
                connected = false,
                statusText = "未连接",
                activeNodeKey = null,
                activeNodeTag = null,
                activeNodeName = "",
                activeLabel = "--",
                activeSpeedMbps = 0.0,
                activeLatencyMs = -1L,
                activeRankingSpeedMbps = 0.0,
                activeRankingSampleCount = 0,
                activeRefSpeedMbps = null,
                activeRefMeasuredAtMs = 0L,
                activeRefSource = null,
                tagsByNodeKey = emptyMap(),
                nodeKeyByTag = emptyMap(),
                lastHealthHealthy = false,
                lastError = null,
            )
        }
        val cleanup = Runnable {
            releaseCore()
            stopForegroundCompat()
            stopSelf()
        }
        try {
            worker.execute(cleanup)
        } catch (_: Exception) {
            cleanup.run()
        }
    }

    private fun ensureForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Vapk 代理状态", NotificationManager.IMPORTANCE_LOW)
            manager.createNotificationChannel(channel)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, buildNotification("Vapk 正在启动"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification("Vapk 正在启动"))
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val launch = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Vapk")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            @Suppress("DEPRECATION")
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        const val ACTION_START = "com.vapk.tv.action.START"
        const val ACTION_STOP = "com.vapk.tv.action.STOP"
        private const val CHANNEL_ID = "vapk_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "VapkService"
        const val SOCKS_PORT = 10808
        const val API_PORT = 10815
        const val BALANCER_TAG = "active"

        @Volatile
        private var instance: VapkVpnService? = null

        fun switchNode(nodeKey: String, profileId: String? = null): Boolean =
            instance?.switchToNodeKey(nodeKey, profileId) ?: false
        fun reloadWithPool(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            selectedKey: String,
        ): Boolean = instance?.reloadCoreWithPool(subscriptionId, profileId, pool, selectedKey) ?: false
        fun syncActivePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
            instance?.syncActivePool(subscriptionId, profileId, pool)
        }
        fun updateActiveScore(profileId: String, record: NodeScoreRecord): Boolean =
            instance?.updateActiveScoreForProfile(profileId, record) ?: false
        fun updateActiveMetrics(
            profileId: String,
            record: NodeScoreRecord,
            rankingSpeedMbps: Double,
            rankingSampleCount: Int,
            activeRefSpeedMbps: Double?,
            activeRefMeasuredAtMs: Long,
            activeRefSource: ActiveRefSource?,
        ): Boolean = instance?.updateActiveMetricsForProfile(
            profileId = profileId,
            record = record,
            rankingSpeedMbps = rankingSpeedMbps,
            rankingSampleCount = rankingSampleCount,
            activeRefSpeedMbps = activeRefSpeedMbps,
            activeRefMeasuredAtMs = activeRefMeasuredAtMs,
            activeRefSource = activeRefSource,
        ) ?: false
        fun isRunningInstance(): Boolean = instance?.isConnected() == true
    }
}
