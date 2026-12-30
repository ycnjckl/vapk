package com.vapk.desktop

import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.border.LineBorder

/**
 * Virtualized, model-driven node list with search/filter/group-collapse support.
 * Only the visible cell renderers are painted by JList; background refreshes update the model
 * instead of rebuilding Swing component trees.
 */
class NodeListPanel : JPanel(BorderLayout()) {
    val model = NodeListModel()
    val list: JList<NodeListRow> = JList<NodeListRow>(model)
    private val scroll = JScrollPane(list)

    var onPoolNodeActivated: ((NodeDisplayItem) -> Unit)? = null
    var onOpenDetail: ((NodeDisplayItem) -> Unit)? = null

    init {
        isOpaque = true
        background = Ui.BG
        border = EmptyBorder(0, 24, 16, 24)

        list.apply {
            isOpaque = true
            background = Ui.BG
            foreground = Ui.TEXT
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            fixedCellWidth = -1
            fixedCellHeight = -1
            cellRenderer = NodeCellRenderer()
            border = null
            isFocusable = true
        }
        scroll.apply {
            border = null
            viewport.background = Ui.BG
            viewport.isOpaque = true
            background = Ui.BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            verticalScrollBar.unitIncrement = 18
        }
        add(scroll, BorderLayout.CENTER)
        list.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                list.revalidate()
            }
        })

        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index < 0) return
                val bounds = list.getCellBounds(index, index) ?: return
                if (!bounds.contains(e.point)) return
                val row = model.rowAt(index) ?: return
                when (row) {
                    is NodeListRow.Header -> {
                        preserveView { model.toggleGroup(row.group) }
                        list.clearSelection()
                    }
                    is NodeListRow.Item -> {
                        list.selectedIndex = index
                        if (e.clickCount >= 2) {
                            onOpenDetail?.invoke(row.item)
                        } else if (row.group == NodeDisplayGroup.POOL) {
                            onPoolNodeActivated?.invoke(row.item)
                        }
                    }
                    is NodeListRow.Empty -> {
                        list.clearSelection()
                    }
                }
            }
        })

        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val row = model.rowAt(list.selectedIndex)
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> {
                        when (row) {
                            is NodeListRow.Item -> onOpenDetail?.invoke(row.item)
                            is NodeListRow.Header -> preserveView { model.toggleGroup(row.group) }
                            else -> return
                        }
                        e.consume()
                    }
                    KeyEvent.VK_SPACE -> {
                        if (row is NodeListRow.Item && row.group == NodeDisplayGroup.POOL) {
                            onPoolNodeActivated?.invoke(row.item)
                            e.consume()
                        }
                    }
                }
            }
        })
    }

    fun updateData(catalog: NodeDisplayCatalog?, nowMs: Long) {
        preserveView { model.updateCatalog(catalog, nowMs) }
    }

    fun setQuery(query: String) {
        preserveView { model.setQuery(query) }
    }

    fun setFilter(filter: NodeStatusFilter) {
        preserveView { model.setFilter(filter) }
    }

    fun selectedItem(): NodeDisplayItem? = model.itemAt(list.selectedIndex)

    fun refreshViewport() {
        list.revalidate()
        list.repaint()
    }

    private fun preserveView(update: () -> Unit) {
        val selectedKey = selectedItem()?.nodeKey
        val scrollValue = scroll.verticalScrollBar.value
        update()
        if (selectedKey != null) {
            val index = model.indexOfKey(selectedKey)
            if (index >= 0) list.selectedIndex = index else list.clearSelection()
        } else if (list.selectedIndex >= model.rowCount) {
            list.clearSelection()
        }
        SwingUtilities.invokeLater {
            val bar = scroll.verticalScrollBar
            val max = (bar.maximum - bar.visibleAmount).coerceAtLeast(0)
            bar.value = scrollValue.coerceIn(0, max)
        }
    }
}

private class NodeCellRenderer : ListCellRenderer<NodeListRow> {
    private val itemRenderer = NodeItemRenderer()
    private val headerRenderer = NodeHeaderRenderer()
    private val emptyRenderer = NodeEmptyRenderer()

    override fun getListCellRendererComponent(
        list: JList<out NodeListRow>?,
        value: NodeListRow?,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component {
        val width = (list?.width ?: 0).let { if (it > 0) it else 480 }
        return when (value) {
            is NodeListRow.Item -> itemRenderer.render(value, isSelected, cellHasFocus, width)
            is NodeListRow.Header -> headerRenderer.render(value, width)
            is NodeListRow.Empty -> emptyRenderer.render(value, width)
            null -> emptyRenderer.render(NodeListRow.Empty(""), width)
        }
    }
}

private abstract class WidthAwareRenderer : JPanel() {
    var availableWidth: Int = 480

