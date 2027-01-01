package com.vapk.tv.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.subscription.NodeCatalogSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppRepositoryTest {
    private lateinit var dir: File
    private lateinit var prefs: FakeSharedPreferences
    private val pidA = "a000000000000001"
    private val pidB = "b000000000000002"
    private val pidC = "c000000000000003"
    private val sub = "sub-test"

    private class FakeSharedPreferences : SharedPreferences {
        val data = LinkedHashMap<String, Any?>()
        var applyCount = 0

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                apply { if (key != null) { if (value == null) data.remove(key) else data[key] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { if (key != null) { if (values == null) data.remove(key) else data[key] = values.toSet() } }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                apply { if (key != null) data[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                apply { if (key != null) data[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                apply { if (key != null) data[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                apply { if (key != null) data[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) data.remove(key) }
            override fun clear(): SharedPreferences.Editor = apply { data.clear() }
            override fun commit(): Boolean = true.also { applyCount++ }
            override fun apply() { applyCount++ }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeContext(private val files: File, private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private fun node(server: String, name: String = server) = ProxyNode(
        name = name,
        type = "vless",
        server = server,
        port = 443,
        uuid = "u",
    )

    private fun score(node: ProxyNode, eligible: Boolean = true) = NodeScoreRecord(
        nodeKey = node.uniqueKey(),
        nodeName = node.name,
        speedMbps = 20.0,
        latencyMs = 100,
        successRate = 1.0,
        score = 50.0,
        label = "BA",
        speedGrade = "B",
        latencyGrade = "A",
        eligible = eligible,
        reason = "ok",
        timestamp = 10L,
        stable = true,
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("vapk-app-repo-test").toFile()
        prefs = FakeSharedPreferences()
        AppRepository.init(FakeContext(dir, prefs))
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun profilesAreIsolatedAndSeedPrefersNewestOtherProfile() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        val poolA = CandidatePool(nodes = listOf(nodeA))
        val poolB = CandidatePool(nodes = listOf(nodeB))
        val scoresA = listOf(score(nodeA))
        val scoresB = listOf(score(nodeB, eligible = false))

        AppRepository.saveProfilePool(sub, pidA, poolA)
        AppRepository.saveProfileScores(sub, pidA, scoresA)
        AppRepository.setProfileLastUpdate(sub, pidA, 100L)
        AppRepository.saveProfilePool(sub, pidB, poolB)
        AppRepository.saveProfileScores(sub, pidB, scoresB)
        AppRepository.setProfileLastUpdate(sub, pidB, 200L)

        assertTrue(File(dir, "profiles/$sub/pool_$pidA.json").isFile)
        assertTrue(File(dir, "profiles/$sub/pool_$pidB.json").isFile)
        assertEquals(poolA, AppRepository.loadProfilePool(sub, pidA))
        assertEquals(poolB, AppRepository.loadProfilePool(sub, pidB))
        assertEquals(scoresA, AppRepository.loadProfileScores(sub, pidA))
        assertEquals(scoresB, AppRepository.loadProfileScores(sub, pidB))
        assertEquals(100L, AppRepository.getProfileLastUpdate(sub, pidA))
        assertEquals(200L, AppRepository.getProfileLastUpdate(sub, pidB))
        assertNull(AppRepository.loadProfilePool(sub, pidC))

        val seed = AppRepository.loadSeedSnapshot(sub, pidC)
        assertNotNull(seed)
        assertEquals(pidB, seed!!.sourceProfileId)
        assertEquals("other_profile", seed.sourceType)
        assertEquals(poolB, seed.pool)
        assertEquals(scoresB, seed.scores)
        val seedExcludingB = AppRepository.loadSeedSnapshot(sub, pidB)
        assertEquals(pidA, seedExcludingB!!.sourceProfileId)
    }

    @Test
    fun legacyPoolAndPrefsActAsSeedFallbackAndCatalogRoundTrips() {
        val legacyNode = node("legacy.example.com")
        File(dir, "pool_$sub.json").writeText(
            JSONObject().put(
                "nodes",
                JSONArray().put(
                    JSONObject()
                        .put("name", legacyNode.name)
                        .put("type", legacyNode.type)
                        .put("server", legacyNode.server)
                        .put("port", legacyNode.port)
                        .put("uuid", legacyNode.uuid),
                ),
            ).toString(),
        )
        val legacyScore = score(legacyNode)
        prefs.edit()
            .putString(
                "scores_$sub",
                JSONArray().put(
                    JSONObject()
                        .put("nodeKey", legacyScore.nodeKey)
                        .put("nodeName", legacyScore.nodeName)
                        .put("speedMbps", legacyScore.speedMbps)
                        .put("latencyMs", legacyScore.latencyMs)
                        .put("successRate", legacyScore.successRate)
                        .put("score", legacyScore.score)
                        .put("label", legacyScore.label)
                        .put("speedGrade", legacyScore.speedGrade)
                        .put("latencyGrade", legacyScore.latencyGrade)
                        .put("eligible", legacyScore.eligible)
                        .put("reason", legacyScore.reason)
                        .put("timestamp", legacyScore.timestamp)
                        .put("stable", legacyScore.stable),
                ).toString(),
            )
            .putLong("last_update_$sub", 77L)
            .apply()

        val legacySeed = AppRepository.loadSeedSnapshot(sub, pidA)
        assertNotNull(legacySeed)
        assertEquals("legacy", legacySeed!!.sourceType)
        assertNull(legacySeed.sourceProfileId)
        assertEquals(legacyNode.uniqueKey(), legacySeed.pool.nodes.single().uniqueKey())
        assertEquals(legacyScore, legacySeed.scores.single())
        assertEquals(77L, legacySeed.lastUpdatedAt)

        val group = ProxyGroup(name = "G", type = "select", proxies = listOf(legacyNode.name))
        val rule = RoutingRule.parse("MATCH,DIRECT")!!
        val catalog = NodeCatalogSnapshot(listOf(legacyNode), listOf(group), listOf(rule))
        AppRepository.saveNodeCatalog(sub, catalog)
        val loaded = AppRepository.loadNodeCatalog(sub)
        assertEquals(1, loaded.nodes.size)
        assertEquals(listOf(group), loaded.groups)
        assertEquals(listOf(rule), loaded.rules)

        // Corrupt profile/catalog files degrade safely.
        File(dir, "profiles/$sub/pool_$pidC.json").apply { parentFile?.mkdirs(); writeText("bad") }
        File(dir, "profiles/$sub/catalog.json").writeText("bad")
        assertNull(AppRepository.loadProfilePool(sub, pidC))
        assertTrue(AppRepository.loadNodeCatalog(sub).nodes.isEmpty())
    }

    @Test
    fun demoteOnlyAffectsRequestedProfile() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        val pool = CandidatePool(nodes = listOf(nodeA, nodeB))
        val scores = listOf(score(nodeA), score(nodeB))
        val catalog = NodeCatalogSnapshot(nodes = listOf(nodeA, nodeB))
        AppRepository.saveNodeCatalog(sub, catalog)
        listOf(pidA, pidB).forEach { pid ->
            AppRepository.saveProfilePool(sub, pid, pool)
            AppRepository.saveProfileScores(sub, pid, scores)
        }

        AppRepository.demoteNodes(sub, pidA, setOf(nodeA.uniqueKey()))

        assertEquals(catalog.nodes.map { it.uniqueKey() }, AppRepository.loadNodeCatalog(sub).nodes.map { it.uniqueKey() })

        assertEquals(listOf(nodeB.uniqueKey()), AppRepository.loadProfilePool(sub, pidA)!!.nodes.map { it.uniqueKey() })
        val aScores = AppRepository.loadProfileScores(sub, pidA)
        assertFalse(aScores.first { it.nodeKey == nodeA.uniqueKey() }.eligible)
        assertTrue(aScores.first { it.nodeKey == nodeB.uniqueKey() }.eligible)
        assertEquals(pool, AppRepository.loadProfilePool(sub, pidB))
        assertEquals(scores, AppRepository.loadProfileScores(sub, pidB))
    }

    @Test
    fun pruneKeepsTwelveProfilesAndRemovesExpiredFilesAndKeys() {
        val pids = (1..14).map { it.toString(16).padStart(16, '0') }
        pids.forEachIndexed { index, pid ->
            AppRepository.setProfileLastUpdate(sub, pid, index.toLong() + 1L)
            AppRepository.saveProfilePool(sub, pid, CandidatePool(nodes = listOf(node("n$index.example.com"))))
            AppRepository.saveProfileScores(sub, pid, listOf(score(node("n$index.example.com"))))
        }
        val remaining = File(dir, "profiles/$sub").listFiles().orEmpty()
            .filter { it.name.startsWith("pool_") && it.name.endsWith(".json") }
            .map { it.name.removePrefix("pool_").removeSuffix(".json") }
        assertEquals(12, remaining.size)
        assertTrue(pids.takeLast(12).all { it in remaining })
        assertFalse(pids.first() in remaining)
        assertNull(AppRepository.getProfileLastUpdate(sub, pids.first()))
        assertNull(prefs.data["scores_${sub}_${pids.first()}"])
        assertNull(prefs.data["scores_${sub}_${pids[1]}"])
        assertTrue(prefs.data.containsKey("scores_${sub}_${pids[2]}"))
    }

    @Test
    fun emptyMarkerDoesNotFallBackToSeedAndClearProfileRemovesSnapshot() {
        val defaultId = com.vapk.core.profile.NetworkProfile.DEFAULT_PROFILE_ID
        val nodeA = node("a.example.com")
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.setProfileLastUpdate(sub, pidA, 100L)
        AppRepository.saveProfilePool(sub, defaultId, CandidatePool(nodes = emptyList()))
        AppRepository.setProfileLastUpdate(sub, defaultId, 50L)

        val effective = AppRepository.loadEffectivePool(sub)
        assertNotNull(effective)
        assertTrue(effective!!.nodes.isEmpty())

        prefs.edit().putString("scores_${sub}_$pidA", "[]").apply()
        AppRepository.clearProfile(sub, pidA)
        assertNull(AppRepository.loadProfilePool(sub, pidA))
        assertNull(AppRepository.getProfileLastUpdate(sub, pidA))
        assertEquals(emptyList<NodeScoreRecord>(), AppRepository.loadProfileScores(sub, pidA))
        assertFalse(File(dir, "profiles/$sub/pool_$pidA.json").exists())
    }

    @Test
    fun seedSkipsEmptyAndCorruptProfilesAndOrdersByTimestampThenKey() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        // Empty marker and corrupt file must be ignored.
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = emptyList()))
        AppRepository.setProfileLastUpdate(sub, pidA, 999L)
        File(dir, "profiles/$sub/pool_$pidB.json").apply { parentFile?.mkdirs(); writeText("corrupt") }
        AppRepository.setProfileLastUpdate(sub, pidB, 999L)
        assertNull(AppRepository.loadSeedSnapshot(sub, pidC))

        // Legacy seed participates; a newer profile wins, same timestamp tie-breaks by key.
        File(dir, "pool_$sub.json").writeText(
            JSONObject().put(
                "nodes",
                JSONArray().put(
                    JSONObject()
                        .put("name", nodeB.name)
                        .put("type", nodeB.type)
                        .put("server", nodeB.server)
                        .put("port", nodeB.port)
                        .put("uuid", nodeB.uuid),
                ),
            ).toString(),
        )
        prefs.edit().putLong("last_update_$sub", 200L).apply()
        val legacySeed = AppRepository.loadSeedSnapshot(sub, pidC)
        assertEquals("legacy", legacySeed!!.sourceType)

        AppRepository.saveProfilePool(sub, pidC, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.setProfileLastUpdate(sub, pidC, 200L)
        val tied = AppRepository.loadSeedSnapshot(sub, "dddddddddddddddd")
        assertEquals(pidC, tied!!.sourceProfileId)
        assertTrue(tied.scores.isEmpty())

        AppRepository.saveProfilePool(sub, pidC, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.setProfileLastUpdate(sub, pidC, 300L)
        assertEquals(pidC, AppRepository.loadSeedSnapshot(sub, "dddddddddddddddd")!!.sourceProfileId)
    }

    @Test
    fun deleteSubscriptionCleansExactProfileDataAndPreservesOtherState() {
        val nodeA = node("a.example.com")
        prefs.edit().putString("active_subscription", "other-sub").apply()
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        AppRepository.setProfileLastUpdate(sub, pidA, 123L)
        AppRepository.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        AppRepository.setManualNodeKey(sub, nodeA.uniqueKey())
        AppRepository.setLastGoodNodeKey(sub, nodeA.uniqueKey())
        AppRepository.addTestBytesUsedToday(sub, 42L)
        File(dir, "pool_$sub.json").writeText("{}")
        // Another subscription sharing the same prefix must survive.
        AppRepository.setManualNodeKey("sub-test-2", "keep-key")
        AppRepository.setProfileLastUpdate("sub-test-2", pidA, 55L)

        AppRepository.deleteSubscription(sub)

        assertEquals("other-sub", AppRepository.getActiveSubscriptionId())
        assertFalse(File(dir, "profiles/$sub").exists())
        assertFalse(File(dir, "pool_$sub.json").exists())
        assertNull(AppRepository.getProfileLastUpdate(sub, pidA))
        assertNull(AppRepository.getManualNodeKey(sub))
        assertNull(AppRepository.getLastGoodNodeKey(sub))
        assertEquals(0L, AppRepository.getTestBytesUsedToday(sub))
        assertNull(AppRepository.getManualNodeKey("sub-test-2"))
        assertEquals("keep-key", AppRepository.getAutoSelectedNodeKey("sub-test-2"))
        assertEquals(55L, AppRepository.getProfileLastUpdate("sub-test-2", pidA))

        AppRepository.setActiveSubscriptionId(sub)
        AppRepository.deleteSubscription(sub)
        assertNull(AppRepository.getActiveSubscriptionId())
    }

    @Test
    fun deleteTombstoneBlocksLateSchedulerSnapshotAndResetClearsSources() {
        val nodeA = node("a.example.com")
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        AppRepository.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        val snap = com.vapk.core.scheduler.SchedulerSnapshot.create(sub, pidA, 10L)
        val stateStore = AppRepository.schedulerStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        assertTrue(File(dir, "profiles/$sub/scheduler_$pidA.json").isFile)

        AppRepository.resetSubscriptionSources(sub)
        assertFalse(File(dir, "profiles/$sub").exists())
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))

        AppRepository.deleteSubscription(sub)
        assertTrue(stateStore.isSubscriptionTombstoned(sub))
        stateStore.saveSchedulerSnapshot(snap)
        AppRepository.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        AppRepository.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        AppRepository.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        assertFalse("late writes must not recreate deleted subscription dir", File(dir, "profiles/$sub").exists())
    }

    @Test
    fun legacyManualKeyMigratesToAutoSelectedAndManualLockIsSeparate() {
        AppRepository.setManualNodeKey(sub, "legacy-auto-key")
        assertNull(AppRepository.getManualNodeKey(sub))
        assertEquals("legacy-auto-key", AppRepository.getAutoSelectedNodeKey(sub))
        assertFalse(prefs.data.keys.contains("manual_node_$sub"))

        val prefsNow = AppRepository.loadPreferences()
        AppRepository.savePreferences(prefsNow.copy(autoSelect = false))
        AppRepository.setManualNodeKey(sub, "manual-lock-key")
        assertEquals("manual-lock-key", AppRepository.getManualNodeKey(sub))
        assertEquals("legacy-auto-key", AppRepository.getAutoSelectedNodeKey(sub))
    }

    @Test
    fun relativeTop8AndAutoCalibrationAreDirectEvolutionDefaults() {
        val defaults = AppRepository.loadPreferences()
        assertFalse(defaults.diagnosticsEnabled)
        assertFalse(defaults.diagnosticsDeepEnabled)
        assertFalse(defaults.allowActiveCalibration)
        assertTrue(defaults.relativeTop8Enabled)
        assertTrue(defaults.activeAutoCalibrationEnabled)

        // Older builds persisted the grey-release false values; direct evolution ignores them.
        AppRepository.savePreferences(
            defaults.copy(
                diagnosticsEnabled = true,
                diagnosticsDeepEnabled = true,
                allowActiveCalibration = true,
                relativeTop8Enabled = false,
                activeAutoCalibrationEnabled = false,
            ),
        )
        val loaded = AppRepository.loadPreferences()
        assertTrue(loaded.diagnosticsEnabled)
        assertTrue(loaded.diagnosticsDeepEnabled)
        assertFalse(loaded.allowActiveCalibration)
        assertTrue(loaded.relativeTop8Enabled)
        assertTrue(loaded.activeAutoCalibrationEnabled)
    }

    @Test
    fun legacyDirectEvolutionPreferencesAreWrittenBackOnce() {
        val legacy = JSONObject()
            .put("autoStart", false)
            .put("refreshIntervalMinutes", 120)
            .put("testConcurrency", 1)
            .put("diagnosticsEnabled", true)
            .put("allowActiveCalibration", false)
            .put("relativeTop8Enabled", false)
            .put("activeAutoCalibrationEnabled", false)
        prefs.edit().putString("app_preferences", legacy.toString()).apply()
        assertFalse(prefs.getBoolean(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, false))

        val loaded = AppRepository.loadPreferences()
        assertFalse(loaded.allowActiveCalibration)
        assertTrue(loaded.relativeTop8Enabled)
        assertTrue(loaded.activeAutoCalibrationEnabled)
        assertTrue(loaded.diagnosticsEnabled)
        assertTrue(loaded.autoStart)
        assertEquals(60, loaded.refreshIntervalMinutes)
        assertEquals(3, loaded.testConcurrency)

        assertTrue(prefs.getBoolean(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, false))
        val persisted = JSONObject(prefs.getString("app_preferences", null)!!)
        assertFalse(persisted.getBoolean("allowActiveCalibration"))
        assertTrue(persisted.getBoolean("relativeTop8Enabled"))
        assertTrue(persisted.getBoolean("activeAutoCalibrationEnabled"))
        assertTrue(persisted.getBoolean("diagnosticsEnabled"))
        assertEquals(60, persisted.getInt("refreshIntervalMinutes"))
        assertEquals(3, persisted.getInt("testConcurrency"))

        val rawAfterMigration = prefs.getString("app_preferences", null)
        val editsAfterMigration = prefs.applyCount
        val again = AppRepository.loadPreferences()
        assertFalse(again.allowActiveCalibration)
        assertTrue(again.relativeTop8Enabled)
        assertTrue(again.activeAutoCalibrationEnabled)
        assertEquals(rawAfterMigration, prefs.getString("app_preferences", null))
        assertEquals(editsAfterMigration, prefs.applyCount)
    }
    @Test
    fun directDomainPreferencesRoundTripAndNormalize() {
        val defaults = AppRepository.loadPreferences()
        assertEquals("", defaults.directDomains)
        assertEquals("223.5.5.5", defaults.directDnsServer)

        AppRepository.savePreferences(
            defaults.copy(
                directDomains = "xiang1tech.com\n*.mail.example.com, full:api.example.com\nbad/path",
                directDnsServer = "192.168.1.1",
            ),
        )
        val loaded = AppRepository.loadPreferences()
        assertEquals("xiang1tech.com\nmail.example.com\nfull:api.example.com", loaded.directDomains)
        assertEquals("192.168.1.1", loaded.directDnsServer)

        AppRepository.savePreferences(loaded.copy(directDnsServer = "not-an-ip"))
        assertEquals("223.5.5.5", AppRepository.loadPreferences().directDnsServer)
    }

    @Test
    fun vpnBypassPackagesDefaultToRecommendedAndRoundTrip() {
        val defaults = AppRepository.loadPreferences()
        assertEquals(VpnAppMode.ALL_APPS_EXCEPT_BYPASS, defaults.vpnAppMode)
        assertEquals(VpnBypassRules.RECOMMENDED_PACKAGES, defaults.vpnBypassPackages)
        assertTrue(defaults.vpnProxyPackages.isEmpty())
        assertTrue("com.dangbei.screencast" in defaults.vpnBypassPackages)

        AppRepository.savePreferences(
            defaults.copy(
                vpnBypassPackages = listOf(
                    "com.dangbei.screencast",
                    " app.orchard.tv ",
                    "com.dangbei.screencast",
                    "bad/package",
                ),
            ),
        )
        val loaded = AppRepository.loadPreferences()
        assertEquals(listOf("com.dangbei.screencast", "app.orchard.tv"), loaded.vpnBypassPackages)

        // Explicit empty selection survives reload instead of falling back to the preset.
        AppRepository.savePreferences(loaded.copy(vpnBypassPackages = emptyList()))
        assertTrue(AppRepository.loadPreferences().vpnBypassPackages.isEmpty())
    }

    @Test
    fun vpnAppModeOnlySelectedAndProxyPackagesRoundTrip() {
        val defaults = AppRepository.loadPreferences()
        AppRepository.savePreferences(
            defaults.copy(
                vpnAppMode = VpnAppMode.ONLY_SELECTED,
                vpnProxyPackages = listOf(" org.smarttube.stable ", "org.smarttube.stable", "bad/pkg"),
            ),
        )
        val loaded = AppRepository.loadPreferences()
        assertEquals(VpnAppMode.ONLY_SELECTED, loaded.vpnAppMode)
        assertEquals(listOf("org.smarttube.stable"), loaded.vpnProxyPackages)
        // The bypass list is preserved independently while the mode is switched.
        assertEquals(defaults.vpnBypassPackages, loaded.vpnBypassPackages)

        AppRepository.savePreferences(loaded.copy(vpnAppMode = VpnAppMode.ALL_APPS_EXCEPT_BYPASS))
        assertEquals(
            VpnAppMode.ALL_APPS_EXCEPT_BYPASS,
            AppRepository.loadPreferences().vpnAppMode,
        )
    }

    @Test
    fun legacyPreferencesWithoutBypassFieldReceiveRecommendedList() {
        val legacy = JSONObject()
            .put("autoStart", true)
            .put("autoConnect", true)
            .put("autoSelect", true)
        prefs.edit().putString("app_preferences", legacy.toString()).apply()

        val loaded = AppRepository.loadPreferences()
        assertEquals(VpnAppMode.ALL_APPS_EXCEPT_BYPASS, loaded.vpnAppMode)
        assertEquals(VpnBypassRules.RECOMMENDED_PACKAGES, loaded.vpnBypassPackages)
        assertTrue(loaded.vpnProxyPackages.isEmpty())
    }

}
