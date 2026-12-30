package com.vapk.desktop

import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * Virtualized node list following the design spec:
 * 72px rows with rank marker, name/badges + endpoint, right-aligned ranking metric;
 * 36px collapsible group headers. Click selects, double-click / Enter opens detail.
 */
class NodeListPanel : JPanel(BorderLayout()) {
    val model = NodeListModel()
    val list: JList<NodeListRow> = JList(model)
    private val scroll = JScrollPane(list)

    var onSelectionChanged: ((NodeDisplayItem?) -> Unit)? = null
    var onOpenDetail: ((NodeDisplayItem) -> Unit)? = null
    private var suppressSelection = false

    init {
        isOpaque = true
        background = Ui.BG
        border = EmptyBorder(0, Ui.SPACE_24, Ui.SPACE_16, Ui.SPACE_24)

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
            putClientProperty("JList.focusWidth", 1)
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

        list.addListSelectionListener { e ->
            if (!e.valueIsAdjusting && !suppressSelection) {
                onSelectionChanged?.invoke(selectedItem())
            }
        }
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val index = list.locationToIndex(e.point)
                if (index < 0) return
                val bounds = list.getCellBounds(index, index) ?: return
                if (!bounds.contains(e.point)) return
                val row = model.rowAt(index) ?: return
                if (row is NodeListRow.Header) {
                    preserveView { model.toggleGroup(row.group) }
                    list.clearSelection()
                    onSelectionChanged?.invoke(null)
                } else if (row is NodeListRow.Item && e.clickCount >= 2) {
                    onOpenDetail?.invoke(row.item)
                }
            }
        })
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val row = model.rowAt(list.selectedIndex)
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    when (row) {
                        is NodeListRow.Item -> onOpenDetail?.invoke(row.item)
                        is NodeListRow.Header -> {
                            preserveView { model.toggleGroup(row.group) }
                            list.clearSelection()
                            onSelectionChanged?.invoke(null)
                        }
                        else -> return
                    }
                    e.consume()
                }
            }
        })
    }

    fun updateData(catalog: NodeDisplayCatalog?, nowMs: Long) {
        preserveView { model.updateCatalog(catalog, nowMs) }
        onSelectionChanged?.invoke(selectedItem())
    }

    fun setQuery(query: String) {
        preserveView { model.setQuery(query) }
        onSelectionChanged?.invoke(selectedItem())
    }

    fun setFilter(filter: NodeStatusFilter) {
        preserveView { model.setFilter(filter) }
        onSelectionChanged?.invoke(selectedItem())
    }

    fun selectedItem(): NodeDisplayItem? = model.itemAt(list.selectedIndex)

    fun clearSelection() {
        list.clearSelection()
        onSelectionChanged?.invoke(null)
    }

    fun refreshViewport() {
        list.revalidate()
        list.repaint()
    }

    private fun preserveView(update: () -> Unit) {
        suppressSelection = true
        val selectedKey = selectedItem()?.nodeKey
        val scrollValue = scroll.verticalScrollBar.value
        update()
        if (selectedKey != null) {
            val index = model.indexOfKey(selectedKey)
            if (index >= 0) list.selectedIndex = index else list.clearSelection()
        } else if (list.selectedIndex >= model.rowCount) {
            list.clearSelection()
        }
        suppressSelection = false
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
        val width = (list?.width ?: 0).let { if (it > 0) it else 760 }
        return when (value) {
            is NodeListRow.Item -> itemRenderer.render(value, isSelected, cellHasFocus, width)
            is NodeListRow.Header -> headerRenderer.render(value, width)
            is NodeListRow.Empty -> emptyRenderer.render(value, width)
            null -> emptyRenderer.render(NodeListRow.Empty(""), width)
        }
    }
}

private class NodeItemRenderer : JPanel(BorderLayout(12, 0)) {
    private var selectedState = false
    private var focusState = false

