package com.vapk.desktop

import com.vapk.core.config.AboutInfo
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.rules.DirectDomainRules
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayClassifier
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeDisplayText
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Frame
import java.awt.Graphics
import java.awt.GraphicsEnvironment
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Rectangle
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

fun main(args: Array<String>) {
    runCatching { System.setProperty("java.net.preferIPv4Stack", "true") }
    if (args.contains("--restore-proxy")) {
        DesktopStore.init()
        WindowsProxyManager.disable()
        return
    }
    if (args.contains("--selftest")) {
        DesktopSelfTest.run(args)
        return
    }
    SwingUtilities.invokeLater {
        Ui.installTheme()
        DesktopStore.init()
        val window = MainWindow(startMinimized = args.contains("--minimized"))
        window.start()
    }
}

/** Grid that always lays out equal-width, equal-height cells and switches column count on resize. */
private class EqualGridPanel(
    private val cards: List<JComponent>,
    private val gap: Int,
    private val columnsFor: (Int) -> Int,
) : JPanel() {
    private var columns = -1

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        cards.forEach { add(it) }
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) = updateColumns()
        })
        updateColumns(2)
    }

    private fun updateColumns(forceWidth: Int? = null) {
        val w = forceWidth ?: width
        val cols = columnsFor(w.coerceAtLeast(1)).coerceAtLeast(1)
        if (cols == columns) return
        columns = cols
        val rows = ((cards.size + cols - 1) / cols).coerceAtLeast(1)
        layout = GridLayout(rows, cols, gap, gap)
        revalidate()
        repaint()
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** Simple vertical stack: full container width per child, content-driven heights. */
private class VerticalStackLayout : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: Component?) {}
    override fun removeLayoutComponent(comp: Component?) {}
    private fun visibleChildren(parent: java.awt.Container): List<Component> =
        (0 until parent.componentCount).map { parent.getComponent(it) }.filter { it.isVisible }
    override fun preferredLayoutSize(parent: java.awt.Container): Dimension {
        val insets = parent.insets
        val kids = visibleChildren(parent)
        val w = kids.maxOfOrNull { it.preferredSize.width } ?: 0
        val h = kids.sumOf { it.preferredSize.height }
        return Dimension(w + insets.left + insets.right, h + insets.top + insets.bottom)
    }
    override fun minimumLayoutSize(parent: java.awt.Container): Dimension = preferredLayoutSize(parent)
    override fun layoutContainer(parent: java.awt.Container) {
        val insets = parent.insets
        val w = (parent.width - insets.left - insets.right).coerceAtLeast(0)
        var y = insets.top
        for (child in visibleChildren(parent)) {
            val ph = child.preferredSize.height
            child.setBounds(insets.left, y, w, ph)
            y += ph
        }
    }
}

private class SidebarNavItem(
    pageName: String,
    val iconName: String,
    private val onClick: () -> Unit,
) : JPanel(BorderLayout()) {
    private var selected = false
    private var collapsed = false
    private var hovered = false
    private val indicator = JPanel().apply {
        isOpaque = true
        background = Ui.ACCENT
        preferredSize = Dimension(3, 0)
    }
    private val iconLabel = JLabel(Ui.icon(iconName, 20, Ui.TEXT_SECONDARY))
    private val textLabel = JLabel(pageName).apply {
        font = Ui.font(14)
        foreground = Ui.TEXT_SECONDARY
    }
    private val content = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
        isOpaque = false
        border = EmptyBorder(0, 12, 0, 8)
        add(iconLabel)
        add(textLabel)
    }

    init {
        isOpaque = false
        preferredSize = Dimension(176, 40)
        maximumSize = Dimension(176, 40)
        minimumSize = Dimension(176, 40)
        alignmentX = Component.LEFT_ALIGNMENT
        add(indicator, BorderLayout.WEST)
        add(content, BorderLayout.CENTER)
        isFocusable = true
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        toolTipText = pageName
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { onClick() }
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_SPACE) {
                    onClick()
                    e.consume()
                }
            }
        })
    }

    fun setSelected(value: Boolean) {
        selected = value
        repaint()
    }

    fun setCollapsed(value: Boolean) {
        collapsed = value
        textLabel.isVisible = !value
        val itemWidth = if (value) 40 else 176
        preferredSize = Dimension(itemWidth, 40)
        maximumSize = Dimension(itemWidth, 40)
        minimumSize = Dimension(itemWidth, 40)
        content.layout = if (value) FlowLayout(FlowLayout.CENTER, 0, 0) else FlowLayout(FlowLayout.LEFT, 10, 0)
        content.border = if (value) EmptyBorder(0, 0, 0, 0) else EmptyBorder(0, 12, 0, 8)
        revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        val bg = when {
            selected -> Ui.ACCENT_SOFT
            hovered -> Ui.SURFACE_HOVER
            else -> Ui.SIDEBAR
        }
        g2.color = bg
        g2.fillRoundRect(0, 0, width, height, 8, 8)
        g2.dispose()
        indicator.isVisible = selected
        iconLabel.icon = Ui.icon(iconName, 20, if (selected) Ui.TEXT else Ui.TEXT_SECONDARY)
        textLabel.foreground = if (selected) Ui.TEXT else Ui.TEXT_SECONDARY
        textLabel.font = Ui.font(14, selected)
        super.paintComponent(g)
        if (isFocusOwner) {
            val g3 = g.create() as java.awt.Graphics2D
            g3.color = Ui.FOCUS_RING
            g3.stroke = java.awt.BasicStroke(1f)
            g3.drawRoundRect(1, 1, width - 2, height - 2, 8, 8)
            g3.dispose()
        }
    }
}

private class MainWindow(private val startMinimized: Boolean) : JFrame(), DesktopListener {
    private val cardLayout = CardLayout()
    private val centerPanel = JPanel(cardLayout).apply { background = Ui.BG }
    private val navItems = LinkedHashMap<String, SidebarNavItem>()
    private val navNames = listOf("首页", "节点与评分", "订阅管理", "设置")
    private val navIcons = mapOf(
        "首页" to "nav_home",
        "节点与评分" to "nav_nodes",
        "订阅管理" to "nav_subs",
        "设置" to "nav_settings",
    )

    private lateinit var sidebarPanel: JPanel
    private lateinit var brandTitle: JLabel
    private lateinit var brandVersion: JLabel
    private lateinit var brandIconLabel: JLabel
    private lateinit var collapseButton: JButton
    private lateinit var sidebarStatusDot: JLabel
    private lateinit var sidebarStatusLabel: JLabel
    private var sidebarCollapsed = false
    private var sidebarUserChoice: Boolean? = null

    // Home
    private lateinit var homeStatusBadge: Ui.BadgeLabel
    private lateinit var homeStatusTitle: JLabel
    private lateinit var homeSubLine: JLabel
    private lateinit var homeNodeLine: JLabel
    private lateinit var homeEndpointLine: JLabel
    private lateinit var connectButton: JButton
    private lateinit var refreshButton: JButton
    private lateinit var homeRankValue: JLabel
    private lateinit var homeRankSub: JLabel
    private lateinit var homeRefValue: JLabel
    private lateinit var homeRefSub: JLabel
    private lateinit var homeDecisionValue: JLabel
    private lateinit var homeDecisionSub: JLabel
    private lateinit var homeExitLabel: JLabel
    private lateinit var homeSocksLabel: JLabel
    private lateinit var homeHttpLabel: JLabel
    private lateinit var homeProxySwitch: Ui.Switch
    private lateinit var homeProxyStatus: Ui.BadgeLabel
    private lateinit var homeProxyHint: JLabel
    private lateinit var homeTaskLabel: JLabel
    private lateinit var homeErrorLabel: JLabel
    private var updatingProxy = false

    // Nodes
    private lateinit var nodesHealthBadge: Ui.BadgeLabel
    private lateinit var autoSwitch: Ui.Switch
    private lateinit var autoStatusLabel: JLabel
    private lateinit var nodesSummary: JTextArea
    private lateinit var nodeSearchField: JTextField
    private lateinit var nodeSearchClear: JButton
    private lateinit var nodesFilterChips: LinkedHashMap<NodeStatusFilter, JToggleButton>
    private var activeNodeFilter: NodeStatusFilter = NodeStatusFilter.ALL
    private var updatingAutoSwitch = false
    private lateinit var nodeListPanel: NodeListPanel
    private lateinit var nodeSelectionLabel: JLabel
    private lateinit var nodeSetCurrentButton: JButton
    private lateinit var nodeDetailButton: JButton
    private lateinit var nodesFeedbackLabel: JLabel
    private lateinit var nodesMoreButton: JButton
    private var nodesRefreshTimer: Timer? = null
    private var nodesFeedbackTimer: Timer? = null
    private var selectedNodeItem: NodeDisplayItem? = null

    // Subscriptions
    private lateinit var subsSummaryLabel: JLabel
    private lateinit var subsCardsPanel: JPanel

    // Settings
    private lateinit var settingsTabButtons: List<SettingsTabButton>
    private lateinit var settingsContentPanel: JPanel
    private lateinit var settingsCardLayout: CardLayout
    private lateinit var settingsSaveBar: JPanel
    private lateinit var settingsMessage: JLabel
    private lateinit var setAutoConnect: Ui.Switch
    private lateinit var setAutoSelect: Ui.Switch
    private lateinit var setMinimizeTray: Ui.Switch
    private lateinit var setDiagnosticsEnabled: Ui.Switch
    private lateinit var setDiagnosticsDeepEnabled: Ui.Switch
    private lateinit var setSocksPort: JTextField
    private lateinit var setHttpPort: JTextField
    private lateinit var setRefreshInterval: JTextField
    private lateinit var setConcurrency: JTextField
    private lateinit var setSpeedBytes: JTextField
    private lateinit var setLatencyUrl: JTextField
    private lateinit var setSpeedUrl: JTextField
    private lateinit var setGfwUrl: JTextField
    private lateinit var setGeositeUrl: JTextField
    private lateinit var setGeoipUrl: JTextField
    private lateinit var setDirectDomains: JTextField
    private lateinit var setDirectDns: JTextField
    private lateinit var ruleUpdatedLabel: JLabel
    private var currentSettingsTab = 0

    private var trayIcon: TrayIcon? = null
    private var lastNormalBounds: Rectangle? = null
    private var lastUpdateRunning = false
    private var lastNodeKey: String? = null
    private var lastRunning = false
    private var lastHealthHealthy = true
    private var lastSubId: String? = null
    private var lastStatusText = ""
    private var lastActiveLabel = "--"
    private var lastActiveSpeedMbps = 0.0
    private var lastActiveLatencyMs = -1L
    private var lastActiveRankingSpeedMbps = 0.0
    private var lastActiveRankingSampleCount = 0
    private var lastActiveRefSpeedMbps: Double? = null
    private var lastActiveRefMeasuredAtMs = 0L
    private var lastActiveRefSource: ActiveRefSource? = null

