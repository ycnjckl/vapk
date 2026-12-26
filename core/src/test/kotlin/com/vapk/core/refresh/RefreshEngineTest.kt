package com.vapk.core.refresh

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.parser.ClashYamlParser
import com.vapk.core.probe.ProbeResult
import com.vapk.core.scoring.ScoringEngine
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.SubscriptionFetcher
import com.vapk.core.subscription.SubscriptionRefreshService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RefreshEngineTest {
    private val yaml = """
        proxies:
          - {name: A, type: vless, server: a.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
          - {name: B, type: vless, server: b.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
    """.trimIndent()
    private val nodes = ClashYamlParser().parse(yaml).nodes
    private val nodeA = nodes.first { it.server == "a.example.com" }
    private val nodeB = nodes.first { it.server == "b.example.com" }
    private val extraNode = ProxyNode(
        name = "C",
        type = "vless",
        server = "c.example.com",
        port = 443,
        uuid = "u",
        tls = true,
        network = "ws",
        wsPath = "/ws",
    )
    private val profileA = "a000000000000001"
    private val profileB = "b000000000000002"

    private fun probe(node: ProxyNode, speedMbps: Double, eligible: Boolean = true): ProbeResult {
        val bytes = 1_000_000L
        val duration = if (eligible) (bytes * 8 / (speedMbps * 1000.0)).toLong().coerceAtLeast(1) else 0L
        val metrics = NodeTestMetrics(
            handshakeMs = 100,
            ttfbMs = 100,
            downloadBytes = if (eligible) bytes else 0,
            downloadDurationMs = duration,
            successes = if (eligible) 10 else 0,
            failures = if (eligible) 0 else 10,
        )
        return ProbeResult(node, metrics, ScoringEngine.score(metrics))
    }

    private fun scoreRecord(node: ProxyNode): NodeScoreRecord = NodeScoreRecord(
        nodeKey = node.uniqueKey(),
        nodeName = node.name,
        speedMbps = 20.0,
        latencyMs = 100,
        successRate = 1.0,
        score = 50.0,
        label = "BA",
        speedGrade = "B",
        latencyGrade = "A",
        eligible = true,
        reason = "ok",
        timestamp = 1L,
        stable = true,
    )

    private class FakeStore(var config: SubscriptionConfig) : RefreshStore {
        val pools = HashMap<Pair<String, String>, CandidatePool>()
        val scores = HashMap<Pair<String, String>, List<NodeScoreRecord>>()
        val lastUpdates = HashMap<Pair<String, String>, Long?>()
        val catalogs = HashMap<String, NodeCatalogSnapshot>()
        val usedBytes = HashMap<String, Long>()
        var activeSubId: String? = config.id
        var manualKey: String? = null
        var lastGoodKey: String? = null
        var autoSelect: Boolean = true
        var currentProfile: String = "a000000000000001"
        var seedSnapshot: SeedSnapshot? = null
        var seedLoads = 0
        var savedSubscriptions = 0

        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            config.takeIf { it.id == subscriptionId }

        override fun currentProfileId(): String = currentProfile
        override fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool? =
            pools[subscriptionId to profileId]

        override fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
            pools[subscriptionId to profileId] = pool
        }

        override fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord> =
            scores[subscriptionId to profileId].orEmpty()

        override fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>) {
            this.scores[subscriptionId to profileId] = scores
        }

        override fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long? =
            lastUpdates[subscriptionId to profileId]

        override fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?) {
            if (timestamp == null) lastUpdates.remove(subscriptionId to profileId)
            else lastUpdates[subscriptionId to profileId] = timestamp
        }

        override fun clearProfile(subscriptionId: String, profileId: String) {
            pools.remove(subscriptionId to profileId)
            scores.remove(subscriptionId to profileId)
            lastUpdates.remove(subscriptionId to profileId)
        }

        override fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? {
            seedLoads++
            return seedSnapshot
        }

        override fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot =
            catalogs[subscriptionId] ?: NodeCatalogSnapshot()

        override fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot) {
            catalogs[subscriptionId] = snapshot
        }

        override fun getActiveSubscriptionId(): String? = activeSubId
        override fun getManualNodeKey(subscriptionId: String): String? = manualKey
        override fun setManualNodeKey(subscriptionId: String, key: String?) { manualKey = key }
        override fun getLastGoodNodeKey(subscriptionId: String): String? = lastGoodKey
        override fun setLastGoodNodeKey(subscriptionId: String, key: String?) { lastGoodKey = key }
        override fun loadAutoSelect(): Boolean = autoSelect
        override fun getTestBytesUsedToday(subscriptionId: String): Long = usedBytes[subscriptionId] ?: 0L
        override fun addTestBytesUsedToday(subscriptionId: String, bytes: Long) {
            usedBytes[subscriptionId] = (usedBytes[subscriptionId] ?: 0L) + bytes
        }
        override fun upsertSubscription(config: SubscriptionConfig) {
            this.config = config
            savedSubscriptions++
        }
    }

    private class FakeRuntime : RefreshRuntime {
        var currentKey: String? = null
        var connected = true
        val switches = ArrayList<String>()
        val earlyKeys = ArrayList<String>()
        val syncedPools = ArrayList<CandidatePool>()
        val updateScoreProfiles = ArrayList<String>()
        var activeScore: NodeScoreRecord? = null
        val statuses = ArrayList<String>()

        override fun activeNodeKey(): String? = currentKey
        override fun isConnectedTo(subscriptionId: String): Boolean = connected
        override fun setUpdateState(running: Boolean, status: String) { statuses.add(status) }
        override fun switchToNode(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            nodeKey: String,
        ): Boolean {
            switches.add(nodeKey)
            currentKey = nodeKey
            return true
        }
        override fun updateActiveScore(profileId: String, record: NodeScoreRecord) {
            updateScoreProfiles.add(profileId)
            activeScore = record
        }
        override fun onEarlyUsable(subscriptionId: String, profileId: String, nodeKey: String) {
            earlyKeys.add(nodeKey)
        }
        override fun syncActivePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
            syncedPools.add(pool)
        }
    }

    private fun engine(
        store: FakeStore,
        runtime: FakeRuntime,
        fetchCounter: AtomicInteger? = null,
        probe: (ProxyNode, Boolean) -> ProbeResult,
    ): RefreshEngine = RefreshEngine(
        store = store,
        runtime = runtime,
        probeFactory = ProbeSessionFactory { _, _ ->
            object : ProbeSession {
                override fun probeQuick(node: ProxyNode): ProbeResult = probe(node, true)
                override fun probeSustained(node: ProxyNode): ProbeResult = probe(node, false)
            }
        },
        subscriptionServiceFactory = {
            SubscriptionRefreshService(object : SubscriptionFetcher {
                override fun fetch(url: String, headers: Map<String, String>): String {
                    fetchCounter?.incrementAndGet()
                    return yaml
                }
            })
        },
        clock = { 1_000L },
    )

    private fun config(quota: Boolean = false, budgetMb: Int = 100, refreshCount: Int = 1) = SubscriptionConfig(
        id = "s1",
        name = "test",
        url = "https://example.com/sub",
        refreshCount = refreshCount,
        quotaLimited = quota,
        dailyTestBudgetMb = budgetMb,
    )

    @Test
    fun autoSelectPromotesFastestAndHotSwitchesFromCurrentNode() {
        val store = FakeStore(config()).apply { currentProfile = profileA }
        store.pools["s1" to profileA] = CandidatePool(nodes = nodes)
        store.scores["s1" to profileA] = nodes.map(::scoreRecord)
        store.manualKey = nodeB.uniqueKey()
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        val engine = engine(store, runtime) { node, _ ->
            if (node.server == nodeA.server) probe(node, 40.0) else probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertEquals(profileA, outcome.profileId)
        assertEquals("A", outcome.bestNodeName)
        assertEquals(nodeA.uniqueKey(), store.manualKey)
        assertEquals(nodeA.uniqueKey(), store.lastGoodKey)
        assertEquals(listOf(nodeA.uniqueKey()), runtime.switches)
        assertEquals(nodeA.uniqueKey(), runtime.currentKey)
        assertTrue(outcome.message.contains("已切换到优选池第 1 名"))
        assertEquals("A", store.pools["s1" to profileA]?.nodes?.firstOrNull()?.name)
    }

    @Test
    fun manualLockIsPreservedEvenWhenAnotherNodeIsFaster() {
        val store = FakeStore(config()).apply {
            currentProfile = profileA
            autoSelect = false
            manualKey = nodeB.uniqueKey()
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = nodes.map(::scoreRecord)
        }
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        val engine = engine(store, runtime) { node, _ ->
            if (node.server == nodeA.server) probe(node, 40.0) else probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = false), profileA)

        assertEquals("B", outcome.bestNodeName)
        assertEquals(nodeB.uniqueKey(), store.manualKey)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun manualLockAbsentFromNewProfileIsInjectedFromCatalogWithoutOverwritingLock() {
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            autoSelect = false
            manualKey = extraNode.uniqueKey()
            catalogs["s1"] = NodeCatalogSnapshot(nodes = nodes + extraNode)
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = nodes.map(::scoreRecord)
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = nodes),
                scores = nodes.map(::scoreRecord),
                sourceProfileId = profileA,
                sourceType = "other_profile",
                lastUpdatedAt = 500L,
            )
        }
        val runtime = FakeRuntime()
        val probed = HashSet<String>()
        val engine = engine(store, runtime) { node, _ ->
            probed.add(node.uniqueKey())
            if (node.server == extraNode.server) probe(node, 50.0) else probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = false), profileB)

        assertTrue(probed.contains(extraNode.uniqueKey()))
        assertEquals("C", outcome.bestNodeName)
        assertEquals(extraNode.uniqueKey(), store.manualKey)
        assertTrue(store.pools["s1" to profileB]!!.nodes.any { it.uniqueKey() == extraNode.uniqueKey() })
        // Existing profile A must remain untouched.
        assertEquals(listOf(nodeA.uniqueKey(), nodeB.uniqueKey()), store.pools["s1" to profileA]?.nodes?.map { it.uniqueKey() })
    }

    @Test
    fun quotaGuardSkipsAllProbingAndKeepsNewPool() {
        val store = FakeStore(config(quota = true, budgetMb = 1)).apply {
            currentProfile = profileA
            usedBytes["s1"] = 2L * 1024 * 1024
        }
        val runtime = FakeRuntime()
        var probed = false
        val engine = engine(store, runtime) { node, _ ->
            probed = true
            probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertFalse(probed)
        assertTrue(outcome.message.contains("限额保护"))
        assertEquals(2, store.pools["s1" to profileA]?.nodes?.size)
        assertEquals(1_000L, store.lastUpdates["s1" to profileA])
    }

    @Test
    fun quotaRefreshGroupThrottleUsesGlobalSubscriptionLastUpdatedAt() {
        val fetchCalls = AtomicInteger(0)
        val store = FakeStore(
            config(quota = true, refreshCount = 3).copy(
                lastUpdatedAt = 900L,
                updateIntervalHours = 1,
            ),
        ).apply {
            currentProfile = profileB
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = nodes),
                scores = nodes.map(::scoreRecord),
                // Much older than the update interval: if the engine wrongly used the seed's
                // timestamp, all 3 refresh groups would be fetched instead of 1.
                lastUpdatedAt = -10_000_000L,
            )
        }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime, fetchCalls) { node, _ -> probe(node, 20.0) }

        engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        // Global config.lastUpdatedAt=900 and clock=1000 are within updateIntervalHours -> only 1 group.
        assertEquals(1, fetchCalls.get())
    }

    @Test
    fun noEligibleNodesKeepsExistingProfilePoolAndScores() {
        val store = FakeStore(config()).apply { currentProfile = profileA }
        val cached = CandidatePool(nodes = nodes)
        store.pools["s1" to profileA] = cached
        store.scores["s1" to profileA] = nodes.map(::scoreRecord)
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, _ -> probe(node, 0.0, eligible = false) }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertTrue(outcome.message.contains("保留原节点池"))
        assertEquals(cached, store.pools["s1" to profileA])
        assertEquals(nodes.map(::scoreRecord), store.scores["s1" to profileA])
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun noEligibleWithNoPreviousPoolPersistsEmptyMarkerAndDoesNotReloadSeedNextRound() {
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = nodes),
                scores = nodes.map(::scoreRecord),
                sourceProfileId = profileA,
                lastUpdatedAt = 500L,
            )
        }
        val runtime = FakeRuntime()
        var allFail = true
        val probed = HashSet<String>()
        val engine = engine(store, runtime) { node, _ ->
            probed.add(node.uniqueKey())
            if (allFail) probe(node, 0.0, eligible = false) else probe(node, 20.0)
        }

        val first = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertTrue(first.message.contains("暂无可用节点池"))
        assertTrue(store.pools["s1" to profileB]?.nodes?.isEmpty() == true)
        assertEquals(emptyList<NodeScoreRecord>(), store.scores["s1" to profileB])
        assertEquals(1_000L, store.lastUpdates["s1" to profileB])
        assertEquals(1, store.seedLoads)

        // Second round: the empty marker means this profile was already attempted, so the
        // engine must not call loadSeedSnapshot again.
        allFail = false
        val second = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)
        assertFalse(second.cancelled)
        assertEquals(1, store.seedLoads)
        assertTrue(probed.contains(nodeA.uniqueKey()))
    }

    @Test
    fun earlyPublishThenAllIneligibleRollsBackPreviousSnapshotAndKeepsCatalog() {
        val previousScores = nodes.map { scoreRecord(it).copy(eligible = false) }
        val store = FakeStore(config()).apply {
            currentProfile = profileA
            autoSelect = true
            manualKey = nodeB.uniqueKey()
            lastGoodKey = nodeB.uniqueKey()
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = previousScores
        }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, quick ->
            if (quick) probe(node, 40.0) else probe(node, 0.0, eligible = false)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertTrue(outcome.message.contains("保留原节点池"))
        assertEquals(1, runtime.earlyKeys.size)
        // Early metadata writes must be rolled back.
        assertEquals(CandidatePool(nodes = nodes), store.pools["s1" to profileA])
        assertEquals(previousScores, store.scores["s1" to profileA])
        assertEquals(nodeB.uniqueKey(), store.manualKey)
        assertEquals(nodeB.uniqueKey(), store.lastGoodKey)
        // The freshly fetched catalog must survive a failed probe round.
        assertEquals(
            setOf(nodeA.uniqueKey(), nodeB.uniqueKey()),
            store.catalogs["s1"]!!.nodes.map { it.uniqueKey() }.toSet(),
        )
    }

    @Test
    fun profileChangeDuringRefreshCancelsAndRollsBackWithoutTouchingOtherProfile() {
        val previousScores = listOf(scoreRecord(nodeB).copy(eligible = false))
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            autoSelect = true
            manualKey = nodeB.uniqueKey()
            lastGoodKey = nodeB.uniqueKey()
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = nodes.map(::scoreRecord)
            pools["s1" to profileB] = CandidatePool(nodes = listOf(nodeB))
            scores["s1" to profileB] = previousScores
            lastUpdates["s1" to profileA] = 111L
            lastUpdates["s1" to profileB] = 222L
        }
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        var quickCalls = 0
        val engine = engine(store, runtime) { node, quick ->
            if (quick) {
                quickCalls++
                probe(node, 40.0)
            } else {
                // Simulate the network changing mid-refresh after early publish.
                store.currentProfile = profileA
                probe(node, 40.0)
            }
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertTrue(outcome.cancelled)
        assertTrue(outcome.message.contains("网络已切换"))
        assertTrue(quickCalls >= 1)
        assertEquals(1, runtime.earlyKeys.size)
        assertTrue(runtime.switches.isEmpty())
        assertTrue(runtime.syncedPools.isEmpty())
        assertTrue(runtime.updateScoreProfiles.isEmpty())
        // Profile B restored to its pre-refresh snapshot.
        assertEquals(listOf(nodeB.uniqueKey()), store.pools["s1" to profileB]?.nodes?.map { it.uniqueKey() })
        assertEquals(previousScores, store.scores["s1" to profileB])
        assertEquals(nodeB.uniqueKey(), store.manualKey)
        assertEquals(nodeB.uniqueKey(), store.lastGoodKey)
        // Profile A untouched.
        assertEquals(nodes.map { it.uniqueKey() }, store.pools["s1" to profileA]?.nodes?.map { it.uniqueKey() })
        assertEquals(111L, store.lastUpdates["s1" to profileA])
        assertEquals(222L, store.lastUpdates["s1" to profileB])
    }

    @Test
    fun earlyPublishThenProfileChangeWithNoPreviousPoolLeavesEmptyMarker() {
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            autoSelect = true
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = nodes),
                scores = nodes.map(::scoreRecord),
                sourceProfileId = profileA,
                lastUpdatedAt = 500L,
            )
        }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, quick ->
            if (!quick) store.currentProfile = profileA
            probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertTrue(outcome.cancelled)
        assertTrue(store.pools["s1" to profileB]!!.nodes.isEmpty())
        assertEquals(emptyList<NodeScoreRecord>(), store.scores["s1" to profileB])
        assertEquals(1_000L, store.lastUpdates["s1" to profileB])
    }

    @Test
    fun profileChangeOnNoEligibleWithExistingPoolReturnsCancelled() {
        val previousScores = nodes.map { scoreRecord(it).copy(eligible = false) }
        val store = FakeStore(config()).apply {
            currentProfile = profileA
            autoSelect = true
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = previousScores
        }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, quick ->
            if (!quick) store.currentProfile = profileB
            probe(node, 0.0, eligible = false)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertTrue(outcome.cancelled)
        assertTrue(outcome.message.contains("网络已切换"))
        assertEquals(previousScores, store.scores["s1" to profileA])
    }

    @Test
    fun earlyPublishManualModeUsesLockAndDoesNotOverwriteManualOrLastGood() {
        val store = FakeStore(config()).apply {
            currentProfile = profileA
            autoSelect = false
            manualKey = nodeB.uniqueKey()
            lastGoodKey = nodeB.uniqueKey()
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = nodes.map { scoreRecord(it).copy(eligible = false) }
        }
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        val engine = engine(store, runtime) { node, _ -> probe(node, 20.0) }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = false), profileA)

        assertFalse(outcome.cancelled)
        assertEquals(listOf(nodeB.uniqueKey()), runtime.earlyKeys)
        assertEquals(nodeB.uniqueKey(), store.manualKey)
        assertEquals(nodeB.uniqueKey(), store.lastGoodKey)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun manualLockUnavailableInNewProfileIsPreservedAndReinjectedNextRound() {
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            autoSelect = false
            manualKey = extraNode.uniqueKey()
            catalogs["s1"] = NodeCatalogSnapshot(nodes = nodes + extraNode)
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = nodes),
                scores = nodes.map(::scoreRecord),
                sourceProfileId = profileA,
                sourceType = "other_profile",
                lastUpdatedAt = 500L,
            )
        }
        val runtime = FakeRuntime()
        val probed = HashSet<String>()
        val engine = engine(store, runtime) { node, _ ->
            probed.add(node.uniqueKey())
            if (node.server == extraNode.server) probe(node, 0.0, eligible = false) else probe(node, 20.0)
        }

        val first = engine.refresh("s1", RefreshPreferences(autoSelect = false), profileB)
        assertFalse(first.cancelled)
        assertTrue(probed.contains(extraNode.uniqueKey()))
        assertEquals(extraNode.uniqueKey(), store.manualKey)
        assertTrue(store.pools["s1" to profileB]!!.nodes.none { it.uniqueKey() == extraNode.uniqueKey() })
        assertNotEquals("C", first.bestNodeName)

        probed.clear()
        val second = engine.refresh("s1", RefreshPreferences(autoSelect = false), profileB)
        assertFalse(second.cancelled)
        assertTrue(probed.contains(extraNode.uniqueKey()))
        assertEquals(extraNode.uniqueKey(), store.manualKey)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun slowButReachableNodesAreKeptAsLowSpeedFallback() {
        val store = FakeStore(config()).apply { currentProfile = profileB }
        val runtime = FakeRuntime()
        // 1 Mbps sustained (below the strict 2 Mbps eligibility threshold), 100 ms latency.
        val engine = engine(store, runtime) { node, _ -> probe(node, 1.0) }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertFalse(outcome.cancelled)
        assertEquals(2, outcome.eligible)
        assertTrue(outcome.message.contains("低速可达"))
        val savedPool = store.pools["s1" to profileB]!!
        assertEquals(2, savedPool.nodes.size)
        val savedScores = store.scores["s1" to profileB]!!
        assertEquals(2, savedScores.size)
        assertTrue(savedScores.all { it.eligible && it.reason.contains("低速可达") })
        assertEquals(savedPool.nodes.first().uniqueKey(), store.manualKey)
        assertTrue(runtime.earlyKeys.isNotEmpty())
    }

    @Test
    fun slowReachableNodesAreAlsoKeptAlongsideStrictEligibleNodes() {
        val store = FakeStore(config()).apply { currentProfile = profileB }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, _ ->
            if (node.server == nodeA.server) probe(node, 30.0) else probe(node, 1.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertFalse(outcome.cancelled)
        assertEquals(2, outcome.eligible)
        assertTrue(outcome.message.contains("另保留低速可达节点 1 个"))
        val savedPool = store.pools["s1" to profileB]!!
        assertEquals(2, savedPool.nodes.size)
        assertEquals("A", outcome.bestNodeName)
        val slow = store.scores["s1" to profileB]!!.first { it.nodeName == "B" }
        assertTrue(slow.eligible)
        assertTrue(slow.reason.contains("低速可达"))
    }

    @Test
    fun seedWithoutScoresStillContributesCandidatesForProbing() {
        val store = FakeStore(config()).apply {
            currentProfile = profileB
            seedSnapshot = SeedSnapshot(
                pool = CandidatePool(nodes = listOf(nodeA)),
                scores = emptyList(),
                sourceProfileId = null,
                sourceType = "legacy",
                lastUpdatedAt = null,
            )
        }
        val runtime = FakeRuntime()
        val probed = HashSet<String>()
        val engine = engine(store, runtime) { node, _ ->
            probed.add(node.uniqueKey())
            probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)

        assertFalse(outcome.cancelled)
        assertTrue(probed.contains(nodeA.uniqueKey()))
        assertTrue(probed.contains(nodeB.uniqueKey()))
        assertTrue(store.catalogs["s1"]!!.nodes.any { it.uniqueKey() == nodeA.uniqueKey() })
        assertEquals(2, store.catalogs["s1"]!!.nodes.size)
    }

    @Test
    fun catalogOnlyCandidatesAndPinnedKeysAreProbedAndGroupsRulesRetained() {
        val group = ProxyGroup(name = "G", type = "select", proxies = listOf(extraNode.name))
        val rule = RoutingRule.parse("MATCH,DIRECT")!!
        val store = FakeStore(config()).apply {
            currentProfile = profileA
            catalogs["s1"] = NodeCatalogSnapshot(
                nodes = nodes + extraNode,
                groups = listOf(group),
                rules = listOf(rule),
            )
        }
        val runtime = FakeRuntime().apply { currentKey = extraNode.uniqueKey() }
        val probed = HashSet<String>()
        val engine = engine(store, runtime) { node, _ ->
            probed.add(node.uniqueKey())
            probe(node, 20.0)
        }
        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)

        assertFalse(outcome.cancelled)
        assertTrue(probed.contains(extraNode.uniqueKey()))
        assertTrue(probed.contains(nodeA.uniqueKey()))
        val savedPool = store.pools["s1" to profileA]!!
        assertTrue(savedPool.nodes.any { it.uniqueKey() == extraNode.uniqueKey() })
        assertEquals(listOf(group), savedPool.groups)
        assertEquals(listOf(rule), savedPool.rules)
        assertEquals(3, store.catalogs["s1"]!!.nodes.size)
        assertEquals(listOf(group), store.catalogs["s1"]!!.groups)
        assertEquals(listOf(rule), store.catalogs["s1"]!!.rules)
    }

    @Test
    fun dailyTestBytesAreAccumulatedPerSubscriptionAcrossProfiles() {
        val store = FakeStore(config(budgetMb = 100)).apply {
            currentProfile = profileA
            pools["s1" to profileA] = CandidatePool(nodes = nodes)
            scores["s1" to profileA] = nodes.map(::scoreRecord)
        }
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node, _ -> probe(node, 20.0) }

        engine.refresh("s1", RefreshPreferences(autoSelect = true), profileA)
        val afterA = store.usedBytes["s1"] ?: 0L
        assertTrue(afterA > 0L)

        store.currentProfile = profileB
        engine.refresh("s1", RefreshPreferences(autoSelect = true), profileB)
        val afterB = store.usedBytes["s1"] ?: 0L
        assertTrue(afterB > afterA)
        assertEquals(setOf("s1"), store.usedBytes.keys)
    }
}
