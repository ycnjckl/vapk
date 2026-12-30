package com.vapk.desktop

import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import javax.swing.JPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {

    private fun fixedBox(width: Int, height: Int): JPanel = JPanel().apply {
        preferredSize = Dimension(width, height)
        minimumSize = Dimension(width, height)
    }

    @Test
    fun truncateMiddleKeepsShortTextAndHandlesEdgeCases() {
        assertEquals("short", Ui.truncateMiddle("short", 10))
        assertEquals("", Ui.truncateMiddle("anything", 0))
        assertEquals("…", Ui.truncateMiddle("anything", 1))
        assertEquals("abc", Ui.truncateMiddle("abc", 3))
        assertEquals("", Ui.truncateMiddle("", 5))
    }

    @Test
    fun truncateMiddleKeepsBothEndsAndRespectsMaxChars() {
        val url = "https://example.com/a/very/long/subscription/path?token=abcdef123456"
        val shortened = Ui.truncateMiddle(url, 20)
        assertEquals(20, shortened.length)
        assertTrue(shortened.contains("…"))
        assertEquals("https://ex…def123456", shortened)
        assertTrue(url.startsWith(shortened.substringBefore("…")))
        assertTrue(url.endsWith(shortened.substringAfter("…")))
        assertEquals(shortened, Ui.ellipsizeMiddle(url, 20))
    }

    @Test
    fun truncateMiddleHandlesOddAndEvenBudgets() {
        val text = "0123456789abcdef"
        val even = Ui.truncateMiddle(text, 10)
        assertEquals(10, even.length)
        assertEquals("01234…cdef", even)
        val odd = Ui.truncateMiddle(text, 9)
        assertEquals(9, odd.length)
        assertEquals("0123…cdef", odd)
    }

    @Test
    fun wrapLayoutHeightReflowsWhenWidthChanges() {
        val layout = WrapLayout(FlowLayout.LEFT, 8, 6)
        val panel = JPanel(layout)
        repeat(3) { panel.add(fixedBox(100, 30)) }

        panel.setSize(250, 120)
        val wide = layout.preferredLayoutSize(panel)
        // Row 1: 100 + 8 + 100 = 208 (fits), row 2: 100. Height = 30 + 6 + 30.
        assertEquals(208, wide.width)
        assertEquals(66, wide.height)

        panel.setSize(150, 120)
        val narrow = layout.preferredLayoutSize(panel)
        // One item per row. Height = 3 * 30 + 2 * 6.
        assertEquals(100, narrow.width)
        assertEquals(102, narrow.height)
    }

    @Test
    fun wrapLayoutPlacesRowsLeftAlignedWithGaps() {
        val layout = WrapLayout(FlowLayout.LEFT, 8, 6)
        val panel = JPanel(layout)
        val children = List(3) { fixedBox(100, 30) }
        children.forEach { panel.add(it) }

        panel.setSize(250, 120)
        layout.layoutContainer(panel)

        assertEquals(Rectangle(0, 0, 100, 30), children[0].bounds)
        assertEquals(Rectangle(108, 0, 100, 30), children[1].bounds)
        assertEquals(Rectangle(0, 36, 100, 30), children[2].bounds)
    }

    @Test
    fun wrapLayoutUsesChildMinimumSizeForMinimumLayoutSize() {
        val layout = WrapLayout(FlowLayout.LEFT, 4, 4)
        val panel = JPanel(layout)
        val child = JPanel().apply {
            preferredSize = Dimension(100, 20)
            minimumSize = Dimension(60, 20)
        }
        panel.add(child)
        panel.setSize(200, 100)

        assertEquals(Dimension(100, 20), layout.preferredLayoutSize(panel))
        assertEquals(Dimension(60, 20), layout.minimumLayoutSize(panel))
    }
}