    private val rankLabel = JLabel("", SwingConstants.CENTER).apply {
        font = Ui.font(12, true)
        foreground = Ui.TEXT_TERTIARY
    }
    private val nameLabel = JLabel("").apply {
        font = Ui.font(14, true)
        foreground = Ui.TEXT
        iconTextGap = 6
    }
    private val badgesRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
    }
    private val topLine = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        add(nameLabel)
    }
    private val endpointLabel = JLabel("").apply {
        font = Ui.monoFont(12)
        foreground = Ui.TEXT_TERTIARY
        alignmentX = Component.LEFT_ALIGNMENT
    }
    private val leftPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        preferredSize = Dimension(32, 0)
        add(rankLabel, BorderLayout.CENTER)
    }
    private val middlePanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        add(topLine)
        add(Ui.spacer(2))
        add(endpointLabel)
    }
    private val metricLabel = JLabel("").apply {
        font = Ui.font(18, true)
        foreground = Ui.TEXT
        horizontalAlignment = SwingConstants.RIGHT
        alignmentX = Component.RIGHT_ALIGNMENT
    }
    private val metricSub = JLabel("").apply {
        font = Ui.font(12)
        foreground = Ui.TEXT_TERTIARY
        horizontalAlignment = SwingConstants.RIGHT
        alignmentX = Component.RIGHT_ALIGNMENT
    }
    private val rightPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        preferredSize = Dimension(156, 0)
        add(metricLabel)
        add(Ui.spacer(2))
        add(metricSub)
    }

    init {
        isOpaque = false
        border = EmptyBorder(10, 12, 10, 12)
        add(leftPanel, BorderLayout.WEST)
        add(middlePanel, BorderLayout.CENTER)
        add(rightPanel, BorderLayout.EAST)
        // Keep topLine aligned to left; badges are shown inline by rebuilding its child list.
        topLine.removeAll()
    }

    fun render(row: NodeListRow.Item, isSelected: Boolean, hasFocus: Boolean, width: Int): NodeItemRenderer {
        selectedState = isSelected
        focusState = hasFocus
        val item = row.item
        val now = System.currentTimeMillis()
        val quarantined = item.quarantineUntilMs > now

        val name = item.node.name.ifBlank { "${item.node.server}:${item.node.port}" }
        val endpoint = "${item.node.server}:${item.node.port}"

        // Rank marker; active state is shown by the green dot before the node name.
        rankLabel.icon = null
        rankLabel.text = if (row.group == NodeDisplayGroup.POOL && item.poolRank != null) "#${item.poolRank}" else "·"
        rankLabel.foreground = if (item.active) Ui.SUCCESS else Ui.TEXT_TERTIARY

        val tagSpecs = ArrayList<Pair<String, Ui.Tone>>()
        if (item.active) tagSpecs.add("当前" to Ui.Tone.SUCCESS)
        if (row.group == NodeDisplayGroup.POOL && !item.active) tagSpecs.add("优选池" to Ui.Tone.ACCENT)
        if (item.manualLocked) tagSpecs.add("手动" to Ui.Tone.ACCENT)
        if (item.stable) tagSpecs.add("稳定" to Ui.Tone.NEUTRAL)
        if (quarantined) tagSpecs.add("隔离" to Ui.Tone.DANGER)
        if (row.group == NodeDisplayGroup.TESTED && item.status.contains("未达标")) {
            tagSpecs.add("未达标" to Ui.Tone.DANGER)
        }
        if (item.inFlight) tagSpecs.add("测速中" to Ui.Tone.ACCENT)
        else if (item.retestAfterMs > now) tagSpecs.add("待复测" to Ui.Tone.WARNING)

        val shownTags = tagSpecs.take(3)
        topLine.removeAll()
        val badgesWidth = shownTags.size * 54 + shownTags.size * 6 + 12
        val textWidth = ((width - 24 - 32 - 156 - 24 - badgesWidth).coerceAtLeast(80))
        val fm = nameLabel.getFontMetrics(nameLabel.font)
        val nameText = Ui.ellipsizeToWidth(name, fm, textWidth, middle = false)
        nameLabel.text = nameText
        nameLabel.toolTipText = name
        nameLabel.icon = if (item.active) Ui.dotIcon(Ui.SUCCESS, 8) else null
        nameLabel.foreground = if (quarantined) Ui.TEXT_SECONDARY else Ui.TEXT
        topLine.add(nameLabel)
        shownTags.forEach { (text, tone) ->
            topLine.add(Ui.badge(text, tone))
        }
        if (tagSpecs.size > 3) topLine.add(Ui.badge("+${tagSpecs.size - 3}", Ui.Tone.NEUTRAL))

        val efm = endpointLabel.getFontMetrics(endpointLabel.font)
        val endpointText = Ui.ellipsizeToWidth(endpoint, efm, (width - 24 - 32 - 156 - 24).coerceAtLeast(100), middle = true)
        endpointLabel.text = endpointText
        endpointLabel.toolTipText = endpoint

        val hasSamples = item.rankingSampleCount > 0
        val speedText = if (item.rankingSpeedMbps > 0.0) {
            "${NodeUiFormat.speedMbps(item.rankingSpeedMbps)} Mbps"
        } else "--"
        metricLabel.text = speedText
        metricLabel.foreground = if (hasSamples && item.rankingSpeedMbps > 0.0) Ui.TEXT else Ui.TEXT_TERTIARY
        val updatedAt = item.rankingUpdatedAtMs.takeIf { it > 0L } ?: item.lastTestedAtMs.takeIf { it > 0L }
        val sub = when {
            hasSamples && updatedAt != null -> "${item.rankingSampleCount} 个样本 · 更新 ${NodeUiFormat.nodeTime(updatedAt, seconds = false)}"
            item.rankingSpeedMbps > 0.0 -> "无有效排名样本"
            else -> "暂无有效排名样本"
        }
        metricSub.text = Ui.ellipsizeToWidth(sub, metricSub.getFontMetrics(metricSub.font), 156, middle = false)
        metricSub.toolTipText = sub
        toolTipText = "$name · $endpoint"
        return this
    }

    // Fixed preferred width: returning the current list width here makes JList's preferred width
    // follow its own width, so after the window shrinks the list stays wider than the viewport
    // and the right-hand metric column is clipped off-screen.
    override fun getPreferredSize(): Dimension = Dimension(320, 72)

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, 72)

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val bg = if (selectedState) Ui.SURFACE_HOVER else Ui.SURFACE
        g2.color = bg
        g2.fill(RoundRectangle2D.Float(0f, 1f, width.toFloat(), (height - 2).toFloat(), 12f, 12f))
        g2.color = when {
            focusState -> Ui.FOCUS_RING
            selectedState -> Ui.ACCENT
            else -> Ui.BORDER
        }
        g2.stroke = BasicStroke(if (selectedState || focusState) 1.5f else 1f)
        g2.draw(RoundRectangle2D.Float(0.5f, 1.5f, width - 1f, height - 3f, 11f, 11f))
        if (selectedState) {
            g2.color = Ui.ACCENT
            g2.fillRoundRect(0, 6, 3, height - 12, 3, 3)
        }
        g2.dispose()
    }
}

