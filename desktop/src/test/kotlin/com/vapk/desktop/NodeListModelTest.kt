package com.vapk.desktop

import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayGroup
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

    @Test
    fun nonPoolFilterAutoExpandsMatchingGroups() {
        val model = NodeListModel()
        model.updateCatalog(emptyCatalog(), 1_000L)
        model.setFilter(NodeStatusFilter.TESTED)
        val tested = (0 until model.rowCount)
            .mapNotNull { model.getElementAt(it) as? NodeListRow.Header }
            .first { it.group == NodeDisplayGroup.TESTED }
        assertTrue(tested.expanded)
        val empty = (0 until model.rowCount).firstOrNull { model.getElementAt(it) is NodeListRow.Empty }
        assertTrue(empty != null)
        val emptyRow = model.getElementAt(empty!!) as NodeListRow.Empty
        assertTrue(emptyRow.message.contains("没有匹配"))
    }
}
