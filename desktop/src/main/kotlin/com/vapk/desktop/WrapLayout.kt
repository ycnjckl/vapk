package com.vapk.desktop

import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Insets
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel

/**
 * FlowLayout that wraps its children into multiple rows and reports a preferred/minimum
 * size that is consistent with the width available to the target container.
 *
 * Unlike the stock FlowLayout, height is recalculated whenever the target width changes,
 * so it can safely be used inside vertical BoxLayouts and width-tracking scroll panes.
 */
class WrapLayout(
    align: Int = FlowLayout.LEFT,
    hgap: Int = 0,
    vgap: Int = 0,
) : FlowLayout(align, hgap, vgap) {

    override fun preferredLayoutSize(target: Container): Dimension = layoutSize(target, preferred = true)

    override fun minimumLayoutSize(target: Container): Dimension = layoutSize(target, preferred = false)

    private fun layoutSize(target: Container, preferred: Boolean): Dimension {
        synchronized(target.treeLock) {
            val insets: Insets = target.insets
            val targetWidth = resolveTargetWidth(target)
            val available = if (targetWidth == Int.MAX_VALUE) {
                Int.MAX_VALUE
            } else {
                (targetWidth - insets.left - insets.right).coerceAtLeast(0)
            }
            val hgap = getHgap()
            val vgap = getVgap()

            var maxRowWidth = 0
            var rowWidth = 0
            var rowHeight = 0
            var totalHeight = 0
            var rows = 0

            fun finishRow() {
                if (rowWidth > 0 || rowHeight > 0) {
                    if (rows > 0) totalHeight += vgap
                    maxRowWidth = maxOf(maxRowWidth, rowWidth)
                    totalHeight += rowHeight
                    rows++
                }
                rowWidth = 0
                rowHeight = 0
            }

            for (i in 0 until target.componentCount) {
                val c = target.getComponent(i)
                if (!c.isVisible) continue
                val d = if (preferred) c.preferredSize else c.minimumSize
                if (rowWidth > 0 && rowWidth + hgap + d.width > available) {
                    finishRow()
                }
                if (rowWidth > 0) rowWidth += hgap
                rowWidth += d.width
                rowHeight = maxOf(rowHeight, d.height)
            }
            finishRow()

            return Dimension(
                maxRowWidth + insets.left + insets.right,
                totalHeight + insets.top + insets.bottom,
            )
        }
    }

    override fun layoutContainer(target: Container) {
        synchronized(target.treeLock) {
            val insets = target.insets
            val available = (target.width - insets.left - insets.right).coerceAtLeast(0)
            val hgap = getHgap()
            val vgap = getVgap()

            val components = ArrayList<Component>()
            val dimensions = ArrayList<Dimension>()
            for (i in 0 until target.componentCount) {
                val c = target.getComponent(i)
                if (!c.isVisible) continue
                components.add(c)
                dimensions.add(c.preferredSize)
            }
            if (components.isEmpty()) return

            val ltr = target.componentOrientation.isLeftToRight
            var index = 0
            var y = insets.top
            while (index < components.size) {
                var rowEnd = index
                var rowWidth = 0
                var rowHeight = 0
                while (rowEnd < components.size) {
                    val d = dimensions[rowEnd]
                    val nextWidth = if (rowEnd == index) d.width else rowWidth + hgap + d.width
                    if (rowEnd > index && nextWidth > available) break
                    rowWidth = nextWidth
                    rowHeight = maxOf(rowHeight, d.height)
                    rowEnd++
                }

                val startX = when (alignment) {
                    FlowLayout.CENTER -> insets.left + (available - rowWidth) / 2
                    FlowLayout.RIGHT -> insets.left + available - rowWidth
                    FlowLayout.LEADING -> if (ltr) insets.left else insets.left + available - rowWidth
                    FlowLayout.TRAILING -> if (ltr) insets.left + available - rowWidth else insets.left
                    else -> insets.left
                }.coerceAtLeast(insets.left)

                var x = startX
                for (i in index until rowEnd) {
                    val c = components[i]
                    val d = dimensions[i]
                    c.setBounds(x, y + (rowHeight - d.height) / 2, d.width, d.height)
                    x += d.width + hgap
                }
                y += rowHeight + vgap
                index = rowEnd
            }
        }
    }

    private fun resolveTargetWidth(target: Container): Int {
        var width = target.width
        if (width > 0) return width
        var parent: Container? = target.parent
        while (parent != null) {
            width = parent.width
            if (width > 0) return width
            parent = parent.parent
        }
        return Int.MAX_VALUE
    }
}

/**
 * A non-opaque wrapping row that stretches to the available width in a vertical BoxLayout
 * while keeping its height derived from the current wrapped content.
 */
class WrapPanel(layout: WrapLayout) : JPanel(layout) {
    private var lastWidth = -1

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                if (width != lastWidth) {
                    lastWidth = width
                    parent?.revalidate()
                }
            }
        })
    }

    override fun getPreferredSize(): Dimension = (layout as WrapLayout).preferredLayoutSize(this)

    override fun getMaximumSize(): Dimension {
        val pref = preferredSize
        return Dimension(Int.MAX_VALUE, pref.height)
    }
}