    fun start() {
        title = "Vapk"
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        runCatching { DesktopStore.init() }
        applyInitialWindowBounds()
        runCatching {
            val icons = ArrayList<java.awt.Image>()
            for (size in listOf(16, 24, 32, 48, 64, 128, 256)) icons.add(Ui.brandIconImage(size))
            iconImages = icons
            iconImage = Ui.brandIconImage(64)
        }
        val root = JPanel(BorderLayout()).apply { background = Ui.BG; isOpaque = true }
        contentPane = root
        root.isFocusable = true
        sidebarPanel = buildSidebar()
        root.add(sidebarPanel, BorderLayout.WEST)
        centerPanel.add(Ui.paddedScroll(buildHomePage()), "首页")
        centerPanel.add(buildNodesPage(), "节点与评分")
        centerPanel.add(Ui.paddedScroll(buildSubscriptionsPage()), "订阅管理")
        centerPanel.add(buildSettingsPage(), "设置")
        root.add(centerPanel, BorderLayout.CENTER)

        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) = onCloseRequest()
        })
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                captureNormalBounds()
                adaptSidebar()
            }
            override fun componentMoved(e: ComponentEvent?) = captureNormalBounds()
        })
        addWindowStateListener { event ->
            if ((event.newState and Frame.MAXIMIZED_BOTH) == 0) captureNormalBounds()
        }
        setupTray()
        DesktopRuntime.addListener(this)
        DesktopController.initialize()
        loadSettingsUi()
        reloadSubscriptions()
        refreshNodesNow()
        renderState(DesktopRuntime.state())
        showCard("首页")
        if (startMinimized && trayIcon != null) isVisible = false else { isVisible = true; toFront() }
        adaptSidebar()
        SwingUtilities.invokeLater { contentPane.requestFocusInWindow() }
    }

    private fun applyInitialWindowBounds() {
        val screen = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        }.getOrNull()?.takeIf { it.width > 0 && it.height > 0 }
            ?: runCatching {
                GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
            }.getOrElse { Rectangle(0, 0, 1280, 800) }
        val minW = minOf(920, screen.width)
        val minH = minOf(600, screen.height)
        minimumSize = Dimension(minW, minH)
        val defaultW = minOf(1120, maxOf(960, (screen.width * 0.8).toInt())).coerceAtMost(screen.width)
        val defaultH = minOf(720, maxOf(640, (screen.height * 0.8).toInt())).coerceAtMost(screen.height)
        val defaultRect = Rectangle(
            screen.x + (screen.width - defaultW) / 2,
            screen.y + (screen.height - defaultH) / 2,
            defaultW, defaultH,
        )
        val saved = runCatching { DesktopStore.loadWindowBounds() }.getOrNull()
        var rect = defaultRect
        var maximized = false
        if (saved != null) {
            val w = saved.width.coerceIn(minW, screen.width)
            val h = saved.height.coerceIn(minH, screen.height)
            if (saved.x != null && saved.y != null) {
                val candidate = Rectangle(saved.x, saved.y, w, h)
                val visible = screen.intersection(candidate)
                if (visible.width >= 160 && visible.height >= 80) {
                    rect = candidate
                    maximized = saved.maximized
                }
            } else {
                rect = Rectangle(screen.x + (screen.width - w) / 2, screen.y + (screen.height - h) / 2, w, h)
                maximized = saved.maximized
            }
        }
        lastNormalBounds = Rectangle(rect)
        bounds = rect
        if (maximized) extendedState = Frame.MAXIMIZED_BOTH
    }

    private fun captureNormalBounds() {
        val state = extendedState
        if ((state and Frame.MAXIMIZED_BOTH) == 0 && (state and Frame.ICONIFIED) == 0) {
            val b = bounds
            if (b.width > 0 && b.height > 0) lastNormalBounds = Rectangle(b)
        }
    }

    private fun saveWindowBoundsNow() {
        val maximized = (extendedState and Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH
        val iconified = (extendedState and Frame.ICONIFIED) != 0
        val b = if (maximized || iconified) lastNormalBounds else bounds.takeIf { it.width > 0 } ?: lastNormalBounds
        if (b != null && b.width > 0 && b.height > 0) {
            runCatching { DesktopStore.saveWindowBounds(b.x, b.y, b.width, b.height, maximized) }
        }
    }

    private fun buildSidebar(): JPanel {
        val side = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.SIDEBAR
            border = EmptyBorder(0, 12, 12, 12)
            preferredSize = Dimension(200, 0)
        }
        val top = JPanel().apply {
            layout = VerticalStackLayout()
            isOpaque = false
        }
        val brand = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            preferredSize = Dimension(176, 56)
            minimumSize = Dimension(176, 56)
            maximumSize = Dimension(176, 56)
            border = EmptyBorder(10, 4, 0, 0)
        }
        brandIconLabel = JLabel(javax.swing.ImageIcon(Ui.brandIconImage(32)))
        brandTitle = Ui.label("Vapk", 18, Ui.TEXT, true)
        val brandText = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(brandTitle)
            brandVersion = Ui.label("版本 ${DesktopStore.APP_VERSION}", 11, Ui.TEXT_TERTIARY)
            add(brandVersion)
        }
        brand.add(brandIconLabel)
        brand.add(brandText)
        top.add(brand)
        top.add(Ui.spacer(10))
        navNames.forEachIndexed { index, name ->
            val item = SidebarNavItem(name, navIcons.getValue(name)) { showCard(name) }
            navItems[name] = item
            top.add(item)
            if (index < navNames.lastIndex) top.add(Ui.spacer(4))
        }
        side.add(top, BorderLayout.NORTH)

        val bottom = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        val statusRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = EmptyBorder(0, 8, 6, 0)
        }
        sidebarStatusDot = Ui.dot(Ui.DISABLED, 8)
        sidebarStatusLabel = Ui.label("未连接", 12, Ui.TEXT_TERTIARY)
        statusRow.add(sidebarStatusDot)
        statusRow.add(sidebarStatusLabel)
        bottom.add(statusRow)
        collapseButton = Ui.iconButton("sidebar_collapse", "收起侧栏", size = 32) { toggleSidebar() }
        collapseButton.alignmentX = Component.LEFT_ALIGNMENT
        bottom.add(collapseButton)
        side.add(bottom, BorderLayout.SOUTH)
        return side
    }

    private fun toggleSidebar() {
        val expanded = sidebarCollapsed
        sidebarUserChoice = expanded
        setSidebarCollapsed(!expanded)
    }

    private fun adaptSidebar() {
        if (width <= 0) return
        val choice = sidebarUserChoice
        setSidebarCollapsed(if (choice != null) !choice else width < 1000)
    }

    private fun setSidebarCollapsed(collapsed: Boolean) {
        if (sidebarCollapsed == collapsed && ::collapseButton.isInitialized) {
            // still ensure state applied once
        }
        sidebarCollapsed = collapsed
        if (!::sidebarPanel.isInitialized) return
        sidebarPanel.preferredSize = Dimension(if (collapsed) 64 else 200, 0)
        brandIconLabel.isVisible = true
        brandTitle.isVisible = !collapsed
        brandVersion.isVisible = !collapsed
        sidebarStatusLabel.isVisible = !collapsed
        navItems.values.forEach { it.setCollapsed(collapsed) }
        collapseButton.icon = Ui.icon(if (collapsed) "sidebar_expand" else "sidebar_collapse", 16, Ui.TEXT_SECONDARY)
        collapseButton.toolTipText = if (collapsed) "展开侧栏" else "收起侧栏"
        sidebarPanel.revalidate()
        sidebarPanel.repaint()
    }

    private fun pageHeader(title: String, right: JComponent? = null, subtitle: JLabel? = null): JPanel {
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = EmptyBorder(0, 0, 16, 0)
        }
        val left = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(Ui.label(title, 22, Ui.TEXT, true))
            if (subtitle != null) {
                add(Ui.spacer(2))
                add(subtitle)
            }
        }
        header.add(left, BorderLayout.CENTER)
        if (right != null) {
            val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                isOpaque = false
                add(right)
            }
            header.add(rightPanel, BorderLayout.EAST)
        }
        header.maximumSize = Dimension(Int.MAX_VALUE, header.preferredSize.height)
        return header
    }

    // ==================== Home ====================

    private fun buildHomePage(): JPanel {
        val root = Ui.panel()
        homeStatusBadge = Ui.badge("未连接", Ui.Tone.NEUTRAL)
        val helpButton = Ui.button("使用说明", ghost = true) { showUsageDialog() }
        val headerRight = Ui.flowRow(8).apply {
            add(homeStatusBadge)
            add(helpButton)
        }
        root.add(pageHeader("首页", headerRight))
        root.add(buildConnectionCard())
        root.add(Ui.spacer(12))
        root.add(buildKpiGrid())
        root.add(Ui.spacer(12))
        root.add(buildSystemProxyCard())
        root.add(Ui.spacer(12))
        root.add(buildHomeTaskBar())
        root.add(Ui.spacer(4))
        homeErrorLabel = Ui.label("", 12, Ui.DANGER)
        homeErrorLabel.isVisible = false
        root.add(homeErrorLabel)
        return root
    }

    private fun buildConnectionCard(): JPanel {
        val card = Ui.surfacePanel(BorderLayout(16, 0))
        val left = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        val statusRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        statusRow.add(Ui.dot(Ui.DISABLED, 10).also { homeStatusDotInCard = it })
        homeStatusTitle = Ui.label("未连接", 20, Ui.TEXT, true)
        statusRow.add(homeStatusTitle)
        left.add(statusRow)
        left.add(Ui.spacer(6))
        homeSubLine = Ui.label("订阅：无 · 当前节点：未选择", 13, Ui.TEXT_SECONDARY)
        homeNodeLine = Ui.label("", 13, Ui.TEXT_SECONDARY)
        homeNodeLine.isVisible = false
        homeEndpointLine = Ui.label("", 12, Ui.TEXT_TERTIARY)
        left.add(homeSubLine)
        left.add(Ui.spacer(2))
        left.add(homeEndpointLine)
        card.add(left, BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        refreshButton = Ui.button("立即刷新", iconName = "refresh") { DesktopController.refreshActive() }
        connectButton = Ui.button("连接", primary = true) { DesktopController.toggleConnection() }
        actions.add(refreshButton)
        actions.add(connectButton)
        card.add(actions, BorderLayout.EAST)
        return card
    }

    private lateinit var homeStatusDotInCard: JLabel

    private fun kpiCard(title: String, valueFont: Font): Triple<JPanel, JLabel, JLabel> {
        val card = Ui.card()
        card.add(Ui.label(title, 12, Ui.TEXT_TERTIARY, true))
        card.add(Ui.spacer(8))
        val value = JLabel("--").apply {
            font = valueFont
            foreground = Ui.TEXT
            alignmentX = Component.LEFT_ALIGNMENT
        }
        card.add(value)
        card.add(Ui.spacer(6))
        val sub = JLabel("").apply {
            font = Ui.font(12)
            foreground = Ui.TEXT_TERTIARY
            alignmentX = Component.LEFT_ALIGNMENT
        }
        card.add(sub)
        card.maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        return Triple(card, value, sub)
    }

    private fun buildKpiGrid(): JPanel {
        val (rankCard, rankValue, rankSub) = kpiCard("调度排名", Ui.metricFont())
        val (refCard, refValue, refSub) = kpiCard("当前基准", Ui.metricFont())
        val (decisionCard, decisionValue, decisionSub) = kpiCard("最近决策", Ui.font(18, true))
        homeRankValue = rankValue; homeRankSub = rankSub
        homeRefValue = refValue; homeRefSub = refSub
        homeDecisionValue = decisionValue; homeDecisionSub = decisionSub

        val exitCard = Ui.card()
        exitCard.add(Ui.label("出口与本地代理", 12, Ui.TEXT_TERTIARY, true))
        exitCard.add(Ui.spacer(8))
        homeExitLabel = JLabel("出口：--").apply {
            font = Ui.font(13)
            foreground = Ui.TEXT
            alignmentX = Component.LEFT_ALIGNMENT
        }
        homeSocksLabel = JLabel("").apply { font = Ui.monoFont(12); foreground = Ui.TEXT_SECONDARY; alignmentX = Component.LEFT_ALIGNMENT }
        homeHttpLabel = JLabel("").apply { font = Ui.monoFont(12); foreground = Ui.TEXT_SECONDARY; alignmentX = Component.LEFT_ALIGNMENT }
        exitCard.add(homeExitLabel)
        exitCard.add(Ui.spacer(6))
        exitCard.add(homeSocksLabel)
        exitCard.add(Ui.spacer(2))
        exitCard.add(homeHttpLabel)
        exitCard.maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)

        return EqualGridPanel(
            cards = listOf(rankCard, refCard, decisionCard, exitCard),
            gap = 12,
            columnsFor = { width -> if (width >= 1040) 4 else if (width >= 620) 2 else 1 },
        ).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }
    }

    private fun buildSystemProxyCard(): JPanel {
        val card = Ui.surfacePanel(BorderLayout(16, 0))
        val left = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        val titleRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        titleRow.add(Ui.label("系统代理", 15, Ui.TEXT, true))
        homeProxyStatus = Ui.badge("未开启", Ui.Tone.NEUTRAL)
        titleRow.add(homeProxyStatus)
        left.add(titleRow)
        left.add(Ui.spacer(4))
        homeProxyHint = Ui.label("默认关闭。使用 Chrome 代理插件时无需开启；需要本机程序跟随系统代理时再打开。", 12, Ui.TEXT_TERTIARY)
        left.add(homeProxyHint)
        card.add(left, BorderLayout.CENTER)
        homeProxySwitch = Ui.switch(false) { selected ->
            if (!updatingProxy) DesktopController.setSystemProxyEnabled(selected)
        }
        card.add(homeProxySwitch, BorderLayout.EAST)
        return card
    }

    private fun buildHomeTaskBar(): JPanel {
        val bar = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Ui.BORDER, 1, true),
                EmptyBorder(10, 16, 10, 16),
            )
            alignmentX = Component.LEFT_ALIGNMENT
        }
        homeTaskLabel = JLabel("后台任务：空闲").apply {
            font = Ui.font(12)
            foreground = Ui.TEXT_SECONDARY
        }
        bar.add(homeTaskLabel, BorderLayout.CENTER)
        bar.maximumSize = Dimension(Int.MAX_VALUE, bar.preferredSize.height)
        return bar
    }

    private fun showUsageDialog() {
        val content = Ui.panel()
        content.add(Ui.wrapText(
            "通常由 Chrome 代理插件或支持 SOCKS5/HTTP 的程序指向本地端口，即可通过 Vapk 选择最快节点。" +
                "只有本机程序需要跟随系统代理时，才需要在首页打开“系统代理”开关。",
            13, Ui.TEXT, selectable = true,
        ))
        content.add(Ui.spacer(12))
        content.add(Ui.label("指标口径", 15, Ui.TEXT, true))
        content.add(Ui.spacer(6))
        content.add(Ui.wrapText(
            "• 调度排名：TTL 内有效 ROUTINE 样本的中位数，是调度与切换的主指标。\n" +
                "• 当前基准（activeRef）：当前节点的速度比较基准，可能来自校准、ROUTINE、CONFIRM 或切换。\n" +
                "• 最近决策：最近一次决策样本的等级、速度、延迟、类型与时间；过期会标为历史样本。\n" +
                "• 绝对评分：仅作参考，不参与相对 Top 8 调度。\n" +
                "• Android 与 Windows 各自拉取订阅，端点可能轮换；跨端对比请核对 server:port 与测速时间。",
            13, Ui.TEXT_SECONDARY, selectable = true,
        ))
        Ui.dialog(this, "使用说明", content, listOf(Ui.DialogButton("关闭", primary = true)), width = 560).isVisible = true
    }

    // ==================== Nodes ====================

    private fun buildNodesPage(): JPanel {
        val root = JPanel(BorderLayout()).apply { background = Ui.BG }
        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(20, 24, 8, 24)
        }
        val row1 = Ui.row(BorderLayout())
        val left = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
            isOpaque = false
            add(Ui.label("节点与评分", 22, Ui.TEXT, true))
            nodesHealthBadge = Ui.badge("未连接", Ui.Tone.NEUTRAL)
            add(nodesHealthBadge)
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            autoStatusLabel = Ui.label("自动选择 · 开（速度优先）", 12, Ui.TEXT_SECONDARY)
            add(autoStatusLabel)
            autoSwitch = Ui.switch(true) { enabled ->
                if (!updatingAutoSwitch) {
                    DesktopController.setAutoSelect(enabled)
                    updateAutoStatus()
                    scheduleNodesRefresh(0)
                }
            }
            add(autoSwitch)
            add(Ui.button("重新测速", iconName = "refresh") { DesktopController.refreshActive() })
            nodesMoreButton = Ui.iconButton("more", "更多操作", size = 32) { showNodesMoreMenu() }
            add(nodesMoreButton)
        }
        row1.add(left, BorderLayout.WEST)
        row1.add(right, BorderLayout.EAST)
        header.add(row1)
        header.add(Ui.spacer(8))
        nodesSummary = Ui.wrapText("", 13, Ui.TEXT_SECONDARY)
        header.add(nodesSummary)
        header.add(Ui.spacer(10))
        header.add(buildNodesFilterRow())
        header.add(Ui.spacer(8))
        header.add(buildNodeSelectionBar())
        nodesFeedbackLabel = Ui.label("", 12, Ui.SUCCESS)
        nodesFeedbackLabel.isVisible = false
        header.add(nodesFeedbackLabel)
        root.add(header, BorderLayout.NORTH)

        nodeListPanel = NodeListPanel()
        nodeListPanel.onSelectionChanged = { item -> updateNodeSelection(item) }
        nodeListPanel.onOpenDetail = { item -> showNodeDetailDialog(item) }
        root.add(nodeListPanel, BorderLayout.CENTER)
        return root
    }

    private fun buildNodesFilterRow(): JPanel {
        val row = Ui.flowRow(8, 8)
        val searchWrap = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = true
            background = Ui.FIELD
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Ui.BORDER, 1, true),
                EmptyBorder(0, 8, 0, 4),
            )
            preferredSize = Dimension(260, 36)
            minimumSize = Dimension(200, 36)
            maximumSize = Dimension(320, 36)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        searchWrap.add(Ui.label("", 12, Ui.TEXT_TERTIARY).apply { icon = Ui.icon("search", 16, Ui.TEXT_TERTIARY) }, BorderLayout.WEST)
        nodeSearchField = JTextField().apply {
            font = Ui.font(13)
            foreground = Ui.TEXT
            background = Ui.FIELD
            caretColor = Ui.TEXT
            border = null
            isOpaque = true
            putClientProperty(com.formdev.flatlaf.FlatClientProperties.PLACEHOLDER_TEXT, "搜索节点名或端点")
        }
        searchWrap.add(nodeSearchField, BorderLayout.CENTER)
        nodeSearchClear = Ui.iconButton("close", "清除搜索", size = 28) {
            nodeSearchField.text = ""
        }
        searchWrap.add(nodeSearchClear, BorderLayout.EAST)
        nodeSearchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = onNodeSearchChanged()
            override fun removeUpdate(e: DocumentEvent?) = onNodeSearchChanged()
            override fun changedUpdate(e: DocumentEvent?) = onNodeSearchChanged()
        })
        row.add(searchWrap)

        nodesFilterChips = LinkedHashMap()
        val group = ButtonGroup()
        NodeStatusFilter.values().forEach { filter ->
            val chip = SettingsTabButton(filter.label, subtle = true).apply {
                font = Ui.font(12, true)
                isFocusable = true
                addActionListener {
                    activeNodeFilter = filter
                    if (::nodeListPanel.isInitialized) nodeListPanel.setFilter(filter)
                    updateFilterChipStyles()
                }
            }
            group.add(chip)
            nodesFilterChips[filter] = chip
            row.add(chip)
        }
        nodesFilterChips.getValue(NodeStatusFilter.ALL).isSelected = true
        updateFilterChipStyles()
        row.add(Ui.button("口径说明", ghost = true) { showMetricsHelpDialog(this) })
        return row
    }

    private fun onNodeSearchChanged() {
        val q = nodeSearchField.text.orEmpty()
        nodeSearchClear.isVisible = q.isNotEmpty()
        if (::nodeListPanel.isInitialized) nodeListPanel.setQuery(q)
    }

    private fun updateFilterChipStyles() {
        nodesFilterChips.forEach { (filter, chip) ->
            chip.text = "${filter.label} ${filterCount(filter)}"
            chip.isSelected = filter == activeNodeFilter
            chip.foreground = if (chip.isSelected) Ui.ACCENT else Ui.TEXT_SECONDARY
            chip.background = if (chip.isSelected) Ui.ACCENT_SOFT else Ui.SURFACE
            chip.repaint()
        }
    }

    private var lastNodeCatalog: NodeDisplayCatalog? = null

    private fun filterCount(filter: NodeStatusFilter): Int {
        val catalog = lastNodeCatalog ?: return 0
        val now = System.currentTimeMillis()
        return catalog.sections.sumOf { section ->
            section.items.count { item -> NodeListRows.matchesFilter(item, filter, now) }
        }
    }

    private fun buildNodeSelectionBar(): JPanel {
        val bar = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.SURFACE
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Ui.BORDER, 1, true),
                EmptyBorder(2, 12, 2, 8),
            )
            preferredSize = Dimension(0, 40)
            maximumSize = Dimension(Int.MAX_VALUE, 40)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        nodeSelectionLabel = JLabel("单击节点查看操作").apply {
            font = Ui.font(12)
            foreground = Ui.TEXT_TERTIARY
        }
        bar.add(nodeSelectionLabel, BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        nodeSetCurrentButton = Ui.button("设为当前", primary = true) {
            val item = selectedNodeItem ?: return@button
            if (item.group != NodeDisplayGroup.POOL) return@button
            DesktopController.selectNode(item.nodeKey)
            setNodeFeedback("已切换并锁定：${item.node.name}")
            scheduleNodesRefresh(0)
        }.apply {
            isEnabled = false
            isVisible = false
        }
        nodeDetailButton = Ui.button("查看详情") {
            selectedNodeItem?.let { showNodeDetailDialog(it) }
        }.apply { isEnabled = false }
        actions.add(nodeSetCurrentButton)
        actions.add(nodeDetailButton)
        bar.add(actions, BorderLayout.EAST)
        return bar
    }

    private fun updateNodeSelection(item: NodeDisplayItem?) {
        selectedNodeItem = item
        if (!::nodeSelectionLabel.isInitialized) return
        if (item == null) {
            nodeSelectionLabel.text = "单击节点查看操作"
            nodeSelectionLabel.foreground = Ui.TEXT_TERTIARY
            nodeSetCurrentButton.isVisible = false
            nodeSetCurrentButton.isEnabled = false
            nodeDetailButton.isEnabled = false
        } else {
            nodeSelectionLabel.text = "已选：${item.node.name}"
            nodeSelectionLabel.foreground = Ui.TEXT
            nodeSetCurrentButton.isVisible = item.group == NodeDisplayGroup.POOL
            nodeSetCurrentButton.isEnabled = item.group == NodeDisplayGroup.POOL
            nodeDetailButton.isEnabled = true
        }
    }

    private fun showNodesMoreMenu() {
        val popup = JPopupMenu()
        val detect = javax.swing.JMenuItem("检测出口IP/地区")
        detect.addActionListener {
            val sub = DesktopStore.activeSubscription()
            val nodes = sub?.let { DesktopStore.loadPool(it.id) }?.nodes.orEmpty()
            if (nodes.isEmpty()) {
                Ui.showMessage(this, "暂无节点", "检测出口")
            } else {
                val started = DesktopLocationServices.exitRegion.detectAsync(nodes, forceRefresh = true) {
                    SwingUtilities.invokeLater { if (isDisplayable) scheduleNodesRefresh(0) }
                }
                if (!started) Ui.showMessage(this, "检测已在进行或暂不可用", "检测出口")
            }
        }
        popup.add(detect)
        val help = javax.swing.JMenuItem("查看口径说明")
        help.addActionListener { showMetricsHelpDialog(nodesMoreButton) }
        popup.add(help)
        popup.show(nodesMoreButton, 0, nodesMoreButton.height)
    }

    private fun showMetricsHelpDialog(owner: Component) {
        val content = Ui.panel()
        val rows = listOf(
            "调度排名" to "TTL 内有效 ROUTINE 样本的中位数，是节点排序、进池与切换的主指标。没有有效样本时显示 --。",
            "当前基准（activeRef）" to "当前节点的速度比较基准，来源可能是 CALIBRATION / ROUTINE / CONFIRM；仅当前节点展示。",
            "最近决策" to "最近一次决策样本的等级、速度、延迟、样本类型与时间；超过 TTL 标为历史样本。",
            "绝对评分参考" to "兼容展示的绝对评分，仅供参考，不参与相对 Top 8 调度。",
            "分组" to "进池=优选池；待测=待测队列；待筛选=延迟筛选；已测=历史测速未进池；未测=新候选。",
            "跨端提示" to "Android / Windows 各自拉取订阅，端点可能轮换导致候选集合不同；对比请核对 server:port 与测速时间。",
        )
        rows.forEach { (title, desc) ->
            content.add(Ui.label(title, 13, Ui.TEXT, true))
            content.add(Ui.spacer(4))
            content.add(Ui.wrapText(desc, 13, Ui.TEXT_SECONDARY, selectable = true))
            content.add(Ui.spacer(12))
        }
        Ui.dialog(owner, "口径说明", content, listOf(Ui.DialogButton("关闭", primary = true)), width = 560).isVisible = true
    }

    private fun updateAutoStatus() {
        if (!::autoStatusLabel.isInitialized) return
        val auto = DesktopStore.loadPrefs().autoSelect
        autoStatusLabel.text = if (auto) "自动选择 · 开（速度优先）" else "自动选择 · 关（手动锁定）"
        if (::autoSwitch.isInitialized) {
            updatingAutoSwitch = true
            autoSwitch.selected = auto
            updatingAutoSwitch = false
        }
    }

    private fun setNodeFeedback(message: String) {
        if (!::nodesFeedbackLabel.isInitialized) return
        nodesFeedbackTimer?.stop()
        nodesFeedbackLabel.text = message
        nodesFeedbackLabel.isVisible = message.isNotBlank()
        nodesFeedbackLabel.parent?.revalidate()
        if (message.isNotBlank()) {
            nodesFeedbackTimer = Timer(3500) { _ ->
                nodesFeedbackTimer = null
                if (::nodesFeedbackLabel.isInitialized) {
                    nodesFeedbackLabel.text = ""
                    nodesFeedbackLabel.isVisible = false
                    nodesFeedbackLabel.parent?.revalidate()
                }
            }.apply { isRepeats = false; start() }
        }
    }

    private fun refreshNodesNow() {
        if (!::nodeListPanel.isInitialized) return
        val prefs = DesktopStore.loadPrefs()
        if (::autoSwitch.isInitialized) updateAutoStatus()
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            nodesSummary.text = "还没有订阅，请先到“订阅管理”添加订阅"
            nodesHealthBadge.setBadge("未连接", Ui.Tone.NEUTRAL)
            lastNodeCatalog = null
            nodeListPanel.updateData(null, System.currentTimeMillis())
            updateFilterChipStyles()
            updateNodeSelection(null)
            return
        }
        val pool = DesktopStore.loadPool(sub.id)
        val scores = DesktopStore.loadScores(sub.id).orEmpty()
        val state = DesktopRuntime.state()
        val currentKey = state.activeNodeKey ?: DesktopStore.getManualNodeKey(sub.id)
        val snapshot = runCatching {
            DesktopStore.schedulerStateStore().loadSchedulerSnapshot(sub.id, DesktopStore.currentProfileId())
        }.getOrNull()
        val nowMs = System.currentTimeMillis()
        val catalog = NodeDisplayClassifier.classify(
            snapshot = snapshot,
            pool = pool,
            scores = scores,
            activeKey = currentKey,
            manualKey = DesktopStore.getManualNodeKey(sub.id),
            autoSelect = prefs.autoSelect,
            nowMs = nowMs,
        )
        lastNodeCatalog = catalog
        val currentEntry = catalog.items(NodeDisplayGroup.POOL).firstOrNull { it.active || it.nodeKey == currentKey }
        val currentName = currentEntry?.node?.name ?: state.activeNodeName.ifBlank { "未选择" }
        val healthText = when {
            !state.running -> "未连接"
            state.lastHealthHealthy -> "健康正常"
            else -> "等待复检/回退"
        }
        nodesHealthBadge.setBadge(healthText, when {
            !state.running -> Ui.Tone.NEUTRAL
            state.lastHealthHealthy -> Ui.Tone.SUCCESS
            else -> Ui.Tone.WARNING
        })
        nodesSummary.text = "订阅：${sub.name} · 当前节点：$currentName · ${if (state.running) "已连接" else "未连接"}"
        updateFilterChipStyles()
        nodeListPanel.updateData(catalog, nowMs)
        updateNodeSelection(nodeListPanel.selectedItem())

        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        val pendingGeo = LinkedHashSet<String>()
        for (item in poolItems) {
            if (DesktopLocationServices.ipLocation.cached(item.node.server) == null) pendingGeo.add(item.node.server)
        }
        if (pendingGeo.isNotEmpty()) {
            DesktopLocationServices.ipLocation.resolveAsync(pendingGeo) {
                SwingUtilities.invokeLater { if (isDisplayable) scheduleNodesRefresh() }
            }
        }
        val poolNodes = poolItems.map { it.node }
        if (poolNodes.isNotEmpty()) {
            DesktopLocationServices.exitRegion.detectAsync(poolNodes, forceRefresh = false) {
                SwingUtilities.invokeLater { if (isDisplayable) scheduleNodesRefresh() }
            }
        }
    }

    private fun reloadNodes() = scheduleNodesRefresh()

    private fun scheduleNodesRefresh(delayMs: Int = 120) {
        if (!::nodeListPanel.isInitialized) return
        nodesRefreshTimer?.stop()
        nodesRefreshTimer = Timer(delayMs) { _ ->
            nodesRefreshTimer = null
            if (isDisplayable) refreshNodesNow()
        }.apply { isRepeats = false; start() }
    }

    private fun showNodeDetailDialog(item: NodeDisplayItem) {
        val now = System.currentTimeMillis()
        val extra = NodeDisplayText.detailExtra(item)
        val decisionAt = item.lastDecisionAtMs.takeIf { it > 0L } ?: item.sampledAtMs
        val decisionSpeed = item.lastDecisionSpeedMbps.takeIf { it > 0.0 } ?: item.speedMbps
        val decisionLatency = item.lastDecisionLatencyMs.takeIf { it > 0L } ?: item.latencyMs
        val decisionLabel = item.lastDecisionLabel.ifBlank { item.label }.ifBlank { "--" }
        val rankingUpdated = item.rankingUpdatedAtMs.takeIf { it > 0L } ?: item.lastTestedAtMs.takeIf { it > 0L } ?: item.sampledAtMs
        val rankingText = if (item.rankingSpeedMbps > 0.0 && item.rankingSampleCount > 0) {
            "${NodeUiFormat.speedMbps(item.rankingSpeedMbps)} Mbps · ${item.rankingSampleCount} 个样本 · 更新 ${NodeUiFormat.nodeTime(rankingUpdated)}"
        } else if (item.rankingSpeedMbps > 0.0) {
            "历史速度 ${NodeUiFormat.speedMbps(item.rankingSpeedMbps)} Mbps（无有效排名样本）"
        } else "无有效排名样本"
        val decisionText = if (decisionAt <= 0L && decisionSpeed <= 0.0 && item.lastDecisionLabel.isBlank()) "--" else buildString {
            append("[$decisionLabel] ")
            append(if (decisionSpeed > 0.0) "${NodeUiFormat.speedMbps(decisionSpeed)} Mbps" else "--")
            append(" · ${if (decisionLatency > 0L) "$decisionLatency ms" else "--"}")
            append(" · ${NodeUiFormat.sampleKindLabel(item.lastDecisionKind)}")
            if (item.lastDecisionSampleBytes > 0L) append(" · ${NodeUiFormat.sampleBytes(item.lastDecisionSampleBytes)}")
            append(" · ${NodeUiFormat.nodeTime(decisionAt)}")
            if (item.lastDecisionStale) append(" · 历史样本")
        }
        val activeRefText = item.activeRefSpeedMbps?.let {
            "${NodeUiFormat.speedMbps2(it)} Mbps · ${NodeUiFormat.activeRefSourceLabel(item.activeRefSource)} · ${NodeUiFormat.nodeTime(item.activeRefMeasuredAtMs)}"
        } ?: if (item.active) "无当前基准" else "仅当前节点提供"
        val exitCached = DesktopLocationServices.exitRegion.cached(item.node)
        val ipCached = DesktopLocationServices.ipLocation.cached(item.node.server)
        val exitText = "出口：${exitCached?.label ?: if (DesktopLocationServices.exitRegion.isRunning()) "检测中…" else "未检测"}" +
            "${exitCached?.ip?.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: ""} · 节点IP归属：${ipCached ?: "查询中…"}"
        val quarantine = buildString {
            if (item.quarantineUntilMs > now) append("隔离至 ${NodeUiFormat.nodeTime(item.quarantineUntilMs)}")
            else if (item.quarantineUntilMs > 0L) append("隔离已结束")
            if (item.retestAfterMs > now) {
                if (isNotEmpty()) append(" · ")
                append("复测等待至 ${NodeUiFormat.nodeTime(item.retestAfterMs)}")
            }
            if (item.screenedLatencyMs != null) {
                if (isNotEmpty()) append(" · ")
                append("延迟筛选 ${item.screenedLatencyMs} ms")
            }
        }.ifBlank { "无" }
        val endpoint = "${item.node.server}:${item.node.port}"
        val coreFields = listOf(
            "调度排名" to rankingText,
            "最近决策" to decisionText,
            "当前基准（activeRef）" to activeRefText,
            "绝对评分参考" to "${item.label.ifBlank { "-" }} ${NodeUiFormat.score(item.scoreValue)}（仅供参考，不参与调度）",
        )
        val infoFields = listOf(
            "端点" to endpoint,
            "来源 / 分组" to "${NodeUiFormat.nodeSourceLabel(item.source)} · ${item.group.title}",
            "出口 / 节点 IP" to exitText,
            "隔离 / 复测" to quarantine,
            "状态" to "${item.status}${if (extra.isNotBlank()) "（$extra）" else ""}",
        )
        val copyAll = buildString {
            (coreFields + infoFields).forEach { (k, v) -> append("$k：$v\n") }
        }
        val content = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        fun addSection(title: String, fields: List<Pair<String, String>>) {
            content.add(Ui.label(title, 15, Ui.TEXT, true))
            content.add(Ui.spacer(8))
            fields.forEach { (label, value) ->
                content.add(Ui.label(label, 12, Ui.TEXT_TERTIARY))
                content.add(Ui.spacer(2))
                content.add(Ui.wrapText(value, 13, Ui.TEXT, selectable = true))
                content.add(Ui.spacer(10))
            }
        }
        addSection("核心指标", coreFields)
        content.add(Ui.divider())
        content.add(Ui.spacer(12))
        addSection("连接信息", infoFields)
        val buttons = ArrayList<Ui.DialogButton>()
        buttons.add(Ui.DialogButton("复制全部") { Ui.copyToClipboard(copyAll) })
        if (item.group == NodeDisplayGroup.POOL) {
            buttons.add(Ui.DialogButton("设为当前", primary = true) {
                DesktopController.selectNode(item.nodeKey)
                setNodeFeedback("已切换并锁定：${item.node.name}")
                scheduleNodesRefresh(0)
            })
        }
        buttons.add(Ui.DialogButton("关闭"))
        val dlg = Ui.dialog(this, "${item.node.name} · ${item.status}", content, buttons, width = 560)
        dlg.isVisible = true
    }

    // ==================== Subscriptions ====================

    private fun buildSubscriptionsPage(): JPanel {
        val root = Ui.panel()
        val addButton = Ui.button("添加订阅", primary = true, iconName = "add") { showSubscriptionDialog(null) }
        root.add(pageHeader("订阅管理", addButton))
        subsSummaryLabel = Ui.label("", 13, Ui.TEXT_SECONDARY)
        root.add(subsSummaryLabel)
        root.add(Ui.spacer(12))
        subsCardsPanel = Ui.panel()
        subsCardsPanel.maximumSize = Dimension(880, Int.MAX_VALUE)
        root.add(subsCardsPanel)
        return root
    }

    private fun reloadSubscriptions() {
        if (!::subsCardsPanel.isInitialized) return
        subsCardsPanel.removeAll()
        val subs = DesktopStore.loadSubscriptions()
        val activeId = DesktopStore.activeSubscription()?.id
        val activeName = subs.firstOrNull { it.id == activeId }?.name
        subsSummaryLabel.text = if (subs.isEmpty()) "还没有订阅" else "共 ${subs.size} 个订阅 · 当前：${activeName ?: "无"}"
        if (subs.isEmpty()) {
            val empty = Ui.card()
            empty.add(Ui.label("还没有订阅", 15, Ui.TEXT, true))
            empty.add(Ui.spacer(6))
            empty.add(Ui.wrapText("添加一个 Clash 订阅链接后，Vapk 会自动拉取节点并选择可用节点。", 13, Ui.TEXT_SECONDARY))
            empty.add(Ui.spacer(12))
            empty.add(Ui.button("添加订阅", primary = true, iconName = "add") { showSubscriptionDialog(null) }.apply {
                alignmentX = Component.LEFT_ALIGNMENT
            })
            empty.maximumSize = Dimension(880, Int.MAX_VALUE)
            subsCardsPanel.add(empty)
        } else {
            subs.forEach { sub ->
                subsCardsPanel.add(buildSubscriptionCard(sub, sub.id == activeId))
                subsCardsPanel.add(Ui.spacer(12))
            }
        }
        subsCardsPanel.revalidate()
        subsCardsPanel.repaint()
    }

    private fun buildSubscriptionCard(sub: SubscriptionConfig, active: Boolean): JPanel {
        val card = Ui.card()
        card.maximumSize = Dimension(880, card.preferredSize.height)
        val row1 = Ui.row(BorderLayout(8, 0))
        val left = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(Ui.dot(if (active) Ui.SUCCESS else if (!sub.enabled) Ui.DISABLED else Ui.TEXT_TERTIARY, 8))
            add(Ui.label(sub.name, 15, if (!sub.enabled) Ui.TEXT_TERTIARY else Ui.TEXT, true))
            if (active) add(Ui.badge("当前", Ui.Tone.SUCCESS))
            if (!sub.enabled) add(Ui.badge("已禁用", Ui.Tone.NEUTRAL))
            add(Ui.badge(ruleLabel(sub.ruleMode, sub.preserveProviderRules), Ui.Tone.NEUTRAL))
            if (sub.quotaLimited) add(Ui.badge("省流量", Ui.Tone.WARNING))
        }
        row1.add(left, BorderLayout.CENTER)
        var moreRef: JButton? = null
        val more = Ui.iconButton("more", "更多操作", size = 28) {
            moreRef?.let { showSubscriptionMenu(sub, active, it) }
        }
        moreRef = more
        row1.add(more, BorderLayout.EAST)
        card.add(row1)
        card.add(Ui.spacer(8))
        val urlRow = Ui.row(BorderLayout(8, 0))
        val masked = DesktopController.maskUrl(sub.url)
        val urlLabel = JLabel(Ui.truncateMiddle(masked, 64)).apply {
            font = Ui.monoFont(12)
            foreground = Ui.TEXT_TERTIARY
            toolTipText = masked
        }
        urlRow.add(urlLabel, BorderLayout.CENTER)
        urlRow.add(Ui.iconButton("copy", "复制订阅地址", size = 28) {
            Ui.copyToClipboard(masked)
        }, BorderLayout.EAST)
        card.add(urlRow)
        card.add(Ui.spacer(10))
        val row3 = Ui.row(BorderLayout(8, 0))
        val meta = sub.lastUpdatedAt?.takeIf { it > 0L }?.let {
            "最近刷新：${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it))}"
        } ?: "尚未刷新"
        row3.add(Ui.label(meta, 12, Ui.TEXT_TERTIARY), BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        actions.add(Ui.smallButton("刷新节点") { DesktopController.refreshSubscription(sub.id, notifyIfRunning = true) })
        if (!active) {
            actions.add(Ui.smallButton("设为当前") {
                if (!sub.enabled) Ui.showMessage(this, "请先启用该订阅", "订阅")
                else {
                    DesktopController.setActiveSubscription(sub.id)
                    reloadSubscriptions(); scheduleNodesRefresh(0)
                }
            })
        }
        row3.add(actions, BorderLayout.EAST)
        card.add(row3)
        card.maximumSize = Dimension(880, card.preferredSize.height)
        return card
    }

    private fun showSubscriptionMenu(sub: SubscriptionConfig, active: Boolean, anchor: JComponent) {
        val popup = JPopupMenu()
        fun item(text: String, action: () -> Unit) {
            val mi = javax.swing.JMenuItem(text)
            mi.addActionListener { action() }
            popup.add(mi)
        }
        item("全量刷新") { DesktopController.refreshSubscription(sub.id, notifyIfRunning = true, fullScan = true) }
        item("编辑") { showSubscriptionDialog(sub) }
        if (!active) {
            item("设为当前") {
                if (!sub.enabled) Ui.showMessage(this, "请先启用该订阅", "订阅")
                else { DesktopController.setActiveSubscription(sub.id); reloadSubscriptions(); scheduleNodesRefresh(0) }
            }
        }
        item(if (sub.enabled) "禁用" else "启用") {
            DesktopController.setSubscriptionEnabled(sub, !sub.enabled)
            reloadSubscriptions(); scheduleNodesRefresh(0)
        }
        popup.addSeparator()
        item("删除") {
            val ok = Ui.showConfirm(
                this,
                "确定删除订阅“${sub.name}”吗？该操作不可撤销。",
                "删除订阅",
                confirmText = "删除订阅",
                danger = true,
            )
            if (ok) {
                DesktopController.deleteSubscription(sub.id)
                reloadSubscriptions(); scheduleNodesRefresh(0)
            }
        }
        popup.show(anchor, 0, anchor.height)
    }

    private fun ruleLabel(mode: RuleMode, preserve: Boolean): String = when {
        mode == RuleMode.GFWLIST_GEOSITE -> "智能分流"
        preserve -> "订阅规则"
        else -> "全部走代理"
    }

    private fun showSubscriptionDialog(existing: SubscriptionConfig?) {
        val content = Ui.panel()
        val nameField = Ui.field(existing?.name ?: "", "例如：我的订阅")
        val urlField = Ui.field(existing?.url ?: "", "https://example.com/sub")
        val urlError = Ui.errorText("")
        content.add(Ui.fieldBlock("名称", nameField))
        content.add(Ui.spacer(12))
        content.add(Ui.fieldBlock("订阅链接", urlField, "保存后会自动刷新并连接，无需手动测速。", urlError))
        content.add(Ui.spacer(12))
        content.add(Ui.label("分流规则", 13, Ui.TEXT, true))
        content.add(Ui.spacer(6))
        val ruleCombo = Ui.combo(listOf("智能分流（推荐）", "使用订阅自带规则", "全部走代理"), when {
            existing == null -> 0
            existing.ruleMode == RuleMode.GFWLIST_GEOSITE -> 0
            existing.preserveProviderRules -> 1
            else -> 2
        })
        val ruleDesc = Ui.wrapText("", 12, Ui.TEXT_TERTIARY)
        fun updateRuleDesc(pos: Int) {
            ruleDesc.text = when (pos) {
                0 -> "国内网站直连，国外网站自动走代理。"
                1 -> "按照订阅里服务商提供的规则分流，适合规则完整的订阅。"
                else -> "所有网站都走代理，速度可能更慢、流量消耗更大。"
            }
            content.revalidate()
        }
        updateRuleDesc(ruleCombo.selectedIndex)
        ruleCombo.addActionListener { updateRuleDesc(ruleCombo.selectedIndex) }
        content.add(ruleCombo)
        content.add(Ui.spacer(6))
        content.add(ruleDesc)
        content.add(Ui.spacer(12))

        val refreshField = Ui.field((existing?.refreshCount ?: 1).toString())
        val quotaField = Ui.field((existing?.dailyTestBudgetMb ?: 100).toString())
        val quotaSwitch = Ui.Switch(existing?.quotaLimited ?: false)
        val quotaPanel = Ui.panel().apply {
            add(Ui.spacer(10))
            add(Ui.fieldBlock("每日测速流量上限（MB）", quotaField, "省流量模式下每天用于测速的流量上限，默认 100 MB。"))
            isVisible = quotaSwitch.selected
        }
        val advancedPanel = Ui.panel().apply { isVisible = false }
        advancedPanel.add(Ui.spacer(8))
        advancedPanel.add(Ui.fieldBlock("刷新次数", refreshField, "每轮向服务商请求的次数，一般保持 1 即可。"))
        advancedPanel.add(Ui.spacer(8))
        val quotaRow = Ui.switchRow("省流量模式", "降低刷新/测速频率并受每日流量预算保护。", quotaSwitch.selected) { enabled ->
            quotaSwitch.selected = enabled
            quotaPanel.isVisible = enabled
            content.revalidate()
        }
        advancedPanel.add(quotaRow.first)
        advancedPanel.add(quotaPanel)
        val toggle = Ui.button("更多选项", ghost = true, iconName = "chevron_down") {
            advancedPanel.isVisible = !advancedPanel.isVisible
            content.revalidate()
            content.repaint()
        }
        content.add(toggle)
        content.add(advancedPanel)

        var dialogRef: JDialog? = null
        fun save() {
            val name = nameField.text.trim().ifBlank { "订阅" }
            val url = urlField.text.trim()
            if (url.isBlank()) {
                urlError.text = "请填写订阅链接"
                urlError.isVisible = true
                urlField.requestFocusInWindow()
                content.revalidate()
                return
            }
            urlError.isVisible = false
            val (ruleMode, preserve) = when (ruleCombo.selectedIndex) {
                1 -> RuleMode.EDGETUNNEL_BUILTIN to true
                2 -> RuleMode.CUSTOM to false
                else -> RuleMode.GFWLIST_GEOSITE to true
            }
            val config = (existing ?: DesktopStore.newSubscription(name, url)).copy(
                name = name,
                url = url,
                refreshCount = refreshField.text.trim().toIntOrNull()?.coerceIn(1, 10) ?: 1,
                updateIntervalHours = existing?.updateIntervalHours ?: 12,
                ruleMode = ruleMode,
                quotaLimited = quotaSwitch.selected,
                dailyTestBudgetMb = quotaField.text.trim().toIntOrNull()?.coerceIn(1, 2000) ?: 100,
                preserveProviderRules = preserve,
            )
            DesktopController.saveSubscription(config, existing == null)
            dialogRef?.dispose()
            reloadSubscriptions()
            scheduleNodesRefresh(0)
        }
        val dlg = Ui.dialog(
            this,
            if (existing == null) "添加订阅" else "编辑订阅",
            content,
            listOf(
                Ui.DialogButton("取消") { dialogRef?.dispose() },
                Ui.DialogButton(if (existing == null) "保存并连接" else "保存", primary = true) { save() },
            ),
            width = 520,
        )
        dialogRef = dlg
        dlg.isVisible = true
    }

    // ==================== Settings ====================

    private class SettingsTabButton(text: String, val subtle: Boolean = false) : JToggleButton(text) {
        init {
            font = Ui.font(13)
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = true
            border = EmptyBorder(6, 10, 6, 10)
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            if (subtle) {
                isOpaque = true
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Ui.BORDER, 1, true),
                    EmptyBorder(5, 10, 5, 10),
                )
            }
        }

        override fun paintComponent(g: Graphics) {
            if (subtle) {
                g.color = if (isSelected) Ui.ACCENT_SOFT else Ui.SURFACE
                (g as java.awt.Graphics2D).fillRoundRect(0, 0, width, height, 14, 14)
            }
            super.paintComponent(g)
            if (!subtle && isSelected) {
                val g2 = g.create() as java.awt.Graphics2D
                g2.color = Ui.ACCENT
                g2.fillRect(6, height - 2, width - 12, 2)
                g2.dispose()
            }
        }
    }

    private data class SettingsTab(val title: String, val icon: String, val subtitle: String?)

    private fun buildSettingsPage(): JPanel {
        val root = JPanel(BorderLayout()).apply { background = Ui.BG }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(20, 24, 8, 24)
        }
        top.add(pageHeader("设置"))
        val tabs = listOf(
            SettingsTab("常规", "nav_settings", null),
            SettingsTab("测速与刷新", "refresh", null),
            SettingsTab("本地代理", "nav_nodes", null),
            SettingsTab("分流规则", "nav_subs", null),
            SettingsTab("诊断", "info", null),
            SettingsTab("关于", "info", null),
        )
        val tabRow = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false }
        val group = ButtonGroup()
        val buttons = ArrayList<SettingsTabButton>()
        tabs.forEachIndexed { idx, tab ->
            val b = SettingsTabButton(tab.title).apply {
                addActionListener { showSettingsTab(idx) }
            }
            group.add(b)
            buttons.add(b)
            tabRow.add(b)
        }
        settingsTabButtons = buttons
        top.add(tabRow)
        top.add(Ui.spacer(4))
        top.add(Ui.divider())
        root.add(top, BorderLayout.NORTH)

        settingsCardLayout = CardLayout()
        settingsContentPanel = JPanel(settingsCardLayout).apply { background = Ui.BG }
        settingsContentPanel.add(buildSettingsGeneralTab(), "0")
        settingsContentPanel.add(buildSettingsTestTab(), "1")
        settingsContentPanel.add(buildSettingsProxyTab(), "2")
        settingsContentPanel.add(buildSettingsRulesTab(), "3")
        settingsContentPanel.add(buildSettingsDiagnosticsTab(), "4")
        settingsContentPanel.add(buildSettingsAboutTab(), "5")
        root.add(Ui.paddedScroll(settingsContentPanel, Insets(0, 24, 24, 24)), BorderLayout.CENTER)

        settingsSaveBar = JPanel(BorderLayout(12, 0)).apply {
            isOpaque = true
            background = Ui.SIDEBAR
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Ui.BORDER),
                EmptyBorder(10, 24, 10, 24),
            )
            preferredSize = Dimension(0, 56)
        }
        settingsMessage = JLabel("").apply {
            font = Ui.font(13)
            foreground = Ui.TEXT_TERTIARY
        }
        settingsSaveBar.add(settingsMessage, BorderLayout.CENTER)
        settingsSaveBar.add(Ui.button("保存设置", primary = true) { saveSettings() }, BorderLayout.EAST)
        root.add(settingsSaveBar, BorderLayout.SOUTH)
        showSettingsTab(0)
        return root
    }

    private fun showSettingsTab(index: Int) {
        currentSettingsTab = index
        settingsTabButtons.forEachIndexed { i, b ->
            b.isSelected = i == index
            b.foreground = if (i == index) Ui.TEXT else Ui.TEXT_TERTIARY
            b.font = Ui.font(13, i == index)
        }
        settingsCardLayout.show(settingsContentPanel, index.toString())
        if (::settingsSaveBar.isInitialized) settingsSaveBar.isVisible = index != 5
    }

    private fun settingsContent(): JPanel = Ui.panel().apply {
        maximumSize = Dimension(880, Int.MAX_VALUE)
        alignmentX = Component.LEFT_ALIGNMENT
    }

    private fun buildSettingsGeneralTab(): JPanel {
        val root = settingsContent()
        val card = Ui.card()
        val (row1, sw1) = Ui.switchRow("打开软件后自动连接", "启动 Vapk 时自动连接当前订阅。", true) {}
        val (row2, sw2) = Ui.switchRow("自动选择最快的节点", "关闭后可在节点页手动选择并锁定节点。", true) {}
        val (row3, sw3) = Ui.switchRow("关闭窗口时最小化到托盘", "关闭主窗口后继续在系统托盘运行。", true) {}
        setAutoConnect = sw1; setAutoSelect = sw2; setMinimizeTray = sw3
        card.add(row1); card.add(Ui.divider()); card.add(row2); card.add(Ui.divider()); card.add(row3)
        root.add(card)
        return root
    }

    private fun buildSettingsTestTab(): JPanel {
        val root = settingsContent()
        setRefreshInterval = Ui.field(placeholder = "60")
        setConcurrency = Ui.field(placeholder = "3")
        setSpeedBytes = Ui.field(placeholder = "1048576")
        setLatencyUrl = Ui.field()
        setSpeedUrl = Ui.field()
        val card = Ui.card()
        val row1 = Ui.row(GridLayout(1, 2, 12, 0)).apply {
            add(Ui.fieldBlock("自动刷新间隔（分钟）", setRefreshInterval, "连接后超过该时间自动更新节点，默认 60。"))
            add(Ui.fieldBlock("后台测速并发数", setConcurrency, "持续下载测速并发，默认 3（1-3）；快速筛选固定 4 路并行。"))
        }
        card.add(row1)
        card.add(Ui.spacer(12))
        val row2 = Ui.row(GridLayout(1, 2, 12, 0)).apply {
            add(Ui.fieldBlock("单个节点测速下载量（字节）", setSpeedBytes, "每个节点测速时下载的数据量，默认 1048576（约 1MB）。"))
            add(JPanel().apply { isOpaque = false })
        }
        card.add(row2)
        card.add(Ui.spacer(12))
        card.add(Ui.fieldBlock("延迟测试地址", setLatencyUrl, "用于判断节点是否能连通，默认即可。"))
        card.add(Ui.spacer(12))
        card.add(Ui.fieldBlock("下载测速地址", setSpeedUrl, "用于测试节点下载速度，默认即可。"))
        root.add(card)
        return root
    }

    private fun buildSettingsProxyTab(): JPanel {
        val root = settingsContent()
        setSocksPort = Ui.field(placeholder = "12808")
        setHttpPort = Ui.field(placeholder = "12809")
        val card = Ui.card()
        card.add(Ui.wrapText("本地代理默认使用 SOCKS5 12808 / HTTP 12809；修改后需保存并重新连接生效。", 12, Ui.TEXT_TERTIARY))
        card.add(Ui.spacer(12))
        val row = Ui.row(GridLayout(1, 2, 12, 0)).apply {
            add(Ui.fieldBlock("SOCKS5 端口", setSocksPort, "默认 12808。"))
            add(Ui.fieldBlock("HTTP 代理端口", setHttpPort, "默认 12809。"))
        }
        card.add(row)
        root.add(card)
        return root
    }

    private fun buildSettingsRulesTab(): JPanel {
        val root = settingsContent()
        setGfwUrl = Ui.field()
        setGeositeUrl = Ui.field()
        setGeoipUrl = Ui.field()
        setDirectDomains = Ui.field(placeholder = "例如 xiang1tech.com, full:mail.example.com")
        setDirectDns = Ui.field(placeholder = "默认 223.5.5.5")
        val card = Ui.card()
        card.add(Ui.label("规则来源", 15, Ui.TEXT, true))
        card.add(Ui.spacer(10))
        card.add(Ui.fieldBlock("gfwlist 规则地址", setGfwUrl, "智能分流规则来源，默认即可。"))
        card.add(Ui.spacer(12))
        card.add(Ui.fieldBlock("geosite 规则地址", setGeositeUrl, "用于识别国内/国外网站，默认即可。"))
        card.add(Ui.spacer(12))
        card.add(Ui.fieldBlock("geoip 规则地址", setGeoipUrl, "用于识别 IP 归属地，默认即可。"))
        card.add(Ui.spacer(16))
        card.add(Ui.divider())
        card.add(Ui.spacer(16))
        card.add(Ui.label("直连域名与 DNS", 15, Ui.TEXT, true))
        card.add(Ui.spacer(10))
        card.add(Ui.fieldBlock("直连域名/后缀（多个用逗号分隔）", setDirectDomains, "这些域名始终直连并绕过 FakeDNS：默认后缀匹配子域名，full: 仅匹配完整域名。"))
        card.add(Ui.spacer(12))
        val dnsRow = Ui.row(GridLayout(1, 2, 12, 0)).apply {
            add(Ui.fieldBlock("直连域名解析 DNS", setDirectDns, "默认 223.5.5.5，可填路由器 DNS（如 192.168.1.1）。"))
            add(JPanel().apply { isOpaque = false })
        }
        card.add(dnsRow)
        card.add(Ui.spacer(14))
        ruleUpdatedLabel = Ui.label("", 12, Ui.TEXT_TERTIARY)
        card.add(ruleUpdatedLabel)
        card.add(Ui.spacer(8))
        card.add(Ui.button("更新分流规则", iconName = "refresh") { DesktopController.updateRules() }.apply {
            alignmentX = Component.LEFT_ALIGNMENT
        })
        root.add(card)
        return root
    }

    private fun buildSettingsDiagnosticsTab(): JPanel {
        val root = settingsContent()
        val card = Ui.card()
        card.add(Ui.wrapText(
            "诊断日志仅保存在本机，不记录订阅链接或节点凭据；默认关闭，开启后最多保留 7 天且总量上限 20MB（4MB 分片滚动）。",
            12, Ui.TEXT_TERTIARY,
        ))
        card.add(Ui.spacer(10))
        val (row1, sw1) = Ui.switchRow("启用诊断日志（本地 JSONL）", "关闭后不再写入新事件。", false) {}
        val (row2, sw2) = Ui.switchRow("允许深度诊断抓取", "需手动启动 15 分钟深度诊断窗口。", false) {}
        setDiagnosticsEnabled = sw1; setDiagnosticsDeepEnabled = sw2
        card.add(row1); card.add(Ui.divider()); card.add(row2)
        card.add(Ui.spacer(16))
        card.add(Ui.label("导出与清理", 13, Ui.TEXT, true))
        card.add(Ui.spacer(8))
        val exportRow = Ui.flowRow(8)
        exportRow.add(Ui.button("导出诊断包（脱敏）") {
            DesktopController.flushDiagnostics()
            val dir = File(DesktopStore.dataDir(), "diagnostics")
            val out = File(DesktopStore.dataDir(), "vapk-diagnostics-${System.currentTimeMillis()}.zip")
            val ok = com.vapk.core.scheduler.DiagnosticsExporter.exportZip(
                diagnosticsDir = dir,
                outFile = out,
                platform = "windows",
                appVersion = DesktopStore.APP_VERSION,
            )
            if (ok) {
                DesktopController.emitDiagnostic(
                    "scheduler-events/1", "diagnostics_exported",
                    mapOf("redactionApplied" to true, "fileSize" to out.length()),
                )
                Ui.showMessage(this, "已导出到：\n${out.absolutePath}", "导出诊断包")
            } else {
                Ui.showMessage(this, "导出失败：暂无诊断文件或写入失败", "导出诊断包")
            }
        })
        exportRow.add(Ui.dangerButton("清除全部诊断数据") {
            val ok = Ui.showConfirm(this, "确定清除本机全部诊断数据吗？该操作不可撤销。", "清除诊断数据", confirmText = "清除全部", danger = true)
            if (ok) {
                val cleared = DesktopController.clearDiagnostics()
                Ui.showMessage(this, if (cleared) "诊断数据已清除" else "清除失败：部分文件可能仍被占用", "诊断")
            }
        })
        card.add(exportRow)
        card.add(Ui.spacer(16))
        card.add(Ui.label("深度诊断", 13, Ui.TEXT, true))
        card.add(Ui.spacer(8))
        val deepRow = Ui.flowRow(8)
        deepRow.add(Ui.button("开始深度诊断（15分钟）") {
            val ok = Ui.showConfirm(
                this,
                "将在 15 分钟内每 2 分钟采样一次当前节点（约 256KB/次，最多约 2MB 流量），并自动停止。需要先开启诊断日志与深度诊断抓取。",
                "开始深度诊断",
                confirmText = "开始诊断",
            )
            if (ok) Ui.showMessage(this, DesktopController.startDeepDiagnostics(), "深度诊断")
        })
        deepRow.add(Ui.button("停止深度诊断") {
            DesktopController.stopDeepDiagnostics()
            Ui.showMessage(this, "已停止深度诊断", "深度诊断")
        })
        card.add(deepRow)
        card.add(Ui.spacer(16))
        card.add(Ui.label("日志查看", 13, Ui.TEXT, true))
        card.add(Ui.spacer(8))
        card.add(Ui.button("查看 Xray 日志", iconName = "external") { showXrayLogDialog() }.apply {
            alignmentX = Component.LEFT_ALIGNMENT
        })
        root.add(card)
        return root
    }

    private fun buildSettingsAboutTab(): JPanel {
        val root = settingsContent()
        val card = Ui.card()
        val head = JPanel(FlowLayout(FlowLayout.LEFT, 12, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(JLabel(javax.swing.ImageIcon(Ui.brandIconImage(48))))
            val text = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                add(Ui.label("Vapk", 20, Ui.TEXT, true))
                add(Ui.label("版本 ${DesktopStore.APP_VERSION}", 12, Ui.TEXT_TERTIARY))
            }
            add(text)
        }
        card.add(head)
        card.add(Ui.spacer(16))
        card.add(Ui.label("开发者", 12, Ui.TEXT_TERTIARY))
        card.add(Ui.wrapText(AboutInfo.DEVELOPER, 13, Ui.TEXT, selectable = true))
        card.add(Ui.spacer(10))
        card.add(Ui.label("许可证", 12, Ui.TEXT_TERTIARY))
        card.add(Ui.wrapText(AboutInfo.LICENSE_NAME, 13, Ui.TEXT, selectable = true))
        card.add(Ui.spacer(10))
        card.add(Ui.label("项目主页", 12, Ui.TEXT_TERTIARY))
        card.add(Ui.wrapText(AboutInfo.PROJECT_URL, 13, Ui.TEXT, selectable = true))
        card.add(Ui.spacer(14))
        card.add(Ui.button("查看许可协议与第三方声明", iconName = "external") { showAboutDialog() }.apply {
            alignmentX = Component.LEFT_ALIGNMENT
        })
        root.add(card)
        return root
    }

    private fun showCard(name: String) {
        cardLayout.show(centerPanel, name)
        navItems.forEach { (key, item) -> item.setSelected(key == name) }
        when (name) {
            "节点与评分" -> scheduleNodesRefresh(0)
            "订阅管理" -> reloadSubscriptions()
            "设置" -> loadSettingsUi()
        }
    }

    private fun loadSettingsUi() {
        val p = DesktopStore.loadPrefs()
        setAutoConnect.selected = p.autoConnect
        setAutoSelect.selected = p.autoSelect
        setMinimizeTray.selected = p.minimizeToTray
        setSocksPort.text = p.socksPort.toString()
        setHttpPort.text = p.httpPort.toString()
        setRefreshInterval.text = p.refreshIntervalMinutes.toString()
        setConcurrency.text = p.testConcurrency.toString()
        setSpeedBytes.text = p.speedTestBytes.toString()
        setLatencyUrl.text = p.latencyTestUrl
        setSpeedUrl.text = p.speedTestUrl
        setGfwUrl.text = p.gfwlistUrl
        setGeositeUrl.text = p.geositeUrl
        setGeoipUrl.text = p.geoipUrl
        setDirectDomains.text = DirectDomainRules.formatInline(p.directDomains)
        setDirectDns.text = p.directDnsServer
        setDiagnosticsEnabled.selected = p.diagnosticsEnabled
        setDiagnosticsDeepEnabled.selected = p.diagnosticsDeepEnabled
        val updated = DesktopStore.getRuleUpdatedAt()
        ruleUpdatedLabel.text = if (updated > 0L) {
            "分流规则更新时间：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(updated))}"
        } else {
            "分流规则更新时间：尚未更新（使用内置/安装包规则）"
        }
        settingsMessage.text = ""
    }

    private fun saveSettings() {
        val old = DesktopStore.loadPrefs()
        fun intOr(field: JTextField, fallback: Int): Int = field.text.trim().toIntOrNull() ?: fallback
        val socks = intOr(setSocksPort, old.socksPort)
        val http = intOr(setHttpPort, old.httpPort)
        if (socks !in 1024..65535 || http !in 1024..65535 || socks == http) {
            settingsMessage.foreground = Ui.DANGER
            settingsMessage.text = "端口必须在 1024–65535 之间，且 SOCKS5 与 HTTP 端口不能相同。"
            return
        }
        val newPrefs = old.copy(
            socksPort = socks,
            httpPort = http,
            autoConnect = setAutoConnect.selected,
            autoSelect = setAutoSelect.selected,
            minimizeToTray = setMinimizeTray.selected,
            refreshIntervalMinutes = PreferenceMigrations.clampRefreshInterval(intOr(setRefreshInterval, old.refreshIntervalMinutes)),
            testConcurrency = PreferenceMigrations.clampConcurrency(intOr(setConcurrency, old.testConcurrency)),
            speedTestBytes = PreferenceMigrations.clampSpeedTestBytes(intOr(setSpeedBytes, old.speedTestBytes)),
            latencyTestUrl = setLatencyUrl.text.trim().ifBlank { old.latencyTestUrl },
            speedTestUrl = setSpeedUrl.text.trim().ifBlank { old.speedTestUrl },
            gfwlistUrl = setGfwUrl.text.trim().ifBlank { old.gfwlistUrl },
            geositeUrl = setGeositeUrl.text.trim().ifBlank { old.geositeUrl },
            geoipUrl = setGeoipUrl.text.trim().ifBlank { old.geoipUrl },
            directDomains = DirectDomainRules.sanitize(setDirectDomains.text.trim()),
            directDnsServer = DirectDomainRules.normalizeDnsServer(setDirectDns.text.trim()),
            diagnosticsEnabled = setDiagnosticsEnabled.selected,
            diagnosticsDeepEnabled = setDiagnosticsDeepEnabled.selected,
            allowActiveCalibration = old.allowActiveCalibration,
            relativeTop8Enabled = old.relativeTop8Enabled,
            activeAutoCalibrationEnabled = old.activeAutoCalibrationEnabled,
        )
        DesktopController.savePreferences(newPrefs)
        if (!newPrefs.diagnosticsEnabled) DesktopController.stopDeepDiagnostics()
        setDirectDomains.text = newPrefs.directDomains
        setDirectDns.text = newPrefs.directDnsServer
        setDirectDomains.text = DirectDomainRules.formatInline(newPrefs.directDomains)
        settingsMessage.foreground = Ui.SUCCESS
        settingsMessage.text = "已保存"
        updateAutoStatus()
        scheduleNodesRefresh(0)
    }

    private fun showAboutDialog() {
        val content = JPanel(BorderLayout()).apply {
            isOpaque = false
            preferredSize = Dimension(600, 360)
            add(Ui.readOnlyTextArea(AboutInfo.licenseDialogText(DesktopStore.APP_VERSION), lineWrap = true, monospace = false), BorderLayout.CENTER)
        }
        Ui.dialog(this, "许可协议与第三方声明", content, listOf(Ui.DialogButton("关闭", primary = true)), width = 640).isVisible = true
    }

    private fun showXrayLogDialog() {
        val chunks = ArrayList<String>()
        for (name in listOf("xray-run.log", "xray-error.log", "xray-access.log")) {
            val f = File(DesktopStore.dataDir(), name)
            if (f.isFile) {
                val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
                chunks.add("== $name (${lines.size} lines) ==")
                chunks.add(lines.takeLast(80).joinToString("\n"))
            } else {
                chunks.add("== $name: missing ==")
            }
        }
        val content = JPanel(BorderLayout()).apply {
            isOpaque = false
            preferredSize = Dimension(600, 360)
            add(Ui.readOnlyTextArea(chunks.joinToString("\n"), lineWrap = false, monospace = true), BorderLayout.CENTER)
        }
        Ui.dialog(this, "Xray 日志", content, listOf(Ui.DialogButton("关闭", primary = true)), width = 640).isVisible = true
    }

    // ==================== State ====================

    private fun renderState(state: DesktopState) {
        if (!statusLabelInitialized()) return
        val connected = state.running
        val statusText = when {
            state.connecting -> "连接中…"
            connected -> "已连接"
            else -> state.statusText.ifBlank { "未连接" }
        }
        updateStatusUi(statusText, state.connecting, connected)

        val sub = DesktopStore.activeSubscription()
        val prefs = DesktopStore.loadPrefs()
        val nodeName = state.activeNodeName.ifBlank { "未选择" }
        homeSubLine.text = "订阅：${state.subscriptionName.ifBlank { sub?.name ?: "无" }} · 当前节点：${Ui.ellipsizeToWidth(nodeName, homeSubLine.getFontMetrics(homeSubLine.font), 360)}"
        homeSubLine.toolTipText = "$nodeName"
        val endpoint = if (state.activeServer.isNotBlank()) "${state.activeServer}:${state.activePort}" else ""
        homeEndpointLine.text = if (endpoint.isBlank()) "" else "端点：${Ui.truncateMiddle(endpoint, 48)}"
        homeEndpointLine.toolTipText = endpoint
        homeEndpointLine.isVisible = endpoint.isNotBlank()

        connectButton.text = when {
            state.connecting -> "连接中…"
            connected -> "断开连接"
            else -> "连接"
        }
        connectButton.isEnabled = !state.connecting
        if (connected) {
            connectButton.background = Ui.SURFACE
            connectButton.foreground = Ui.TEXT
            connectButton.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Ui.BORDER, 1, true), EmptyBorder(8, 14, 8, 14))
        } else {
            connectButton.background = Ui.ACCENT_STRONG
            connectButton.foreground = Color.WHITE
            connectButton.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Ui.ACCENT_STRONG, 1, true), EmptyBorder(8, 14, 8, 14))
        }
        refreshButton.isEnabled = !state.updateRunning
        refreshButton.text = if (state.updateRunning) "刷新中…" else "立即刷新"

        // KPI cards
        val rankSpeed = state.activeRankingSpeedMbps
        val rankSamples = state.activeRankingSampleCount
        if (rankSamples > 0 && rankSpeed > 0.0) {
            homeRankValue.text = "${NodeUiFormat.speedMbps(rankSpeed)} Mbps"
            homeRankSub.text = "$rankSamples 个样本 · 来自调度候选"
        } else {
            homeRankValue.text = "--"
            homeRankSub.text = "暂无有效排名样本"
        }
        val refSpeed = state.activeRefSpeedMbps
        if (refSpeed != null && refSpeed > 0.0) {
            homeRefValue.text = "${NodeUiFormat.speedMbps2(refSpeed)} Mbps"
            homeRefSub.text = "${NodeUiFormat.activeRefSourceLabel(state.activeRefSource)} · ${formatTime(state.activeRefMeasuredAtMs)}"
        } else {
            homeRefValue.text = "--"
            homeRefSub.text = "无当前基准"
        }
        val decisionSpeed = state.activeSpeedMbps
        if (decisionSpeed > 0.0 || state.activeLatencyMs > 0L || state.activeLabel.isNotBlank() && state.activeLabel != "--") {
            val fullDecision = "[${state.activeLabel}] ${if (decisionSpeed > 0) "${NodeUiFormat.speedMbps(decisionSpeed)} Mbps" else "--"} · ${if (state.activeLatencyMs > 0) "${state.activeLatencyMs} ms" else "--"}"
            homeDecisionValue.text = Ui.ellipsizeToWidth(
                fullDecision,
                homeDecisionValue.getFontMetrics(homeDecisionValue.font),
                ((homeDecisionValue.parent?.width ?: 340) - 8).coerceAtLeast(120),
                middle = false,
            )
            homeDecisionValue.toolTipText = fullDecision
            homeDecisionSub.text = "最近决策样本"
        } else {
            homeDecisionValue.text = "--"
            homeDecisionSub.text = "暂无最近决策"
        }
        homeDecisionValue.toolTipText = homeDecisionValue.text

        val activeSub = sub
        val activePool = activeSub?.let { DesktopStore.loadPool(it.id) }
        val activeNode = activePool?.nodes?.firstOrNull { it.uniqueKey() == state.activeNodeKey }
        val exitCached = activeNode?.let { DesktopLocationServices.exitRegion.cached(it) }
        val cardTextWidth = ((homeExitLabel.parent?.width ?: 330) - 8).coerceAtLeast(140)
        homeExitLabel.text = when {
            !state.running -> "出口：--"
            exitCached != null -> "出口：${Ui.ellipsizeToWidth(exitCached.label, homeExitLabel.getFontMetrics(homeExitLabel.font), cardTextWidth, middle = true)}"
            DesktopLocationServices.exitRegion.isRunning() -> "出口：检测中…"
            else -> "出口：未检测"
        }
        homeExitLabel.toolTipText = exitCached?.label
        homeSocksLabel.text = "SOCKS5 127.0.0.1:${prefs.socksPort}"
        homeHttpLabel.text = "HTTP  127.0.0.1:${prefs.httpPort}"
        if (state.running && activeSub != null && !activePool?.nodes.isNullOrEmpty()) {
            DesktopLocationServices.exitRegion.detectAsync(activePool!!.nodes, forceRefresh = false) {
                SwingUtilities.invokeLater { if (isDisplayable) renderState(DesktopRuntime.state()) }
            }
        }

        updatingProxy = true
        homeProxySwitch.selected = state.systemProxyEnabled
        homeProxySwitch.isEnabled = state.running || state.systemProxyEnabled
        homeProxyStatus.setBadge(if (state.systemProxyEnabled) "已开启" else "未开启", if (state.systemProxyEnabled) Ui.Tone.SUCCESS else Ui.Tone.NEUTRAL)
        updatingProxy = false
        homeProxyHint.text = if (state.systemProxyEnabled) {
            "已开启 → 127.0.0.1:${prefs.httpPort}；断开连接或退出时会自动恢复原设置。"
        } else {
            "默认关闭。使用 Chrome 代理插件时无需开启；需要本机程序跟随系统代理时再打开。"
        }

        val current = if (state.updateRunning) {
            state.updateCurrent.ifBlank { state.updateStatus }.ifBlank { "执行中…" }
        } else "空闲"
        homeTaskLabel.text = "后台任务：$current" +
            if (!state.updateRunning && state.updatePrevious.isNotBlank()) " · 上一条：${state.updatePrevious}" else ""
        homeTaskLabel.toolTipText = "${state.updateDetail}\n${state.updatePrevious}"
        homeErrorLabel.text = state.lastError.orEmpty()
        homeErrorLabel.isVisible = !state.lastError.isNullOrBlank()

        if (::subsSummaryLabel.isInitialized) {
            // update subscription meta on next reload if a task completed
        }
    }

    private fun statusLabelInitialized(): Boolean = ::homeStatusTitle.isInitialized

    private fun nowOrStateTime(): Long = System.currentTimeMillis()

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return "--"
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
    }

    private fun updateStatusUi(statusText: String, connecting: Boolean, connected: Boolean) {
        val tone = when {
            connecting -> Ui.Tone.ACCENT
            connected -> Ui.Tone.SUCCESS
            else -> Ui.Tone.NEUTRAL
        }
        homeStatusBadge.setBadge(statusText, tone)
        homeStatusTitle.text = statusText
        homeStatusTitle.foreground = when {
            connecting -> Ui.ACCENT
            connected -> Ui.SUCCESS
            else -> Ui.TEXT
        }
        if (::homeStatusDotInCard.isInitialized) {
            homeStatusDotInCard.icon = Ui.dot(if (connected) Ui.SUCCESS else if (connecting) Ui.ACCENT else Ui.DISABLED, 10).icon
            homeStatusDotInCard.text = ""
        }
        if (::sidebarStatusLabel.isInitialized) {
            sidebarStatusLabel.text = if (connected) "已连接" else "未连接"
            sidebarStatusDot.icon = Ui.dot(if (connected) Ui.SUCCESS else Ui.DISABLED, 8).icon
        }
    }

    override fun onStateChanged(state: DesktopState) {
        SwingUtilities.invokeLater {
            renderState(state)
            val structureChanged = (lastUpdateRunning && !state.updateRunning) ||
                lastNodeKey != state.activeNodeKey || lastRunning != state.running || lastSubId != state.subscriptionId
            val healthChanged = lastHealthHealthy != state.lastHealthHealthy
            val activeMetricsChanged = lastActiveLabel != state.activeLabel ||
                lastActiveSpeedMbps != state.activeSpeedMbps ||
                lastActiveLatencyMs != state.activeLatencyMs ||
                lastActiveRankingSpeedMbps != state.activeRankingSpeedMbps ||
                lastActiveRankingSampleCount != state.activeRankingSampleCount ||
                lastActiveRefSpeedMbps != state.activeRefSpeedMbps ||
                lastActiveRefMeasuredAtMs != state.activeRefMeasuredAtMs ||
                lastActiveRefSource != state.activeRefSource
            lastUpdateRunning = state.updateRunning
            lastNodeKey = state.activeNodeKey
            lastRunning = state.running
            lastHealthHealthy = state.lastHealthHealthy
            lastSubId = state.subscriptionId
            lastActiveLabel = state.activeLabel
            lastActiveSpeedMbps = state.activeSpeedMbps
            lastActiveLatencyMs = state.activeLatencyMs
            lastActiveRankingSpeedMbps = state.activeRankingSpeedMbps
            lastActiveRankingSampleCount = state.activeRankingSampleCount
            lastActiveRefSpeedMbps = state.activeRefSpeedMbps
            lastActiveRefMeasuredAtMs = state.activeRefMeasuredAtMs
            lastActiveRefSource = state.activeRefSource
            if (structureChanged) {
                reloadSubscriptions()
                scheduleNodesRefresh(0)
            } else if (activeMetricsChanged || healthChanged) {
                scheduleNodesRefresh()
            }
        }
    }

    // ==================== Tray / window ====================

    private fun setupTray() {
        if (!SystemTray.isSupported()) return
        runCatching {
            val tray = SystemTray.getSystemTray()
            val popup = java.awt.PopupMenu()
            val showItem = java.awt.MenuItem("显示主界面")
            showItem.addActionListener { showFromTray() }
            val toggleItem = java.awt.MenuItem("连接 / 断开")
            toggleItem.addActionListener { DesktopController.toggleConnection() }
            val exitItem = java.awt.MenuItem("退出")
            exitItem.addActionListener { exitApp() }
            popup.add(showItem)
            popup.add(toggleItem)
            popup.addSeparator()
            popup.add(exitItem)
            val icon = TrayIcon(Ui.brandIconImage(32), "Vapk", popup).apply {
                isImageAutoSize = true
                addActionListener { showFromTray() }
            }
            tray.add(icon)
            trayIcon = icon
        }
    }

    private fun showFromTray() {
        SwingUtilities.invokeLater {
            isVisible = true
            extendedState = Frame.NORMAL
            toFront()
            requestFocus()
        }
    }

    private fun onCloseRequest() {
        saveWindowBoundsNow()
        val prefs = DesktopStore.loadPrefs()
        if (trayIcon != null && prefs.minimizeToTray) {
            isVisible = false
        } else {
            exitApp()
        }
    }

    private fun exitApp() {
        nodesRefreshTimer?.stop()
        nodesFeedbackTimer?.stop()
        saveWindowBoundsNow()
        runCatching { DesktopController.shutdown() }
        trayIcon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
        dispose()
        System.exit(0)
    }
}

