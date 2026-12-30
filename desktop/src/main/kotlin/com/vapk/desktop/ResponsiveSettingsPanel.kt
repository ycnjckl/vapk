package com.vapk.desktop

import java.awt.Component
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel

/**
 * Card grid that switches between one column on narrow content widths and up to [maxColumns]
 * on wide screens. Column count is derived from the actual available width, never from fixed
 * child pixel sizes.
 */
class ResponsiveGridPanel(
    private val cards: List<Component>,
    private val minColumnWidth: Int = 320,
    private val maxColumns: Int = 2,
    private val hgap: Int = 12,
    private val vgap: Int = 12,
) : JPanel() {
    private var columns = -1

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        layout = GridBagLayout()
        cards.forEach { add(it) }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                applyColumns(targetColumns())
            }
        })
        applyColumns(maxColumns.coerceAtLeast(1))
    }

    private fun targetColumns(): Int {
        if (width <= 0) return maxColumns.coerceAtLeast(1)
        val fit = ((width + hgap) / (minColumnWidth + hgap)).coerceAtLeast(1)
        return fit.coerceAtMost(maxColumns.coerceAtLeast(1))
    }

    private fun applyColumns(newColumns: Int) {
        val cols = newColumns.coerceIn(1, maxColumns.coerceAtLeast(1))
        if (cols == columns && componentCount == cards.size) return
        columns = cols
        removeAll()
        cards.forEachIndexed { index, card ->
            val col = index % cols
            val row = index / cols
            val constraints = GridBagConstraints().apply {
                gridx = col
                gridy = row
                weightx = 1.0
                weighty = 0.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
                insets = Insets(0, 0, vgap, if (col == cols - 1) 0 else hgap)
            }
            add(card, constraints)
        }
        revalidate()
        repaint()
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}
