package com.vapk.tv.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.vapk.core.config.XrayBuildRequest
import com.vapk.core.config.XrayBuildResult
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.rules.GfwListParser
import com.vapk.core.startup.CachedNodeEntry
import com.vapk.core.startup.StartupPlanner
import com.vapk.tv.R
import com.vapk.tv.data.AppRepository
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
    @Volatile private var activePool: CandidatePool? = null
    private var activeBuildResult: XrayBuildResult? = null
    @Volatile private var stopping = false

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
            val pool = AppRepository.loadPool(sub.id) ?: error("订阅尚未刷新，请先刷新并测试节点")
            if (pool.nodes.isEmpty()) error("订阅中没有可用节点")
            val scores = AppRepository.loadScores(sub.id)
            val scoreByKey = scores.associateBy { it.nodeKey }
            val cachedHistory = scores.map { s ->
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
            val startupPrefs = AppRepository.loadPreferences()
            val topCachedKey = pool.nodes.firstOrNull()?.uniqueKey()
            // In auto mode rank #1 of the curated pool is always the active node, so cold start
            // dials that same first row shown in "节点与评分". Manual mode keeps the explicit lock.
            val startupPlan = StartupPlanner.plan(
                nodes = pool.nodes,
                history = cachedHistory,
                lastGoodKey = if (startupPrefs.autoSelect) topCachedKey else AppRepository.getLastGoodNodeKey(sub.id),
                manualKey = if (startupPrefs.autoSelect) null else AppRepository.getManualNodeKey(sub.id),
            )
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
            runCatching { builder.addDisallowedApplication(packageName) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { builder.setMetered(false) }
            }
            val fd = builder.establish() ?: error("无法建立 VPN 接口，请重新授权 VPN 权限")
            vpnInterface = fd

            java.io.File(filesDir, "xray-access.log").delete()
            java.io.File(filesDir, "xray-error.log").delete()
            val core = controller ?: Libv2ray.newCoreController(callback).also { controller = it }
            core.startLoop(build.json, fd.fd)

            activeTagsByKey = build.tagsByNodeKey
            activeNodeKey = selectedKey
            activeTag = build.tagsByNodeKey[selectedKey] ?: build.activeTag
            activeSubscriptionId = sub.id
            activePool = pool
            activeBuildResult = build

            val activeScore = scoreByKey[selectedKey]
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
                    activeLatencyMs = activeScore?.latencyMs ?: -1,
                    tagsByNodeKey = activeTagsByKey,
                    nodeKeyByTag = activeTagsByKey.entries.associate { (k, v) -> v to k },
                    activePool = pool,
                    lastError = warning,
                )
            }
            updateNotification("已连接 · ${activeNode?.name ?: ""}")
            startStartupHealthTask(sub.id, pool, selectedKey, startupPlan, activeNode?.name ?: "")
            startPeriodicTasks(sub.id)
        } catch (e: Throwable) {
            Log.e(TAG, "startVpnInternal failed: ${e.message}", e)
            releaseCore()
            val msg = e.message ?: e.javaClass.simpleName
            VapkRuntime.update {
                it.copy(
                    serviceRunning = false,
                    connected = false,
                    statusText = "连接失败",
                    lastError = msg,
                )
            }
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun startStartupHealthTask(
        subscriptionId: String,
        pool: CandidatePool,
        selectedKey: String,
        plan: com.vapk.core.startup.StartupPlan,
        selectedName: String,
    ) {
        Thread(Runnable {
            var healthy = ActivePathChecker.check(3000)
            var effectiveKey = selectedKey
            if (healthy) {
                AppRepository.setLastGoodNodeKey(subscriptionId, selectedKey)
                AppRepository.setManualNodeKey(subscriptionId, selectedKey)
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
                    val next = StartupPlanner.nextFallback(plan, tried)
                    if (next == null) break
                    tried.add(next)
                    attempts++
                    if (activeTagsByKey[next] == null) continue
                    val fallbackNode = pool.nodes.firstOrNull { it.uniqueKey() == next }
                    VapkRuntime.setUpdateState(true, "缓存节点不可用，快速回退中...")
                    val switched = switchToNodeKey(next)
                    if (switched) {
                        Thread.sleep(300)
                        if (ActivePathChecker.check(3000)) {
                            healthy = true
                            effectiveKey = next
                            AppRepository.setLastGoodNodeKey(subscriptionId, next)
                            AppRepository.setManualNodeKey(subscriptionId, next)
                            // Failed earlier nodes leave the pool so the healthy fallback becomes
                            // rank #1 in both the active state and "节点与评分".
                            AppRepository.demoteNodes(subscriptionId, failedKeys)
                            AppRepository.loadPool(subscriptionId)?.let { remaining ->
                                syncActivePool(subscriptionId, remaining)
                            }
                            if (fallbackNode != null) {
                                VapkRuntime.setUpdateState(false, "已快速回退到优选池第 1 名 ${fallbackNode.name}")
                            }
                        } else {
                            failedKeys.add(next)
                        }
                    } else {
                        failedKeys.add(next)
                    }
                }
                if (healthy) {
                    if (effectiveKey == selectedKey) {
                        VapkRuntime.setUpdateState(false, "已快速回退到可用节点")
                    }
                } else {
                    VapkRuntime.setError("缓存节点暂不可用，正在后台重新测试")
                }
            }
            if (healthy) {
                val node = pool.nodes.firstOrNull { it.uniqueKey() == effectiveKey }
                VapkRuntime.update {
                    it.copy(
                        activeNodeKey = effectiveKey,
                        activeNodeName = node?.name ?: selectedName,
                        lastError = null,
                    )
                }
            }
            // After the fast path is established (or failed), start background refresh/stability tests.
            BackgroundUpdateManager.onServiceConnected(subscriptionId)
        }, "vapk-startup-health").start()
    }

    private fun buildConfig(sub: SubscriptionConfig, pool: CandidatePool, selectedKey: String): XrayBuildResult {
        val gfwRules = if (sub.ruleMode == RuleMode.GFWLIST_GEOSITE) {
            GfwListParser.parse(AppRepository.readGfwlist())
        } else emptyList()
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
            )
        )
    }

    @Synchronized
    fun switchToNodeKey(nodeKey: String): Boolean {
        val tag = activeTagsByKey[nodeKey]
        if (tag == null) {
            // Newly discovered node is not in the running core. Keep it selected for a follow-up
            // controlled reload rather than pretending the active node changed.
            activeSubscriptionId?.let { AppRepository.setManualNodeKey(it, nodeKey) }
            return false
        }
        val ok = XrayApiClient.overrideBalancerTarget(API_PORT, BALANCER_TAG, tag)
        if (ok) {
            activeNodeKey = nodeKey
            activeTag = tag
            activeSubscriptionId?.let { AppRepository.setManualNodeKey(it, nodeKey) }
            val subId = activeSubscriptionId
            val score = subId?.let { AppRepository.loadScores(it).firstOrNull { s -> s.nodeKey == nodeKey } }
            val node = activePool?.nodes?.firstOrNull { it.uniqueKey() == nodeKey }
            VapkRuntime.update {
                it.copy(
                    activeNodeKey = nodeKey,
                    activeNodeTag = tag,
                    activeNodeName = node?.name ?: it.activeNodeName,
                    activeLabel = score?.label ?: it.activeLabel,
                    activeSpeedMbps = score?.speedMbps ?: it.activeSpeedMbps,
                    activeLatencyMs = score?.latencyMs ?: it.activeLatencyMs,
                    lastError = null,
                )
            }
            updateNotification("已连接 · ${node?.name ?: ""}")
        }
        return ok
    }

    /**
     * Rebuilds the Xray config with a freshly refreshed pool while keeping the same VPN interface
     * (TUN fd) alive. Existing TCP sessions will reconnect, but VpnService itself is not torn down.
     * Used when a newly discovered node is not present in the running core's outbound list.
     */
    @Synchronized
    fun reloadCoreWithPool(subscriptionId: String, pool: CandidatePool, selectedKey: String): Boolean {
        if (!isConnected()) return false
        val sub = AppRepository.loadSubscriptionById(subscriptionId) ?: return false
        val fd = vpnInterface ?: return false
        val core = controller ?: return false
        val oldBuild = activeBuildResult
        return try {
            val newBuild = buildConfig(sub, pool, selectedKey)
            core.stopLoop()
            try {
                core.startLoop(newBuild.json, fd.fd)
            } catch (e: Throwable) {
                // Try to restore the previous configuration on the same VPN interface.
                if (oldBuild != null) runCatching { core.startLoop(oldBuild.json, fd.fd) }
                throw e
            }
            activeBuildResult = newBuild
            activeTagsByKey = newBuild.tagsByNodeKey
            activeNodeKey = selectedKey
            activeTag = newBuild.tagsByNodeKey[selectedKey] ?: newBuild.activeTag
            activeSubscriptionId = sub.id
            activePool = pool
            val score = AppRepository.loadScores(subscriptionId).firstOrNull { it.nodeKey == selectedKey }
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
                    activeLatencyMs = score?.latencyMs ?: -1,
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
    fun syncActivePool(subscriptionId: String, pool: CandidatePool) {
        if (activeSubscriptionId != subscriptionId) return
        activePool = pool
        VapkRuntime.update { it.copy(activePool = pool) }
    }

    @Synchronized
    private fun releaseCore() {
        runCatching { controller?.stopLoop() }
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        controller = null
        activeTagsByKey = emptyMap()
        activePool = null
        activeBuildResult = null
    }

    private fun stopPeriodicTasks() {
        val s = periodicScheduler
        periodicScheduler = null
        runCatching { s?.shutdownNow() }
    }

    /**
     * While VPN is connected: every 2 minutes check the active path and fail over through the
     * ordered pool; refresh when the cached snapshot is older than the configurable interval
     * (default 60 min) or after two consecutive health failures where no fallback is healthy.
     */
    private fun startPeriodicTasks(subscriptionId: String) {
        stopPeriodicTasks()
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "vapk-periodic").apply { isDaemon = true }
        }
        periodicScheduler = executor
        var healthFailures = 0
        executor.scheduleWithFixedDelay({
            try {
                if (stopping || !isConnected()) return@scheduleWithFixedDelay
                // Never run health failover while a full refresh is probing nodes: the probes use
                // CPU/network and can make the active-path check look temporarily dead, which used
                // to switch nodes mid-refresh using the stale pool and show contradictory UI text.
                if (VapkRuntime.state().updateRunning) return@scheduleWithFixedDelay
                val healthy = ActivePathChecker.check(3000)
                if (healthy) {
                    healthFailures = 0
                } else {
                    // First try the next nodes in the persisted ordered pool immediately so a TV
                    // that is playing video recovers without waiting for the next full refresh.
                    val fallbackKey = tryOrderedPoolFailover(subscriptionId, activeNodeKey)
                    if (fallbackKey != null) {
                        healthFailures = 0
                    } else {
                        healthFailures += 1
                        if (healthFailures >= 2) {
                            healthFailures = 0
                            BackgroundUpdateManager.refresh(applicationContext, subscriptionId)
                        }
                    }
                }
                BackgroundUpdateManager.maybeRefreshIfStale(subscriptionId)
            } catch (_: Throwable) {
            }
        }, 2, 2, TimeUnit.MINUTES)
    }

    /**
     * Tries the persisted pool in its curated best-first order, excluding the node that just
     * failed. Restores the original selection if every fallback is also unreachable.
     */
    private fun tryOrderedPoolFailover(subscriptionId: String, failedKey: String?): String? {
        val pool = activePool ?: AppRepository.loadPool(subscriptionId) ?: return null
        val originalKey = activeNodeKey ?: failedKey
        val candidates = pool.nodes.map { it.uniqueKey() }.filter { it != originalKey }
        val failedKeys = LinkedHashSet<String>()
        originalKey?.let { failedKeys.add(it) }
        for (key in candidates) {
            if (stopping || !isConnected()) return null
            // A refresh may have started between the periodic check and this failover attempt.
            if (VapkRuntime.state().updateRunning) return null
            if (activeTagsByKey[key] == null) continue
            val node = pool.nodes.firstOrNull { it.uniqueKey() == key } ?: continue
            VapkRuntime.setUpdateState(true, "当前节点不可用，尝试备用节点 ${node.name}...")
            if (!switchToNodeKey(key)) {
                failedKeys.add(key)
                continue
            }
            Thread.sleep(300)
            if (ActivePathChecker.check(3000)) {
                AppRepository.setManualNodeKey(subscriptionId, key)
                AppRepository.setLastGoodNodeKey(subscriptionId, key)
                // Remove failed nodes so the healthy fallback is now rank #1 of the persisted pool
                // and the "节点与评分" first row matches the active node.
                AppRepository.demoteNodes(subscriptionId, failedKeys)
                AppRepository.loadPool(subscriptionId)?.let { remaining ->
                    syncActivePool(subscriptionId, remaining)
                }
                VapkRuntime.setUpdateState(false, "当前节点不可用，已切换到优选池新的第 1 名 ${node.name}")
                return key
            }
            failedKeys.add(key)
        }
        if (originalKey != null && activeNodeKey != originalKey && activeTagsByKey[originalKey] != null) {
            switchToNodeKey(originalKey)
        }
        VapkRuntime.setUpdateState(false, "备用节点均不可用，准备刷新")
        return null
    }

    private fun stopVpn() {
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
                activeLatencyMs = -1,
                tagsByNodeKey = emptyMap(),
                nodeKeyByTag = emptyMap(),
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
        private const val SOCKS_PORT = 10808
        const val API_PORT = 10815
        const val BALANCER_TAG = "active"

        @Volatile
        private var instance: VapkVpnService? = null

        fun switchNode(nodeKey: String): Boolean = instance?.switchToNodeKey(nodeKey) ?: false
        fun reloadWithPool(subscriptionId: String, pool: CandidatePool, selectedKey: String): Boolean =
            instance?.reloadCoreWithPool(subscriptionId, pool, selectedKey) ?: false
        fun syncActivePool(subscriptionId: String, pool: CandidatePool) {
            instance?.syncActivePool(subscriptionId, pool)
        }
        fun isRunningInstance(): Boolean = instance?.isConnected() == true
    }
}
