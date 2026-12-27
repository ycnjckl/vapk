package com.vapk.core.startup

import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPlannerTest {
    private fun node(name: String, port: Int = 443) = ProxyNode(
        name = name,
        type = "vless",
        server = "$name.example.com",
        port = port,
        uuid = "11111111-1111-1111-1111-111111111111",
        tls = true,
        network = "ws",
        wsPath = "/",
    )

    @Test
    fun lastGoodNodeIsPreferredImmediatelyOnColdStart() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val history = listOf(
            CachedNodeEntry(a.uniqueKey(), "a", eligible = true, stable = true, score = 60.0),
            CachedNodeEntry(b.uniqueKey(), "b", eligible = true, stable = true, score = 95.0),
            CachedNodeEntry(c.uniqueKey(), "c", eligible = false, score = 0.0),
        )
        val plan = StartupPlanner.plan(
            nodes = listOf(a, b, c),
            history = history,
            lastGoodKey = a.uniqueKey(),
        )
        assertEquals(a.uniqueKey(), plan.primaryKey)
        assertTrue(plan.reason.contains("last good"))
        assertEquals(listOf(b.uniqueKey(), c.uniqueKey()), plan.fallbackKeys)
    }

    @Test
    fun manualLockOverridesLastGoodAndScore() {
        val a = node("a")
        val b = node("b")
        val history = listOf(
            CachedNodeEntry(a.uniqueKey(), score = 10.0, eligible = true),
            CachedNodeEntry(b.uniqueKey(), score = 99.0, eligible = true, stable = true),
        )
        val plan = StartupPlanner.plan(
            nodes = listOf(a, b),
            history = history,
            lastGoodKey = b.uniqueKey(),
            manualKey = a.uniqueKey(),
        )
        assertEquals(a.uniqueKey(), plan.primaryKey)
        assertTrue(plan.reason.contains("manual"))
    }

    @Test
    fun usesCachedBestEligibleWhenNoLastGoodExists() {
        val a = node("a")
        val b = node("b")
        val history = listOf(
            CachedNodeEntry(a.uniqueKey(), score = 50.0, eligible = true, speedMbps = 8.0),
            CachedNodeEntry(b.uniqueKey(), score = 85.0, eligible = true, speedMbps = 20.0),
        )
        val plan = StartupPlanner.plan(listOf(a, b), history, lastGoodKey = null)
        assertEquals(b.uniqueKey(), plan.primaryKey)
        assertEquals(listOf(a.uniqueKey()), plan.fallbackKeys)
    }

    @Test
    fun staleCacheKeysAreIgnoredAndEmptyPoolHandled() {
        val a = node("a")
        val plan = StartupPlanner.plan(
            nodes = listOf(a),
            history = listOf(CachedNodeEntry("missing-key", score = 100.0)),
            lastGoodKey = "gone",
            manualKey = "also-gone",
        )
        assertEquals(a.uniqueKey(), plan.primaryKey)
        assertTrue(plan.fallbackKeys.isEmpty())
        val empty = StartupPlanner.plan(emptyList(), emptyList(), null)
        assertNull(empty.primaryKey)
        assertTrue(empty.fallbackKeys.isEmpty())
    }

    @Test
    fun nextFallbackSkipsTriedNodes() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val plan = StartupPlanner.plan(
            nodes = listOf(a, b, c),
            history = listOf(CachedNodeEntry(b.uniqueKey(), score = 80.0, eligible = true)),
            lastGoodKey = a.uniqueKey(),
        )
        assertEquals(b.uniqueKey(), StartupPlanner.nextFallback(plan, setOf(a.uniqueKey())))
        assertEquals(c.uniqueKey(), StartupPlanner.nextFallback(plan, setOf(a.uniqueKey(), b.uniqueKey())))
        assertNull(StartupPlanner.nextFallback(plan, plan.fallbackKeys.toSet() + a.uniqueKey()))
    }

    @Test
    fun coldStartPrefersQualityUsableThenRankingSpeedOverAbsoluteScore() {
        val slowQuality = node("slowQuality")
        val fastQuality = node("fastQuality")
        val absoluteFast = node("absoluteFast")
        val history = listOf(
            CachedNodeEntry(
                slowQuality.uniqueKey(), "slowQuality", eligible = false, score = 0.0,
                speedMbps = 0.8, qualityUsable = true, rankingSpeedMbps = 0.8,
            ),
            CachedNodeEntry(
                fastQuality.uniqueKey(), "fastQuality", eligible = false, score = 0.0,
                speedMbps = 2.0, qualityUsable = true, rankingSpeedMbps = 2.0,
            ),
            CachedNodeEntry(
                absoluteFast.uniqueKey(), "absoluteFast", eligible = true, stable = true,
                score = 99.0, speedMbps = 50.0,
            ),
        )
        val plan = StartupPlanner.plan(
            nodes = listOf(slowQuality, absoluteFast, fastQuality),
            history = history,
            lastGoodKey = null,
        )
        assertEquals(fastQuality.uniqueKey(), plan.primaryKey)
        assertTrue(plan.reason.contains("quality"))
    }

    @Test
    fun cachedEntriesEnrichLegacyScoresWithSchedulerRankingAndQualityFields() {
        val a = node("a")
        val b = node("b")
        val scores = listOf(
            com.vapk.core.model.NodeScoreRecord(
                a.uniqueKey(), "a", 0.8, 900L, 1.0, 0.0, "DD", "D", "C",
                false, "speed below minimum", 5_000L,
            ),
            com.vapk.core.model.NodeScoreRecord(
                b.uniqueKey(), "b", 3.0, 500L, 1.0, 25.0, "BC", "C", "B",
                true, "ok", 6_000L,
            ),
        )
        val now = 100_000L
        val freshSample = com.vapk.core.scheduler.NodeSample(
            "s1", "slot-1", "sub", "p", a.uniqueKey(), 1L, 1L, 1,
            com.vapk.core.scheduler.SampleKind.ROUTINE, 256_000L, 500L, 200, 256_000L,
            0.9, 100L, timestampMs = now - 1_000L,
        )
        val expiredSample = freshSample.copy(sampleId = "s2", slotId = "slot-2", timestampMs = now - 10_000_000L)
        val candidates = mapOf(
            a.uniqueKey() to com.vapk.core.scheduler.NodeCandidateState(
                node = a, nodeKey = a.uniqueKey(), rankingSpeedMbps = 0.9,
                qualityUsable = true, degradedUsable = true,
                quarantineUntilMs = 10_000L,
                validSamples = mutableListOf(freshSample),
            ),
            b.uniqueKey() to com.vapk.core.scheduler.NodeCandidateState(
                node = b, nodeKey = b.uniqueKey(), rankingSpeedMbps = 3.0,
                qualityUsable = true, degradedUsable = true,
                validSamples = mutableListOf(expiredSample),
            ),
        )
        val entries = StartupPlanner.cachedEntries(scores, candidates, nowMs = now)
        val ea = entries.first { it.nodeKey == a.uniqueKey() }
        val eb = entries.first { it.nodeKey == b.uniqueKey() }
        assertEquals(0.9, ea.rankingSpeedMbps, 1e-9)
        assertFalse(ea.qualityUsable)
        assertFalse(ea.degradedUsable)
        assertEquals(3.0, eb.rankingSpeedMbps, 1e-9)
        assertFalse(eb.qualityUsable)
        assertFalse(eb.degradedUsable)
        val unquarantined = candidates.mapValues { (_, c) ->
            if (c.nodeKey == a.uniqueKey()) c.copy(quarantineUntilMs = 0L) else c
        }
        val freshEntry = StartupPlanner.cachedEntries(scores, unquarantined, nowMs = now)
            .first { it.nodeKey == a.uniqueKey() }
        assertTrue(freshEntry.qualityUsable)
        assertTrue(freshEntry.degradedUsable)
    }

    @Test
    fun fallbackFollowsCuratedPoolOrderEvenIfOldHistoryDisagrees() {
        val top = node("top")
        val second = node("second")
        val third = node("third")
        val history = listOf(
            CachedNodeEntry(top.uniqueKey(), score = 90.0, eligible = true, stable = true),
            CachedNodeEntry(second.uniqueKey(), score = 70.0, eligible = true, stable = false),
            // Older score says third was better than second, but the curated pool order is authoritative.
            CachedNodeEntry(third.uniqueKey(), score = 99.0, eligible = true, stable = true),
        )
        val plan = StartupPlanner.plan(
            nodes = listOf(top, second, third),
            history = history,
            lastGoodKey = top.uniqueKey(),
        )
        assertEquals(top.uniqueKey(), plan.primaryKey)
        assertEquals(listOf(second.uniqueKey(), third.uniqueKey()), plan.fallbackKeys)
    }
}
