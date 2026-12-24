package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoricalNodesTest {
    private fun node(server: String, name: String = server) = ProxyNode(
        name = name,
        type = "vless",
        server = server,
        port = 443,
        uuid = "uuid",
        tls = true,
        network = "ws",
        wsPath = "/",
    )

    @Test
    fun selectsTopEligibleScoresAndPinnedNodes() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val d = node("d")
        val e = node("e")
        val scores = listOf(
            HistoricalNodeScore(a.uniqueKey(), eligible = true, score = 70.0, speedMbps = 5.0),
            HistoricalNodeScore(b.uniqueKey(), eligible = true, score = 90.0, speedMbps = 10.0),
            HistoricalNodeScore(c.uniqueKey(), eligible = true, score = 80.0, speedMbps = 8.0),
            HistoricalNodeScore(d.uniqueKey(), eligible = false, score = 0.0),
            HistoricalNodeScore(e.uniqueKey(), eligible = true, score = 85.0, speedMbps = 9.0),
        )
        val selected = HistoricalNodes.select(
            cachedNodes = listOf(a, b, c, d, e),
            scores = scores,
            keep = 2,
            pinnedKeys = setOf(a.uniqueKey(), d.uniqueKey()),
        )
        // Top 2 eligible (b, e) + pinned active (a) and pinned ineligible current (d).
        assertEquals(listOf("b", "e", "a", "d"), selected.map { it.server })
    }

    @Test
    fun mergeKeepsNewNodesAndAppendsUniqueHistoricalOnes() {
        val aNew = node("a", name = "new-a")
        val b = node("b")
        val aOld = node("a", name = "old-a")
        val c = node("c")
        val pool = CandidatePool(
            nodes = listOf(aNew, b),
            rules = listOf(RoutingRule.parse("MATCH,DIRECT")!!),
            duplicatesRemoved = 5,
        )
        val merged = HistoricalNodes.merge(pool, listOf(aOld, c))
        assertEquals(listOf("a", "b", "c"), merged.nodes.map { it.server })
        assertEquals("new-a", merged.nodes.first().name)
        assertEquals(pool.rules, merged.rules)
        assertEquals(5, merged.duplicatesRemoved)
    }
}
