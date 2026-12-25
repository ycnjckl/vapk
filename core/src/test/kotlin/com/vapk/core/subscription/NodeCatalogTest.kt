package com.vapk.core.subscription

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeCatalogTest {
    private fun node(server: String, name: String = server) = ProxyNode(
        name = name,
        type = "vless",
        server = server,
        port = 443,
        uuid = "u",
    )

    @Test
    fun freshNodesComeFirstAndReSeenNodeGetsFreshMetadata() {
        val oldA = node("a", "old-a")
        val oldB = node("b")
        val freshA = node("a", "fresh-a")
        val freshC = node("c")
        val merged = NodeCatalog.merge(
            existing = NodeCatalogSnapshot(nodes = listOf(oldA, oldB)),
            fresh = CandidatePool(nodes = listOf(freshA, freshC)),
        )
        assertEquals(listOf("fresh-a", "c", "b"), merged.nodes.map { it.name })
        assertEquals("fresh-a", merged.nodes.first().name)
    }

    @Test
    fun protectsPinnedExistingNodeEvenWhenFreshFillsCapacity() {
        val oldA = node("a")
        val oldB = node("b")
        val oldC = node("c")
        val group = ProxyGroup(name = "G", type = "select", proxies = listOf("a"))
        val rule = RoutingRule.parse("MATCH,DIRECT")!!
        val freshNodes = listOf(node("d"), node("e"))
        val merged = NodeCatalog.merge(
            existing = NodeCatalogSnapshot(
                nodes = listOf(oldA, oldB, oldC),
                groups = listOf(group),
                rules = listOf(rule),
            ),
            fresh = CandidatePool(nodes = freshNodes),
            maxNodes = 2,
            protectKeys = setOf(oldC.uniqueKey()),
        )
        // Protected c is reserved first; only one fresh d fits; rules retained from existing.
        assertEquals(listOf("c", "d"), merged.nodes.map { it.server })
        assertEquals(listOf(group), merged.groups)
        assertEquals(listOf(rule), merged.rules)
    }

    @Test
    fun protectsPinnedFreshNodeBeyondLimitAndMultiplePinnedNodes() {
        val fresh = (1..5).map { node("n$it") }
        val pinnedFresh = fresh[4]
        val oldPinned = node("old")
        val merged = NodeCatalog.merge(
            existing = NodeCatalogSnapshot(nodes = listOf(oldPinned)),
            fresh = CandidatePool(nodes = fresh),
            maxNodes = 3,
            protectKeys = setOf(pinnedFresh.uniqueKey(), oldPinned.uniqueKey()),
        )
        assertEquals(listOf("n5", "old", "n1"), merged.nodes.map { it.server })
    }

    @Test
    fun deduplicatesFreshAndExistingWithFreshPriority() {
        val group = ProxyGroup(name = "fresh", type = "select", proxies = listOf("a"))
        val oldRule = RoutingRule.parse("MATCH,PROXY")!!
        val newRule = RoutingRule.parse("MATCH,DIRECT")!!
        val merged = NodeCatalog.merge(
            existing = NodeCatalogSnapshot(
                nodes = listOf(node("a", "old-a"), node("b")),
                groups = listOf(ProxyGroup(name = "old", type = "select")),
                rules = listOf(oldRule),
            ),
            fresh = CandidatePool(
                nodes = listOf(node("a", "fresh-a"), node("a", "fresh-a-2")),
                groups = listOf(group),
                rules = listOf(newRule),
            ),
        )
        assertEquals(listOf("fresh-a-2", "b"), merged.nodes.map { it.name })
        assertEquals(listOf(group), merged.groups)
        assertEquals(listOf(newRule), merged.rules)
    }

    @Test
    fun defaultCapacityKeepsNewestFourHundredNodes() {
        val existing = (1..400).map { node("old$it") }
        val fresh = (401..420).map { node("new$it") }
        val merged = NodeCatalog.merge(
            existing = NodeCatalogSnapshot(nodes = existing),
            fresh = CandidatePool(nodes = fresh),
        )
        assertEquals(400, merged.nodes.size)
        assertEquals("new401", merged.nodes.first().server)
        assertEquals("new420", merged.nodes[19].server)
        assertEquals("old380", merged.nodes.last().server)
    }

    @Test
    fun snapshotToCandidatePoolCarriesGroupsAndRules() {
        val group = ProxyGroup(name = "G", type = "select", proxies = listOf("a"))
        val rule = RoutingRule.parse("MATCH,DIRECT")!!
        val pool = NodeCatalogSnapshot(listOf(node("a")), listOf(group), listOf(rule)).toCandidatePool()
        assertEquals(listOf(group), pool.groups)
        assertEquals(listOf(rule), pool.rules)
        assertTrue(pool.nodes.isNotEmpty())
    }
}
