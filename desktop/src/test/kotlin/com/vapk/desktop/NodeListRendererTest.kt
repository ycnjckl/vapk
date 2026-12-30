package com.vapk.desktop

import com.vapk.core.model.ProxyNode
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import java.awt.Dimension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeListRendererTest {
    private fun item(name: String): NodeDisplayItem {
        val node = ProxyNode(name = name, type = "vless", server = "1.1.1.1", port = 443, uuid = "u")
        return NodeDisplayItem(
            node = node,
            nodeKey = node.uniqueKey(),
            group = NodeDisplayGroup.TESTED,
            status = "已测未达标",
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
            quarantineUntilMs = 0L,
            retestAfterMs = 0L,
            source = null,
            rankingSpeedMbps = 1.59,
            rankingSampleCount = 1,
            rankingUpdatedAtMs = 1_000L,
        )
    }

    @Test
    fun rowRendererPreferredWidthIsStableAcrossListWidths() {
        val cls = Class.forName("com.vapk.desktop.NodeItemRenderer")
        val ctor = cls.getDeclaredConstructor()
        ctor.isAccessible = true
        val renderer = ctor.newInstance() as javax.swing.JComponent
        val row = NodeListRow.Item(item("n1"), NodeDisplayGroup.TESTED)
        val render = cls.getDeclaredMethod(
            "render",
            NodeListRow.Item::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        render.isAccessible = true
        render.invoke(renderer, row, false, false, 1133)
        val wide = Dimension(renderer.preferredSize)
        render.invoke(renderer, row, false, false, 500)
        val narrow = Dimension(renderer.preferredSize)
        assertEquals(wide, narrow)
        assertEquals(320, wide.width)
        assertEquals(72, wide.height)
        // The right-side metric panel must exist and stay inside the row width.
        renderer.setSize(900, 72)
        renderer.doLayout()
        assertTrue(renderer.componentCount >= 3)
    }
}
