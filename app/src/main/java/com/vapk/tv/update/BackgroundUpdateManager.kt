package com.vapk.tv.update

import android.content.Context
import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshEngine
import com.vapk.core.refresh.RefreshOutcome
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.tv.data.AppRepository
import com.vapk.tv.probe.NodeProbe
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android adapter around the shared core RefreshEngine. Keeps only Android scheduling, storage,
 * native probe transport and runtime switching.
 */
object BackgroundUpdateManager {
    private val refreshQueued = AtomicBoolean(false)

    private val single = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vapk-update").apply { isDaemon = true }
    }

    private val store = object : RefreshStore {
        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            AppRepository.loadSubscriptionById(subscriptionId)

        override fun loadPool(subscriptionId: String): CandidatePool? =
            AppRepository.loadPool(subscriptionId)

        override fun loadScores(subscriptionId: String): List<NodeScoreRecord> =
            AppRepository.loadScores(subscriptionId)

        override fun getLastUpdate(subscriptionId: String): Long? =
            AppRepository.getLastUpdate(subscriptionId)

        override fun getActiveSubscriptionId(): String? =
            AppRepository.getActiveSubscriptionId()

        override fun getManualNodeKey(subscriptionId: String): String? =
            AppRepository.getManualNodeKey(subscriptionId)

        override fun setManualNodeKey(subscriptionId: String, key: String?) =
            AppRepository.setManualNodeKey(subscriptionId, key)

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

        override fun savePool(subscriptionId: String, pool: CandidatePool) =
            AppRepository.savePool(subscriptionId, pool)

        override fun saveScores(subscriptionId: String, scores: List<NodeScoreRecord>) =
            AppRepository.saveScores(subscriptionId, scores)

        override fun setLastUpdate(subscriptionId: String, timestamp: Long) =
            AppRepository.setLastUpdate(subscriptionId, timestamp)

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

        override fun switchToNode(subscriptionId: String, pool: CandidatePool, nodeKey: String): Boolean {
            if (VapkVpnService.switchNode(nodeKey)) return true
            return VapkVpnService.reloadWithPool(subscriptionId, pool, nodeKey)
        }

        override fun updateActiveScore(record: NodeScoreRecord) {
            VapkRuntime.update {
                it.copy(
                    activeLabel = record.label,
                    activeSpeedMbps = record.speedMbps,
                    activeLatencyMs = record.latencyMs,
                )
            }
        }

        override fun syncActivePool(subscriptionId: String, pool: CandidatePool) {
            VapkVpnService.syncActivePool(subscriptionId, pool)
        }
    }

    private val probeFactory = ProbeSessionFactory { _, preferences ->
        object : ProbeSession {
            override fun probeQuick(node: ProxyNode) = NodeProbe.probeQuick(node, preferences)
            override fun probeSustained(node: ProxyNode) = NodeProbe.probeSustained(node, preferences)
        }
    }

    private val engine = RefreshEngine(store, runtime, probeFactory)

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

    @Suppress("UNUSED_PARAMETER")
    fun refresh(
        context: Context,
        subscriptionId: String,
        onDone: (RefreshOutcome) -> Unit = {},
    ) {
        if (!refreshQueued.compareAndSet(false, true)) return
        single.execute {
            val outcome = try {
                engine.refresh(subscriptionId, refreshPreferences())
            } finally {
                refreshQueued.set(false)
            }
            VapkRuntime.setUpdateState(
                false,
                if (outcome.error == null) outcome.message else "更新失败: ${outcome.error}",
            )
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
            AppDefaults.REFRESH_INTERVAL_MIN_MINUTES,
            AppDefaults.REFRESH_INTERVAL_MAX_MINUTES,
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
}
