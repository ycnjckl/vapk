package com.vapk.desktop

import java.awt.Dimension
import java.awt.LayoutManager
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants

/**
 * Panel intended as the view of a JScrollPane.
 *
 * It tracks the viewport width and never tracks viewport height, so page content always
 * reflows to the available width and only scrolls vertically when it is taller than the view.
 */
class ScrollablePanel(layout: LayoutManager? = null) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 16

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) {
            maxOf(16, visibleRect.height - 16)
        } else {
            maxOf(16, visibleRect.width - 16)
        }

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}
