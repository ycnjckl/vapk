package com.vapk.core.scheduler

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.profile.ProfileResolution
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.probe.ProbeResult
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.ProbeSessionFactory
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.refresh.RefreshRuntime
import com.vapk.core.refresh.RefreshStore
import com.vapk.core.refresh.SeedSnapshot
import com.vapk.core.scoring.ScoringEngine
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.SubscriptionFetcher
import com.vapk.core.subscription.SubscriptionRefreshService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulerCoordinatorTest {
    private val yaml = """
        proxies:
          - {name: A, type: vless, server: a.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
          - {name: B, type: vless, server: b.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
    """.trimIndent()

    private val nodeA = ProxyNode(
        name = "A", type = "vless", server = "a.example.com", port = 443,
        uuid = "u", tls = true, network = "ws", wsPath = "/ws",
    )
    private val nodeB = ProxyNode(
        name = "B", type = "vless", server = "b.example.com", port = 443,
        uuid = "u", tls = true, network = "ws", wsPath = "/ws",
    )

    private fun probeResult(node: ProxyNode, speedMbps: Double = 12.0, complete: Boolean = true): ProbeResult {
        val bytes = if (complete) 256_000L else 32_000L
        val duration = if (complete && speedMbps > 0) ((bytes * 8.0) / (speedMbps * 1000.0)).toLong().coerceAtLeast(1L) else 0L
        val metrics = NodeTestMetrics(
            handshakeMs = 80,
            ttfbMs = 80,
            downloadBytes = bytes,
            downloadDurationMs = duration,
            successes = if (complete) 4 else 1,
            failures = if (complete) 0 else 3,
        )
        return ProbeResult(
            node = node,
            metrics = metrics,
            score = ScoringEngine.score(metrics),
            status = if (complete) 200 else -1,
            bytesRead = bytes,
            totalMs = duration + 80,
            bodyDurationMs = duration,
            responseDurationMs = 80,
            errorClass = if (complete) ErrorClass.NONE else ErrorClass.TIMEOUT_TRANSFER,
            environment = SampleEnvironment.OK,
            complete = complete,
        )
    }

    private fun probeResultWithLatency(
        node: ProxyNode,
        speedMbps: Double,
        latencyMs: Long,
        complete: Boolean = true,
    ): ProbeResult {
        val base = probeResult(node, speedMbps, complete)
        val metrics = base.metrics.copy(handshakeMs = latencyMs, ttfbMs = latencyMs)
        return base.copy(metrics = metrics, score = ScoringEngine.score(metrics))
    }

    private fun yamlFor(names: List<String>): String = buildString {
        appendLine("proxies:")
        names.forEach { name ->
            appendLine("  - {name: $name, type: vless, server: ${name.lowercase()}.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}")
        }
    }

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
        var currentProfile: String = "p"
        var profileResolution: ProfileResolution? = null
        var seedSnapshot: SeedSnapshot? = null

        override fun loadSubscription(subscriptionId: String): SubscriptionConfig? =
            config.takeIf { it.id == subscriptionId }

        override fun currentProfileId(): String = currentProfile
        override fun currentProfileResolution(): ProfileResolution =
            profileResolution ?: ProfileResolution.Resolved(currentProfile)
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

        override fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? = seedSnapshot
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
        }
    }

    private class MemoryStateStore : SchedulerStateStore {
        val snapshots = HashMap<Pair<String, String>, SchedulerSnapshot>()
        val tombstoned = HashSet<String>()
        val epochs = HashMap<String, Long>()

        override fun loadSchedulerSnapshot(subscriptionId: String, profileId: String): SchedulerSnapshot? {
            if (subscriptionId in tombstoned) return null
            return snapshots[subscriptionId to profileId]
        }

        override fun saveSchedulerSnapshot(snapshot: SchedulerSnapshot) {
            if (snapshot.subscriptionId in tombstoned) return
            snapshots[snapshot.subscriptionId to snapshot.profileId] = snapshot
        }

        override fun deleteSchedulerSnapshot(subscriptionId: String, profileId: String) {
            snapshots.remove(subscriptionId to profileId)
        }

        override fun isSubscriptionTombstoned(subscriptionId: String): Boolean = subscriptionId in tombstoned
        override fun tombstoneSubscription(subscriptionId: String) { tombstoned.add(subscriptionId) }
        override fun clearSubscriptionTombstone(subscriptionId: String) { tombstoned.remove(subscriptionId) }
        override fun subscriptionEpoch(subscriptionId: String): Long = epochs[subscriptionId] ?: 0L
        override fun bumpSubscriptionEpoch(subscriptionId: String): Long {
            val next = (epochs[subscriptionId] ?: 0L) + 1L
            epochs[subscriptionId] = next
            return next
        }
    }

    private data class ActiveMetricsUpdate(
        val nodeKey: String,
        val rankingSpeedMbps: Double,
        val rankingSampleCount: Int,
        val activeRefSpeedMbps: Double?,
        val activeRefMeasuredAtMs: Long,
        val activeRefSource: ActiveRefSource?,
        val record: NodeScoreRecord,
    )

    private class FakeRuntime : RefreshRuntime {
        var currentKey: String? = null
        var connected = false
        val switches = ArrayList<String>()
        val statuses = ArrayList<String>()
        val taskUpdates = ArrayList<String>()
        val syncedPools = ArrayList<CandidatePool>()
        val scoreUpdates = ArrayList<NodeScoreRecord>()
        val metricUpdates = ArrayList<ActiveMetricsUpdate>()
        var onSwitch: ((String) -> Unit)? = null
        var switchSucceeds: Boolean = true

        override fun activeNodeKey(): String? = currentKey
        override fun isConnectedTo(subscriptionId: String): Boolean = connected
        override fun setUpdateState(running: Boolean, status: String) { statuses.add(status) }
        override fun updateTaskStatus(
            running: Boolean,
            current: String,
            previous: String,
            detail: String,
        ) {
            taskUpdates.add("$running|$current|$previous|$detail")
        }
        override fun switchToNode(
            subscriptionId: String,
            profileId: String,
            pool: CandidatePool,
            nodeKey: String,
        ): Boolean {
            onSwitch?.invoke(nodeKey)
            if (!switchSucceeds) return false
            switches.add(nodeKey)
            currentKey = nodeKey
            return true
        }
        override fun updateActiveScore(profileId: String, record: NodeScoreRecord) {
            scoreUpdates.add(record)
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
            metricUpdates.add(
                ActiveMetricsUpdate(
                    nodeKey = record.nodeKey,
                    rankingSpeedMbps = rankingSpeedMbps,
                    rankingSampleCount = rankingSampleCount,
                    activeRefSpeedMbps = activeRefSpeedMbps,
                    activeRefMeasuredAtMs = activeRefMeasuredAtMs,
                    activeRefSource = activeRefSource,
                    record = record,
                ),
            )
            updateActiveScore(profileId, record)
        }
        override fun syncActivePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
            syncedPools.add(pool)
        }
    }

    private fun config(quota: Boolean = false, budgetMb: Int = 100) = SubscriptionConfig(
        id = "s1",
        name = "test",
        url = "https://example.com/sub",
        quotaLimited = quota,
        dailyTestBudgetMb = budgetMb,
    )

    private fun coordinator(
        store: FakeStore,
        stateStore: MemoryStateStore,
        runtime: FakeRuntime,
        probeRoutine: (ProxyNode) -> ProbeResult = { probeResult(it) },
        probeConfirm: (ProxyNode) -> ProbeResult = { probeResult(it) },
        diagnostics: DiagnosticsSink? = null,
        prefsProvider: () -> RefreshPreferences = { RefreshPreferences(autoSelect = true) },
        allowActiveCalibrationProvider: () -> Boolean = { false },
        diagnosticsEnabledProvider: () -> Boolean = { true },
        deepDiagnosticsAllowedProvider: (() -> Boolean)? = null,
        onFetch: () -> Unit = {},
        subscriptionYaml: String = yaml,
        policy: SchedulerPolicy = SchedulerPolicy(relativeTop8Enabled = false),
        probeLatencyForScreen: (ProxyNode, Long) -> Long = { _, _ -> 60L },
        probeRoutineBootstrap: (ProxyNode, Long) -> ProbeResult = { node, _ -> probeRoutine(node) },
        onProbePreferences: (RefreshPreferences) -> Unit = {},
        probeOpenFailures: Int = 0,
        probeOpenFailIndices: Set<Int> = emptySet(),
    ): SchedulerCoordinator {
        val probeOpens = java.util.concurrent.atomic.AtomicInteger(0)
        return SchedulerCoordinator(
        store = store,
        stateStore = stateStore,
        runtime = runtime,
        probeFactory = ProbeSessionFactory { _, probePrefs ->
            val call = probeOpens.incrementAndGet()
            if ((probeOpenFailures > 0 && call <= probeOpenFailures) || call in probeOpenFailIndices) {
                throw java.io.IOException("synthetic probe core start failure")
            }
            onProbePreferences(probePrefs)
            object : ProbeSession {
                override fun probeQuick(node: ProxyNode): ProbeResult = probeRoutine(node)
                override fun probeSustained(node: ProxyNode): ProbeResult = probeConfirm(node)
                override fun probeRoutine(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): ProbeResult =
                    probeRoutine(node)
                override fun probeRoutineBootstrap(
                    node: ProxyNode,
                    signal: com.vapk.core.probe.CancellationSignal?,
                    timeoutMs: Long,
                ): ProbeResult = probeRoutineBootstrap(node, timeoutMs)
                override fun probeConfirm(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): ProbeResult =
                    probeConfirm(node)
                override fun probeLatency(node: ProxyNode, signal: com.vapk.core.probe.CancellationSignal?): Long = 60L
                override fun probeLatencyForScreen(
                    node: ProxyNode,
                    signal: com.vapk.core.probe.CancellationSignal?,
                    timeoutMs: Long,
                ): Long = probeLatencyForScreen(node, timeoutMs)
            }
        },
        policy = policy,
        preferencesProvider = prefsProvider,
        subscriptionServiceFactory = {
            SubscriptionRefreshService(object : SubscriptionFetcher {
                override fun fetch(url: String, headers: Map<String, String>): String {
                    onFetch()
                    return subscriptionYaml
                }
            })
        },
        diagnostics = diagnostics,
        allowActiveCalibrationProvider = allowActiveCalibrationProvider,
        diagnosticsEnabledProvider = diagnosticsEnabledProvider,
        deepDiagnosticsAllowedProvider = deepDiagnosticsAllowedProvider ?: diagnosticsEnabledProvider,
        )
    }

    private fun input(
        now: Long,
        connected: Boolean,
        manual: Boolean = false,
    ) = SchedulerTickInput(
        subscriptionId = "s1",
        profileId = "p",
        connected = connected,
        nowWallMs = now,
        nowElapsedMs = now,
        localDayKey = "20261227",
        bootId = "boot",
        manualRefresh = manual,
        currentHealthy = true,
    )

    @Test
    fun screeningUsesConfiguredTimeoutAndCollectsCompletedCandidatesWithinDeadline() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val seenTimeouts = java.util.Collections.synchronizedList(ArrayList<Long>())
        val bootstrapTimeouts = java.util.Collections.synchronizedList(ArrayList<Long>())
        var capturedPrefs: RefreshPreferences? = null
        val policy = SchedulerPolicy(
            screenTimeoutMs = 123L,
            screenWallDeadlineMs = 250L,
            screenConcurrency = 2,
            routineSampleBytes = 333_000L,
            confirmSampleBytes = 777_000L,
            deepSampleBytes = 222_000L,
            bootstrapSampleTimeoutMs = 444L,
        )
        val coord = coordinator(
            store = store,
            stateStore = stateStore,
            runtime = runtime,
            policy = policy,
            onProbePreferences = { capturedPrefs = it },
            probeLatencyForScreen = { node, timeoutMs ->
                seenTimeouts.add(timeoutMs)
                if (node.name == "A") Thread.sleep(600L) else Thread.sleep(20L)
                if (node.name == "A") -1L else 80L
            },
            probeRoutineBootstrap = { node, timeoutMs ->
                bootstrapTimeouts.add(timeoutMs)
                probeResult(node)
            },
        )
        coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)
        assertEquals(2, seenTimeouts.size)
        assertTrue(seenTimeouts.all { it == 123L })
        assertTrue(bootstrapTimeouts.isNotEmpty() && bootstrapTimeouts.all { it == 444L })
        assertNotNull(capturedPrefs)
        assertEquals(333_000L, capturedPrefs!!.routineSampleBytes)
        assertEquals(777_000L, capturedPrefs!!.confirmSampleBytes)
        assertEquals(222_000L, capturedPrefs!!.deepSampleBytes)
        val snapshot = stateStore.snapshots["s1" to "p"]
        assertNotNull(snapshot)
        val screened = snapshot!!.candidates.values.filter {
            it.lastScreenedAtMs > 0L && it.screenedLatencyMs != null
        }
        assertEquals(listOf("B"), screened.map { it.node.name })
        assertEquals(80L, screened.single().screenedLatencyMs)
    }

    @Test
    fun manualRefreshBootstrapWithRecentLegacyScoresStillScreensCandidates() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val recent = now - 10_000L
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 10.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = recent, stable = true,
            ),
            NodeScoreRecord(
                nodeKey = nodeB.uniqueKey(), nodeName = "B", speedMbps = 10.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = recent, stable = true,
            ),
        )
        val coord = coordinator(store, stateStore, runtime)

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = true)

        assertEquals(result.message, "bootstrap_ready", result.action)
        assertTrue(store.pools["s1" to "p"]?.nodes?.isNotEmpty() == true)
    }

    @Test
    fun connectedManualRefreshWithRecentScoresStillScreensAndUpdatesPool() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val recent = now - 10_000L
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 10.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = recent, stable = true,
            ),
            NodeScoreRecord(
                nodeKey = nodeB.uniqueKey(), nodeName = "B", speedMbps = 10.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = recent, stable = true,
            ),
        )
        val coord = coordinator(store, stateStore, runtime, probeRoutine = { node -> probeResult(node, 20.0) })

        val result = coord.manualRefresh(input(now, connected = true, manual = true), hasUsablePool = true)

        assertTrue("unexpected failure: ${result.message}", result.action != "failed")
        assertTrue("expected actual refresh work, got ${result.action}", result.action != "fetch_only")
        assertTrue("manual refresh message must stay visible, got '${result.message}'", result.message.isNotBlank())
        assertTrue(store.pools["s1" to "p"]!!.nodes.isNotEmpty())
    }

    @Test
    fun connectedManualRefreshFetchFailureKeepsFailureActionAndMessage() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, 20.0) },
            onFetch = { throw IllegalStateException("network down") },
        )

        val result = coord.manualRefresh(input(now, connected = true, manual = true), hasUsablePool = true)

        assertEquals("fetch_failed", result.action)
        assertTrue("got '${result.message}'", result.message.contains("拉取订阅失败"))
    }

    @Test
    fun manualRefreshSingleNodeSubscriptionReprobesActiveNode() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false; currentKey = nodeA.uniqueKey() }
        val recent = now - 10_000L
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 10.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = recent, stable = true,
            ),
        )
        val singleYaml = """
            proxies:
              - {name: A, type: vless, server: a.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
        """.trimIndent()
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, 20.0) },
            subscriptionYaml = singleYaml,
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = true)

        assertEquals(result.message, "bootstrap_ready", result.action)
        assertTrue(store.pools["s1" to "p"]?.nodes?.isNotEmpty() == true)
    }

    @Test
    fun disconnectedBootstrapFetchesProbesAndPersistsPoolWithoutSwitching() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val coord = coordinator(store, stateStore, runtime, probeRoutine = { node ->
            probeResult(node, if (node.name == "A") 25.0 else 9.0)
        })

        val result = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)

        assertEquals(result.message, "bootstrap_ready", result.action)
        assertFalse(result.switched)
        assertTrue(runtime.switches.isEmpty())
        val pool = store.pools["s1" to "p"]
        assertNotNull(pool)
        assertTrue(pool!!.nodes.isNotEmpty())
        val snap = stateStore.snapshots["s1" to "p"]!!
        assertEquals(snap.activeNodeKey, pool.nodes.first().uniqueKey())
        assertTrue(snap.candidates.values.any { it.lastDecisionAtMs > 0L })
        assertTrue(snap.budget.usedBytes > 0L)
    }

    @Test
    fun bootstrapContinuesToNextWaveWhenFirstWaveHasNoUsableNode() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val yamlFive = (1..5).joinToString(separator = "\n", prefix = "proxies:\n") {
            "  - {name: N$it, type: vless, server: n$it.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}"
        }
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val coord = coordinator(
            store, stateStore, runtime,
            subscriptionYaml = yamlFive,
            probeRoutineBootstrap = { node, _ ->
                val n = calls.incrementAndGet()
                probeResult(node, if (n <= 4) 0.5 else 9.0)
            },
        )

        val result = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        assertEquals(5, calls.get())
        assertTrue(store.pools["s1" to "p"]!!.nodes.isNotEmpty())
    }

    @Test
    fun bootstrapProbeCoreFailureInFirstWaveContinuesToNextWave() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val yamlFive = (1..5).joinToString(separator = "\n", prefix = "proxies:\n") {
            "  - {name: N$it, type: vless, server: n$it.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}"
        }
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val coord = coordinator(
            store, stateStore, runtime,
            subscriptionYaml = yamlFive,
            probeOpenFailIndices = setOf(2),
            probeRoutineBootstrap = { node, _ ->
                calls.incrementAndGet()
                probeResult(node, 9.0)
            },
        )

        val result = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        assertEquals(1, calls.get())
    }

    @Test
    fun fullRefreshCoreFailureRequeuesAffectedNodesAndContinues() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val yamlSix = (1..6).joinToString(separator = "\n", prefix = "proxies:\n") {
            "  - {name: F$it, type: vless, server: f$it.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}"
        }
        val events = ArrayList<Pair<String, Map<String, Any?>>>()
        val coord = coordinator(
            store, stateStore, runtime,
            subscriptionYaml = yamlSix,
            probeOpenFailIndices = setOf(1),
            probeRoutine = { node -> probeResult(node, 12.0) },
            diagnostics = DiagnosticsSink { _, event, fields -> events.add(event to fields) },
        )

        val result = coord.manualFullRefresh(input(now, connected = false, manual = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertTrue(result.message, result.message.contains("测速 3/6"))
        val snap = stateStore.snapshots["s1" to "p"]!!
        val failedWaveKeys = snap.candidates.values
            .filter { it.node.name in setOf("F1", "F2", "F3") }
            .map { it.nodeKey }
            .toSet()
        assertEquals(3, failedWaveKeys.size)
        assertTrue(snap.screenedPending.containsAll(failedWaveKeys))
        assertTrue(snap.admittedKeys.containsAll(failedWaveKeys))
        assertTrue(events.any { it.first == "full_refresh_requeued" && it.second["nodeCount"] == 3 })
        assertTrue(events.any { it.first == "full_refresh_finished" && it.second["status"] == "partial" })
    }

    @Test
    fun fullRefreshConsecutiveCoreFailuresRequeueRemainingWaves() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val yamlNine = (1..9).joinToString(separator = "\n", prefix = "proxies:\n") {
            "  - {name: G$it, type: vless, server: g$it.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}"
        }
        val events = ArrayList<Pair<String, Map<String, Any?>>>()
        val coord = coordinator(
            store, stateStore, runtime,
            subscriptionYaml = yamlNine,
            probeOpenFailIndices = setOf(1, 2),
            probeRoutine = { node -> probeResult(node, 12.0) },
            diagnostics = DiagnosticsSink { _, event, fields -> events.add(event to fields) },
        )

        val result = coord.manualFullRefresh(input(now, connected = false, manual = true), hasUsablePool = true)

        assertEquals("failed", result.action)
        val snap = stateStore.snapshots["s1" to "p"]!!
        val allKeys = snap.candidates.values.filter { it.node.name.startsWith("G") }.map { it.nodeKey }.toSet()
        assertEquals(9, allKeys.size)
        assertTrue(snap.screenedPending.containsAll(allKeys))
        assertEquals(allKeys, snap.admittedKeys.toSet())
        assertTrue(events.any { it.first == "full_refresh_requeued" && it.second["nodeCount"] == 9 })
        assertEquals(2, events.count { it.first == "probe_core_failed" })
    }

    @Test
    fun connectedBootstrapSwitchesCoreToBestNode() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        val coord = coordinator(store, stateStore, runtime, probeRoutine = { node ->
            probeResult(node, if (node.name == "A") 30.0 else 8.0)
        })

        val result = coord.manualRefresh(input(1_000L, connected = true, manual = true), hasUsablePool = false)

        assertEquals(result.message, "bootstrap_ready", result.action)
        assertTrue(result.switched)
        assertTrue(runtime.switches.isNotEmpty())
        assertEquals(runtime.currentKey, stateStore.snapshots["s1" to "p"]!!.activeNodeKey)
        assertEquals(1, runtime.syncedPools.size)
    }

    @Test
    fun quotaLimitedBootstrapIsSkippedWhenBudgetInsufficient() {
        val store = FakeStore(config(quota = true, budgetMb = 0))
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val coord = coordinator(store, stateStore, runtime)

        val result = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)

        assertEquals("failed", result.action)
        assertTrue(result.message, result.message.contains("预算"))
        assertTrue(runtime.switches.isEmpty())
        assertTrue(store.pools.isEmpty())
    }

    @Test
    fun manualRefreshConnectedWithPoolRunsIncrementalTickNotBootstrap() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply {
            connected = true
            currentKey = nodeA.uniqueKey()
        }
        // Seed a legacy pool + snapshot hydrated from it; current node A is active.
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 8.0, latencyMs = 80,
                successRate = 1.0, score = 40.0, label = "CB", speedGrade = "C", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = 1_000L, stable = true,
            ),
            NodeScoreRecord(
                nodeKey = nodeB.uniqueKey(), nodeName = "B", speedMbps = 12.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = 1_000L, stable = true,
            ),
        )
        val coord = coordinator(store, stateStore, runtime, probeRoutine = { node ->
            probeResult(node, if (node.name == "B") 40.0 else 6.0)
        })

        val result = coord.manualRefresh(input(60_000L, connected = true, manual = true), hasUsablePool = true)

        assertTrue(result.action != "failed")
        assertTrue("expected incremental action, got ${result.action}", result.action != "bootstrap_ready")
        assertNotNull(stateStore.snapshots["s1" to "p"])
        // No bootstrap re-creation: pool remains fresh and snapshot was persisted by tick.
        assertTrue(store.pools["s1" to "p"]!!.nodes.isNotEmpty())
    }

    @Test
    fun manualFullRefreshTestsAllFetchedNodesThenResumesRollingState() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val routineCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node ->
                routineCalls.incrementAndGet()
                probeResult(node, if (node.name == "A") 25.0 else 8.0)
            },
        )

        val result = coord.manualFullRefresh(input(now, connected = true, manual = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertEquals(2, routineCalls.get())
        assertTrue(result.switched)
        assertTrue(result.message, result.message.contains("测速 2/2 个"))
        assertEquals(nodeA.uniqueKey(), stateStore.snapshots["s1" to "p"]!!.activeNodeKey)
        assertEquals(SchedulerState.PROBING, stateStore.snapshots["s1" to "p"]!!.state)
        assertTrue(stateStore.snapshots["s1" to "p"]!!.nextSlotDueAtMs >= now)
        assertEquals(nodeA.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
        assertTrue(runtime.switches.isNotEmpty())
    }

    @Test
    fun fullRefreshRetestsExistingPoolRecoversQuarantinedAndPreservesQueue() {
        val now = 100_000_000L
        val nodeC = ProxyNode(
            name = "C", type = "vless", server = "c.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val nodeD = ProxyNode(
            name = "D", type = "vless", server = "d.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val nodeE = ProxyNode(
            name = "E", type = "vless", server = "e.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeC, nodeD))
        val snapshot = SchedulerSnapshot.create("s1", "p", now)
        snapshot.activeNodeKey = nodeC.uniqueKey()
        snapshot.candidates[nodeC.uniqueKey()] = NodeCandidateState(
            node = nodeC, nodeKey = nodeC.uniqueKey(), source = NodeSource.LEGACY,
            lastEligible = true, lastDecisionScore = 30.0, lastDecisionAtMs = now - 1_000L,
            lastTestedAtMs = now - 1_000L,
        )
        snapshot.candidates[nodeD.uniqueKey()] = NodeCandidateState(
            node = nodeD, nodeKey = nodeD.uniqueKey(), source = NodeSource.LEGACY,
            lastEligible = true, lastDecisionScore = 28.0, lastDecisionAtMs = now - 1_000L,
            lastTestedAtMs = now - 1_000L, quarantineUntilMs = now + 60_000L, quarantineCount = 1,
        )
        snapshot.candidates[nodeE.uniqueKey()] = NodeCandidateState(
            node = nodeE, nodeKey = nodeE.uniqueKey(), source = NodeSource.FRESH,
        )
        snapshot.screenedPending.add(nodeE.uniqueKey())
        snapshot.admittedKeys.add(nodeE.uniqueKey())
        stateStore.snapshots["s1" to "p"] = snapshot
        val speeds = mapOf("A" to 5.0, "B" to 8.0, "C" to 20.0, "D" to 18.0)
        val routineCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node ->
                routineCalls.incrementAndGet()
                probeResult(node, speeds.getValue(node.name))
            },
        )

        val result = coord.manualFullRefresh(input(now, connected = false, manual = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertEquals(4, routineCalls.get())
        assertTrue(result.message, result.message.contains("测速 4/4 个"))
        val saved = stateStore.snapshots["s1" to "p"]!!
        val poolKeys = store.pools["s1" to "p"]!!.nodes.map { it.uniqueKey() }.toSet()
        assertEquals(setOf(nodeA.uniqueKey(), nodeB.uniqueKey(), nodeC.uniqueKey(), nodeD.uniqueKey()), poolKeys)
        assertTrue(nodeD.uniqueKey() in poolKeys)
        assertEquals(0L, saved.candidates[nodeD.uniqueKey()]!!.quarantineUntilMs)
        assertEquals(nodeC.uniqueKey(), saved.activeNodeKey)
        assertTrue(nodeE.uniqueKey() in saved.screenedPending)
        assertTrue(nodeE.uniqueKey() in saved.admittedKeys)
    }

    @Test
    fun disconnectedManualFullRefreshFillsPoolWithoutSwitching() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, if (node.name == "A") 6.0 else 18.0) },
        )

        val result = coord.manualFullRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("full_refresh_done", result.action)
        assertFalse(result.switched)
        assertTrue(runtime.switches.isEmpty())
        assertEquals(nodeB.uniqueKey(), stateStore.snapshots["s1" to "p"]!!.activeNodeKey)
        assertEquals(nodeB.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
    }

    @Test
    fun manualFullRefreshAbortsWhenSubscriptionChangesDuringFetch() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val coord = coordinator(
            store, stateStore, runtime,
            onFetch = { stateStore.bumpSubscriptionEpoch("s1") },
        )

        val result = coord.manualFullRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("subscription_changed", result.action)
        assertTrue(store.pools.isEmpty())
        assertTrue(stateStore.snapshots.isEmpty())
    }

    @Test
    fun abandonedSlotSampleIsDiscardedWithoutChangingScores() {
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val snapshot = SchedulerSnapshot.create("s1", "p", 1_000L).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), lastDecisionScore = 50.0, lastDecisionAtMs = 1_000L)
            candidates[nodeB.uniqueKey()] = NodeCandidateState(node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.SCREENED_PENDING)
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        val plan = engine.planNextSlot(snapshot, nodeA.uniqueKey(), 2_000L, true, false, false, 0L)
        assertNotNull(plan)
        val aborted = NodeSample(
            sampleId = "s1", slotId = plan!!.slotId, subscriptionId = "s1", profileId = "p",
            nodeKey = nodeB.uniqueKey(), generation = snapshot.profileGeneration, slotToken = plan.token,
            configVersion = snapshot.configVersion, testKind = SampleKind.ROUTINE,
            sampleBytes = 256_000L, latencyMs = 80L, status = -1, bytesRead = 32_000L,
            speedMbps = 0.0, downloadDurationMs = 0L, bodyDurationMs = 0L, environment = SampleEnvironment.OK,
            outcome = SampleOutcome.DISCARDED_ABORTED, errorClass = ErrorClass.CANCELLED,
            timestampMs = 2_000L, complete = false, expectedBytes = 256_000L,
        )
        val before = snapshot.candidates[nodeB.uniqueKey()]!!.failStreak
        val res = engine.recordSample(snapshot, aborted, 2_000L, 2_000L, 0L, canAffordConfirm = false, currentHealthy = true, autoSelect = true)
        assertTrue(res.discarded)
        assertEquals(before, snapshot.candidates[nodeB.uniqueKey()]!!.failStreak)
        assertTrue(nodeB.uniqueKey() in snapshot.screenedPending)
    }

    @Test
    fun subscriptionSourceChangeMidFetchDiscardsStaleFetchResult() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val coord = coordinator(
            store, stateStore, runtime,
            onFetch = { stateStore.bumpSubscriptionEpoch("s1") },
        )

        val result = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)

        assertEquals("subscription_changed", result.action)
        assertTrue(store.pools.isEmpty())
        assertTrue(stateStore.snapshots.isEmpty())
        assertEquals(1L, stateStore.subscriptionEpoch("s1"))
    }

    @Test
    fun tombstonedSubscriptionRejectsLateSnapshotWrites() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore().apply { tombstoneSubscription("s1") }
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val coord = coordinator(store, stateStore, runtime)

        val tick = coord.tick(input(now, connected = true))
        assertEquals("subscription_deleted", tick.action)
        val manual = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)
        assertEquals("subscription_deleted", manual.action)

        val snap = SchedulerSnapshot.create("s1", "p", now)
        stateStore.saveSchedulerSnapshot(snap)
        assertTrue(stateStore.snapshots.isEmpty())
        assertFalse(coord.recordManualSwitch("s1", "p", nodeA.uniqueKey(), now))
    }

    @Test
    fun unresolvedNetworkHoldsSchedulerWithoutDefaultProfileWrites() {
        val now = 100_000_000L
        val store = FakeStore(config()).apply {
            profileResolution = ProfileResolution.NoNetwork("airplane")
        }
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = ArrayList<String>()
        val snap = SchedulerSnapshot.create("s1", "p", now - 10_000L).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            lastFetchStartedAtMs = now - 10_000L
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, _ -> events.add(event) },
        )

        val result = coord.tick(input(now, connected = true))

        assertEquals("hold_network", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(SchedulerState.PAUSED, saved.state)
        assertEquals(HoldReason.NO_NETWORK, saved.holdReason)
        assertTrue(events.contains("network_hold"))
        assertTrue(store.pools.isEmpty())
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun abandonedPersistedSlotIsRecoveredWithoutPenalty() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = false }
        val events = ArrayList<String>()
        val snap = SchedulerSnapshot.create("s1", "p", now - 60_000L).apply {
            state = SchedulerState.WARMUP
            activeNodeKey = nodeA.uniqueKey()
            warmupSlotsRemaining = 3
            ownerSessionId = "old-session"
            ownerBootId = "old-boot"
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            inFlight = InFlightSlot(
                slotId = "old-slot",
                nodeKey = nodeB.uniqueKey(),
                token = 7L,
                kind = SampleKind.ROUTINE,
                role = SlotRole.NEW,
                startedAtMs = now - 60_000L,
                generation = 1L,
                slotIntervalMs = 300_000L,
                isNewQueue = true,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, _ -> events.add(event) },
        )

        val result = coord.tick(input(now, connected = false).copy(bootId = "new-boot"))

        assertEquals("idle_disconnected", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(null, saved.inFlight)
        assertEquals(3, saved.warmupSlotsRemaining)
        assertTrue(saved.nextSlotDueAtMs >= now)
        assertTrue(events.contains("slot_recovered_abandoned"))
        assertTrue(saved.candidates.values.sumOf { it.failStreak } == 0)
    }

    @Test
    fun periodicSlotProbesConfirmsAndHotSwitchesToFasterCandidate() {
        val now = 100_000_000L
        val threeHours = 3 * 3_600_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 8.0, latencyMs = 80,
                successRate = 1.0, score = 30.0, label = "CB", speedGrade = "C", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = now - threeHours, stable = true,
            ),
            NodeScoreRecord(
                nodeKey = nodeB.uniqueKey(), nodeName = "B", speedMbps = 3.0, latencyMs = 90,
                successRate = 1.0, score = 10.0, label = "DB", speedGrade = "D", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = now - threeHours, stable = true,
            ),
        )
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastScore = 30.0, lastDecisionScore = 30.0, lastDecisionSpeedMbps = 8.0,
                lastDecisionAtMs = now - threeHours, lastDecisionKind = SampleKind.ROUTINE,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - threeHours,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastScore = 10.0, lastDecisionScore = 10.0, lastDecisionSpeedMbps = 3.0,
                lastDecisionAtMs = now - threeHours, lastDecisionKind = SampleKind.ROUTINE,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - threeHours,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        var confirmCalls = 0
        runtime.onSwitch = { key ->
            val saved = store.scores["s1" to "p"]?.firstOrNull { it.nodeKey == key }
            assertNotNull("score must be persisted before platform switch", saved)
            assertTrue("fresh confirm score should be visible at switch time", saved!!.speedMbps > 40.0)
        }
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, if (node.name == "B") 40.0 else 1.0) },
            probeConfirm = { node -> confirmCalls += 1; probeResult(node, 45.0) },
        )

        val result = coord.tick(input(now + 1_000L, connected = true))

        assertEquals(result.message, "switched", result.action)
        assertTrue(result.switched)
        assertEquals(listOf(nodeB.uniqueKey()), runtime.switches)
        assertEquals(nodeB.uniqueKey(), runtime.currentKey)
        assertTrue("expected same-slot CONFIRM", confirmCalls >= 1)
        assertTrue(
            "active score must be pushed to runtime after switch",
            runtime.scoreUpdates.any { it.nodeKey == nodeB.uniqueKey() && it.speedMbps > 40.0 },
        )
        assertTrue(
            "three-line status must report running probe and completed switch summary",
            runtime.taskUpdates.any { it.startsWith("true|正在测速 B") } &&
                runtime.taskUpdates.any { it.contains("|空闲|已切换到 B") },
        )
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertEquals(nodeB.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
        assertTrue(saved.candidates[nodeB.uniqueKey()]!!.lastSwitchSuccessAtMs > 0L)
    }

    @Test
    fun confirmedCandidateRejectedByDwellIsDeferredAndSwitchesWhenDwellExpires() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastScore = 30.0, lastDecisionScore = 30.0, lastDecisionSpeedMbps = 5.0,
                lastDecisionAtMs = now - 1_000L, lastDecisionKind = SampleKind.ROUTINE,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - 1_000L,
                lastSwitchSuccessAtMs = now - 350_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - 1_000L,
                lastDecisionAtMs = now - 1_000L,
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        var routineCalls = 0
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> routineCalls++; probeResult(node, 3.0) },
            probeConfirm = { node -> probeResult(node, 45.0) },
        )

        val first = coord.tick(input(now + 1_000L, connected = true))

        assertEquals("slot_done", first.action)
        assertFalse(first.switched)
        val afterFirst = stateStore.snapshots["s1" to "p"]!!
        val deferred = afterFirst.candidates[nodeB.uniqueKey()]!!
        assertTrue("confirmed candidate must be deferred until dwell ends", deferred.retestAfterMs >= now - 350_000L + 600_000L)
        assertEquals(1, routineCalls)

        // Dwell expires; no new probe slot is due yet, but the deferred confirmed candidate must
        // be reconsidered and switched without disappearing until the 2h TTL.
        val second = coord.tick(input(deferred.retestAfterMs + 1_000L, connected = true))

        assertEquals("switched", second.action)
        assertTrue(second.switched)
        assertEquals(nodeB.uniqueKey(), runtime.currentKey)
        assertEquals(nodeB.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
        assertEquals(1, routineCalls)
    }

    @Test
    fun cachedConfirmedCandidateRejectedByDwellSwitchesAfterUpgrade() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 0.0, lastDecisionSpeedMbps = 1.9,
                lastDecisionAtMs = now - 1_000_000L, lastDecisionKind = SampleKind.ROUTINE,
                lastEligible = false, lastTestedAtMs = now - 1_000_000L,
                lastSwitchSuccessAtMs = now - 900_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 31.0, lastDecisionSpeedMbps = 3.5,
                lastDecisionAtMs = now - 600_000L, lastDecisionKind = SampleKind.CONFIRM,
                lastEligible = true, lastStable = true,
                confirmScore = 31.0, confirmSpeedMbps = 3.5, confirmEligible = true,
                retestAfterMs = 0L, lastTestedAtMs = now - 600_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        val result = coord.tick(input(now, connected = true))

        assertEquals("switched", result.action)
        assertTrue(result.switched)
        assertEquals(nodeB.uniqueKey(), runtime.currentKey)
    }

    @Test
    fun quarantinedRetestSuccessEmitsNodeRestoredEvent() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 30.0, lastDecisionSpeedMbps = 5.0,
                lastDecisionAtMs = now - 1_000L, lastEligible = true, lastStable = true,
                lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.ACTIVE,
                lastTestedAtMs = now - 5_000L, quarantineUntilMs = now - 1_000L,
                quarantineCount = 1, lastEligible = false,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val events = ArrayList<Pair<String, Map<String, Any?>>>()
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, 12.0) },
            probeConfirm = { node -> probeResult(node, 12.0) },
            diagnostics = DiagnosticsSink { _, event, fields -> events.add(event to fields) },
        )

        coord.tick(input(now + 1_000L, connected = true))

        assertTrue(events.any { it.first == "node_restored" })
        val restored = events.first { it.first == "node_restored" }.second
        assertEquals("retest_success", restored["reason"])
        assertTrue(restored["eligible"] == true)
    }

    @Test
    fun expiredQuarantineRetestFailureStillEmitsQuarantinedWithReason() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 30.0, lastDecisionSpeedMbps = 5.0,
                lastDecisionAtMs = now - 1_000L, lastEligible = true, lastStable = true,
                lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.ACTIVE,
                lastTestedAtMs = now - 5_000L, quarantineUntilMs = now - 1_000L,
                quarantineCount = 1, failStreak = 1, lastEligible = false,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val events = ArrayList<Pair<String, Map<String, Any?>>>()
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, 1.0, complete = false) },
            diagnostics = DiagnosticsSink { _, event, fields -> events.add(event to fields) },
        )

        coord.tick(input(now + 1_000L, connected = true))

        assertTrue(events.any { it.first == "node_quarantined" })
        val q = events.first { it.first == "node_quarantined" }.second
        assertEquals("probe_failure", q["reason"])
        assertEquals(2, q["failStreak"])
    }

    @Test
    fun decisionCodeUsesRejectNotEligibleWhenConfirmWasNotRequestedOrFailed() {
        fun runCase(
            probeRoutineSpeed: Double,
            confirmComplete: Boolean,
            activeScore: Double,
            activeSpeed: Double,
        ): List<String> {
            val now = 100_000_000L
            val store = FakeStore(config())
            val stateStore = MemoryStateStore()
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
            val snap = SchedulerSnapshot.create("s1", "p", now).apply {
                state = SchedulerState.PROBING
                activeNodeKey = nodeA.uniqueKey()
                lastFetchStartedAtMs = now
                nextSlotDueAtMs = 0L
                candidates[nodeA.uniqueKey()] = NodeCandidateState(
                    node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                    lastDecisionScore = activeScore, lastDecisionSpeedMbps = activeSpeed,
                    lastDecisionAtMs = now - 1_000L, lastDecisionKind = SampleKind.ROUTINE,
                    lastEligible = true, lastStable = true, lastTestedAtMs = now - 1_000L,
                )
                candidates[nodeB.uniqueKey()] = NodeCandidateState(
                    node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.FRESH,
                    admittedInCycle = true, screenedLatencyMs = 800L,
                )
                screenedPending.add(nodeB.uniqueKey())
                admittedKeys.add(nodeB.uniqueKey())
            }
            stateStore.saveSchedulerSnapshot(snap)
            val codes = ArrayList<String>()
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node -> probeResult(node, probeRoutineSpeed) },
                probeConfirm = { node -> probeResult(node, 6.0, complete = confirmComplete) },
                diagnostics = DiagnosticsSink { schema, event, fields ->
                    if (schema == "decisions/1" && event == "switch_decision") {
                        codes.add(fields["decisionCode"].toString())
                    }
                },
            )
            coord.tick(input(now + 1_000L, connected = true))
            return codes
        }

        val lowCodes = runCase(
            probeRoutineSpeed = 1.5,
            confirmComplete = false,
            activeScore = 30.0,
            activeSpeed = 5.0,
        )
        assertTrue(DecisionCode.REJECT_NOT_ELIGIBLE.name in lowCodes)
        assertFalse(DecisionCode.CONFIRM_REQUIRED.name in lowCodes)

        val failedConfirmCodes = runCase(
            probeRoutineSpeed = 9.0,
            confirmComplete = false,
            activeScore = 20.0,
            activeSpeed = 3.0,
        )
        assertTrue(DecisionCode.REJECT_NOT_ELIGIBLE.name in failedConfirmCodes)
        assertFalse(DecisionCode.CONFIRM_REQUIRED.name in failedConfirmCodes)
    }

    @Test
    fun cancelledRoutineSlotDoesNotProceedToDecisionOrSwitch() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 30.0, lastDecisionSpeedMbps = 5.0,
                lastDecisionAtMs = now - 1_000L, lastDecisionKind = SampleKind.ROUTINE,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.ACTIVE,
                confirmScore = 40.0, confirmSpeedMbps = 8.0, confirmEligible = true,
                lastDecisionScore = 40.0, lastDecisionSpeedMbps = 8.0,
                lastDecisionAtMs = now - 1_000L, lastDecisionKind = SampleKind.CONFIRM,
                lastEligible = true, lastTestedAtMs = now - 1_000L,
                retestAfterMs = now + 60_000L,
                admittedInCycle = true, screenedLatencyMs = 800L,
            ).also { c ->
                c.validSamples.add(
                    NodeSample(
                        sampleId = "old-confirm", slotId = "old-slot", subscriptionId = "s1",
                        profileId = "p", nodeKey = nodeB.uniqueKey(), generation = 1L, slotToken = 1L,
                        configVersion = 1, testKind = SampleKind.CONFIRM, sampleBytes = 1_048_576L,
                        latencyMs = 80L, status = 200, bytesRead = 1_048_576L, speedMbps = 8.0,
                        downloadDurationMs = 1_000L, bodyDurationMs = 1_000L,
                        responseDurationMs = 1_000L, totalMs = 1_080L, timestampMs = now - 1_000L,
                        complete = true, expectedBytes = 1_048_576L,
                    ),
                )
            }
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        lateinit var coord: SchedulerCoordinator
        coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node ->
                coord.cancelCurrent("manual_switch")
                probeResult(node, 12.0)
            },
            probeConfirm = { node -> probeResult(node, 10.0) },
        )

        val result = coord.tick(input(now + 1_000L, connected = true))

        assertEquals("slot_cancelled", result.action)
        assertFalse(result.switched)
        assertTrue(runtime.switches.isEmpty())
        val afterCancel = stateStore.snapshots["s1" to "p"]!!
        assertTrue(afterCancel.inFlight == null)
        val cancelled = afterCancel.candidates[nodeB.uniqueKey()]!!
        assertFalse(cancelled.confirmEligible)
        assertEquals(null, cancelled.confirmSpeedMbps)
        assertTrue(cancelled.validSamples.none { it.testKind == SampleKind.CONFIRM })
        // A subsequent tick must not promote the candidate through cached-confirmed deferred switch.
        val next = coord.tick(input(now + 2_000L, connected = true))
        assertFalse(next.switched)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun buildPoolKeepsConfirmedEligibleCandidateAfterLaterRoutineOverwrite() {
        val now = 100_000_000L
        val nodeC = ProxyNode(
            name = "C", type = "vless", server = "c.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val nodeD = ProxyNode(
            name = "D", type = "vless", server = "d.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeC.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeC, nodeD))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 30.0, lastDecisionSpeedMbps = 5.0,
                lastDecisionAtMs = now - 60_000L, lastEligible = true,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.ACTIVE,
                confirmScore = 34.0, confirmSpeedMbps = 4.2, confirmEligible = true,
                lastDecisionKind = SampleKind.ROUTINE, lastDecisionScore = 0.0,
                lastDecisionSpeedMbps = 1.2, lastDecisionAtMs = now - 1_000L,
                lastEligible = false, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeC.uniqueKey()] = NodeCandidateState(
                node = nodeC, nodeKey = nodeC.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 0.0, lastDecisionSpeedMbps = 1.0,
                lastDecisionAtMs = now - 1_000L, lastEligible = false,
            )
            candidates[nodeD.uniqueKey()] = NodeCandidateState(
                node = nodeD, nodeKey = nodeD.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 0.0, lastDecisionSpeedMbps = 1.5,
                lastDecisionAtMs = now - 1_000L, lastEligible = false,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordHealthFailover("s1", "p", nodeA.uniqueKey(), nodeC.uniqueKey(), now))

        val keys = store.pools["s1" to "p"]!!.nodes.map { it.uniqueKey() }
        assertEquals(nodeC.uniqueKey(), keys.first())
        assertTrue("confirmed eligible candidate must stay in pool after routine overwrite", nodeB.uniqueKey() in keys)
        assertEquals(nodeB.uniqueKey(), keys[1])
        assertTrue("ineligible existing member remains behind confirmed candidate", nodeD.uniqueKey() in keys)
        assertFalse("quarantined old active must stay out of pool", nodeA.uniqueKey() in keys)
    }

    @Test
    fun healthFailoverQueuesRelativeChallengerInLowBaselineEnvironment() {
        val now = 100_000_000L
        val nodeC = ProxyNode(
            name = "C", type = "vless", server = "c.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionSpeedMbps = 1.2, lastDecisionScore = 0.0,
                lastDecisionAtMs = now - 60_000L, lastEligible = false,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionSpeedMbps = 1.0, lastDecisionScore = 0.0,
                lastDecisionAtMs = now - 60_000L, lastEligible = false,
            )
            candidates[nodeC.uniqueKey()] = NodeCandidateState(
                node = nodeC, nodeKey = nodeC.uniqueKey(), source = NodeSource.LEGACY,
                provisional = true, routineMedianSpeedMbps = 1.8,
                lastDecisionSpeedMbps = 1.8, lastDecisionScore = 0.0,
                lastDecisionAtMs = now - 60_000L, lastTestedAtMs = now - 60_000L,
                lastEligible = false,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordHealthFailover("s1", "p", nodeA.uniqueKey(), nodeB.uniqueKey(), now))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeC.uniqueKey(), saved.admittedKeys.first())
        assertTrue(nodeC.uniqueKey() in store.pools["s1" to "p"]!!.nodes.map { it.uniqueKey() })
    }

    @Test
    fun expiredQuarantineAndIneligibleSpeedOnlyCandidatesStayOutOfPoolAndChallenger() {
        val now = 100_000_000L
        val nodeC = ProxyNode(
            name = "C", type = "vless", server = "c.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val nodeD = ProxyNode(
            name = "D", type = "vless", server = "d.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionSpeedMbps = 1.2, lastDecisionScore = 0.0,
                lastDecisionAtMs = now - 60_000L, lastEligible = false,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionSpeedMbps = 1.0, lastDecisionScore = 0.0,
                lastDecisionAtMs = now - 60_000L, lastEligible = false,
            )
            // Quarantine expired but not yet successfully retested: must stay out.
            candidates[nodeC.uniqueKey()] = NodeCandidateState(
                node = nodeC, nodeKey = nodeC.uniqueKey(), source = NodeSource.ACTIVE,
                confirmEligible = true, confirmSpeedMbps = 3.0, confirmScore = 30.0,
                provisional = true, routineMedianSpeedMbps = 2.5,
                lastDecisionSpeedMbps = 2.5, lastDecisionAtMs = now - 60_000L,
                lastTestedAtMs = now - 60_000L, lastEligible = true,
                quarantineUntilMs = now - 1_000L, quarantineCount = 1,
            )
            // Speed >= 1 Mbps but explicitly ineligible (latency/failure): must not be promoted.
            candidates[nodeD.uniqueKey()] = NodeCandidateState(
                node = nodeD, nodeKey = nodeD.uniqueKey(), source = NodeSource.LEGACY,
                provisional = false, routineEligible = false, confirmEligible = false,
                lastEligible = false, lastDecisionSpeedMbps = 1.8, lastDecisionScore = 0.0,
                routineMedianSpeedMbps = 1.8, lastDecisionAtMs = now - 60_000L,
                lastTestedAtMs = now - 60_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordHealthFailover("s1", "p", nodeA.uniqueKey(), nodeB.uniqueKey(), now))

        val saved = stateStore.snapshots["s1" to "p"]!!
        val poolKeys = store.pools["s1" to "p"]!!.nodes.map { it.uniqueKey() }.toSet()
        assertFalse(nodeC.uniqueKey() in poolKeys)
        assertFalse(nodeC.uniqueKey() in saved.admittedKeys)
        assertFalse(nodeD.uniqueKey() in poolKeys)
        assertFalse(nodeD.uniqueKey() in saved.admittedKeys)
    }

    @Test
    fun healthFailoverQueuesBestRoutineChallengerForNextSlot() {
        val now = 100_000_000L
        val nodeC = ProxyNode(
            name = "C", type = "vless", server = "c.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            candidates[nodeB.uniqueKey()] = NodeCandidateState(node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY)
            candidates[nodeC.uniqueKey()] = NodeCandidateState(
                node = nodeC, nodeKey = nodeC.uniqueKey(), source = NodeSource.LEGACY,
                routineScore = 30.0, routineEligible = true, routineMedianSpeedMbps = 3.5,
                lastDecisionScore = 0.0, lastDecisionAtMs = now - 60_000L, lastTestedAtMs = now - 60_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordHealthFailover("s1", "p", nodeA.uniqueKey(), nodeB.uniqueKey(), now))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertEquals(nodeC.uniqueKey(), saved.admittedKeys.first())
        assertTrue(nodeC.uniqueKey() in saved.screenedPending)
        assertEquals(now, saved.candidates[nodeC.uniqueKey()]!!.retestAfterMs)
    }

    @Test
    fun quarantinedConfirmedCandidateIsNotPromotedWithoutRetestAfterExpiry() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = now + 300_000L
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 0.0, lastDecisionAtMs = now - 1_000_000L,
                lastTestedAtMs = now - 1_000_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionScore = 31.0, lastDecisionSpeedMbps = 3.5,
                lastDecisionAtMs = now - 100_000L, lastDecisionKind = SampleKind.CONFIRM,
                lastEligible = true, lastStable = true,
                confirmScore = 31.0, confirmSpeedMbps = 3.5, confirmEligible = true,
                lastTestedAtMs = now - 1_000_000L,
                quarantineUntilMs = now - 10_000L, quarantineCount = 1,
                retestAfterMs = now - 10_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        val result = coord.tick(input(now, connected = true))

        assertFalse(result.switched)
        assertEquals(nodeA.uniqueKey(), runtime.currentKey)
    }

    @Test
    fun changedProbeConfigInvalidatesSamplesAndVersions() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        var prefs = RefreshPreferences(autoSelect = true, speedTestUrl = "https://speed.example/a")
        val coord = coordinator(store, stateStore, runtime, prefsProvider = { prefs })
        val bootstrap = coord.manualRefresh(input(1_000L, connected = false, manual = true), hasUsablePool = false)
        assertEquals(bootstrap.message, "bootstrap_ready", bootstrap.action)
        val before = stateStore.snapshots["s1" to "p"]!!
        val v0 = before.configVersion
        val g0 = before.profileGeneration
        assertTrue(before.configFingerprint.isNotEmpty())
        assertTrue(before.candidates.values.any { it.validSamples.isNotEmpty() })
        runtime.connected = true
        runtime.currentKey = before.activeNodeKey

        prefs = prefs.copy(speedTestUrl = "https://speed.example/b")
        coord.tick(input(2_000L, connected = true))

        val after = stateStore.snapshots["s1" to "p"]!!
        assertEquals(v0 + 1, after.configVersion)
        assertEquals(g0 + 1, after.profileGeneration)
        assertTrue(after.candidates.values.all { it.validSamples.isEmpty() })
        assertTrue(after.candidates.values.none { it.source == NodeSource.ACTIVE })
        assertTrue(after.candidates.values.any { it.lastDecisionAtMs == 0L })
    }

    @Test
    fun manualSwitchUpdatesSnapshotManualLockAndSelectionVersion() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.manualKey = nodeB.uniqueKey()
        val snap = SchedulerSnapshot.create("s1", "p", 1_000L).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            candidates[nodeB.uniqueKey()] = NodeCandidateState(node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY)
        }
        val versionBefore = snap.selectionVersion
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordManualSwitch("s1", "p", nodeB.uniqueKey(), 5_000L))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertEquals(nodeB.uniqueKey(), saved.manualNodeKey)
        assertEquals(versionBefore + 1, saved.selectionVersion)
        assertEquals(5_000L, saved.candidates[nodeB.uniqueKey()]!!.lastSwitchSuccessAtMs)
        assertEquals(nodeB.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
    }

    @Test
    fun healthFailoverQuarantinesOldActiveAndPromotesFallback() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeB.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 8.0, latencyMs = 80,
                successRate = 1.0, score = 40.0, label = "CB", speedGrade = "C", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = 1_000L, stable = true,
            ),
            NodeScoreRecord(
                nodeKey = nodeB.uniqueKey(), nodeName = "B", speedMbps = 12.0, latencyMs = 80,
                successRate = 1.0, score = 45.0, label = "BB", speedGrade = "B", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = 1_000L, stable = true,
            ),
        )
        val snap = SchedulerSnapshot.create("s1", "p", 1_000L).apply {
            activeNodeKey = nodeA.uniqueKey()
            state = SchedulerState.PROBING
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            candidates[nodeB.uniqueKey()] = NodeCandidateState(node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY)
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordHealthFailover("s1", "p", nodeA.uniqueKey(), nodeB.uniqueKey(), 2_000L))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertEquals(nodeB.uniqueKey(), saved.lastGoodNodeKey)
        assertTrue(saved.candidates[nodeA.uniqueKey()]!!.isQuarantined(2_000L))
        assertEquals(listOf(nodeB.uniqueKey()), store.pools["s1" to "p"]!!.nodes.map { it.uniqueKey() })
        assertTrue(saved.candidates[nodeB.uniqueKey()]!!.lastSwitchSuccessAtMs > 0L)
        assertTrue(runtime.syncedPools.isNotEmpty())
        val metrics = runtime.metricUpdates.last()
        assertEquals(nodeB.uniqueKey(), metrics.nodeKey)
    }

    @Test
    fun hydratedLegacyScoresUseUnknownDecisionKindAndPublishActiveMetrics() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        store.scores["s1" to "p"] = listOf(
            NodeScoreRecord(
                nodeKey = nodeA.uniqueKey(), nodeName = "A", speedMbps = 8.0, latencyMs = 80,
                successRate = 1.0, score = 40.0, label = "CB", speedGrade = "C", latencyGrade = "B",
                eligible = true, reason = "ok", timestamp = 1_000L, stable = true,
            ),
        )
        val coord = coordinator(store, stateStore, runtime)

        assertTrue(coord.recordManualSwitch("s1", "p", nodeA.uniqueKey(), 2_000L))

        val saved = stateStore.snapshots["s1" to "p"]!!
        val hydrated = saved.candidates[nodeA.uniqueKey()]!!
        assertNull(hydrated.lastDecisionKind)
        assertEquals(1_000L, hydrated.lastDecisionAtMs)
        val metrics = runtime.metricUpdates.last()
        assertEquals(nodeA.uniqueKey(), metrics.nodeKey)
        assertEquals(8.0, metrics.record.speedMbps, 1e-9)
        assertEquals(0, metrics.rankingSampleCount)
        assertEquals(8.0, metrics.activeRefSpeedMbps!!, 1e-9)
        assertEquals(1_000L, metrics.activeRefMeasuredAtMs)
        assertEquals(ActiveRefSource.LEGACY_STALE, metrics.activeRefSource)
    }

    @Test
    fun deepWindowRejectsMeteredRoamingAndInsufficientQuotaBudgetAtStart() {
        val now = 100_000_000L
        val store = FakeStore(config(quota = true, budgetMb = 1))
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val coord = coordinator(store, stateStore, runtime)
        assertFalse(coord.startDeepWindow(now, nodeA.uniqueKey(), nowElapsedMs = now, isMetered = true))
        assertFalse(coord.startDeepWindow(now, nodeA.uniqueKey(), nowElapsedMs = now, isRoaming = true))

        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            budget = DailyBudgetState("20261227", now, now, 1_000_000L, "boot")
        }
        stateStore.saveSchedulerSnapshot(snap)
        // Quota-limited subscription with 1MB budget cannot reserve the 8-sample DEEP window.
        val prefs = coordinator(store, stateStore, runtime)
        prefs.tick(input(now, connected = true)) // loads lastLoadedSnapshot
        assertFalse(prefs.startDeepWindow(now, nodeA.uniqueKey(), nowElapsedMs = now))
    }

    @Test
    fun deepWindowRespectsDiagnosticsSwitchesAndStopsWhenDisabled() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        var diagnosticsOn = false
        val events = ArrayList<String>()
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, _ -> events.add(event) },
            diagnosticsEnabledProvider = { diagnosticsOn },
        )
        assertFalse(coord.startDeepWindow(now, nodeA.uniqueKey()))
        diagnosticsOn = true
        assertTrue(coord.startDeepWindow(now, nodeA.uniqueKey(), nowElapsedMs = now))

        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY)
            state = SchedulerState.PROBING
            lastFetchStartedAtMs = now
        }
        stateStore.saveSchedulerSnapshot(snap)
        diagnosticsOn = false
        val result = coord.tick(input(now + 1_000L, connected = true))

        assertEquals("deep_stopped_disabled", result.action)
        assertFalse(coord.isDeepActive(now + 1_000L))
        assertTrue(events.contains("deep_window_started"))
        assertTrue(events.contains("deep_window_stopped"))
    }

    @Test
    fun activeCalibrationRequiresConfirmedCandidateBlockedByCurrentScore() {
        val now = 100_000_000L
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val base = SchedulerSnapshot.create("s1", "p", now).apply {
            activeNodeKey = nodeA.uniqueKey()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastScore = 60.0, lastDecisionScore = 60.0, lastDecisionSpeedMbps = 20.0,
                lastDecisionAtMs = now - 10_000L,
                lastEligible = true, lastStable = true, lastTestedAtMs = now - 10_000L, lastSwitchSuccessAtMs = now - 3_600_000L,
            )
        }
        // No confirmed candidate yet.
        assertFalse(engine.hasConfirmedCandidateBlockedByCurrent(base, nodeA.uniqueKey(), now, true))
        base.candidates[nodeB.uniqueKey()] = NodeCandidateState(
            node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
            confirmScore = 40.0, confirmSpeedMbps = 8.0, confirmEligible = true,
            routineScore = 40.0, routineEligible = true,
            lastScore = 40.0, lastDecisionScore = 40.0, lastDecisionAtMs = now - 10_000L,
            lastEligible = true, lastStable = true, lastTestedAtMs = now - 10_000L,
        )
        assertTrue(engine.hasConfirmedCandidateBlockedByCurrent(base, nodeA.uniqueKey(), now, true))
        // Manually locked disables automatic promotion, so calibration is not justified by a candidate.
        base.manualNodeKey = nodeA.uniqueKey()
        assertFalse(engine.hasConfirmedCandidateBlockedByCurrent(base, nodeA.uniqueKey(), now, false))
    }

    @Test
    fun deepWindowAutoStopsWhenExpired() {
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = ArrayList<String>()
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, _ -> events.add(event) },
        )

        assertFalse(coord.isDeepActive(1_000L))
        assertTrue(coord.startDeepWindow(1_000L, nodeA.uniqueKey(), durationMinutes = 15))
        assertTrue(coord.isDeepActive(1_000L + 14 * 60_000L))
        assertFalse(coord.isDeepActive(1_000L + 15 * 60_000L + 1))

        // A tick past the deadline stops the window (no candidates needed to trigger expiry).
        val snap = SchedulerSnapshot.create("s1", "p", 1_000L).apply {
            activeNodeKey = nodeA.uniqueKey()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(node = nodeA, nodeKey = nodeA.uniqueKey())
            state = SchedulerState.PROBING
        }
        stateStore.saveSchedulerSnapshot(snap)
        coord.tick(input(1_000L + 15 * 60_000L + 1, connected = true))

        assertFalse(coord.isDeepActive(1_000L + 15 * 60_000L + 2))
        assertTrue(events.contains("deep_window_started"))
        assertTrue(events.contains("deep_window_stopped"))
    }

    private fun relativeNode(name: String) = ProxyNode(
        name = name, type = "vless", server = "$name.example.com", port = 443,
        uuid = "uuid-$name", tls = true, network = "ws",
    )

    private fun freshRelativeCandidate(
        node: ProxyNode,
        speedMbps: Double,
        sampleCount: Int = 2,
        latencyMs: Long = 500L,
        nowMs: Long = 10_000_000L,
    ): NodeCandidateState {
        val c = NodeCandidateState(
            node = node,
            nodeKey = node.uniqueKey(),
            source = NodeSource.FRESH,
            rankingSpeedMbps = speedMbps,
            rankingSampleCount = sampleCount,
            qualityUsable = true,
            degradedUsable = latencyMs <= 8_000L,
            lastTestedAtMs = nowMs - 50L,
            lastDecisionAtMs = nowMs - 50L,
            lastDecisionSpeedMbps = speedMbps,
        )
        repeat(sampleCount.coerceAtLeast(1)) { i ->
            c.validSamples.add(
                NodeSample(
                    sampleId = "s-$i-${node.name}",
                    slotId = "slot-${node.name}-$i",
                    subscriptionId = "s1",
                    profileId = "p",
                    nodeKey = node.uniqueKey(),
                    generation = 1L,
                    slotToken = i + 1L,
                    configVersion = 1,
                    testKind = SampleKind.ROUTINE,
                    sampleBytes = 256_000L,
                    latencyMs = latencyMs,
                    status = 200,
                    bytesRead = 256_000L,
                    speedMbps = speedMbps,
                    downloadDurationMs = 100L,
                    bodyDurationMs = 100L,
                    timestampMs = nowMs - 100L - i,
                ),
            )
        }
        c.recentOutcomes.add(AttemptOutcome.COMMITTED)
        return c
    }

    @Test
    fun relativeTop8PoolKeepsActiveFirstAndCapsAtEight() {
        val now = 10_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val nodes = (1..9).map { relativeNode("top$it") }
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodes.first().uniqueKey()
            latestFetchedKeys = nodes.map { it.uniqueKey() }.toMutableList()
        }
        nodes.forEachIndexed { idx, n ->
            snapshot.candidates[n.uniqueKey()] = freshRelativeCandidate(n, 9.0 - idx, nowMs = now)
        }
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val coord = coordinator(store, stateStore, FakeRuntime(), policy = policy)
        val pool = coord.buildPool(snapshot, "s1", "p", now)
        assertEquals(8, pool.nodes.size)
        assertEquals(nodes.first().uniqueKey(), pool.nodes.first().uniqueKey())
        assertFalse(pool.nodes.any { it.uniqueKey() == nodes.last().uniqueKey() })
    }

    @Test
    fun relativeTop8PoolHysteresisUsesTwoSampleAndSingleSampleThresholds() {
        val now = 10_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val coord = coordinator(store, stateStore, FakeRuntime(), policy = policy)

        fun runCase(challengerSpeed: Double, challengerSamples: Int): List<String> {
            val nodes = (1..8).map { relativeNode("inc$it") }
            val active = nodes.first()
            val incumbents = nodes.drop(1) // 7 fresh non-active; weakest speed 2.0
            val challenger = relativeNode("challenger")
            val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
                state = SchedulerState.PROBING
                activeNodeKey = active.uniqueKey()
                latestFetchedKeys = (nodes + challenger).map { it.uniqueKey() }.toMutableList()
            }
            snapshot.candidates[active.uniqueKey()] = freshRelativeCandidate(active, 8.0, nowMs = now)
            incumbents.forEachIndexed { i, n ->
                snapshot.candidates[n.uniqueKey()] = freshRelativeCandidate(n, 2.0 + i, nowMs = now)
            }
            snapshot.candidates[challenger.uniqueKey()] =
                freshRelativeCandidate(challenger, challengerSpeed, challengerSamples, nowMs = now)
            store.saveProfilePool("s1", "p", CandidatePool(nodes = nodes))
            return coord.buildPool(snapshot, "s1", "p", now).nodes.map { it.uniqueKey() }
        }

        assertFalse(runCase(2.0 * 1.09, 2).contains(relativeNode("challenger").uniqueKey()))
        assertTrue(runCase(2.0 * 1.10, 2).contains(relativeNode("challenger").uniqueKey()))
        assertTrue(runCase(2.0 * 2.0, 2).contains(relativeNode("challenger").uniqueKey()))
        assertFalse(runCase(2.0 * 1.14, 1).contains(relativeNode("challenger").uniqueKey()))
        assertTrue(runCase(2.0 * 1.15, 1).contains(relativeNode("challenger").uniqueKey()))
    }

    @Test
    fun relativeTop8PoolReplacesStaleMemberUnconditionallyAndKeepsSeedFallback() {
        val now = 10_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val coord = coordinator(store, stateStore, FakeRuntime(), policy = policy)

        val active = relativeNode("active")
        val fresh = (1..6).map { relativeNode("fresh$it") }
        val stale = relativeNode("stale")
        val challenger = relativeNode("weak")
        val nodes = listOf(active) + fresh + stale
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = active.uniqueKey()
            latestFetchedKeys = (nodes + challenger).map { it.uniqueKey() }.toMutableList()
        }
        snapshot.candidates[active.uniqueKey()] = freshRelativeCandidate(active, 5.0, nowMs = now)
        fresh.forEachIndexed { i, n ->
            snapshot.candidates[n.uniqueKey()] = freshRelativeCandidate(n, 4.0 + i, nowMs = now)
        }
        snapshot.candidates[stale.uniqueKey()] = NodeCandidateState(
            node = stale, nodeKey = stale.uniqueKey(), source = NodeSource.LEGACY,
            rankingSpeedMbps = 100.0, lastTestedAtMs = now - 3 * 3_600_000L,
        )
        snapshot.candidates[challenger.uniqueKey()] =
            freshRelativeCandidate(challenger, 0.5, sampleCount = 2, nowMs = now)
        store.saveProfilePool("s1", "p", CandidatePool(nodes = nodes))
        val replaced = coord.buildPool(snapshot, "s1", "p", now).nodes.map { it.uniqueKey() }
        assertEquals(8, replaced.size)
        assertTrue(replaced.contains(challenger.uniqueKey()))
        assertFalse(replaced.contains(stale.uniqueKey()))

        // Seed/legacy pool is visible as fallback before retest and enters Top 8 after fresh test.
        val seedNode = relativeNode("seeded")
        val legacyNode = relativeNode("legacy")
        val seedStore = FakeStore(config())
        seedStore.seedSnapshot = SeedSnapshot(
            pool = CandidatePool(nodes = listOf(seedNode, legacyNode)),
            sourceProfileId = "old-profile",
            sourceType = "other_profile",
        )
        val seedCoord = coordinator(seedStore, MemoryStateStore(), FakeRuntime(), policy = policy)
        val seedSnap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            latestFetchedKeys = mutableListOf(seedNode.uniqueKey())
        }
        val fallbackPool = seedCoord.buildPool(seedSnap, "s1", "p", now)
        assertEquals(setOf(seedNode.uniqueKey(), legacyNode.uniqueKey()), fallbackPool.nodes.map { it.uniqueKey() }.toSet())
        seedSnap.candidates[seedNode.uniqueKey()] = freshRelativeCandidate(seedNode, 2.5, nowMs = now)
        val promoted = seedCoord.buildPool(seedSnap, "s1", "p", now)
        assertEquals(seedNode.uniqueKey(), promoted.nodes.first().uniqueKey())
        assertTrue(promoted.nodes.any { it.uniqueKey() == seedNode.uniqueKey() })
    }

    @Test
    fun relativeTop8PoolContinuesHysteresisAfterReplacingStaleMembers() {
        val now = 10_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val coord = coordinator(store, stateStore, FakeRuntime(), policy = policy)
        val active = relativeNode("active")
        val fresh = (1..5).map { relativeNode("inc$it") } // speeds 6..10
        val staleA = relativeNode("staleA")
        val staleB = relativeNode("staleB")
        val poolNodes = listOf(active) + fresh + listOf(staleA, staleB)
        val challengers = listOf(relativeNode("c20"), relativeNode("c19"), relativeNode("c18"))
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = active.uniqueKey()
            latestFetchedKeys = (poolNodes + challengers).map { it.uniqueKey() }.toMutableList()
        }
        snapshot.candidates[active.uniqueKey()] = freshRelativeCandidate(active, 1.0, nowMs = now)
        fresh.forEachIndexed { i, n ->
            snapshot.candidates[n.uniqueKey()] = freshRelativeCandidate(n, 6.0 + i, nowMs = now)
        }
        listOf(staleA, staleB).forEach { n ->
            snapshot.candidates[n.uniqueKey()] = NodeCandidateState(
                node = n, nodeKey = n.uniqueKey(), source = NodeSource.LEGACY,
                rankingSpeedMbps = 99.0, lastTestedAtMs = now - 3 * 3_600_000L,
            )
        }
        listOf(20.0, 19.0, 18.0).forEachIndexed { i, speed ->
            snapshot.candidates[challengers[i].uniqueKey()] = freshRelativeCandidate(
                challengers[i], speed, sampleCount = 2, nowMs = now,
            )
        }
        store.saveProfilePool("s1", "p", CandidatePool(nodes = poolNodes))
        val keys = coord.buildPool(snapshot, "s1", "p", now).nodes.map { it.uniqueKey() }
        assertEquals(8, keys.size)
        assertTrue(keys.contains(challengers[0].uniqueKey()))
        assertTrue(keys.contains(challengers[1].uniqueKey()))
        assertTrue(keys.contains(challengers[2].uniqueKey()))
        assertFalse(keys.contains(fresh[0].uniqueKey())) // weakest fresh 6.0 replaced by 18.0 >= 6.0*1.10
        assertFalse(keys.contains(staleA.uniqueKey()))
        assertFalse(keys.contains(staleB.uniqueKey()))
    }

    @Test
    fun relativeBootstrapScreeningExcludesHistoricalCatalogNodes() {
        val now = 10_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val oldNode = ProxyNode(
            name = "OLD", type = "vless", server = "old.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        store.catalogs["s1"] = NodeCatalogSnapshot(nodes = listOf(oldNode))
        val screened = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            policy = SchedulerPolicy(relativeTop8Enabled = true),
            probeLatencyForScreen = { node, _ ->
                screened.add(node.name)
                60L
            },
        )
        coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)
        assertFalse(screened.contains("OLD"))
        assertTrue(screened.contains("A"))
        assertTrue(screened.contains("B"))
    }

    @Test
    fun relativeSwitchFailureCooldownReusesUnexpiredConfirm() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply {
            connected = true
            currentKey = nodeA.uniqueKey()
            switchSucceeds = false
        }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            activeRefSpeedMbps = 0.5
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.CONFIRM
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastSwitchSuccessAtMs = now - 700_000L,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        var routineCalls = 0
        var confirmCalls = 0
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            probeRoutine = { node -> routineCalls++; probeResult(node, 0.8) },
            probeConfirm = { node -> confirmCalls++; probeResult(node, 0.8) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val first = coord.tick(input(now + 1_000L, connected = true))
        assertFalse(first.switched)
        val afterFirst = stateStore.snapshots["s1" to "p"]!!
        val failedCandidate = afterFirst.candidates[nodeB.uniqueKey()]!!
        assertEquals(RetestReason.SWITCH_COOLDOWN, failedCandidate.retestReason)
        val switchDeferred = events.last { it["event"] == "confirm_deferred" }
        assertEquals("switch_cooldown", switchDeferred["reason"])
        assertTrue(switchDeferred.containsKey("untilMs"))
        assertTrue(failedCandidate.retestAfterMs > now + 1_000L)
        assertTrue(failedCandidate.confirmSpeedMbps != null)
        assertEquals(1, routineCalls)
        assertEquals(1, confirmCalls)

        runtime.switchSucceeds = true
        val second = coord.tick(input(failedCandidate.retestAfterMs + 1_000L, connected = true))
        assertEquals("switched", second.action)
        assertTrue(second.switched)
        assertEquals(1, routineCalls)
        assertEquals(1, confirmCalls)
    }

    @Test
    fun relativeTop8OwnPoolDoesNotInheritOtherProfileSeedAndExcludesExpiredQuarantine() {
        val now = 10_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val own = relativeNode("own")
        val foreign = relativeNode("foreign-seed")
        val expiredQ = relativeNode("expired-q")
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        store.saveProfilePool("s1", "p", CandidatePool(nodes = listOf(own, expiredQ)))
        store.seedSnapshot = SeedSnapshot(
            pool = CandidatePool(nodes = listOf(foreign)),
            sourceProfileId = "old-profile",
        )
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = own.uniqueKey()
        }
        snapshot.candidates[own.uniqueKey()] = freshRelativeCandidate(own, 3.0, nowMs = now)
        snapshot.candidates[expiredQ.uniqueKey()] = freshRelativeCandidate(expiredQ, 5.0, nowMs = now).apply {
            quarantineUntilMs = now - 1_000L
        }
        val coord = coordinator(store, stateStore, FakeRuntime(), policy = policy)
        val pool = coord.buildPool(snapshot, "s1", "p", now)
        assertEquals(listOf(own.uniqueKey()), pool.nodes.map { it.uniqueKey() })
        assertFalse(snapshot.candidates.containsKey(foreign.uniqueKey()))
    }

    @Test
    fun dynamicPolicyProviderSwitchesRollbackFlagAtRuntime() {
        val now = 10_000_000L
        var relativeEnabled = false
        val candidateNode = relativeNode("dynamic")
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            latestFetchedKeys = mutableListOf(candidateNode.uniqueKey())
        }
        snapshot.candidates[candidateNode.uniqueKey()] =
            freshRelativeCandidate(candidateNode, 2.0, nowMs = now).apply {
                lastEligible = false
                routineEligible = false
                confirmEligible = false
                provisional = false
            }
        val coord = SchedulerCoordinator(
            store = FakeStore(config()),
            stateStore = MemoryStateStore(),
            runtime = FakeRuntime(),
            probeFactory = ProbeSessionFactory { _, _ -> object : ProbeSession {
                override fun probeQuick(node: ProxyNode): ProbeResult = probeResult(node)
                override fun probeSustained(node: ProxyNode): ProbeResult = probeResult(node)
            } },
            preferencesProvider = { RefreshPreferences(autoSelect = true) },
            policy = SchedulerPolicy(relativeTop8Enabled = false),
            policyProvider = { SchedulerPolicy(relativeTop8Enabled = relativeEnabled) },
        )
        assertFalse(coord.buildPool(snapshot, "s1", "p", now).nodes.any { it.uniqueKey() == candidateNode.uniqueKey() })
        relativeEnabled = true
        assertTrue(coord.buildPool(snapshot, "s1", "p", now).nodes.any { it.uniqueKey() == candidateNode.uniqueKey() })
        relativeEnabled = false
        assertFalse(coord.buildPool(snapshot, "s1", "p", now).nodes.any { it.uniqueKey() == candidateNode.uniqueKey() })
    }

    @Test
    fun relativeDwellDefersLowSpeedQualityConfirmedCandidateAndReusesCachedConfirm() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            activeRefSpeedMbps = 0.5
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.CONFIRM
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastSwitchSuccessAtMs = now - 350_000L,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        var routineCalls = 0
        var confirmCalls = 0
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            probeRoutine = { node -> routineCalls++; probeResult(node, 0.8) },
            probeConfirm = { node -> confirmCalls++; probeResult(node, 0.8) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val first = coord.tick(input(now + 1_000L, connected = true))
        assertEquals("slot_done", first.action)
        assertFalse(first.switched)
        val afterFirst = stateStore.snapshots["s1" to "p"]!!
        val deferred = afterFirst.candidates[nodeB.uniqueKey()]!!
        assertTrue(deferred.retestAfterMs >= now - 350_000L + 600_000L)
        assertEquals(RetestReason.DWELL, deferred.retestReason)
        assertEquals(1, routineCalls)
        assertEquals(1, confirmCalls)
        assertTrue(events.any { it["event"] == "confirm_attempt" })
        val deferredEvent = events.first { it["event"] == "confirm_deferred" }
        assertEquals("dwell", deferredEvent["reason"])
        assertTrue(deferredEvent.containsKey("attempts"))
        assertTrue(deferredEvent.containsKey("budgetBytes"))
        assertTrue(deferredEvent.containsKey("retestAtMs"))
        assertTrue(deferredEvent.containsKey("untilMs"))
        assertTrue(deferred.confirmSpeedMbps != null)
        assertFalse("low-speed confirm must not require absolute score eligibility", deferred.confirmEligible)

        // Dwell expires: reuse the cached CONFIRM without another ROUTINE/CONFIRM download.
        val second = coord.tick(input(deferred.retestAfterMs + 1_000L, connected = true))
        assertEquals("switched", second.action)
        assertTrue(second.switched)
        assertEquals(nodeB.uniqueKey(), runtime.currentKey)
        assertEquals(1, routineCalls)
        assertEquals(1, confirmCalls)
    }

    @Test
    fun pendingRelativeRecheckIsConsumedAndQueuesPriorityRecheckSlot() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = now + 300_000L
            activeRefSpeedMbps = 1.0
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.CONFIRM
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = freshRelativeCandidate(nodeB, 2.0, sampleCount = 2, nowMs = now)
                .copy(source = NodeSource.LEGACY, lastDecisionAtMs = now - 1_000L)
            pendingRelativeRecheck.add(
                PendingRelativeRecheck(
                    nodeKey = nodeB.uniqueKey(), routineSampleAtMs = now - 100L,
                    speedMbps = 2.0, latencyMs = 500L, reason = "ACTIVE_REF_STALE",
                    queuedAtMs = now - 500L, expiresAtMs = now + 900_000L,
                ),
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        val events = ArrayList<String>()
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, _ -> events.add(event) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        coord.tick(input(now + 1_000L, connected = true))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertTrue(saved.pendingRelativeRecheck.isEmpty())
        val b = saved.candidates[nodeB.uniqueKey()]!!
        assertTrue(b.recheckPriority)
        assertEquals(RetestReason.RELATIVE_RECHECK, b.retestReason)
        assertTrue(events.contains("relative_recheck_queued"))
    }

    @Test
    fun processPendingRecheckDoesNotMutateListDuringIterationAndPreservesExpiry() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val nodeC = relativeNode("pendingC")
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB, nodeC))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = now + 300_000L
            activeRefSpeedMbps = 5.0
            activeRefMeasuredAtMs = now - 90 * 60_000L
            activeRefSource = ActiveRefSource.CONFIRM
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = freshRelativeCandidate(nodeB, 6.0, nowMs = now)
                .copy(source = NodeSource.LEGACY, lastDecisionAtMs = now - 1_000L)
            candidates[nodeC.uniqueKey()] = freshRelativeCandidate(nodeC, 7.0, nowMs = now)
                .copy(source = NodeSource.LEGACY, lastDecisionAtMs = now - 1_000L)
            pendingRelativeRecheck.add(
                PendingRelativeRecheck(
                    nodeKey = nodeB.uniqueKey(), routineSampleAtMs = now - 200L,
                    speedMbps = 6.0, latencyMs = 500L, reason = "ACTIVE_REF_STALE",
                    queuedAtMs = now - 5_000L, expiresAtMs = now + 900_000L,
                ),
            )
            pendingRelativeRecheck.add(
                PendingRelativeRecheck(
                    nodeKey = nodeC.uniqueKey(), routineSampleAtMs = now - 100L,
                    speedMbps = 7.0, latencyMs = 500L, reason = "ACTIVE_REF_STALE",
                    queuedAtMs = now - 4_000L, expiresAtMs = now + 800_000L,
                ),
            )
            screenedPending.addAll(listOf(nodeB.uniqueKey(), nodeC.uniqueKey()))
            admittedKeys.addAll(listOf(nodeB.uniqueKey(), nodeC.uniqueKey()))
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.tick(input(now + 1_000L, connected = true))

        assertNotNull(result)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(2, saved.pendingRelativeRecheck.size)
        val bEntry = saved.pendingRelativeRecheck.first { it.nodeKey == nodeB.uniqueKey() }
        val cEntry = saved.pendingRelativeRecheck.first { it.nodeKey == nodeC.uniqueKey() }
        assertEquals(now - 5_000L, bEntry.queuedAtMs)
        assertEquals(now + 900_000L, bEntry.expiresAtMs)
        assertEquals(now - 4_000L, cEntry.queuedAtMs)
        assertEquals(now + 800_000L, cEntry.expiresAtMs)
    }

    @Test
    fun pendingRelativeRecheckKeepsEntryWhenConfirmBudgetInsufficient() {
        val now = 100_000_000L
        val store = FakeStore(config(quota = true, budgetMb = 1))
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = now + 300_000L
            activeRefSpeedMbps = 1.0
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.CONFIRM
            budget = DailyBudgetState(
                dayKey = "20261227", dayStartWallMs = now, dayStartElapsedMs = now,
                usedBytes = 1_000_000L, bootId = "boot",
            )
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = freshRelativeCandidate(nodeB, 2.0, sampleCount = 2, nowMs = now)
                .copy(source = NodeSource.LEGACY, lastDecisionAtMs = now - 1_000L)
            pendingRelativeRecheck.add(
                PendingRelativeRecheck(
                    nodeKey = nodeB.uniqueKey(), routineSampleAtMs = now - 100L,
                    speedMbps = 2.0, latencyMs = 500L, reason = "ACTIVE_REF_STALE",
                    queuedAtMs = now - 500L, expiresAtMs = now + 900_000L,
                ),
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        coord.tick(input(now + 1_000L, connected = true))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(1, saved.pendingRelativeRecheck.size)
        val b = saved.candidates[nodeB.uniqueKey()]!!
        assertFalse(b.recheckPriority)
        assertTrue(b.retestReason != RetestReason.RELATIVE_RECHECK)
    }

    @Test
    fun relativeFullRefreshFallsBackToDegradedModeAndReportsCounts() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            probeRoutine = { node ->
                probeResultWithLatency(node, if (node.name == "A") 2.0 else 3.0, 3_200L)
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = false), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertTrue(saved.candidates[nodeB.uniqueKey()]!!.degradedUsable)
        assertFalse(saved.candidates[nodeB.uniqueKey()]!!.qualityUsable)
        val finished = events.first { it["event"] == "full_refresh_finished" }
        assertEquals(0, finished["qualityUsableCount"])
        assertEquals(2, finished["degradedUsableCount"])
        assertEquals(true, finished["degradedMode"])
    }

    @Test
    fun relativeFullRefreshFailedNodesAreNotUsedAsFallback() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, 0.0, complete = false) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = false), hasUsablePool = true)

        assertEquals("failed", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(null, saved.activeNodeKey)
        assertTrue(store.pools["s1" to "p"]?.nodes.isNullOrEmpty())
    }

    @Test
    fun relativeFullRefreshKeepsActiveWhenBestBelowSpeedThreshold() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            activeRefSpeedMbps = 5.0
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.ROUTINE
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node ->
                probeResult(node, if (node.name == "A") 5.0 else 5.8)
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertFalse(result.switched)
        assertEquals(nodeA.uniqueKey(), stateStore.snapshots["s1" to "p"]!!.activeNodeKey)
        assertTrue(runtime.switches.isEmpty())
    }

    @Test
    fun relativeFullRefreshScansSeedPoolAndCanPromoteSeedAfterRetest() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val seedNode = ProxyNode(
            name = "SEED", type = "vless", server = "seed.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        store.seedSnapshot = SeedSnapshot(
            pool = CandidatePool(nodes = listOf(seedNode)),
            scores = emptyList(),
            sourceProfileId = "old-profile",
        )
        val tested = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node ->
                tested.add(node.name)
                probeResult(node, if (node.name == "SEED") 10.0 else 3.0)
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = false), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertTrue(tested.contains("SEED"))
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(seedNode.uniqueKey(), saved.activeNodeKey)
        assertEquals(seedNode.uniqueKey(), store.pools["s1" to "p"]!!.nodes.first().uniqueKey())
    }

    @Test
    fun relativeBootstrapAllSlowScansAllPlannedWavesAndSelectsFastest() {
        val now = 100_000_000L
        val names = (1..10).map { "n$it" }
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val probeCalls = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
            subscriptionYaml = yamlFor(names),
            probeRoutineBootstrap = { node, _ ->
                probeCalls.add(node.name)
                val speed = 0.3 + 0.06 * names.indexOf(node.name) // n10 -> 0.84, n1 -> 0.3
                probeResult(node, speed)
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        assertEquals(10, probeCalls.size)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals("n10", saved.candidates[saved.activeNodeKey]!!.node.name)
        val connectedEvent = events.first { it["event"] == "bootstrap_connected" }
        assertEquals(false, connectedEvent["bootstrapPartial"])
        assertEquals(false, connectedEvent["bootstrap_partial"])
        assertEquals(10, connectedEvent["scannedCount"])
        assertEquals(10, connectedEvent["totalPlanned"])
        assertEquals(3, connectedEvent["completedWaves"])
        assertEquals(3, connectedEvent["plannedWaves"])
        assertEquals(false, connectedEvent["budgetExhausted"])
    }

    @Test
    fun relativeBootstrapDegradedHighLatencyFallsBackAndSelectsFastest() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
            probeRoutine = { node ->
                probeResultWithLatency(node, if (node.name == "A") 0.6 else 0.8, 3_200L)
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        val connectedEvent = events.first { it["event"] == "bootstrap_connected" }
        assertEquals(0, connectedEvent["qualityUsableCount"])
        assertEquals(2, connectedEvent["degradedUsableCount"])
        assertEquals(true, connectedEvent["degradedMode"])
    }

    @Test
    fun relativeBootstrapBudgetExhaustionSelectsCompletedFastestAndMarksPartial() {
        val now = 100_000_000L
        val names = (1..10).map { "n$it" }
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val probeCalls = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                bootstrapAllSlowBudgetMs = 100L,
                bootstrapWaveSize = 2,
                bootstrapWaveConcurrency = 1,
            ),
            subscriptionYaml = yamlFor(names),
            probeRoutineBootstrap = { node, _ ->
                probeCalls.add(node.name)
                if (node.name == "n1" || node.name == "n2") {
                    probeResult(node, if (node.name == "n1") 0.6 else 0.4)
                } else {
                    Thread.sleep(500L)
                    probeResult(node, 0.9)
                }
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals("n1", saved.candidates[saved.activeNodeKey]!!.node.name)
        val connectedEvent = events.first { it["event"] == "bootstrap_connected" }
        assertEquals(true, connectedEvent["bootstrapPartial"])
        assertEquals(true, connectedEvent["bootstrap_partial"])
        assertEquals(10, connectedEvent["totalPlanned"])
        assertEquals(true, connectedEvent["budgetExhausted"])
        assertTrue((connectedEvent["scannedCount"] as Int) in 1..9)
        assertTrue((connectedEvent["completedWaves"] as Int) < 5)
    }

    @Test
    fun relativeBootstrapEarlyStopsAtOneMbpsAndIsNotMarkedPartial() {
        val now = 100_000_000L
        val names = (1..10).map { "n$it" }
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val probeCalls = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
            subscriptionYaml = yamlFor(names),
            probeRoutineBootstrap = { node, _ ->
                probeCalls.add(node.name)
                probeResult(node, if (node.name == "n1" || node.name == "n2") 2.0 else 0.5)
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        assertTrue(probeCalls.size < 10)
        val connectedEvent = events.first { it["event"] == "bootstrap_connected" }
        assertEquals(false, connectedEvent["bootstrapPartial"])
        assertEquals(false, connectedEvent["budgetExhausted"])
        assertEquals(0, connectedEvent["completedWaves"])
    }

    @Test
    fun relativeBootstrapLastWaveBudgetExhaustionReportsBudgetReasonAndPartial() {
        val now = 100_000_000L
        val names = listOf("n1", "n2")
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                bootstrapAllSlowBudgetMs = 100L,
                bootstrapWaveSize = 4,
                bootstrapWaveConcurrency = 1,
            ),
            subscriptionYaml = yamlFor(names),
            probeRoutineBootstrap = { node, _ ->
                Thread.sleep(400L)
                probeResult(node, 0.5)
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("failed", result.action)
        val failed = events.first { it["event"] == "bootstrap_failed" }
        assertEquals("budget", failed["reason"])
        assertEquals(true, failed["budgetExhausted"])
        assertEquals(true, failed["bootstrapPartial"])
        assertEquals(true, failed["bootstrap_partial"])
        assertEquals(0, failed["completedWaves"])
        assertEquals(1, failed["plannedWaves"])
        assertEquals(2, failed["totalPlanned"])
    }

    @Test
    fun relativeBootstrapManualLockedHighLatencyNodeStillWinsOverQualityNode() {
        val now = 100_000_000L
        val store = FakeStore(config()).apply {
            autoSelect = false
            manualKey = nodeB.uniqueKey()
        }
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
            probeRoutine = { node ->
                if (node.name == "A") probeResultWithLatency(node, 0.5, 80L)
                else probeResultWithLatency(node, 0.8, 3_200L)
            },
        )

        val result = coord.manualRefresh(input(now, connected = false, manual = true), hasUsablePool = false)

        assertEquals("bootstrap_ready", result.action)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        val connectedEvent = events.first { it["event"] == "bootstrap_connected" }
        assertEquals(false, connectedEvent["degradedMode"])
        assertEquals(1, connectedEvent["qualityUsableCount"])
    }

    @Test
    fun relativeFullRefreshUsesFreshRoutineForActiveRefAndIgnoresOldConfirmCache() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            activeRefSpeedMbps = 5.0
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.ROUTINE
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                confirmSpeedMbps = 99.0, confirmScore = 90.0, // stale/unbacked old field
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, if (node.name == "A") 5.0 else 6.2) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertTrue(result.switched)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeB.uniqueKey(), saved.activeNodeKey)
        assertTrue(saved.activeRefSpeedMbps!! in 6.0..6.3)
        assertEquals(ActiveRefSource.ROUTINE, saved.activeRefSource)
    }

    @Test
    fun relativeFullRefreshSwitchFailureRollsBackActiveRef() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply {
            connected = true
            currentKey = nodeA.uniqueKey()
            switchSucceeds = false
        }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            activeRefSpeedMbps = 5.0
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.ROUTINE
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
        }
        stateStore.saveSchedulerSnapshot(snap)
        val coord = coordinator(
            store, stateStore, runtime,
            probeRoutine = { node -> probeResult(node, if (node.name == "A") 5.0 else 6.2) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        val result = coord.manualFullRefresh(input(now, connected = true), hasUsablePool = true)

        assertEquals("full_refresh_done", result.action)
        assertFalse(result.switched)
        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(nodeA.uniqueKey(), saved.activeNodeKey)
        assertTrue(saved.activeRefSpeedMbps!! in 4.9..5.1)
        assertEquals(ActiveRefSource.ROUTINE, saved.activeRefSource)
    }

    @Test
    fun relativeDiagnosticsDualWriteNewFieldsAndEmitActiveRefStale() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            activeRefSpeedMbps = 5.0
            activeRefMeasuredAtMs = now - 90 * 60_000L
            activeRefSource = ActiveRefSource.CONFIRM
            latestFetchedKeys = mutableListOf(nodeA.uniqueKey(), nodeB.uniqueKey())
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            probeRoutine = { node -> probeResult(node, 6.0) },
            policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = false),
        )

        coord.tick(input(now + 1_000L, connected = true))

        val required = listOf(
            "validSample", "qualityUsable", "degradedUsable", "rankingSpeedMbps",
            "rankingSampleCount", "poolRank", "poolReplaceDecision",
            "activeRefSpeedMbps", "activeRefMeasuredAtMs", "activeRefStale",
            "activeCalibrationAction",
        )
        for (eventName in listOf("probe_sample", "switch_decision", "slot_finished")) {
            val event = events.firstOrNull { it["event"] == eventName }
            assertNotNull("missing event $eventName: ${events.map { it["event"] }}", event)
            required.forEach { key ->
                assertTrue("$eventName missing $key", event!!.containsKey(key))
            }
        }
        val stale = events.firstOrNull { it["event"] == "active_ref_stale" }
        assertNotNull("active_ref_stale event missing", stale)
        assertEquals(5.0, stale!!["activeRefSpeedMbps"])
        assertEquals("ACTIVE_REF_STALE", stale["reason"])
    }

    private fun calibrationSettings(
        now: Long,
        peerSpeeds: List<Double> = listOf(0.8, 0.9),
        activeRefSpeed: Double = 10.0,
        activeRefMeasuredAtMs: Long = now - 10 * 60_000L,
        activeRefSource: ActiveRefSource = ActiveRefSource.CONFIRM,
        slotDueAtMs: Long = now + 10 * 3_600_000L,
        peerSampleAgeMs: Long = 5 * 60_000L,
    ): Triple<FakeStore, SchedulerSnapshot, List<ProxyNode>> {
        val store = FakeStore(config())
        val peers = peerSpeeds.indices.map { idx -> relativeNode("peer$idx") }
        val all = listOf(nodeA) + peers
        store.pools["s1" to "p"] = CandidatePool(nodes = all)
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = slotDueAtMs
            this.activeRefSpeedMbps = activeRefSpeed
            this.activeRefMeasuredAtMs = activeRefMeasuredAtMs
            this.activeRefSource = activeRefSource
            latestFetchedKeys = all.map { it.uniqueKey() }.toMutableList()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastScore = 42.0, lastDecisionScore = 42.0, lastDecisionSpeedMbps = activeRefSpeed,
                lastDecisionAtMs = now - 10_000L, lastTestedAtMs = now - 10_000L,
                lastStable = true, provisional = true, failStreak = 1, lowStreak = 2,
                lastLabel = "AC",
            )
            peers.forEachIndexed { idx, peer ->
                val sampleAt = now - peerSampleAgeMs + idx
                val cand = freshRelativeCandidate(peer, peerSpeeds[idx], sampleCount = 2, nowMs = sampleAt + 100L)
                cand.source = NodeSource.LEGACY
                cand.lastDecisionAtMs = now - 10_000L
                cand.lastTestedAtMs = now - 10_000L
                candidates[peer.uniqueKey()] = cand
                screenedPending.add(peer.uniqueKey())
                admittedKeys.add(peer.uniqueKey())
            }
        }
        return Triple(store, snap, peers)
    }

    @Test
    fun relativeActiveCalibrationPeriodicUpdatesOnlyActiveRefAndSameTickSwitchesConfirmedCandidate() {
        val now = 100_000_000L
        val (store, snap, _) = calibrationSettings(
            now,
            peerSpeeds = listOf(1.0),
            activeRefSpeed = 10.0,
            activeRefMeasuredAtMs = now - 3 * 3_600_000L,
            activeRefSource = ActiveRefSource.ROUTINE,
            slotDueAtMs = now + 10 * 3_600_000L,
        )
        val peer = snap.candidates.entries.first { it.key != nodeA.uniqueKey() }.value
        peer.lastStable = true
        peer.qualityUsable = true
        peer.degradedUsable = true
        peer.confirmSpeedMbps = 1.0
        peer.confirmScore = 0.0
        peer.confirmEligible = false
        peer.retestAfterMs = 0L
        peer.validSamples.add(
            NodeSample(
                sampleId = "confirm-peer", slotId = "slot-confirm", subscriptionId = "s1",
                profileId = "p", nodeKey = peer.nodeKey, generation = 1L, slotToken = 1L,
                configVersion = 1, testKind = SampleKind.CONFIRM, sampleBytes = 1_048_576L,
                latencyMs = 500L, status = 200, bytesRead = 1_048_576L, speedMbps = 1.0,
                downloadDurationMs = 100L, timestampMs = now - 500L, complete = true,
                expectedBytes = 1_048_576L,
            ),
        )
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        var routineCalls = 0
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            probeRoutine = { node ->
                routineCalls++
                probeResult(node, if (node.name == "A") 0.5 else 0.5)
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        val result = coord.tick(input(now + 1_000L, connected = true))

        assertEquals("switched", result.action)
        assertTrue(result.switched)
        assertEquals(peer.nodeKey, runtime.currentKey)
        assertEquals(1, routineCalls)
        val saved = stateStore.snapshots["s1" to "p"]!!
        val active = saved.candidates[nodeA.uniqueKey()]!!
        assertEquals(42.0, active.lastScore, 1e-9)
        assertEquals("AC", active.lastLabel)
        assertTrue(active.provisional)
        assertEquals(1, active.failStreak)
        assertEquals(2, active.lowStreak)
        assertTrue(active.validSamples.isEmpty())
        assertTrue(active.recentOutcomes.isEmpty())
        assertEquals(0L, active.quarantineUntilMs)
        assertEquals(10.0, saved.preCalibrationRefSpeedMbps!!, 1e-9)
        val completed = events.first { it["event"] == "active_calibration_completed" }
        assertEquals(10.0, completed["preCalibrationRefSpeedMbps"])
        assertTrue((completed["measuredSpeedMbps"] as Double) in 0.49..0.51)
        assertEquals("periodic", completed["triggerReason"])
        assertTrue(events.any { it["event"] == "active_calibration_started" })
        assertEquals(1.0, saved.activeRefSpeedMbps!!, 1e-9)
        assertEquals(ActiveRefSource.CONFIRM, saved.activeRefSource)
        val calibrationMetric = runtime.metricUpdates.firstOrNull {
            it.nodeKey == nodeA.uniqueKey() && it.activeRefSource == ActiveRefSource.CALIBRATION
        }
        assertNotNull(calibrationMetric)
        assertTrue(calibrationMetric!!.activeRefSpeedMbps!! in 0.49..0.51)
    }

    @Test
    fun relativeActiveCalibrationSevereTriggerSuppressesAndCapturesIndependentPreSnapshot() {
        val now = 100_000_000L
        val (store, snap, peers) = calibrationSettings(
            now,
            peerSpeeds = listOf(0.8, 0.9),
            activeRefSpeed = 10.0,
            activeRefMeasuredAtMs = now - 10 * 60_000L,
            activeRefSource = ActiveRefSource.CONFIRM,
        )
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        var calibrationCalls = 0
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node ->
                calibrationCalls++
                probeResult(node, if (calibrationCalls == 1) 9.5 else 9.0)
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        coord.tick(input(now, connected = true))
        val afterFirst = stateStore.snapshots["s1" to "p"]!!
        assertEquals(1, calibrationCalls)
        assertTrue(afterFirst.activeRefSpeedMbps!! in 9.4..9.6)
        assertEquals(ActiveRefSource.CALIBRATION, afterFirst.activeRefSource)
        assertEquals(10.0, afterFirst.preCalibrationRefSpeedMbps!!, 1e-9)
        assertEquals(now + 3_600_000L, afterFirst.activeSevereTriggerSuppressedUntilMs)
        assertTrue(events.any { it["event"] == "active_calibration_suppressed" })
        val suppressed = events.first { it["event"] == "active_calibration_suppressed" }
        assertEquals(10.0, suppressed["preCalibrationRefSpeedMbps"])
        assertTrue((suppressed["measuredSpeedMbps"] as Double) in 9.4..9.6)
        peers.forEach { peer ->
            val c = afterFirst.candidates[peer.uniqueKey()]!!
            assertEquals(2, c.validSamples.size)
            assertEquals(now - 10_000L, c.lastTestedAtMs)
            assertEquals(0.0, c.lastScore, 1e-9)
        }

        // Within suppression window: slow peers must not trigger calibration again.
        coord.tick(input(now + 10_000L, connected = true))
        assertEquals(1, calibrationCalls)

        // After suppression/60min regular age: verify preCalibration snapshot is captured fresh.
        val t2 = afterFirst.activeSevereTriggerSuppressedUntilMs + 1_000L
        coord.tick(input(t2, connected = true))
        assertEquals(2, calibrationCalls)
        val afterSecond = stateStore.snapshots["s1" to "p"]!!
        assertTrue(afterSecond.preCalibrationRefSpeedMbps!! in 9.4..9.6)
        assertTrue(afterSecond.activeRefSpeedMbps!! in 8.9..9.1)
        val completedEvents = events.filter { it["event"] == "active_calibration_completed" }
        assertEquals(2, completedEvents.size)
        assertEquals("periodic", completedEvents.last()["triggerReason"])
    }

    @Test
    fun relativeActiveCalibrationSevereTriggerAlsoDetectsCohesiveRejectMarginPeers() {
        val now = 100_000_000L
        val (store, snap, _) = calibrationSettings(
            now,
            peerSpeeds = listOf(8.0, 8.1),
            activeRefSpeed = 10.0,
            activeRefMeasuredAtMs = now - 10 * 60_000L,
            activeRefSource = ActiveRefSource.CONFIRM,
        )
        snap.candidates.values.filter { it.nodeKey != nodeA.uniqueKey() }.forEach { c ->
            c.lastConfirmTriggerCode = DecisionCode.REJECT_MARGIN.name
            c.lastConfirmTriggerAtMs = now - 60_000L
        }
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node -> probeResult(node, 9.5) },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        coord.tick(input(now, connected = true))

        val started = events.first { it["event"] == "active_calibration_started" }
        assertEquals("severe_degradation", started["triggerReason"])
        assertTrue(events.any { it["event"] == "active_calibration_suppressed" })
    }

    @Test
    fun relativeActiveCalibrationFailureBacksOffWithoutTouchingCandidateOrQuarantine() {
        val now = 100_000_000L
        val (store, snap, _) = calibrationSettings(
            now,
            peerSpeeds = listOf(0.8, 0.9),
            activeRefSpeed = 5.0,
            activeRefMeasuredAtMs = now - 3 * 3_600_000L,
            activeRefSource = ActiveRefSource.ROUTINE,
        )
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        var probeCalls = 0
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node ->
                probeCalls++
                probeResult(node, 0.0, complete = false)
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        coord.tick(input(now + 1_000L, connected = true))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(1, probeCalls)
        assertEquals(5.0, saved.activeRefSpeedMbps!!, 1e-9)
        assertEquals(now - 3 * 3_600_000L, saved.activeRefMeasuredAtMs)
        assertEquals(now + 1_000L + 900_000L, saved.activeCalibrationBackoffUntilMs)
        val failed = events.first { it["event"] == "active_calibration_failed" }
        assertEquals("invalid_sample", failed["reason"])
        val active = saved.candidates[nodeA.uniqueKey()]!!
        assertEquals(42.0, active.lastScore, 1e-9)
        assertEquals(1, active.failStreak)
        assertEquals(0L, active.quarantineUntilMs)
        assertTrue(active.validSamples.isEmpty())

        coord.tick(input(now + 2_000L, connected = true))
        assertEquals("within retry backoff no second calibration probe", 1, probeCalls)
    }

    @Test
    fun relativeActiveCalibrationRequiresEnabledFlagManualAutoselectAndBudget() {
        val now = 100_000_000L
        // Disabled flag: no calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            var probes = 0
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node -> probes++; probeResult(node, 9.5) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = false),
            )
            coord.tick(input(now, connected = true))
            assertEquals(0, probes)
        }
        // Manual lock: no calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            store.autoSelect = false
            store.manualKey = nodeA.uniqueKey()
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            var probes = 0
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node -> probes++; probeResult(node, 9.5) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now, connected = true))
            assertEquals(0, probes)
        }
        // Quota budget insufficient: rejected, backed off, node untouched.
        run {
            val store = FakeStore(config(quota = true, budgetMb = 1))
            val allPeers = listOf(relativeNode("peer0"), relativeNode("peer1"))
            val all = listOf(nodeA) + allPeers
            store.pools["s1" to "p"] = CandidatePool(nodes = all)
            val snap = SchedulerSnapshot.create("s1", "p", now).apply {
                state = SchedulerState.PROBING
                activeNodeKey = nodeA.uniqueKey()
                lastFetchStartedAtMs = now
                nextSlotDueAtMs = now + 10 * 3_600_000L
                activeRefSpeedMbps = 5.0
                activeRefMeasuredAtMs = now - 3 * 3_600_000L
                activeRefSource = ActiveRefSource.ROUTINE
                latestFetchedKeys = all.map { it.uniqueKey() }.toMutableList()
                budget = DailyBudgetState(
                    dayKey = "20261227", dayStartWallMs = now, dayStartElapsedMs = now,
                    usedBytes = 1_000_000L, bootId = "boot",
                )
                candidates[nodeA.uniqueKey()] = NodeCandidateState(
                    node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                    lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
                )
                allPeers.forEachIndexed { i, peer ->
                    candidates[peer.uniqueKey()] = freshRelativeCandidate(
                        peer, 0.8 + i * 0.1, nowMs = now - 60_000L,
                    )
                }
            }
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            var probes = 0
            val coord = coordinator(
                store, stateStore, runtime,
                diagnostics = DiagnosticsSink { _, event, fields ->
                    events.add(fields + ("event" to event))
                },
                probeRoutine = { node -> probes++; probeResult(node, 9.5) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now + 1_000L, connected = true))
            assertEquals(0, probes)
            assertTrue(events.any { it["event"] == "active_calibration_rejected" && it["reason"] == "budget" })
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(5.0, saved.activeRefSpeedMbps!!, 1e-9)
            assertEquals(now + 1_000L + 900_000L, saved.activeCalibrationBackoffUntilMs)
            assertEquals(0L, saved.candidates[nodeA.uniqueKey()]!!.quarantineUntilMs)
        }
    }

    @Test
    fun relativeActiveCalibrationSameTickQueuesPendingRoutineRecheck() {
        val now = 100_000_000L
        val (store, snap, _) = calibrationSettings(
            now,
            peerSpeeds = listOf(1.0),
            activeRefSpeed = 5.0,
            activeRefMeasuredAtMs = now - 3 * 3_600_000L,
            activeRefSource = ActiveRefSource.ROUTINE,
        )
        val peerKey = snap.candidates.keys.first { it != nodeA.uniqueKey() }
        snap.pendingRelativeRecheck.add(
            PendingRelativeRecheck(
                nodeKey = peerKey, routineSampleAtMs = now - 5 * 60_000L,
                speedMbps = 1.0, latencyMs = 500L, reason = "ACTIVE_REF_STALE",
                queuedAtMs = now - 60_000L, expiresAtMs = now + 900_000L,
            ),
        )
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node -> probeResult(node, 0.5) },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        coord.tick(input(now + 1_000L, connected = true))

        val saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(0.5, saved.activeRefSpeedMbps!!, 1e-9)
        assertTrue(saved.pendingRelativeRecheck.isEmpty())
        assertTrue(saved.candidates[peerKey]!!.recheckPriority)
        assertEquals(RetestReason.RELATIVE_RECHECK, saved.candidates[peerKey]!!.retestReason)
        assertTrue(events.any { it["event"] == "relative_recheck_queued" })
    }

    @Test
    fun relativeActiveCalibrationSevereTriggerUsesRealRejectMarginRoutineFlow() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val nodeC = relativeNode("C")
        val all = listOf(nodeA, nodeB, nodeC)
        store.pools["s1" to "p"] = CandidatePool(nodes = all)
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            activeRefSpeedMbps = 10.0
            activeRefMeasuredAtMs = now - 10 * 60_000L
            activeRefSource = ActiveRefSource.CONFIRM
            latestFetchedKeys = all.map { it.uniqueKey() }.toMutableList()
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            listOf(nodeB, nodeC).forEach { n ->
                candidates[n.uniqueKey()] = NodeCandidateState(
                    node = n, nodeKey = n.uniqueKey(), source = NodeSource.LEGACY,
                    lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
                )
                screenedPending.add(n.uniqueKey())
                admittedKeys.add(n.uniqueKey())
            }
        }
        val stateStore = MemoryStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val probeNames = java.util.Collections.synchronizedList(ArrayList<String>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node ->
                probeNames.add(node.name)
                when (node.name) {
                    "A" -> probeResult(node, 9.5)
                    "B" -> probeResult(node, 8.0)
                    else -> probeResult(node, 8.1)
                }
            },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = true,
            ),
        )

        coord.tick(input(now + 1_000L, connected = true))
        var saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(DecisionCode.REJECT_MARGIN.name, saved.candidates[nodeB.uniqueKey()]!!.lastConfirmTriggerCode)
        saved.nextSlotDueAtMs = 0L
        stateStore.saveSchedulerSnapshot(saved)

        coord.tick(input(now + 2_000L, connected = true))
        saved = stateStore.snapshots["s1" to "p"]!!
        assertEquals(DecisionCode.REJECT_MARGIN.name, saved.candidates[nodeC.uniqueKey()]!!.lastConfirmTriggerCode)
        saved.nextSlotDueAtMs = 0L
        stateStore.saveSchedulerSnapshot(saved)

        coord.tick(input(now + 3_000L, connected = true))

        assertEquals(listOf("B", "C", "A"), probeNames)
        val started = events.first { it["event"] == "active_calibration_started" }
        assertEquals("severe_degradation", started["triggerReason"])
        assertTrue(events.any { it["event"] == "active_calibration_suppressed" })
    }

    @Test
    fun relativeActiveCalibrationLegacyZeroAgeAndMinimumAgeTriggers() {
        // LEGACY_STALE with fresh peer triggers even when the legacy age is recent.
        run {
            val now = 100_000_000L
            val (store, snap, _) = calibrationSettings(
                now,
                peerSpeeds = listOf(0.8, 0.9),
                activeRefSpeed = 2.0,
                activeRefMeasuredAtMs = now - 1_000L,
                activeRefSource = ActiveRefSource.LEGACY_STALE,
                peerSampleAgeMs = 1_000L,
            )
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            val coord = coordinator(
                store, stateStore, runtime,
                diagnostics = DiagnosticsSink { _, event, fields ->
                    events.add(fields + ("event" to event))
                },
                probeRoutine = { node -> probeResult(node, 1.0) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now, connected = true))
            val started = events.first { it["event"] == "active_calibration_started" }
            assertEquals("legacy_stale", started["triggerReason"])
        }
        // measuredAt <= 0 triggers periodic calibration even without a speed reference.
        run {
            val now = 100_000_000L
            val (store, snap, _) = calibrationSettings(
                now,
                peerSpeeds = listOf(0.8, 0.9),
                activeRefSpeed = 0.0,
                activeRefMeasuredAtMs = 0L,
                activeRefSource = ActiveRefSource.UNKNOWN,
                peerSampleAgeMs = 1_000L,
            )
            snap.activeRefSpeedMbps = null
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            val coord = coordinator(
                store, stateStore, runtime,
                diagnostics = DiagnosticsSink { _, event, fields ->
                    events.add(fields + ("event" to event))
                },
                probeRoutine = { node -> probeResult(node, 0.8) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now, connected = true))
            val started = events.first { it["event"] == "active_calibration_started" }
            assertEquals("periodic", started["triggerReason"])
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertTrue(saved.activeRefSpeedMbps!! in 0.79..0.81)
            assertEquals(ActiveRefSource.CALIBRATION, saved.activeRefSource)
        }
        // activeRef younger than 5 minutes must not trigger severe calibration.
        run {
            val now = 100_000_000L
            val (store, snap, _) = calibrationSettings(
                now,
                peerSpeeds = listOf(0.8, 0.9),
                activeRefSpeed = 10.0,
                activeRefMeasuredAtMs = now - 3 * 60_000L,
                activeRefSource = ActiveRefSource.CONFIRM,
                peerSampleAgeMs = 1 * 60_000L,
            )
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            var probes = 0
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node -> probes++; probeResult(node, 9.5) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now, connected = true))
            assertEquals(0, probes)
        }
        // Severe calibration that measures a real drop (< pre*0.80) does not suppress.
        run {
            val now = 100_000_000L
            val (store, snap, _) = calibrationSettings(
                now,
                peerSpeeds = listOf(0.8, 0.9),
                activeRefSpeed = 10.0,
                activeRefMeasuredAtMs = now - 10 * 60_000L,
                activeRefSource = ActiveRefSource.CONFIRM,
            )
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            val coord = coordinator(
                store, stateStore, runtime,
                diagnostics = DiagnosticsSink { _, event, fields ->
                    events.add(fields + ("event" to event))
                },
                probeRoutine = { node -> probeResult(node, 7.0) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(input(now, connected = true))
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(0L, saved.activeSevereTriggerSuppressedUntilMs)
            assertTrue(events.none { it["event"] == "active_calibration_suppressed" })
            assertTrue(saved.activeRefSpeedMbps!! in 6.9..7.1)
        }
    }

    @Test
    fun relativeActiveCalibrationSkipsForManualRefreshUnhealthyMeteredRoaming() {
        val now = 100_000_000L
        val cases = listOf(
            "manual_refresh" to (input(now, connected = true, manual = true)),
            "unhealthy" to input(now, connected = true).copy(currentHealthy = false),
            "metered" to input(now, connected = true).copy(isMetered = true),
            "roaming" to input(now, connected = true).copy(isRoaming = true),
        )
        for ((name, tickInput) in cases) {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
            var probes = 0
            val coord = coordinator(
                store, stateStore, runtime,
                diagnostics = DiagnosticsSink { _, event, fields ->
                    events.add(fields + ("event" to event))
                },
                prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
                probeRoutine = { node -> probes++; probeResult(node, 9.5) },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            coord.tick(tickInput)
            assertTrue("$name should not calibrate", events.none { it["event"] == "active_calibration_started" })
            assertEquals("$name should not probe calibration", 0, probes)
        }
    }

    @Test
    fun relativeActiveCalibrationGuardsDiscardResultAndStopTick() {
        val now = 100_000_000L
        // Epoch change during calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node ->
                    stateStore.bumpSubscriptionEpoch("s1")
                    probeResult(node, 9.5)
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("subscription_changed", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
            assertEquals(now - 10 * 60_000L, saved.activeRefMeasuredAtMs)
        }
        // Profile change during calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node ->
                    store.profileResolution = ProfileResolution.Resolved("other")
                    probeResult(node, 9.5)
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("profile_mismatch", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
        }
        // Subscription deletion during calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node ->
                    store.config = config().copy(id = "other-sub")
                    probeResult(node, 9.5)
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("subscription_deleted", result.action)
            assertFalse(stateStore.snapshots.containsKey("s1" to "p"))
        }
        // External cancellation during calibration.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            lateinit var coord: SchedulerCoordinator
            coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = { node ->
                    coord.cancelCurrent("test_cancel")
                    probeResult(node, 9.5)
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("cancelled", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
        }
    }

    @Test
    fun relativeActiveCalibrationExceptionPathsStillHonorContextGuards() {
        val now = 100_000_000L
        class Boom : RuntimeException("probe failed")
        // Profile change + probe exception.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = {
                    store.profileResolution = ProfileResolution.Resolved("other")
                    throw Boom()
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("profile_mismatch", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
            assertEquals(0L, saved.activeCalibrationBackoffUntilMs)
        }
        // Epoch change + probe exception.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = {
                    stateStore.bumpSubscriptionEpoch("s1")
                    throw Boom()
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("subscription_changed", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
        }
        // Subscription deletion + probe exception.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            val coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = {
                    store.config = config().copy(id = "other-sub")
                    throw Boom()
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("subscription_deleted", result.action)
            assertFalse(stateStore.snapshots.containsKey("s1" to "p"))
        }
        // Signal cancel + probe exception.
        run {
            val (store, snap, _) = calibrationSettings(now)
            val stateStore = MemoryStateStore()
            stateStore.saveSchedulerSnapshot(snap)
            val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
            lateinit var coord: SchedulerCoordinator
            coord = coordinator(
                store, stateStore, runtime,
                probeRoutine = {
                    coord.cancelCurrent("test_cancel")
                    throw Boom()
                },
                policy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = true),
            )
            val result = coord.tick(input(now, connected = true))
            assertEquals("cancelled", result.action)
            val saved = stateStore.snapshots["s1" to "p"]!!
            assertEquals(10.0, saved.activeRefSpeedMbps!!, 1e-9)
            assertEquals(0L, saved.activeCalibrationBackoffUntilMs)
        }
    }

    @Test
    fun relativePoolRefreshDropsExpiredSamplesAndPoolBuiltKeepsPrivacy() {
        val now = 100_000_000L
        val policy = SchedulerPolicy(relativeTop8Enabled = true)
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val old = relativeNode("old")
        val fresh = relativeNode("fresh")
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            latestFetchedKeys = mutableListOf(old.uniqueKey(), fresh.uniqueKey())
        }
        snapshot.candidates[old.uniqueKey()] = freshRelativeCandidate(
            old, 10.0, sampleCount = 2, nowMs = now - 3 * 3_600_000L,
        )
        snapshot.candidates[fresh.uniqueKey()] = freshRelativeCandidate(fresh, 1.0, sampleCount = 2, nowMs = now)
        store.saveProfilePool("s1", "p", CandidatePool(nodes = listOf(old)))
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, FakeRuntime(),
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            policy = policy,
        )

        val pool = coord.buildPool(snapshot, "s1", "p", now)

        assertEquals(fresh.uniqueKey(), pool.nodes.first().uniqueKey())
        val oldCand = snapshot.candidates[old.uniqueKey()]!!
        assertEquals(0.0, oldCand.rankingSpeedMbps, 1e-9)
        assertEquals(0, oldCand.rankingSampleCount)
        val poolBuilt = events.first { it["event"] == "pool_built" }
        assertFalse(poolBuilt.containsKey("poolKeys"))
        assertTrue(poolBuilt.containsKey("poolNodeIds"))
        val rawKeys = (poolBuilt["poolNodeIds"] as List<*>).joinToString(" ")
        assertFalse(rawKeys.contains(old.uniqueKey()))
        assertFalse(rawKeys.contains("server="))
        assertFalse(rawKeys.contains("uuid="))
    }

    @Test
    fun relativeConfirmFailureEmitsConfirmAttemptAndRejectedDiagnostics() {
        val now = 100_000_000L
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime().apply { connected = true; currentKey = nodeA.uniqueKey() }
        store.pools["s1" to "p"] = CandidatePool(nodes = listOf(nodeA, nodeB))
        val snap = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            lastFetchStartedAtMs = now
            nextSlotDueAtMs = 0L
            activeRefSpeedMbps = 0.5
            activeRefMeasuredAtMs = now - 1_000L
            activeRefSource = ActiveRefSource.CONFIRM
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.ACTIVE,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            candidates[nodeB.uniqueKey()] = NodeCandidateState(
                node = nodeB, nodeKey = nodeB.uniqueKey(), source = NodeSource.LEGACY,
                lastDecisionAtMs = now - 1_000L, lastTestedAtMs = now - 1_000L,
            )
            screenedPending.add(nodeB.uniqueKey())
            admittedKeys.add(nodeB.uniqueKey())
        }
        stateStore.saveSchedulerSnapshot(snap)
        val events = java.util.Collections.synchronizedList(ArrayList<Map<String, Any?>>())
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields ->
                events.add(fields + ("event" to event))
            },
            prefsProvider = { RefreshPreferences(autoSelect = true, refreshIntervalMinutes = 1440) },
            probeRoutine = { node -> probeResult(node, 0.8) },
            probeConfirm = { node -> probeResult(node, 0.0, complete = false) },
            policy = SchedulerPolicy(relativeTop8Enabled = true),
        )

        coord.tick(input(now + 1_000L, connected = true))

        assertTrue(events.any { it["event"] == "confirm_attempt" })
        val rejected = events.first { it["event"] == "confirm_rejected" }
        assertTrue((rejected["attempts"] as Int) >= 1)
        assertTrue(rejected.containsKey("reason"))
        assertTrue(rejected.containsKey("budgetBytes"))
        assertTrue(rejected.containsKey("retestAtMs"))
    }

    @Test
    fun relativeFetchPrunesOutOfScopePendingAndReportsQueueAdmittedScopeDiagnostics() {
        val now = 100_000_000L
        val stale = ProxyNode(
            name = "STALE", type = "vless", server = "stale.example.com", port = 443,
            uuid = "u", tls = true, network = "ws", wsPath = "/ws",
        )
        val staleKey = stale.uniqueKey()
        val store = FakeStore(config())
        val stateStore = MemoryStateStore()
        val runtime = FakeRuntime()
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            activeNodeKey = nodeA.uniqueKey()
            latestFetchedKeys = mutableListOf(nodeA.uniqueKey())
            candidates[nodeA.uniqueKey()] = NodeCandidateState(
                node = nodeA, nodeKey = nodeA.uniqueKey(), source = NodeSource.FRESH,
            )
            candidates[staleKey] = NodeCandidateState(
                node = stale,
                nodeKey = staleKey,
                source = NodeSource.LEGACY,
                admittedInCycle = true,
                lastScreenedAtMs = 900L,
            )
            screenedPending.add(staleKey)
            admittedKeys.add(staleKey)
        }
        stateStore.snapshots["s1" to "p"] = snapshot
        val events = ArrayList<Pair<String, Map<String, Any?>>>()
        val coord = coordinator(
            store, stateStore, runtime,
            diagnostics = DiagnosticsSink { _, event, fields -> events.add(event to fields) },
            policy = SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = false,
            ),
        )

        coord.tick(input(now, connected = true))

        val admittedEvent = events.first { it.first == "queue_admitted" }.second
        assertEquals(2, admittedEvent["candidateScopeSize"])
        assertEquals(1, admittedEvent["inScopePending"])
        assertEquals(1, admittedEvent["inScopeAdmitted"])
        assertEquals(true, admittedEvent["admittedInScope"])
        assertEquals(1, admittedEvent["droppedOutOfScopePending"])
        assertEquals(1, admittedEvent["droppedOutOfScopeAdmitted"])
        assertFalse(staleKey in snapshot.screenedPending)
        assertFalse(staleKey in snapshot.admittedKeys)
        assertFalse(snapshot.candidates[staleKey]!!.admittedInCycle)
    }

    @Test
    fun relativeTop8FlagOffKeepsLegacyPoolAdmission() {
        val now = 10_000_000L
        val candidateNode = relativeNode("legacy-only")
        val snapshot = SchedulerSnapshot.create("s1", "p", now).apply {
            state = SchedulerState.PROBING
            latestFetchedKeys = mutableListOf(candidateNode.uniqueKey())
        }
        snapshot.candidates[candidateNode.uniqueKey()] = freshRelativeCandidate(candidateNode, 2.0, nowMs = now).apply {
            lastEligible = false
            routineEligible = false
            confirmEligible = false
            provisional = false
            lastDecisionAtMs = now - 50L
        }
        val relative = coordinator(FakeStore(config()), MemoryStateStore(), FakeRuntime(),
            policy = SchedulerPolicy(relativeTop8Enabled = true))
        val legacy = coordinator(FakeStore(config()), MemoryStateStore(), FakeRuntime(),
            policy = SchedulerPolicy(relativeTop8Enabled = false))
        assertTrue(relative.buildPool(snapshot, "s1", "p", now).nodes.any { it.uniqueKey() == candidateNode.uniqueKey() })
        assertFalse(legacy.buildPool(snapshot, "s1", "p", now).nodes.any { it.uniqueKey() == candidateNode.uniqueKey() })
    }
}
