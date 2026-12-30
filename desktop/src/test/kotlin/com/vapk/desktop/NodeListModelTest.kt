package com.vapk.desktop

import com.vapk.core.model.ProxyNode
import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeDisplaySection
import com.vapk.core.scheduler.NodeDisplaySummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeListModelTest {
    private fun emptyCatalog() = NodeDisplayCatalog(
        sections = emptyList(),
        summary = NodeDisplaySummary(
            totalCandidates = 0,
            poolCount = 0,
            admittedCount = 0,
            pendingCount = 0,
            testedCount = 0,
            untestedCount = 0,
        ),
    )

    @Test
    fun defaultExpansionExpandsOnlyPoolGroup() {
        val model = NodeListModel()
        model.updateCatalog(emptyCatalog(), 1_000L)
        val headers = (0 until model.rowCount).mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
        assertEquals(NodeDisplayGroup.values().size, headers.size)
        assertTrue(headers.first { it.group == NodeDisplayGroup.POOL }.expanded)
        NodeDisplayGroup.values().filter { it != NodeDisplayGroup.POOL }.forEach { group ->
            assertFalse(headers.first { it.group == group }.expanded)
        }
        assertTrue((0 until model.rowCount).any { model.getElementAt(it) is NodeListRow.Empty })
    }

    @Test
    fun togglingGroupUpdatesHeaderExpansionState() {
        val model = NodeListModel()
        model.updateCatalog(emptyCatalog(), 1_000L)
        model.toggleGroup(NodeDisplayGroup.TESTED)
        val tested = (0 until model.rowCount)
            .mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
            .first { it.group == NodeDisplayGroup.TESTED }
        assertTrue(tested.expanded)
        model.toggleGroup(NodeDisplayGroup.TESTED)
        val collapsed = (0 until model.rowCount)
            .mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
            .first { it.group == NodeDisplayGroup.TESTED }
        assertFalse(collapsed.expanded)
    }

    private fun item(
        name: String,
        group: NodeDisplayGroup,
        status: String,
        quarantineUntilMs: Long = 0L,
    ): NodeDisplayItem {
        val node = ProxyNode(name = name, type = "vless", server = "1.1.1.1", port = 443, uuid = "u")
        return NodeDisplayItem(
            node = node,
            nodeKey = node.uniqueKey() + "|$name",
            group = group,
            status = status,
            detail = "",
            label = "",
            speedMbps = 0.0,
            latencyMs = -1L,
            scoreValue = 0.0,
            eligible = false,
            provisional = false,
            stable = false,
            confirmEligible = false,
            sampledAtMs = 0L,
            lastTestedAtMs = 0L,
            screenedLatencyMs = null,
            quarantineUntilMs = quarantineUntilMs,
            retestAfterMs = 0L,
            source = null,
        )
    }

    private fun sampleCatalog() = NodeDisplayCatalog(
        sections = listOf(
            NodeDisplaySection(
                NodeDisplayGroup.POOL,
                listOf(item("Pool1", NodeDisplayGroup.POOL, "优选池")),
            ),
            NodeDisplaySection(NodeDisplayGroup.ADMITTED, emptyList()),
            NodeDisplaySection(NodeDisplayGroup.PENDING_SCREEN, emptyList()),
            NodeDisplaySection(
                NodeDisplayGroup.TESTED,
                listOf(
                    item("Bad1", NodeDisplayGroup.TESTED, "已测未达标"),
                    item("Good1", NodeDisplayGroup.TESTED, "已测合格"),
                ),
            ),
            NodeDisplaySection(
                NodeDisplayGroup.UNTESTED,
                listOf(item("New1", NodeDisplayGroup.UNTESTED, "未测候选")),
            ),
        ),
        summary = NodeDisplaySummary(5, 1, 0, 0, 2, 1),
    )

    @Test
    fun nonPoolFilterAutoExpandsOnlyMatchingGroupsAndHidesEmptyGroups() {
        val model = NodeListModel()
        model.updateCatalog(sampleCatalog(), 1_000L)
        model.setFilter(NodeStatusFilter.TESTED)
        val headers = (0 until model.rowCount).mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
        assertEquals(listOf(NodeDisplayGroup.TESTED), headers.map { it.group })
        assertEquals(2, headers.single().count)
        assertEquals(2, headers.single().totalCount)
        assertTrue(headers.single().expanded)
        assertTrue((0 until model.rowCount).none { model.getElementAt(it) is NodeListRow.Empty })
    }

    @Test
    fun abnormalFilterUsesSameMatchingRuleAsChipCount() {
        val model = NodeListModel()
        model.updateCatalog(sampleCatalog(), 1_000L)
        model.setFilter(NodeStatusFilter.ABNORMAL)
        val headers = (0 until model.rowCount).mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
        assertEquals(listOf(NodeDisplayGroup.TESTED), headers.map { it.group })
        assertEquals(1, headers.single().count)
        assertEquals(2, headers.single().totalCount)
        val items = (0 until model.rowCount).map { model.getElementAt(it) }.filterIsInstance<NodeListRow.Item>()
        assertEquals(listOf("Bad1"), items.map { it.item.node.name })
    }

    @Test
    fun filterWithNoMatchesShowsOnlyEmptyState() {
        val model = NodeListModel()
        model.updateCatalog(sampleCatalog(), 1_000L)
        model.setQuery("does-not-exist")
        val headers = (0 until model.rowCount).mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
        assertTrue(headers.isEmpty())
        val empty = (0 until model.rowCount).map { model.getElementAt(it) }.filterIsInstance<NodeListRow.Empty>().single()
        assertTrue(empty.message.contains("没有匹配"))
    }
}
