package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePoolCuratorTest {
    private fun node(server: String) = ProxyNode(
        name = server,
        type = "vless",
        server = server,
        port = 443,
        uuid = "uuid",
        tls = true,
        network = "ws",
        wsPath = "/",
    )

    @Test
    fun keepsBestEligibleAndDropsUnusableNodes() {
        val nodes = listOf("a", "b", "c", "d", "e").map(::node)
        val pool = CandidatePool(nodes = nodes, duplicatesRemoved = 2)
        val curated = NodePoolCurator.curate(
            pool = pool,
            rankedEligibleKeys = listOf(nodes[2].uniqueKey(), nodes[0].uniqueKey(), nodes[4].uniqueKey()),
            maxBest = 2,
        )
        assertEquals(listOf("c", "a"), curated.pool.nodes.map { it.server })
        assertEquals(setOf(nodes[2].uniqueKey(), nodes[0].uniqueKey()), curated.keptKeys)
        assertEquals(3, curated.droppedCount)
        assertEquals(2, curated.pool.duplicatesRemoved)
    }

    @Test
    fun keepsEligiblePinnedNodeOutsideTopBest() {
        val nodes = listOf("a", "b", "c", "d").map(::node)
        val pool = CandidatePool(nodes = nodes)
        val curated = NodePoolCurator.curate(
            pool = pool,
            rankedEligibleKeys = listOf(nodes[0].uniqueKey(), nodes[1].uniqueKey(), nodes[2].uniqueKey()),
            pinnedEligibleKeys = setOf(nodes[2].uniqueKey(), nodes[3].uniqueKey()),
            maxBest = 2,
        )
        // c is eligible but outside top2 and pinned (manual/active) -> kept. d is not eligible -> dropped.
        assertEquals(listOf("a", "b", "c"), curated.pool.nodes.map { it.server })
        assertTrue(!curated.keptKeys.contains(nodes[3].uniqueKey()))
    }
}
