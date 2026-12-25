package com.vapk.core.refresh

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.parser.ClashYamlParser
import com.vapk.core.probe.ProbeResult
import com.vapk.core.scoring.ScoringEngine
import com.vapk.core.subscription.SubscriptionFetcher
import com.vapk.core.subscription.SubscriptionRefreshService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshEngineTest {
    private val yaml = """
        proxies:
          - {name: A, type: vless, server: a.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
          - {name: B, type: vless, server: b.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
    """.trimIndent()
    private val nodes = ClashYamlParser().parse(yaml).nodes
    private val nodeA = nodes.first { it.server == "a.example.com" }
    private val nodeB = nodes.first { it.server == "b.example.com" }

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
        val pools = HashMap<String, CandidatePool>()
        val scores = HashMap<String, List<NodeScoreRecord>>()
        val lastUpdates = HashMap<String, Long>()
        val usedBytes = HashMap<String, Long>()
        var activeSubId: String? = config.id
        var manualKey: String? = null
        var lastGoodKey: String? = null
        var autoSelect: Boolean = true
        var savedSubscriptions = 0

        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            config.takeIf { it.id == subscriptionId }

        override fun loadPool(subscriptionId: String): CandidatePool? = pools[subscriptionId]
        override fun loadScores(subscriptionId: String): List<NodeScoreRecord> = scores[subscriptionId].orEmpty()
        override fun getLastUpdate(subscriptionId: String): Long? = lastUpdates[subscriptionId]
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
        override fun savePool(subscriptionId: String, pool: CandidatePool) { pools[subscriptionId] = pool }
        override fun saveScores(subscriptionId: String, scores: List<NodeScoreRecord>) { this.scores[subscriptionId] = scores }
        override fun setLastUpdate(subscriptionId: String, timestamp: Long) { lastUpdates[subscriptionId] = timestamp }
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
        var activeScore: NodeScoreRecord? = null
        val statuses = ArrayList<String>()

        override fun activeNodeKey(): String? = currentKey
        override fun isConnectedTo(subscriptionId: String): Boolean = connected
        override fun setUpdateState(running: Boolean, status: String) { statuses.add(status) }
        override fun switchToNode(subscriptionId: String, pool: CandidatePool, nodeKey: String): Boolean {
            switches.add(nodeKey)
            currentKey = nodeKey
            return true
        }
        override fun updateActiveScore(record: NodeScoreRecord) { activeScore = record }
        override fun onEarlyUsable(subscriptionId: String, nodeKey: String) { earlyKeys.add(nodeKey) }
        override fun syncActivePool(subscriptionId: String, pool: CandidatePool) {}
    }

    private fun engine(
        store: FakeStore,
        runtime: FakeRuntime,
        probeLambda: (ProxyNode) -> ProbeResult,
    ): RefreshEngine = RefreshEngine(
        store = store,
        runtime = runtime,
        probeFactory = ProbeSessionFactory { _, _ ->
            object : ProbeSession {
                override fun probeQuick(node: ProxyNode): ProbeResult = probeLambda(node)
                override fun probeSustained(node: ProxyNode): ProbeResult = probeLambda(node)
            }
        },
        subscriptionServiceFactory = {
            SubscriptionRefreshService(object : SubscriptionFetcher {
                override fun fetch(url: String, headers: Map<String, String>): String = yaml
            })
        },
        clock = { 1_000L },
    )

    private fun config(quota: Boolean = false, budgetMb: Int = 100) = SubscriptionConfig(
        id = "s1",
        name = "test",
        url = "https://example.com/sub",
        refreshCount = 1,
        quotaLimited = quota,
        dailyTestBudgetMb = budgetMb,
    )

    @Test
    fun autoSelectPromotesFastestAndHotSwitchesFromCurrentNode() {
        val store = FakeStore(config())
        store.pools["s1"] = CandidatePool(nodes = nodes)
        store.scores["s1"] = nodes.map(::scoreRecord)
        store.manualKey = nodeB.uniqueKey()
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        val engine = engine(store, runtime) { node ->
            if (node.server == nodeA.server) probe(node, 40.0) else probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true))

        assertEquals("A", outcome.bestNodeName)
        assertEquals(nodeA.uniqueKey(), store.manualKey)
        assertEquals(nodeA.uniqueKey(), store.lastGoodKey)
        assertEquals(listOf(nodeA.uniqueKey()), runtime.switches)
        assertEquals(nodeA.uniqueKey(), runtime.currentKey)
        assertTrue(outcome.message.contains("已切换到优选池第 1 名"))
        assertEquals("A", store.pools["s1"]?.nodes?.firstOrNull()?.name)
    }

    @Test
    fun manualLockIsPreservedEvenWhenAnotherNodeIsFaster() {
        val store = FakeStore(config()).apply {
            autoSelect = false
            manualKey = nodeB.uniqueKey()
            pools["s1"] = CandidatePool(nodes = nodes)
            scores["s1"] = nodes.map(::scoreRecord)
        }
        val runtime = FakeRuntime().apply { currentKey = nodeB.uniqueKey() }
        val engine = engine(store, runtime) { node ->
            if (node.server == nodeA.server) probe(node, 40.0) else probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = false))

        assertEquals("B", outcome.bestNodeName)
        assertEquals(nodeB.uniqueKey(), store.manualKey)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun quotaGuardSkipsAllProbingAndKeepsNewPool() {
        val store = FakeStore(config(quota = true, budgetMb = 1)).apply {
            usedBytes["s1"] = 2L * 1024 * 1024
        }
        val runtime = FakeRuntime()
        var probed = false
        val engine = engine(store, runtime) { node ->
            probed = true
            probe(node, 20.0)
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true))

        assertTrue(!probed)
        assertTrue(outcome.message.contains("限额保护"))
        assertEquals(2, store.pools["s1"]?.nodes?.size)
        assertEquals(1_000L, store.lastUpdates["s1"])
    }

    @Test
    fun noEligibleNodesKeepsExistingCachedPool() {
        val store = FakeStore(config())
        val cached = CandidatePool(nodes = nodes)
        store.pools["s1"] = cached
        store.scores["s1"] = nodes.map(::scoreRecord)
        val runtime = FakeRuntime()
        val engine = engine(store, runtime) { node -> probe(node, 0.0, eligible = false) }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true))

        assertTrue(outcome.message.contains("保留原节点池"))
        assertEquals(cached, store.pools["s1"])
        assertEquals(nodes.map(::scoreRecord), store.scores["s1"])
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun bootstrapPublishesEarlyUsableNode() {
        val store = FakeStore(config())
        val runtime = FakeRuntime().apply { connected = false }
        val engine = engine(store, runtime) { node ->
            if (node.server == nodeB.server) {
                Thread.sleep(30)
                probe(node, 20.0)
            } else {
                probe(node, 40.0)
            }
        }

        val outcome = engine.refresh("s1", RefreshPreferences(autoSelect = true))

        assertEquals("A", outcome.bestNodeName)
        assertTrue(runtime.earlyKeys.isNotEmpty())
        assertEquals(2, store.pools["s1"]?.nodes?.size)
    }
}
