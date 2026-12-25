package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePoolMaintenanceTest {
    private fun node(server: String) = ProxyNode(name = server, type = "vless", server = server, port = 443, uuid = "u")
    private fun score(key: String) = NodeScoreRecord(
        nodeKey = key, nodeName = key, speedMbps = 10.0, latencyMs = 100, successRate = 1.0,
        score = 80.0, label = "AA", speedGrade = "A", latencyGrade = "A", eligible = true,
        reason = "ok", timestamp = 1L, stable = true,
    )

    @Test
    fun demotesFailedNodesFromPoolAndScores() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val failed = setOf(a.uniqueKey())
        val result = NodePoolMaintenance.demoteNodes(
            pool = CandidatePool(nodes = listOf(a, b, c)),
            scores = listOf(score(a.uniqueKey()), score(b.uniqueKey())),
            failedKeys = failed,
            now = 99L,
        )
        assertEquals(listOf("b", "c"), result.pool?.nodes?.map { it.server })
        val failedScore = result.scores.first { it.nodeKey == a.uniqueKey() }
        assertFalse(failedScore.eligible)
        assertFalse(failedScore.stable)
        assertEquals(0.0, failedScore.score, 0.0)
        assertEquals(99L, failedScore.timestamp)
        assertTrue(result.scores.first { it.nodeKey == b.uniqueKey() }.eligible)
    }

    @Test
    fun neverEmptiesPool() {
        val a = node("a")
        val pool = CandidatePool(nodes = listOf(a))
        val result = NodePoolMaintenance.demoteNodes(
            pool = pool,
            scores = emptyList(),
            failedKeys = setOf(a.uniqueKey()),
            now = 99L,
        )
        assertEquals(pool, result.pool)
    }
}
