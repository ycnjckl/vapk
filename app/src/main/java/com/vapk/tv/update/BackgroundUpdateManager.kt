package com.vapk.tv.update

import android.content.Context
import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.profile.ProfileRefreshCooldown
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshEngine
import com.vapk.core.refresh.RefreshOutcome
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.refresh.SeedSnapshot
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.NetworkProfileResolver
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

        override fun switchToNode(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            nodeKey: String,
        ): Boolean {
            if (currentProfileId() != profileId) return false
            if (VapkVpnService.switchNode(nodeKey, profileId)) return true
            return VapkVpnService.reloadWithPool(subscriptionId, profileId, pool, nodeKey)
        }

        override fun updateActiveScore(profileId: String, record: NodeScoreRecord) {
            if (currentProfileId() != profileId) return
            VapkVpnService.updateActiveScore(profileId, record)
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
        profileIdOverride: String? = null,
        onDone: (RefreshOutcome) -> Unit = {},
    ): Boolean {
        if (!refreshQueued.compareAndSet(false, true)) return false
        single.execute {
            val profileId = profileIdOverride ?: currentProfileId()
            val outcome = try {
                engine.refresh(subscriptionId, refreshPreferences(), profileId)
            } finally {
                refreshQueued.set(false)
            }
            VapkRuntime.setUpdateState(
                false,
                if (outcome.error == null) outcome.message else "更新失败: ${outcome.error}",
            )
            onDone(outcome)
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

    /** Shared stale check used by connection startup, app foreground and the periodic timer. */
    fun maybeRefreshIfStale(subscriptionId: String) {
        val profileId = currentProfileId()
        val ownPool = AppRepository.loadProfilePool(subscriptionId, profileId)
        val last = AppRepository.getProfileLastUpdate(subscriptionId, profileId) ?: 0L
        val now = System.currentTimeMillis()
        val prefs = AppRepository.loadPreferences()
        val intervalMinutes = prefs.refreshIntervalMinutes.coerceIn(
            AppDefaults.REFRESH_INTERVAL_MIN_MINUTES,
            AppDefaults.REFRESH_INTERVAL_MAX_MINUTES,
        )
        val intervalMs = intervalMinutes * 60_000L
        // No own pool, or an empty "attempted" marker, always needs a fresh attempt even if the
        // marker timestamp is recent; never keep reusing a dead seed or stay empty forever.
        if (ownPool != null && ownPool.nodes.isNotEmpty() && last > 0L && now - last < intervalMs) return
        if (refreshQueued.get() || VapkRuntime.state().updateRunning) return
        refreshWithCooldown(VapkRuntime.context(), subscriptionId, profileId)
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
