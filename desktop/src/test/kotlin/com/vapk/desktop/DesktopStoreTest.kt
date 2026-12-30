package com.vapk.desktop

import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.subscription.NodeCatalogSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class DesktopStoreTest {
    private lateinit var dir: File
    private val pidA = "a000000000000001"
    private val pidB = "b000000000000002"
    private val pidC = "c000000000000003"
    private val sub = "sub-test"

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
        dir = Files.createTempDirectory("vapk-desktop-store-test").toFile()
        DesktopStore.init(dir)
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun profilesKeepIndependentPoolScoresAndLastUpdate() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        val poolA = CandidatePool(nodes = listOf(nodeA))
        val poolB = CandidatePool(nodes = listOf(nodeB))
        val scoresA = listOf(score(nodeA, eligible = true))
        val scoresB = listOf(score(nodeB, eligible = false))

        DesktopStore.saveProfilePool(sub, pidA, poolA)
        DesktopStore.saveProfileScores(sub, pidA, scoresA)
        DesktopStore.setProfileLastUpdate(sub, pidA, 100L)
        DesktopStore.saveProfilePool(sub, pidB, poolB)
        DesktopStore.saveProfileScores(sub, pidB, scoresB)
        DesktopStore.setProfileLastUpdate(sub, pidB, 200L)

        assertEquals(poolA, DesktopStore.loadProfilePool(sub, pidA))
        assertEquals(poolB, DesktopStore.loadProfilePool(sub, pidB))
        assertEquals(scoresA, DesktopStore.loadProfileScores(sub, pidA))
        assertEquals(scoresB, DesktopStore.loadProfileScores(sub, pidB))
        assertEquals(100L, DesktopStore.getProfileLastUpdate(sub, pidA))
        assertEquals(200L, DesktopStore.getProfileLastUpdate(sub, pidB))
        assertNull(DesktopStore.loadProfilePool(sub, pidC))

        // Seed prefers the most recently updated other profile and carries its scores.
        val seed = DesktopStore.loadSeedSnapshot(sub, pidC)
        assertNotNull(seed)
        assertEquals(pidB, seed!!.sourceProfileId)
        assertEquals("other_profile", seed.sourceType)
        assertEquals(poolB, seed.pool)
        assertEquals(scoresB, seed.scores)
        assertEquals(200L, seed.lastUpdatedAt)

        val seedExcludingNewest = DesktopStore.loadSeedSnapshot(sub, pidB)
        assertEquals(pidA, seedExcludingNewest!!.sourceProfileId)
        assertEquals(poolA, seedExcludingNewest.pool)
    }

    @Test
    fun legacyPoolAndScoresActAsReadOnlySeedFallback() {
        val legacyNode = node("legacy.example.com")
        val legacyPoolFile = File(dir, "pool_$sub.bin")
        val profilePool = File(dir, "profiles/$sub/pool_$pidC.bin")
        DesktopStore.saveProfilePool(sub, pidC, CandidatePool(nodes = listOf(legacyNode)))
        profilePool.parentFile?.mkdirs()
        profilePool.copyTo(legacyPoolFile, overwrite = true)
        profilePool.delete()
        File(dir, "profiles/$sub/scores_$pidC.bin").delete()

        // Legacy scores binary has no header (old format).
        val legacyScore = score(legacyNode)
        DataOutputStream(FileOutputStream(File(dir, "scores_$sub.bin"))).use { out ->
            out.writeInt(1)
            out.writeUTF(legacyScore.nodeKey)
            out.writeUTF(legacyScore.nodeName)
            out.writeDouble(legacyScore.speedMbps)
            out.writeLong(legacyScore.latencyMs)
            out.writeDouble(legacyScore.successRate)
            out.writeDouble(legacyScore.score)
            out.writeUTF(legacyScore.label)
            out.writeUTF(legacyScore.speedGrade)
            out.writeUTF(legacyScore.latencyGrade)
            out.writeBoolean(legacyScore.eligible)
            out.writeUTF(legacyScore.reason)
            out.writeLong(legacyScore.timestamp)
            out.writeBoolean(legacyScore.stable)
        }

        val seed = DesktopStore.loadSeedSnapshot(sub, pidA)
        assertNotNull(seed)
        assertEquals("legacy", seed!!.sourceType)
        assertNull(seed.sourceProfileId)
        assertEquals(legacyNode.uniqueKey(), seed.pool.nodes.single().uniqueKey())
        assertEquals(legacyScore, seed.scores.single())
    }

    @Test
    fun catalogRoundTripPreservesGroupsAndRules() {
        val nodeA = node("a.example.com")
        val group = ProxyGroup(name = "G", type = "select", proxies = listOf(nodeA.name))
        val rule = RoutingRule.parse("MATCH,DIRECT")!!
        val snapshot = NodeCatalogSnapshot(nodes = listOf(nodeA), groups = listOf(group), rules = listOf(rule))
        DesktopStore.saveNodeCatalog(sub, snapshot)
        val loaded = DesktopStore.loadNodeCatalog(sub)
        assertEquals(1, loaded.nodes.size)
        assertEquals(listOf(group), loaded.groups)
        assertEquals(listOf(rule), loaded.rules)
    }

    @Test
    fun corruptProfileAndCatalogFilesAreIgnored() {
        val profileDir = File(dir, "profiles/$sub")
        profileDir.mkdirs()
        File(profileDir, "pool_$pidA.bin").writeText("not-a-pool")
        File(profileDir, "scores_$pidA.bin").writeText("not-scores")
        File(profileDir, "catalog.bin").writeText("not-catalog")

        assertNull(DesktopStore.loadProfilePool(sub, pidA))
        assertEquals(emptyList<NodeScoreRecord>(), DesktopStore.loadProfileScores(sub, pidA))
        assertTrue(DesktopStore.loadNodeCatalog(sub).nodes.isEmpty())
        assertNull(DesktopStore.loadSeedSnapshot(sub, pidB))
    }

    @Test
    fun pruneKeepsAtMostTwelveProfilesByLastUpdate() {
        val pids = (1..14).map { it.toString(16).padStart(16, '0') }
        pids.forEachIndexed { index, pid ->
            DesktopStore.setProfileLastUpdate(sub, pid, index.toLong() + 1L)
            DesktopStore.saveProfilePool(sub, pid, CandidatePool(nodes = listOf(node("n$index.example.com"))))
            DesktopStore.saveProfileScores(sub, pid, emptyList())
        }
        val dirProfiles = File(dir, "profiles/$sub")
        val remaining = dirProfiles.listFiles().orEmpty()
            .filter { it.name.startsWith("pool_") && it.name.endsWith(".bin") }
            .map { it.name.removePrefix("pool_").removeSuffix(".bin") }
        assertEquals(NetworkProfile.MAX_PROFILES, remaining.size)
        assertFalse(pidA in remaining)
        assertTrue(pids.takeLast(NetworkProfile.MAX_PROFILES).all { it in remaining })
        assertNull(DesktopStore.getProfileLastUpdate(sub, pids.first()))
    }

    @Test
    fun pruneProtectsCurrentProfileEvenWhenItIsOldest() {
        val pids = (1..13).map { it.toString(16).padStart(16, '0') }
        val profileDir = File(dir, "profiles/$sub")
        DesktopStore.saveProfilePool(sub, pids[0], CandidatePool(nodes = listOf(node("base.example.com"))))
        pids.drop(1).forEach { pid ->
            File(profileDir, "pool_${pids[0]}.bin").copyTo(File(profileDir, "pool_$pid.bin"), overwrite = true)
            DesktopStore.saveProfileScores(sub, pid, emptyList())
        }
        pids.forEachIndexed { index, pid -> DesktopStore.setProfileLastUpdate(sub, pid, index.toLong() + 1L) }

        DesktopStore.pruneProfiles(sub, pids[0])

        assertTrue(File(profileDir, "pool_${pids[0]}.bin").isFile)
        assertFalse(File(profileDir, "pool_${pids[1]}.bin").isFile)
        assertTrue(pids.drop(2).all { File(profileDir, "pool_$it.bin").isFile })
        assertNull(DesktopStore.getProfileLastUpdate(sub, pids[1]))
    }

    @Test
    fun pruneHonorsExtraProtectedWithinLimit() {
        val pids = (1..13).map { it.toString(16).padStart(16, '0') }
        val profileDir = File(dir, "profiles/$sub")
        DesktopStore.saveProfilePool(sub, pids[0], CandidatePool(nodes = listOf(node("base2.example.com"))))
        pids.drop(1).forEach { pid ->
            File(profileDir, "pool_${pids[0]}.bin").copyTo(File(profileDir, "pool_$pid.bin"), overwrite = true)
        }
        pids.forEachIndexed { index, pid -> DesktopStore.setProfileLastUpdate(sub, pid, index.toLong() + 1L) }

        DesktopStore.pruneProfiles(sub, pids[12], extraProtected = setOf(pids[0]))

        val remaining = profileDir.listFiles().orEmpty()
            .filter { it.name.startsWith("pool_") && it.name.endsWith(".bin") }
        assertEquals(12, remaining.size)
        assertTrue(File(profileDir, "pool_${pids[0]}.bin").isFile)
        assertFalse(File(profileDir, "pool_${pids[1]}.bin").isFile)
        assertTrue(File(profileDir, "pool_${pids[2]}.bin").isFile)
    }

    @Test
    fun corruptCountsAreRejectedWithoutLargeAllocation() {
        val profileDir = File(dir, "profiles/$sub").apply { mkdirs() }
        DataOutputStream(FileOutputStream(File(profileDir, "pool_$pidA.bin"))).use { out ->
            out.writeInt(0x56504B31); out.writeInt(1); out.writeInt(Int.MAX_VALUE)
        }
        DataOutputStream(FileOutputStream(File(profileDir, "scores_$pidA.bin"))).use { out ->
            out.writeInt(0x56534B31); out.writeInt(1); out.writeInt(Int.MAX_VALUE)
        }
        DataOutputStream(FileOutputStream(File(profileDir, "catalog.bin"))).use { out ->
            out.writeInt(0x56504B31); out.writeInt(1); out.writeInt(Int.MAX_VALUE)
        }
        assertNull(DesktopStore.loadProfilePool(sub, pidA))
        assertEquals(emptyList<NodeScoreRecord>(), DesktopStore.loadProfileScores(sub, pidA))
        assertTrue(DesktopStore.loadNodeCatalog(sub).nodes.isEmpty())
    }

    @Test
    fun legacyAndProfileSeedTieBreakIsDeterministic() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        DesktopStore.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        DesktopStore.setProfileLastUpdate(sub, pidA, 100L)
        val legacyFile = File(dir, "pool_$sub.bin")
        File(dir, "profiles/$sub/pool_$pidA.bin").copyTo(legacyFile, overwrite = true)
        DesktopStore.setProfileLastUpdate(sub, pidA, 100L)
        // Write legacy timestamp through state via a temporary save/rename is not exposed; use
        // a newer legacy timestamp through the state key by deleting the profile key instead.
        val state = File(dir, "state.properties")
        state.writeText(state.readText() + "\nlastUpdate_$sub=100\n")
        DesktopStore.init(dir)
        val tied = DesktopStore.loadSeedSnapshot(sub, pidB)
        // Profile key "a..." sorts before "legacy" on equal timestamps.
        assertEquals(pidA, tied!!.sourceProfileId)
        assertEquals(nodeA.uniqueKey(), tied.pool.nodes.single().uniqueKey())
        assertTrue(legacyFile.isFile)
        assertFalse(nodeB.uniqueKey() == tied.pool.nodes.single().uniqueKey())
    }

    @Test
    fun largeProviderRuleSetRoundTrips() {
        val bigRules = List(12_380) { RoutingRule.parse("DOMAIN-SUFFIX,example$it.com,PROXY")!! }
        val pool = CandidatePool(
            nodes = listOf(node("a.example.com")),
            groups = listOf(ProxyGroup(name = "G", type = "select", proxies = listOf("a.example.com"))),
            rules = bigRules,
        )
        DesktopStore.saveProfilePool(sub, pidA, pool)
        val loaded = DesktopStore.loadProfilePool(sub, pidA)
        assertNotNull(loaded)
        assertEquals(1, loaded!!.nodes.size)
        assertEquals(12_380, loaded.rules.size)
        DesktopStore.saveNodeCatalog(sub, com.vapk.core.subscription.NodeCatalogSnapshot(
            nodes = pool.nodes,
            groups = pool.groups,
            rules = pool.rules,
        ))
        assertEquals(12_380, DesktopStore.loadNodeCatalog(sub).rules.size)
    }

    @Test
    fun demoteOnlyAffectsRequestedProfile() {
        val nodeA = node("a.example.com")
        val nodeB = node("b.example.com")
        val pool = CandidatePool(nodes = listOf(nodeA, nodeB))
        val scores = listOf(score(nodeA), score(nodeB))
        val catalog = com.vapk.core.subscription.NodeCatalogSnapshot(nodes = listOf(nodeA, nodeB))
        DesktopStore.saveNodeCatalog(sub, catalog)
        listOf(pidA, pidB).forEach { pid ->
            DesktopStore.saveProfilePool(sub, pid, pool)
            DesktopStore.saveProfileScores(sub, pid, scores)
        }

        DesktopStore.demoteNodes(sub, pidA, setOf(nodeA.uniqueKey()))

        assertEquals(catalog.nodes.map { it.uniqueKey() }, DesktopStore.loadNodeCatalog(sub).nodes.map { it.uniqueKey() })

        assertEquals(listOf(nodeB.uniqueKey()), DesktopStore.loadProfilePool(sub, pidA)!!.nodes.map { it.uniqueKey() })
        val aScores = DesktopStore.loadProfileScores(sub, pidA)
        assertFalse(aScores.first { it.nodeKey == nodeA.uniqueKey() }.eligible)
        assertTrue(aScores.first { it.nodeKey == nodeB.uniqueKey() }.eligible)
        assertEquals(pool, DesktopStore.loadProfilePool(sub, pidB))
        assertEquals(scores, DesktopStore.loadProfileScores(sub, pidB))
    }

    @Test
    fun deleteSubscriptionCleansExactProfileDataAndPreservesOtherActiveState() {
        val nodeA = node("a.example.com")
        DesktopStore.setActiveSubscriptionId("other-sub")
        DesktopStore.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        DesktopStore.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        DesktopStore.setProfileLastUpdate(sub, pidA, 123L)
        DesktopStore.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        DesktopStore.setManualNodeKey(sub, nodeA.uniqueKey())
        DesktopStore.setLastGoodNodeKey(sub, nodeA.uniqueKey())
        DesktopStore.addTestBytesUsedToday(sub, 42L)
        File(dir, "pool_$sub.bin").writeText("legacy-pool")
        File(dir, "scores_$sub.bin").writeText("legacy-scores")
        // Keys of another subscription that share a prefix must survive.
        DesktopStore.setManualNodeKey("sub-test-2", "keep-key")
        DesktopStore.setProfileLastUpdate("sub-test-2", pidA, 55L)

        DesktopStore.deleteSubscription(sub)

        assertEquals("other-sub", DesktopStore.getActiveSubscriptionId())
        assertFalse(File(dir, "profiles/$sub").exists())
        assertFalse(File(dir, "pool_$sub.bin").exists())
        assertFalse(File(dir, "scores_$sub.bin").exists())
        assertNull(DesktopStore.getProfileLastUpdate(sub, pidA))
        assertNull(DesktopStore.getManualNodeKey(sub))
        assertNull(DesktopStore.getLastGoodNodeKey(sub))
        assertEquals(0L, DesktopStore.getTestBytesUsedToday(sub))
        assertNull(DesktopStore.getManualNodeKey("sub-test-2"))
        assertEquals("keep-key", DesktopStore.getAutoSelectedNodeKey("sub-test-2"))
        assertEquals(55L, DesktopStore.getProfileLastUpdate("sub-test-2", pidA))

        // Deleting the active subscription does clear active state.
        DesktopStore.setActiveSubscriptionId(sub)
        DesktopStore.deleteSubscription(sub)
        assertNull(DesktopStore.getActiveSubscriptionId())
    }

    @Test
    fun deleteTombstoneBlocksLateSchedulerSnapshotAndResetClearsSources() {
        val nodeA = node("a.example.com")
        DesktopStore.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        DesktopStore.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        DesktopStore.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        val snap = com.vapk.core.scheduler.SchedulerSnapshot.create(sub, pidA, 10L)
        val stateStore = DesktopStore.schedulerStateStore()
        stateStore.saveSchedulerSnapshot(snap)
        assertTrue(File(dir, "profiles/$sub/scheduler_$pidA.json").isFile)

        DesktopStore.resetSubscriptionSources(sub)
        assertFalse(File(dir, "profiles/$sub").exists())
        DesktopStore.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))

        DesktopStore.deleteSubscription(sub)
        assertTrue(stateStore.isSubscriptionTombstoned(sub))
        stateStore.saveSchedulerSnapshot(snap)
        DesktopStore.saveProfilePool(sub, pidA, CandidatePool(nodes = listOf(nodeA)))
        DesktopStore.saveProfileScores(sub, pidA, listOf(score(nodeA)))
        DesktopStore.saveNodeCatalog(sub, NodeCatalogSnapshot(nodes = listOf(nodeA)))
        assertFalse("late writes must not recreate deleted subscription dir", File(dir, "profiles/$sub").exists())
    }

    @Test
    fun legacyManualKeyMigratesToAutoSelectedAndManualLockIsSeparate() {
        DesktopStore.setManualNodeKey(sub, "legacy-auto-key")
        assertNull(DesktopStore.getManualNodeKey(sub))
        assertEquals("legacy-auto-key", DesktopStore.getAutoSelectedNodeKey(sub))
        val props = java.util.Properties()
        java.io.FileInputStream(File(dir, "state.properties")).use { props.load(it) }
        assertFalse(props.containsKey("manual_$sub"))

        val prefsNow = DesktopStore.loadPrefs()
        DesktopStore.savePrefs(prefsNow.copy(autoSelect = false))
        DesktopStore.setManualNodeKey(sub, "manual-lock-key")
        assertEquals("manual-lock-key", DesktopStore.getManualNodeKey(sub))
        assertEquals("legacy-auto-key", DesktopStore.getAutoSelectedNodeKey(sub))
    }

    @Test
    fun relativeTop8AndAutoCalibrationAreDirectEvolutionDefaults() {
        val defaults = DesktopStore.loadPrefs()
        assertFalse(defaults.diagnosticsEnabled)
        assertFalse(defaults.diagnosticsDeepEnabled)
        assertFalse(defaults.allowActiveCalibration)
        assertTrue(defaults.relativeTop8Enabled)
        assertTrue(defaults.activeAutoCalibrationEnabled)

        // Older builds persisted the grey-release false values; direct evolution ignores them.
        DesktopStore.savePrefs(
            defaults.copy(
                diagnosticsEnabled = true,
                diagnosticsDeepEnabled = true,
                allowActiveCalibration = true,
                relativeTop8Enabled = false,
                activeAutoCalibrationEnabled = false,
            ),
        )
        val loaded = DesktopStore.loadPrefs()
        assertTrue(loaded.diagnosticsEnabled)
        assertTrue(loaded.diagnosticsDeepEnabled)
        assertFalse(loaded.allowActiveCalibration)
        assertTrue(loaded.relativeTop8Enabled)
        assertTrue(loaded.activeAutoCalibrationEnabled)
    }

    @Test
    fun legacyDirectEvolutionSettingsAreWrittenBackOnceAndPreserveOtherFields() {
        val settingsFile = File(dir, "settings.properties")
        val legacy = java.util.Properties()
        legacy.setProperty("socksPort", "13000")
        legacy.setProperty("diagnosticsEnabled", "true")
        legacy.setProperty("refreshIntervalMinutes", "120")
        legacy.setProperty("allowActiveCalibration", "false")
        legacy.setProperty("relativeTop8Enabled", "false")
        legacy.setProperty("activeAutoCalibrationEnabled", "false")
        FileOutputStream(settingsFile).use { legacy.store(it, "legacy") }
        assertFalse(legacy.containsKey(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY))

        val loaded = DesktopStore.loadPrefs()
        assertFalse(loaded.allowActiveCalibration)
        assertTrue(loaded.relativeTop8Enabled)
        assertTrue(loaded.activeAutoCalibrationEnabled)
        assertEquals(13000, loaded.socksPort)
        assertTrue(loaded.diagnosticsEnabled)
        assertEquals(60, loaded.refreshIntervalMinutes)

        val migrated = java.util.Properties()
        java.io.FileInputStream(settingsFile).use { migrated.load(it) }
        assertEquals("false", migrated.getProperty("allowActiveCalibration"))
        assertEquals("true", migrated.getProperty("relativeTop8Enabled"))
        assertEquals("true", migrated.getProperty("activeAutoCalibrationEnabled"))
        assertEquals("true", migrated.getProperty(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY))
        assertEquals("true", migrated.getProperty("refreshIntervalV2Migrated"))
        assertEquals("60", migrated.getProperty("refreshIntervalMinutes"))
        assertEquals("13000", migrated.getProperty("socksPort"))
        assertEquals("true", migrated.getProperty("diagnosticsEnabled"))

        val contentAfterMigration = settingsFile.readText()
        val fixedMtime = 1_600_000_000_000L
        assertTrue(settingsFile.setLastModified(fixedMtime))

        val again = DesktopStore.loadPrefs()
        assertFalse(again.allowActiveCalibration)
        assertTrue(again.relativeTop8Enabled)
        assertTrue(again.activeAutoCalibrationEnabled)
        assertEquals(contentAfterMigration, settingsFile.readText())
        assertEquals(fixedMtime, settingsFile.lastModified())
    }
    @Test
    fun directDomainPreferencesRoundTripAndNormalize() {
        val defaults = DesktopStore.loadPrefs()
        assertEquals("", defaults.directDomains)
        assertEquals("223.5.5.5", defaults.directDnsServer)

        DesktopStore.savePrefs(
            defaults.copy(
                directDomains = "xiang1tech.com\n*.mail.example.com, full:api.example.com\nbad/path",
                directDnsServer = "192.168.1.1",
            ),
        )
        val loaded = DesktopStore.loadPrefs()
        assertEquals("xiang1tech.com\nmail.example.com\nfull:api.example.com", loaded.directDomains)
        assertEquals("192.168.1.1", loaded.directDnsServer)

        DesktopStore.savePrefs(loaded.copy(directDnsServer = "not-an-ip"))
        assertEquals("223.5.5.5", DesktopStore.loadPrefs().directDnsServer)
    }

}