/** Headless end-to-end check used by `--selftest`. */
object DesktopSelfTest {
    fun run(args: Array<String>) {
        val url = System.getenv("VAPK_SELFTEST_SUB")?.takeIf { it.isNotBlank() }
            ?: args.firstOrNull { it.startsWith("--sub=") }?.removePrefix("--sub=")
        if (url.isNullOrBlank()) {
            System.err.println("selftest requires VAPK_SELFTEST_SUB or --sub=URL")
            kotlin.system.exitProcess(2)
        }
        DesktopController.initialize()
        val existing = DesktopStore.loadSubscriptions()
        val config = if (existing.isEmpty()) {
            DesktopStore.newSubscription("selftest", url).let {
                DesktopStore.upsertSubscription(it)
                DesktopStore.setActiveSubscriptionId(it.id)
                it
            }
        } else existing.first()
        DesktopController.saveSubscription(config, isNew = existing.isEmpty())
        val deadline = System.currentTimeMillis() + 150_000
        var printed = ""
        var sawUpdate = false
        while (System.currentTimeMillis() < deadline) {
            val st = DesktopRuntime.state()
            if (st.updateRunning) sawUpdate = true
            val line = "${st.statusText} | running=${st.running} | node=${st.activeNodeName} | ${st.activeLabel} | upd=${st.updateStatus} | err=${st.lastError ?: ""}"
            if (line != printed) {
                println("[selftest] $line")
                printed = line
            }
            if (st.running && sawUpdate && !st.updateRunning) break
            if (st.lastError?.startsWith("更新失败") == true) break
            if (sawUpdate && !st.updateRunning && !st.connecting) break
            Thread.sleep(500)
        }
        val st = DesktopRuntime.state()
        val currentSub = DesktopStore.activeSubscription()
        if (currentSub != null) {
            DesktopStore.loadScores(currentSub.id).take(6).forEach { s ->
                println("[selftest] node=${s.nodeName} label=${s.label} score=${s.score} speed=${s.speedMbps} lat=${s.latencyMs} eligible=${s.eligible} stable=${s.stable} reason=${s.reason}")
            }
        }
        if (st.running) {
            val prefs = DesktopStore.loadPrefs()
            val res = SocksHttpClient.request(prefs.socksPort, prefs.latencyTestUrl, false, 0, 7000)
            println("[selftest] local proxy check: HTTP ${res.status} in ${res.totalMs}ms")
        }
        println("[selftest] result running=${st.running} node=${st.activeNodeName} score=${st.activeLabel} update=${st.updateStatus}")
        DesktopController.disconnect()
        Thread.sleep(800)
        DesktopController.shutdown()
        kotlin.system.exitProcess(if (st.running) 0 else 1)
    }
}