private class NodeHeaderRenderer : JPanel(BorderLayout()) {
    private val iconLabel = JLabel()
    private val titleLabel = JLabel().apply { font = Ui.font(14, true) }
    private val countLabel = JLabel().apply { font = Ui.font(12); foreground = Ui.TEXT_TERTIARY }

    init {
        isOpaque = false
        border = EmptyBorder(8, 4, 4, 4)
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(iconLabel)
            add(titleLabel)
            add(countLabel)
        }
        add(row, BorderLayout.CENTER)
    }

    fun render(row: NodeListRow.Header, width: Int): NodeHeaderRenderer {
        iconLabel.icon = Ui.icon(if (row.expanded) "chevron_down" else "chevron_right", 16, Ui.TEXT_TERTIARY)
        titleLabel.text = row.group.title
        titleLabel.foreground = if (row.expanded) Ui.TEXT else Ui.TEXT_SECONDARY
        countLabel.text = if (row.count != row.totalCount) "${row.count}/${row.totalCount}" else row.count.toString()
        return this
    }

    override fun getPreferredSize(): Dimension = Dimension(240, 38)
    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, 38)
}

private class NodeEmptyRenderer : JPanel(BorderLayout()) {
    private val messageLabel = JLabel("").apply {
        font = Ui.font(13)
        foreground = Ui.TEXT_TERTIARY
    }

    init {
        isOpaque = false
        border = EmptyBorder(24, 8, 24, 8)
        add(messageLabel, BorderLayout.CENTER)
    }

    fun render(row: NodeListRow.Empty, width: Int): NodeEmptyRenderer {
        messageLabel.text = row.message
        return this
    }

    override fun getPreferredSize(): Dimension = Dimension(240, 56)
    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, 56)
}