    override fun getPreferredSize(): Dimension {
        val targetWidth = availableWidth.coerceAtLeast(120)
        if (width != targetWidth) setSize(targetWidth, height.coerceAtLeast(0))
        val preferred = super.getPreferredSize()
        return Dimension(targetWidth, preferred.height.coerceAtLeast(1))
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

private class NodeItemRenderer : WidthAwareRenderer() {
    private val titleArea = Ui.wrapText("", 15, Ui.TEXT, bold = true, selectable = false)
    private val metricArea = Ui.wrapText("", 18, Ui.TEXT, bold = true, selectable = false)
    private val subArea = Ui.wrapText("", 12, Ui.MUTED, selectable = false)

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = true
        background = Ui.CARD
        titleArea.font = Ui.font(15, true)
        metricArea.font = Ui.font(18, true)
        subArea.font = Ui.font(12)
        add(titleArea)
        add(metricArea)
        add(subArea)
    }

    fun render(row: NodeListRow.Item, isSelected: Boolean, hasFocus: Boolean, width: Int): NodeItemRenderer {
        availableWidth = width
        val item = row.item
        val now = System.currentTimeMillis()
        val quarantined = item.quarantineUntilMs > now
        background = if (isSelected) Ui.CARD_HOVER else Ui.CARD
        val borderColor = when {
            hasFocus -> Ui.FOCUS_RING
            isSelected -> Ui.ACCENT
            else -> Ui.BORDER
        }
        border = BorderFactory.createCompoundBorder(
            LineBorder(borderColor, 1, true),
            EmptyBorder(10, 12, 10, 12),
        )

        val tags = ArrayList<String>()
        if (item.active) tags.add("当前")
        if (row.group == NodeDisplayGroup.POOL) tags.add("优选池")
        if (item.stable) tags.add("稳定")
        if (item.manualLocked) tags.add("手动")
        if (quarantined) tags.add("隔离")
        if (item.inFlight) tags.add("测速中") else if (item.retestAfterMs > now) tags.add("待复测")

        val name = item.node.name.ifBlank { "${item.node.server}:${item.node.port}" }
        val prefix = when {
            item.active -> "● "
            row.group == NodeDisplayGroup.POOL && item.poolRank != null -> "#${item.poolRank} "
            else -> ""
        }
        val tagText = if (tags.isEmpty()) "" else "  " + tags.joinToString(" ") { "[$it]" }
        titleArea.text = "$prefix$name$tagText"
        titleArea.foreground = when {
            item.active -> Ui.GREEN
            quarantined -> Ui.DANGER
            else -> Ui.TEXT
        }

        val speed = item.rankingSpeedMbps
        val hasSamples = item.rankingSampleCount > 0
        val speedText = if (speed > 0.0) "${NodeUiFormat.speedMbps(speed)} Mbps" else "--"
        val sampleText = if (hasSamples) "${item.rankingSampleCount} 样本" else "无有效排名样本"
        val updatedAt = item.rankingUpdatedAtMs.takeIf { it > 0L }
            ?: item.lastTestedAtMs.takeIf { it > 0L }
            ?: item.sampledAtMs
        val updateText = if (updatedAt > 0L) "更新 ${NodeUiFormat.nodeTime(updatedAt)}" else "更新 --"
        metricArea.text = "$speedText · $sampleText · $updateText"
        metricArea.foreground = if (hasSamples && speed > 0.0) Ui.TEXT else Ui.MUTED

        subArea.text = "状态：${item.status}"
        return this
    }
}

private class NodeHeaderRenderer : WidthAwareRenderer() {
    private val headerArea = Ui.wrapText("", 14, Ui.ACCENT, bold = true, selectable = false)

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        border = EmptyBorder(8, 2, 4, 2)
        headerArea.font = Ui.font(14, true)
        add(headerArea)
    }

    fun render(row: NodeListRow.Header, width: Int): NodeHeaderRenderer {
        availableWidth = width
        val arrow = if (row.expanded) "▾" else "▸"
        headerArea.text = "$arrow ${row.group.title}（${row.count}）"
        headerArea.foreground = if (row.expanded) Ui.ACCENT else Ui.MUTED
        return this
    }
}

private class NodeEmptyRenderer : WidthAwareRenderer() {
    private val messageArea = Ui.wrapText("", 13, Ui.MUTED, selectable = false)

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        border = EmptyBorder(12, 4, 12, 4)
        add(messageArea)
    }

    fun render(row: NodeListRow.Empty, width: Int): NodeEmptyRenderer {
        availableWidth = width
        messageArea.text = row.message
        return this
    }
}
