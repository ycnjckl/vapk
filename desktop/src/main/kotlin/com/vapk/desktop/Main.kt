package com.vapk.desktop

import com.vapk.core.config.AboutInfo
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.rules.DirectDomainRules
import com.vapk.core.scheduler.NodeDisplayClassifier
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeDisplayText
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.Rectangle
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

fun main(args: Array<String>) {
    // Windows networks may expose a broken IPv6 route; prefer IPv4 for JVM HTTP/DNS.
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

private class MainWindow(private val startMinimized: Boolean) : JFrame(), DesktopListener {
    private val cardLayout = CardLayout()
    private val centerPanel = JPanel(cardLayout).apply { background = Ui.BG }
    private val navButtons = LinkedHashMap<String, JToggleButton>()
    private val navIcons = mapOf(
        "首页" to "⌂",
        "订阅管理" to "☰",
        "节点与评分" to "◎",
        "设置" to "⚙",
    )
    private val navGroup = ButtonGroup()
    private val navNames = listOf("首页", "订阅管理", "节点与评分", "设置")

    private lateinit var sidebarPanel: JPanel
    private lateinit var brandTitleLabel: JLabel
    private lateinit var brandVersionLabel: JLabel
    private lateinit var collapseSidebarButton: JButton
    private var sidebarCollapsed = false

    // Home page
    private lateinit var homeRoot: JPanel
    private lateinit var statusLabel: JLabel
    private lateinit var subLabel: JTextArea
    private lateinit var nodeLabel: JTextArea
    private lateinit var homeNodeNameLabel: JTextArea
    private lateinit var homeNodeEndpointLabel: JTextArea
    private lateinit var homeNodeModeLabel: JTextArea
    private lateinit var rankingSpeedLabel: JTextArea
    private lateinit var rankingSampleLabel: JTextArea
    private lateinit var activeRefLabel: JTextArea
    private lateinit var recentDecisionLabel: JTextArea
    private lateinit var scoreLabel: JTextArea
    private lateinit var exitLabel: JTextArea
    private lateinit var localProxyLabel: JTextArea
    private lateinit var systemProxyStatusLabel: JTextArea
    private lateinit var updateLabel: JTextArea
    private lateinit var errorLabel: JTextArea
    private lateinit var proxyHint: JTextArea
    private lateinit var connectButton: JButton
    private lateinit var refreshButton: JButton
    private lateinit var proxyCheck: JCheckBox
    private var updatingProxy = false

    // Subscriptions page
    private lateinit var subsStatus: JTextArea
    private lateinit var subsListPanel: JPanel

    // Nodes page
    private lateinit var nodesSummary: JTextArea
    private lateinit var nodesCountsRow: JPanel
    private lateinit var poolBadge: JLabel
    private lateinit var admittedBadge: JLabel
    private lateinit var pendingBadge: JLabel
    private lateinit var testedBadge: JLabel
    private lateinit var untestedBadge: JLabel
    private lateinit var totalBadge: JLabel
    private lateinit var nodesToolbar: JPanel
    private lateinit var autoButton: JToggleButton
    private lateinit var searchField: JTextField
    private lateinit var filterCombo: JComboBox<String>
    private lateinit var nodesHelpToggle: JToggleButton
    private lateinit var nodesHelpPanel: JPanel
    private lateinit var nodesFeedbackLabel: JTextArea
    private lateinit var nodesDetailButton: JButton
    private lateinit var nodeListPanel: NodeListPanel
    private var nodesRefreshTimer: Timer? = null
    private var nodeFeedbackTimer: Timer? = null

    // Settings page
    private lateinit var setAutoConnect: JCheckBox
    private lateinit var setAutoSelect: JCheckBox
    private lateinit var setDiagnosticsEnabled: JCheckBox
    private lateinit var setDiagnosticsDeepEnabled: JCheckBox
    private lateinit var setMinimizeTray: JCheckBox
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
    private lateinit var ruleUpdatedLabel: JTextArea
    private lateinit var settingsMessage: JTextArea
    private lateinit var advancedPanel: JPanel
    private lateinit var advancedToggle: JToggleButton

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
    private var lastActiveRefSource: com.vapk.core.scheduler.ActiveRefSource? = null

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
        contentPane.background = Ui.BG
        val root = JPanel(BorderLayout()).apply {
            background = Ui.BG
            isOpaque = true
        }
        contentPane = root
        root.add(buildSidebar(), BorderLayout.WEST)
        centerPanel.add(Ui.paddedScroll(buildHomeCard()), "首页")
        centerPanel.add(Ui.paddedScroll(buildSubscriptionsCard()), "订阅管理")
        centerPanel.add(buildNodesPage(), "节点与评分")
        centerPanel.add(buildSettingsCard(), "设置")
        root.add(centerPanel, BorderLayout.CENTER)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) = onCloseRequest()
        })
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) = captureNormalBounds()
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
        if (startMinimized && trayIcon != null) {
            isVisible = false
        } else {
            isVisible = true
            toFront()
        }
    }

    private fun applyInitialWindowBounds() {
        val screen = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        }.getOrNull()?.takeIf { it.width > 0 && it.height > 0 }
            ?: runCatching {
                GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .defaultScreenDevice.defaultConfiguration.bounds
            }.getOrElse { Rectangle(0, 0, 1280, 800) }
        val minW = minOf(820, screen.width)
        val minH = minOf(600, screen.height)
        minimumSize = Dimension(minW, minH)
        val defaultW = minOf(1200, (screen.width * 0.8).toInt()).coerceAtLeast(minW).coerceAtMost(screen.width)
        val defaultH = minOf(820, (screen.height * 0.8).toInt()).coerceAtLeast(minH).coerceAtMost(screen.height)
        val defaultRect = Rectangle(
            screen.x + (screen.width - defaultW) / 2,
            screen.y + (screen.height - defaultH) / 2,
            defaultW,
            defaultH,
        )
        val saved = runCatching { DesktopStore.loadWindowBounds() }.getOrNull()
        var normalRect = defaultRect
        var maximized = false
        if (saved != null) {
            val w = saved.width.coerceIn(minW, screen.width)
            val h = saved.height.coerceIn(minH, screen.height)
            val x = saved.x
            val y = saved.y
            if (x != null && y != null) {
                val candidate = Rectangle(x, y, w, h)
                val visiblePart = screen.intersection(candidate)
                if (visiblePart.width >= 160 && visiblePart.height >= 80) {
                    normalRect = candidate
                    maximized = saved.maximized
                }
            } else {
                normalRect = Rectangle(
                    screen.x + (screen.width - w) / 2,
                    screen.y + (screen.height - h) / 2,
                    w,
                    h,
                )
                maximized = saved.maximized
            }
        }
        lastNormalBounds = Rectangle(normalRect)
        setBounds(normalRect)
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
        val b = if (maximized || iconified) {
            lastNormalBounds
        } else {
            bounds.takeIf { it.width > 0 && it.height > 0 } ?: lastNormalBounds
        } ?: return
        if (b.width > 0 && b.height > 0) {
            runCatching { DesktopStore.saveWindowBounds(b.x, b.y, b.width, b.height, maximized) }
        }
    }

    private fun buildSidebar(): JPanel {
        val side = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.SIDEBAR
            border = EmptyBorder(20, 12, 14, 12)
        }
        sidebarPanel = side
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        val brandRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        val iconLabel = JLabel(ImageIcon(Ui.brandIconImage(28)))
        brandRow.add(iconLabel)
        brandTitleLabel = Ui.label("Vapk", 22, Ui.TEXT, true)
        brandRow.add(brandTitleLabel)
        brandRow.maximumSize = Dimension(Int.MAX_VALUE, brandRow.preferredSize.height)
        top.add(brandRow)
        brandVersionLabel = Ui.label("版本 ${DesktopStore.APP_VERSION}", 11, Ui.MUTED)
        top.add(brandVersionLabel)
        top.add(Ui.spacer(22))
        navNames.forEach { name ->
            val icon = navIcons[name] ?: ""
            val toggle = Ui.toggle("$icon $name", name == "首页") { showCard(name) }
            toggle.toolTipText = name
            navGroup.add(toggle)
            navButtons[name] = toggle
            top.add(toggle)
            top.add(Ui.spacer(6))
        }
        side.add(top, BorderLayout.NORTH)
        val bottom = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        collapseSidebarButton = Ui.smallButton("« 收起") { setSidebarCollapsed(!sidebarCollapsed) }
        collapseSidebarButton.alignmentX = Component.LEFT_ALIGNMENT
        collapseSidebarButton.toolTipText = "折叠侧栏"
        bottom.add(collapseSidebarButton)
        side.add(bottom, BorderLayout.SOUTH)
        return side
    }

    private fun setSidebarCollapsed(collapsed: Boolean) {
        sidebarCollapsed = collapsed
        brandTitleLabel.isVisible = !collapsed
        brandVersionLabel.isVisible = !collapsed
        navButtons.forEach { (name, btn) ->
            val icon = navIcons[name] ?: ""
            btn.text = if (collapsed) icon else "$icon $name"
            btn.toolTipText = if (collapsed) name else null
        }
        collapseSidebarButton.text = if (collapsed) "»" else "« 收起"
        collapseSidebarButton.toolTipText = if (collapsed) "展开侧栏" else "折叠侧栏"
        sidebarPanel.revalidate()
        sidebarPanel.repaint()
    }

    private fun buildHomeCard(): JPanel {
        val root = Ui.panel()
        homeRoot = root
        root.add(Ui.label("首页", 24, Ui.TEXT, true))
        root.add(Ui.wrapText("自动连接 · 自动选节点 · 智能分流", 13, Ui.MUTED, selectable = false))
        root.add(Ui.spacer(12))

        val statusCard = Ui.card()
        val statusRow = Ui.flowRow(8)
        statusLabel = Ui.label("○ 未连接", 24, Ui.ACCENT, true)
        statusRow.add(statusLabel)
        statusCard.add(statusRow)
        subLabel = Ui.wrapText("当前订阅：无", 14, Ui.TEXT, selectable = false)
        nodeLabel = Ui.wrapText("当前节点：未选择", 14, Ui.TEXT, selectable = true)
        statusCard.add(subLabel)
        statusCard.add(nodeLabel)
        statusCard.add(Ui.spacer(10))
        val actions = Ui.flowRow(8)
        connectButton = Ui.button("连接", primary = true) { DesktopController.toggleConnection() }
        refreshButton = Ui.button("立即刷新") { DesktopController.refreshActive() }
        actions.add(connectButton)
        actions.add(refreshButton)
        statusCard.add(actions)
        root.add(statusCard)
        errorLabel = Ui.errorText("")
        errorLabel.isVisible = false
        errorLabel.border = EmptyBorder(8, 0, 8, 0)
        root.add(errorLabel)
        root.add(Ui.spacer(8))

        val currentNodeCard = Ui.card("当前节点")
        homeNodeNameLabel = Ui.wrapText("--", 16, Ui.TEXT, bold = true, selectable = true)
        homeNodeNameLabel.font = Ui.font(16, true)
        homeNodeEndpointLabel = Ui.wrapText("端点：--", 12, Ui.MUTED, selectable = true)
        homeNodeModeLabel = Ui.wrapText("模式：自动选择", 12, Ui.MUTED, selectable = false)
        currentNodeCard.add(homeNodeNameLabel)
        currentNodeCard.add(Ui.spacer(4))
        currentNodeCard.add(homeNodeEndpointLabel)
        currentNodeCard.add(homeNodeModeLabel)

        val rankingCard = Ui.card("调度排名")
        rankingSpeedLabel = Ui.wrapText("--", 28, Ui.TEXT, bold = true, selectable = false)
        rankingSpeedLabel.font = Ui.font(28, true)
        rankingSampleLabel = Ui.wrapText("样本数：0", 12, Ui.MUTED, selectable = false)
        rankingCard.add(rankingSpeedLabel)
        rankingCard.add(Ui.spacer(4))
        rankingCard.add(rankingSampleLabel)

        val refCard = Ui.card("当前基准与最近决策")
        activeRefLabel = Ui.wrapText("当前基准：--", 13, Ui.TEXT, selectable = true)
        recentDecisionLabel = Ui.wrapText("最近决策：--", 13, Ui.TEXT, selectable = true)
        scoreLabel = Ui.wrapText("辅助参考：综合等级 -- · 下载 -- · 延迟 --", 12, Ui.MUTED, selectable = true)
        refCard.add(activeRefLabel)
        refCard.add(Ui.spacer(4))
        refCard.add(recentDecisionLabel)
        refCard.add(Ui.spacer(4))
        refCard.add(scoreLabel)

        val exitCard = Ui.card("出口与代理")
        exitLabel = Ui.wrapText("出口IP/地区：--", 13, Ui.TEXT, selectable = true)
        localProxyLabel = Ui.wrapText("本地代理：--", 12, Ui.MUTED, selectable = true)
        systemProxyStatusLabel = Ui.wrapText("系统代理：未开启", 12, Ui.MUTED, selectable = false)
        exitCard.add(exitLabel)
        exitCard.add(Ui.spacer(4))
        exitCard.add(localProxyLabel)
        exitCard.add(Ui.spacer(4))
        exitCard.add(systemProxyStatusLabel)

        val metricGrid = ResponsiveGridPanel(
            listOf(currentNodeCard, rankingCard, refCard, exitCard),
            minColumnWidth = 300,
            maxColumns = 2,
            hgap = 12,
            vgap = 12,
        )
        root.add(metricGrid)
        root.add(Ui.spacer(12))

        val proxyCard = Ui.card("系统代理")
        proxyCheck = Ui.checkBox("设为 Windows 系统代理")
        proxyCheck.addActionListener {
            if (!updatingProxy) {
                DesktopController.setSystemProxyEnabled(proxyCheck.isSelected)
            }
        }
        proxyCard.add(proxyCheck)
        proxyHint = Ui.wrapText("", 12, Ui.MUTED, selectable = false)
        proxyCard.add(Ui.spacer(4))
        proxyCard.add(proxyHint)
        root.add(proxyCard)
        root.add(Ui.spacer(10))

        val helpPanel = Ui.card()
        helpPanel.isVisible = false
        helpPanel.add(
            Ui.hintBlock(
                "使用方式：通常由 Chrome 代理插件选择 127.0.0.1 的 SOCKS5 / HTTP 端口；" +
                    "只有本机程序需要跟随系统代理时，再打开上面的开关。",
            ),
        )
        val helpToggle = Ui.toggle("使用说明", false) { selected ->
            helpPanel.isVisible = selected
            helpPanel.parent?.revalidate()
            helpPanel.parent?.repaint()
        }
        root.add(helpToggle)
        root.add(Ui.spacer(4))
        root.add(helpPanel)
        root.add(Ui.spacer(12))

        val taskCard = Ui.card("后台任务")
        updateLabel = Ui.wrapText("后台任务：空闲", 13, Ui.TEXT, selectable = true)
        taskCard.add(updateLabel)
        root.add(taskCard)
        return root
    }

    private fun buildSubscriptionsCard(): JPanel {
        val root = Ui.panel()
        root.add(Ui.label("订阅管理", 24, Ui.TEXT, true))
        root.add(Ui.wrapText("添加订阅后会自动寻找可用节点并连接，不需要手动测速。", 13, Ui.MUTED, selectable = false))
        subsStatus = Ui.wrapText("后台任务：空闲", 12, Ui.MUTED, selectable = false)
        root.add(subsStatus)
        root.add(Ui.spacer(8))
        root.add(Ui.button("＋ 添加订阅", primary = true) { showSubscriptionDialog(null) })
        root.add(Ui.spacer(10))
        subsListPanel = Ui.panel()
        root.add(subsListPanel)
        return root
    }

    private fun buildNodesPage(): JPanel {
        nodeListPanel = NodeListPanel()
        val root = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.BG
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = true
            background = Ui.BG
            border = EmptyBorder(20, 24, 8, 24)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        top.add(Ui.label("节点与评分", 24, Ui.TEXT, true))
        nodesSummary = Ui.wrapText("", 13, Ui.MUTED, selectable = false)
        top.add(nodesSummary)
        top.add(Ui.spacer(6))

        nodesCountsRow = Ui.flowRow(6)
        poolBadge = Ui.badge("进池 0", Ui.GREEN)
        admittedBadge = Ui.badge("待测 0", Ui.ACCENT)
        pendingBadge = Ui.badge("待筛选 0", Ui.ACCENT)
        testedBadge = Ui.badge("已测 0", Ui.WARNING)
        untestedBadge = Ui.badge("未测 0", Ui.MUTED)
        totalBadge = Ui.badge("合计 0", Ui.MUTED)
        listOf(poolBadge, admittedBadge, pendingBadge, testedBadge, untestedBadge, totalBadge).forEach {
            nodesCountsRow.add(it)
        }
        top.add(nodesCountsRow)
        top.add(Ui.spacer(6))

        nodesToolbar = Ui.flowRow(8)
        autoButton = Ui.toggle("自动选择：关（手动锁定中）", false) { _ -> }
        autoButton.addActionListener {
            val selected = autoButton.isSelected
            DesktopController.setAutoSelect(selected)
            autoButton.text = if (selected) "自动选择：开（速度优先）" else "自动选择：关（手动锁定中）"
            nodesToolbar.revalidate()
            scheduleNodesRefresh()
        }
        val refreshNodesButton = Ui.button("重新测速") { DesktopController.refreshActive() }
        val detectExitButton = Ui.button("检测出口IP/地区") {
            val sub = DesktopStore.activeSubscription()
            val nodes = sub?.let { DesktopStore.loadPool(it.id) }?.nodes.orEmpty()
            if (nodes.isEmpty()) {
                Ui.showMessage(this, "暂无节点", "检测出口")
            } else {
                val started = DesktopLocationServices.exitRegion.detectAsync(nodes, forceRefresh = true) {
                    SwingUtilities.invokeLater { if (isDisplayable) scheduleNodesRefresh() }
                }
                Ui.showMessage(
                    this,
                    if (started) "后台检测节点出口IP/地区中..." else "检测已在进行或暂不可用",
                    "检测出口",
                )
            }
        }
        searchField = Ui.field(placeholder = "搜索节点名或 server:port").apply {
            columns = 22
        }
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) { nodeListPanel.setQuery(searchField.text) }
            override fun removeUpdate(e: DocumentEvent?) { nodeListPanel.setQuery(searchField.text) }
            override fun changedUpdate(e: DocumentEvent?) { nodeListPanel.setQuery(searchField.text) }
        })
        filterCombo = Ui.combo(NodeStatusFilter.values().map { it.label }, 0)
        filterCombo.addActionListener {
            val filter = NodeStatusFilter.values().getOrNull(filterCombo.selectedIndex) ?: NodeStatusFilter.ALL
            nodeListPanel.setFilter(filter)
        }
        nodesHelpPanel = Ui.card()
        nodesHelpPanel.isVisible = false
        nodesHelpPanel.add(
            Ui.hintBlock(
                "分组：进池=优选池；待测=待测队列；待筛选=延迟筛选；已测=已测候选（未进池）；未测=未测候选。\n" +
                    "口径：调度排名速度=TTL 内有效 ROUTINE 样本中位数（用于调度）；测速时间=最近决策样本时间；绝对评分仅供参考，不参与调度。\n" +
                    "最近决策：按样本类型/字节/时间单独展示，过期标记[历史样本]；无类型历史记录显示“历史记录”。\n" +
                    "当前基准（activeRef）：当前节点最近校准/决策速度基准，展示来源与时间（仅 active 节点）。\n" +
                    "跨端提示：Android / Windows 各自拉取订阅端点可能轮换，候选集合与端点可能不同；跨端对比请核对 server:port 与测速时间。\n" +
                    "操作：点击优选池节点会切换为手动锁定；单击其他分组节点选中，双击或点击“查看详情”查看完整字段。",
            ),
        )
        nodesHelpToggle = Ui.toggle("口径说明", false) { selected ->
            nodesHelpPanel.isVisible = selected
            top.revalidate()
            top.repaint()
        }
        nodesDetailButton = Ui.button("查看详情") {
            val item = nodeListPanel.selectedItem()
            if (item == null) {
                Ui.showMessage(this, "请先在列表中选择一个节点。", "节点详情")
            } else {
                showNodeDetailDialog(item)
            }
        }
        nodesToolbar.add(autoButton)
        nodesToolbar.add(refreshNodesButton)
        nodesToolbar.add(detectExitButton)
        nodesToolbar.add(searchField)
        nodesToolbar.add(filterCombo)
        nodesToolbar.add(nodesHelpToggle)
        nodesToolbar.add(nodesDetailButton)
        top.add(nodesToolbar)
        nodesFeedbackLabel = Ui.wrapText("", 12, Ui.GREEN, selectable = false)
        nodesFeedbackLabel.isVisible = false
        top.add(nodesFeedbackLabel)

        nodeListPanel.onPoolNodeActivated = { item ->
            DesktopController.selectNode(item.nodeKey)
            setNodeFeedback("已切换并手动锁定：${item.node.name}")
            scheduleNodesRefresh()
        }
        nodeListPanel.onOpenDetail = { item -> showNodeDetailDialog(item) }

        root.add(top, BorderLayout.NORTH)
        root.add(nodeListPanel, BorderLayout.CENTER)
        return root
    }

    private fun setNodeFeedback(message: String) {
        if (!::nodesFeedbackLabel.isInitialized) return
        nodeFeedbackTimer?.stop()
        nodesFeedbackLabel.text = message
        nodesFeedbackLabel.isVisible = message.isNotBlank()
        nodesFeedbackLabel.parent?.revalidate()
        nodesFeedbackLabel.parent?.repaint()
        if (message.isNotBlank()) {
            nodeFeedbackTimer = Timer(4000) { _ ->
                nodeFeedbackTimer = null
                if (::nodesFeedbackLabel.isInitialized) {
                    nodesFeedbackLabel.text = ""
                    nodesFeedbackLabel.isVisible = false
                    nodesFeedbackLabel.parent?.revalidate()
                    nodesFeedbackLabel.parent?.repaint()
                }
            }.apply {
                isRepeats = false
                start()
            }
        }
    }

    private fun buildSettingsCard(): JPanel {
        val root = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.BG
        }
        val content = Ui.panel()
        content.add(Ui.label("设置", 24, Ui.TEXT, true))
        content.add(Ui.wrapText("日常使用只需要打开下面的开关，高级选项一般不用改。", 13, Ui.MUTED, selectable = false))
        content.add(Ui.spacer(8))

        setAutoConnect = Ui.checkBox("打开软件后自动连接")
        setAutoSelect = Ui.checkBox("自动选择最快的节点")
        setMinimizeTray = Ui.checkBox("关闭窗口时最小化到托盘")
        setSocksPort = Ui.field()
        setHttpPort = Ui.field()
        setRefreshInterval = Ui.field()
        setConcurrency = Ui.field()
        setSpeedBytes = Ui.field()
        setLatencyUrl = Ui.field()
        setSpeedUrl = Ui.field()
        setGfwUrl = Ui.field()
        setGeositeUrl = Ui.field()
        setGeoipUrl = Ui.field()
        setDirectDomains = Ui.field(placeholder = "例如 xiang1tech.com, full:mail.example.com")
        setDirectDns = Ui.field(placeholder = "默认 223.5.5.5，可填路由器 DNS")
        setDiagnosticsEnabled = Ui.checkBox("启用诊断日志（本地 JSONL，默认关闭）")
        setDiagnosticsDeepEnabled = Ui.checkBox("允许深度诊断抓取（需手动启动 15 分钟窗口）")
        ruleUpdatedLabel = Ui.wrapText("", 12, Ui.MUTED, selectable = false)

        val generalCard = Ui.card("常规")
        generalCard.add(setAutoConnect)
        generalCard.add(setAutoSelect)
        generalCard.add(setMinimizeTray)
        generalCard.add(Ui.spacer(4))
        generalCard.add(Ui.hintBlock("关闭“自动选择”后，可以在“节点与评分”里手动指定节点。"))

        val testCard = Ui.card("测速与刷新")
        testCard.add(
            Ui.fieldBlock(
                "自动刷新间隔（分钟）",
                setRefreshInterval,
                "连接后超过这个时间会自动更新节点，默认 60。",
            ),
        )
        testCard.add(Ui.spacer(4))
        testCard.add(
            Ui.fieldBlock(
                "后台测速并发数",
                setConcurrency,
                "持续下载测速并发，默认 3（1-3 生效）；快速筛选固定 4 路并行，稳定性复测最多 2 路。",
            ),
        )
        testCard.add(Ui.spacer(4))
        testCard.add(
            Ui.fieldBlock(
                "单个节点测速下载量（字节）",
                setSpeedBytes,
                "测速时每个节点下载的数据量，默认 1048576（约 1MB）。",
            ),
        )
        testCard.add(Ui.spacer(4))
        testCard.add(Ui.fieldBlock("延迟测试地址", setLatencyUrl, "用来判断节点是否能连通，默认即可。"))
        testCard.add(Ui.spacer(4))
        testCard.add(Ui.fieldBlock("下载测速地址", setSpeedUrl, "用来测试节点下载速度，默认即可。"))

        val localProxyCard = Ui.card("本地代理")
        localProxyCard.add(Ui.hintBlock("本地代理端口默认 12808 / 12809，与旧 Xray 脚本习惯一致。"))
        localProxyCard.add(Ui.spacer(4))
        localProxyCard.add(Ui.fieldBlock("SOCKS5 端口", setSocksPort, "本地 SOCKS5 监听端口，默认 12808。"))
        localProxyCard.add(Ui.spacer(4))
        localProxyCard.add(Ui.fieldBlock("HTTP 代理端口", setHttpPort, "本地 HTTP 代理监听端口，默认 12809。"))

        val rulesCard = Ui.card("分流规则")
        rulesCard.add(Ui.fieldBlock("gfwlist 规则地址", setGfwUrl, "智能分流规则来源，默认即可。"))
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(Ui.fieldBlock("geosite 规则地址", setGeositeUrl, "用于识别国内/国外网站，默认即可。"))
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(Ui.fieldBlock("geoip 规则地址", setGeoipUrl, "用于识别 IP 归属地，默认即可。"))
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(
            Ui.fieldBlock(
                "直连域名/后缀（多个用逗号分隔）",
                setDirectDomains,
                "这些域名始终直连并绕过 FakeDNS：默认后缀匹配子域名，*.example.com 同样按后缀处理，full: 仅精确匹配。",
            ),
        )
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(
            Ui.fieldBlock(
                "直连域名解析 DNS",
                setDirectDns,
                "用于解析上面的直连域名，默认 223.5.5.5；局域网自建服务可填路由器 DNS（如 192.168.1.1）。保存后重新连接生效。",
            ),
        )
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(ruleUpdatedLabel)
        rulesCard.add(Ui.spacer(4))
        rulesCard.add(Ui.button("更新分流规则") { DesktopController.updateRules() })

        val diagnosticsCard = Ui.card("诊断")
        diagnosticsCard.add(setDiagnosticsEnabled)
        diagnosticsCard.add(setDiagnosticsDeepEnabled)
        diagnosticsCard.add(Ui.spacer(4))
        diagnosticsCard.add(
            Ui.hintBlock(
                "诊断日志仅保存在本机，不记录订阅链接/节点凭据；默认关闭，开启后本地最多保留 7 天且总量上限 20MB（4MB 分片滚动），关闭后不再写入新事件。",
            ),
        )
        diagnosticsCard.add(Ui.spacer(6))
        val diagButtons = Ui.flowRow(8)
        val exportButton = Ui.button("导出诊断包（脱敏）") {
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
            }
            Ui.showMessage(
                this,
                if (ok) "已导出到：\n${out.absolutePath}" else "导出失败：暂无诊断文件或写入失败",
                "导出诊断包",
            )
        }
        val clearButton = Ui.dangerButton("清除全部诊断数据") {
            if (Ui.showConfirm(this, "确定清除全部诊断数据吗？此操作不可撤销。", "清除诊断数据")) {
                val ok = DesktopController.clearDiagnostics()
                Ui.showMessage(
                    this,
                    if (ok) "诊断数据已清除" else "清除失败：部分文件可能仍被占用",
                    "诊断",
                )
            }
        }
        val deepStartButton = Ui.button("开始深度诊断（15分钟，仅当前节点）") {
            val confirm = Ui.showConfirm(
                this,
                "将在 15 分钟内每 2 分钟采样一次当前节点（约 256KB/次，预计最多约 2MB 流量），并自动停止。\n" +
                    "需要先开启“诊断日志”和“深度诊断抓取”。是否继续？",
                "开始深度诊断",
            )
            if (confirm) {
                Ui.showMessage(this, DesktopController.startDeepDiagnostics(), "深度诊断")
            }
        }
        val deepStopButton = Ui.button("停止深度诊断") {
            DesktopController.stopDeepDiagnostics()
            Ui.showMessage(this, "已停止深度诊断", "深度诊断")
        }
        val xrayLogButton = Ui.button("查看 Xray 日志") { showXrayLogDialog() }
        diagButtons.add(exportButton)
        diagButtons.add(clearButton)
        diagButtons.add(deepStartButton)
        diagButtons.add(deepStopButton)
        diagButtons.add(xrayLogButton)
        diagnosticsCard.add(diagButtons)

        val aboutCard = Ui.card("关于")
        aboutCard.add(Ui.wrapText("${AboutInfo.APP_NAME} 版本 ${DesktopStore.APP_VERSION}", 14, Ui.TEXT, bold = true, selectable = true))
        aboutCard.add(Ui.wrapText("开发者：${AboutInfo.DEVELOPER}", 12, Ui.MUTED, selectable = true))
        aboutCard.add(Ui.wrapText("许可证：${AboutInfo.LICENSE_NAME}", 12, Ui.MUTED, selectable = true))
        aboutCard.add(Ui.wrapText("项目主页：${AboutInfo.PROJECT_URL}", 12, Ui.MUTED, selectable = true))
        aboutCard.add(Ui.spacer(6))
        aboutCard.add(Ui.button("查看许可协议与第三方声明") { showAboutDialog() })

        val mainGrid = ResponsiveGridPanel(
            listOf(generalCard, testCard, localProxyCard, aboutCard),
            minColumnWidth = 340,
            maxColumns = 2,
            hgap = 12,
            vgap = 12,
        )
        content.add(mainGrid)
        content.add(Ui.spacer(10))

        advancedPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            isVisible = false
            add(
                ResponsiveGridPanel(
                    listOf(rulesCard, diagnosticsCard),
                    minColumnWidth = 360,
                    maxColumns = 2,
                    hgap = 12,
                    vgap = 12,
                ),
                BorderLayout.CENTER,
            )
        }
        advancedToggle = Ui.toggle("高级选项（分流规则 / 诊断）", false) { selected ->
            advancedPanel.isVisible = selected
            advancedToggle.text = if (selected) "收起高级选项" else "高级选项（分流规则 / 诊断）"
            advancedPanel.parent?.revalidate()
            advancedPanel.parent?.repaint()
        }
        content.add(advancedToggle)
        content.add(Ui.spacer(6))
        content.add(advancedPanel)

        val saveBar = JPanel(BorderLayout(12, 0)).apply {
            isOpaque = true
            background = Ui.SIDEBAR
            border = EmptyBorder(10, 24, 12, 24)
        }
        settingsMessage = Ui.wrapText("", 13, Ui.MUTED, selectable = false)
        val saveButton = Ui.button("保存设置", primary = true) { saveSettings() }
        saveBar.add(settingsMessage, BorderLayout.CENTER)
        saveBar.add(saveButton, BorderLayout.EAST)

        root.add(Ui.paddedScroll(content), BorderLayout.CENTER)
        root.add(saveBar, BorderLayout.SOUTH)
        return root
    }

    private fun showAboutDialog() {
        val scroll = Ui.textAreaReadOnly(
            AboutInfo.licenseDialogText(DesktopStore.APP_VERSION),
            lineWrap = true,
            fontSize = 13,
            monospace = false,
        )
        val dialog = Ui.responsiveDialog(this, "许可协议与第三方声明", scroll, resizable = true, scrollable = false)
        dialog.isVisible = true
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
        val scroll = Ui.textAreaReadOnly(
            chunks.joinToString("\n"),
            lineWrap = false,
            fontSize = 12,
            monospace = true,
        )
        val dialog = Ui.responsiveDialog(this, "Xray 日志", scroll, resizable = true, scrollable = false)
        dialog.isVisible = true
    }

    private fun showCard(name: String) {
        cardLayout.show(centerPanel, name)
        navButtons.forEach { (k, b) -> b.isSelected = k == name }
        when (name) {
            "订阅管理" -> reloadSubscriptions()
            "节点与评分" -> refreshNodesNow()
            "设置" -> loadSettingsUi()
        }
    }

    private fun loadSettingsUi() {
        if (!::setAutoConnect.isInitialized) return
        val p = DesktopStore.loadPrefs()
        setAutoConnect.isSelected = p.autoConnect
        setAutoSelect.isSelected = p.autoSelect
        setMinimizeTray.isSelected = p.minimizeToTray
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
        setDiagnosticsEnabled.isSelected = p.diagnosticsEnabled
        setDiagnosticsDeepEnabled.isSelected = p.diagnosticsDeepEnabled
        val updated = DesktopStore.getRuleUpdatedAt()
        ruleUpdatedLabel.text = if (updated > 0L) {
            "分流规则更新时间：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(updated))}"
        } else {
            "分流规则更新时间：尚未更新（使用内置/安装包规则）"
        }
        settingsMessage.foreground = Ui.MUTED
        settingsMessage.text = ""
        settingsMessage.parent?.revalidate()
    }

    private fun saveSettings() {
        val old = DesktopStore.loadPrefs()
        fun intOr(field: JTextField, fallback: Int): Int = field.text.trim().toIntOrNull() ?: fallback
        val socks = intOr(setSocksPort, old.socksPort)
        val http = intOr(setHttpPort, old.httpPort)
        if (socks !in 1024..65535 || http !in 1024..65535 || socks == http) {
            settingsMessage.foreground = Ui.DANGER
            settingsMessage.text = "端口必须在 1024–65535 之间，且 SOCKS5 与 HTTP 端口不能相同。"
            settingsMessage.parent?.revalidate()
            return
        }
        val newPrefs = old.copy(
            socksPort = socks,
            httpPort = http,
            autoConnect = setAutoConnect.isSelected,
            autoSelect = setAutoSelect.isSelected,
            minimizeToTray = setMinimizeTray.isSelected,
            refreshIntervalMinutes = PreferenceMigrations.clampRefreshInterval(
                intOr(setRefreshInterval, old.refreshIntervalMinutes),
            ),
            testConcurrency = PreferenceMigrations.clampConcurrency(
                intOr(setConcurrency, old.testConcurrency),
            ),
            speedTestBytes = PreferenceMigrations.clampSpeedTestBytes(
                intOr(setSpeedBytes, old.speedTestBytes),
            ),
            latencyTestUrl = setLatencyUrl.text.trim().ifBlank { old.latencyTestUrl },
            speedTestUrl = setSpeedUrl.text.trim().ifBlank { old.speedTestUrl },
            gfwlistUrl = setGfwUrl.text.trim().ifBlank { old.gfwlistUrl },
            geositeUrl = setGeositeUrl.text.trim().ifBlank { old.geositeUrl },
            geoipUrl = setGeoipUrl.text.trim().ifBlank { old.geoipUrl },
            directDomains = DirectDomainRules.sanitize(setDirectDomains.text.trim()),
            directDnsServer = DirectDomainRules.normalizeDnsServer(setDirectDns.text.trim()),
            diagnosticsEnabled = setDiagnosticsEnabled.isSelected,
            diagnosticsDeepEnabled = setDiagnosticsDeepEnabled.isSelected,
            allowActiveCalibration = old.allowActiveCalibration,
            relativeTop8Enabled = old.relativeTop8Enabled,
            activeAutoCalibrationEnabled = old.activeAutoCalibrationEnabled,
        )
        DesktopController.savePreferences(newPrefs)
        if (!newPrefs.diagnosticsEnabled) DesktopController.stopDeepDiagnostics()
        loadSettingsUi()
        settingsMessage.foreground = Ui.GREEN
        settingsMessage.text = "设置已保存"
        settingsMessage.parent?.revalidate()
    }

    private fun reloadSubscriptions() {
        if (!::subsListPanel.isInitialized) return
        subsListPanel.removeAll()
        val subs = DesktopStore.loadSubscriptions()
        val activeId = DesktopStore.activeSubscription()?.id
        if (subs.isEmpty()) {
            subsListPanel.add(Ui.hintBlock("还没有订阅，点击上面的“＋ 添加订阅”开始。"))
        }
        subs.forEach { sub ->
            val card = Ui.card()
            val nameColor = if (sub.id == activeId) Ui.ACCENT else Ui.TEXT
            card.add(Ui.wrapText(sub.name, 16, nameColor, bold = true, selectable = true))
            val badges = Ui.flowRow(6)
            if (sub.id == activeId) badges.add(Ui.badge("当前订阅", Ui.GREEN))
            if (!sub.enabled) badges.add(Ui.badge("已禁用", Ui.DANGER))
            if (sub.quotaLimited) badges.add(Ui.badge("省流量", Ui.WARNING))
            badges.add(Ui.badge(ruleLabel(sub.ruleMode, sub.preserveProviderRules), Ui.ACCENT))
            card.add(Ui.spacer(4))
            card.add(badges)

            val masked = DesktopController.maskUrl(sub.url)
            val shown = Ui.truncateMiddle(masked, 72)
            val urlArea = Ui.wrapText(shown, 12, Ui.MUTED, selectable = true)
            urlArea.toolTipText = masked
            card.add(Ui.spacer(4))
            card.add(urlArea)
            card.add(Ui.spacer(6))

            val ops = Ui.flowRow(6)
            val currentButton = Ui.smallButton(if (sub.id == activeId) "当前订阅" else "设为当前") {
                if (sub.id != activeId) {
                    if (!sub.enabled) {
                        Ui.showMessage(this, "请先启用该订阅", "切换订阅")
                    } else {
                        DesktopController.setActiveSubscription(sub.id)
                        reloadSubscriptions()
                        reloadNodes()
                    }
                }
            }.apply {
                if (sub.id == activeId) isEnabled = false
            }
            val refreshButton = Ui.smallButton("刷新节点") {
                DesktopController.refreshSubscription(sub.id, notifyIfRunning = true)
            }
            val popup = JPopupMenu()
            val fullItem = JMenuItem("全量刷新").apply {
                addActionListener {
                    DesktopController.refreshSubscription(sub.id, notifyIfRunning = true, fullScan = true)
                }
            }
            val editItem = JMenuItem("编辑").apply {
                addActionListener { showSubscriptionDialog(sub) }
            }
            val toggleEnabledItem = JMenuItem(if (sub.enabled) "禁用" else "启用").apply {
                addActionListener {
                    DesktopController.setSubscriptionEnabled(sub, !sub.enabled)
                    reloadSubscriptions()
                    reloadNodes()
                }
            }
            val deleteItem = JMenuItem("删除").apply {
                foreground = Ui.DANGER
                addActionListener {
                    if (Ui.showConfirm(this@MainWindow, "确定删除订阅“${sub.name}”吗？此操作不可撤销。", "删除订阅")) {
                        DesktopController.deleteSubscription(sub.id)
                        reloadSubscriptions()
                        reloadNodes()
                    }
                }
            }
            popup.add(fullItem)
            popup.add(editItem)
            popup.add(toggleEnabledItem)
            popup.addSeparator()
            popup.add(deleteItem)
            val moreButton = Ui.smallButton("更多 ▾") {}
            moreButton.addActionListener { popup.show(moreButton, 0, moreButton.height) }
            ops.add(currentButton)
            ops.add(refreshButton)
            ops.add(moreButton)
            card.add(ops)
            subsListPanel.add(card)
            subsListPanel.add(Ui.spacer(10))
        }
        subsListPanel.revalidate()
        subsListPanel.repaint()
    }

    private fun ruleLabel(mode: RuleMode, preserve: Boolean): String = when {
        mode == RuleMode.GFWLIST_GEOSITE -> "智能分流"
        preserve -> "订阅自带规则"
        else -> "全部走代理"
    }

    private fun showSubscriptionDialog(existing: SubscriptionConfig?) {
        val form = Ui.panel()
        form.add(Ui.hintBlock("不知道选什么就保持默认，填好订阅链接后点“保存”即可。"))
        form.add(Ui.spacer(6))

        val nameField = Ui.field(existing?.name ?: "")
        nameField.toolTipText = "给订阅起个名字，例如：我的订阅"
        val urlField = Ui.field(existing?.url ?: "")
        urlField.toolTipText = "把服务商提供的订阅链接粘贴到这里"
        val basicCard = Ui.card("基础信息")
        basicCard.add(Ui.fieldBlock("名称", nameField, "给订阅起个名字，例如：我的订阅"))
        basicCard.add(Ui.spacer(6))
        basicCard.add(Ui.fieldBlock("订阅链接", urlField, "保存后会自动刷新并连接，无需再手动测速。"))
        form.add(basicCard)
        form.add(Ui.spacer(8))

        val ruleOptions = listOf("智能分流（推荐）", "使用订阅自带规则", "全部走代理")
        val initialRule = when {
            existing == null -> 0
            existing.ruleMode == RuleMode.GFWLIST_GEOSITE -> 0
            existing.preserveProviderRules -> 1
            else -> 2
        }
        val ruleCombo = Ui.combo(ruleOptions, initialRule)
        val ruleDesc = Ui.wrapText("", 12, Ui.MUTED, selectable = false)
        fun updateRuleDesc(pos: Int) {
            ruleDesc.text = when (pos) {
                0 -> "国内网站直连，国外网站自动走代理。不知道选哪个就保持这个。"
                1 -> "按照订阅里服务商提供的规则分流；适合规则完整、自带分流规则的订阅。"
                else -> "所有网站都走代理，速度可能更慢、流量消耗更大，一般不用选。"
            }
        }
        updateRuleDesc(initialRule)
        ruleCombo.addActionListener {
            updateRuleDesc(ruleCombo.selectedIndex)
            form.revalidate()
        }
        val ruleCard = Ui.card("分流规则")
        ruleCard.add(ruleCombo)
        ruleCard.add(Ui.spacer(4))
        ruleCard.add(ruleDesc)
        form.add(ruleCard)
        form.add(Ui.spacer(8))

        val advanced = Ui.panel().apply { isVisible = false }
        val refreshField = Ui.field((existing?.refreshCount ?: 1).toString())
        val quotaCheck = Ui.checkBox("这是按流量计费的订阅（省流量模式）", existing?.quotaLimited ?: false)
        val budgetField = Ui.field((existing?.dailyTestBudgetMb ?: 100).toString())
        val quotaPanel = Ui.panel().apply { isVisible = quotaCheck.isSelected }
        quotaPanel.add(
            Ui.fieldBlock(
                "每日测速流量上限（MB）",
                budgetField,
                "省流量模式下，每天用于测速的流量上限，默认 100 MB；刷新周期以设置中的自动刷新间隔为准。",
            ),
        )
        quotaCheck.addActionListener {
            quotaPanel.isVisible = quotaCheck.isSelected
            advanced.revalidate()
            advanced.repaint()
        }
        advanced.add(
            Ui.fieldBlock(
                "刷新次数",
                refreshField,
                "每轮向服务商请求的次数。优选池会保留历史最优节点并逐轮合并测试，一般保持 1 即可。",
            ),
        )
        advanced.add(Ui.spacer(4))
        advanced.add(quotaCheck)
        advanced.add(Ui.hintBlock("开启后会降低刷新/测速频率并受每日测速预算保护，更省流量；没有流量限制的订阅不要开启。拉取周期在“设置”里统一控制。"))
        advanced.add(quotaPanel)
        val advancedToggle = Ui.toggle("更多选项（一般不用改）", false) { selected ->
            advanced.isVisible = selected
            form.revalidate()
            form.repaint()
        }
        form.add(advancedToggle)
        form.add(Ui.spacer(4))
        form.add(advanced)

        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply {
            isOpaque = true
            background = Ui.BG
            border = EmptyBorder(0, 16, 4, 16)
        }
        var dialogRef: JDialog? = null
        val cancel = Ui.button("取消") { dialogRef?.dispose() }
        val save = Ui.button(if (existing == null) "保存并连接" else "保存", primary = true) {
            val name = nameField.text.trim().ifBlank { "订阅" }
            val url = urlField.text.trim()
            if (url.isBlank()) {
                Ui.showMessage(dialogRef ?: this@MainWindow, "请先填写订阅链接", "保存订阅")
                return@button
            }
            val ruleMode: RuleMode
            val preserve: Boolean
            when (ruleCombo.selectedIndex) {
                1 -> {
                    ruleMode = RuleMode.EDGETUNNEL_BUILTIN
                    preserve = true
                }
                2 -> {
                    ruleMode = RuleMode.CUSTOM
                    preserve = false
                }
                else -> {
                    ruleMode = RuleMode.GFWLIST_GEOSITE
                    preserve = true
                }
            }
            val config = (existing ?: DesktopStore.newSubscription(name, url)).copy(
                name = name,
                url = url,
                refreshCount = refreshField.text.trim().toIntOrNull()?.coerceIn(1, 10) ?: 1,
                // Legacy field retained for compatibility; the incremental scheduler uses
                // the global refreshIntervalMinutes setting instead.
                updateIntervalHours = existing?.updateIntervalHours ?: 12,
                ruleMode = ruleMode,
                quotaLimited = quotaCheck.isSelected,
                dailyTestBudgetMb = budgetField.text.trim().toIntOrNull()?.coerceIn(1, 2000) ?: 100,
                preserveProviderRules = preserve,
            )
            DesktopController.saveSubscription(config, existing == null)
            dialogRef?.dispose()
            reloadSubscriptions()
            reloadNodes()
        }
        buttons.add(cancel)
        buttons.add(save)

        val root = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = Ui.BG
        }
        root.add(Ui.paddedScroll(form, Insets(16, 18, 12, 18)), BorderLayout.CENTER)
        root.add(buttons, BorderLayout.SOUTH)
        val dialog = Ui.responsiveDialog(
            this,
            if (existing == null) "添加订阅" else "编辑订阅",
            root,
            resizable = true,
            scrollable = false,
        )
        dialogRef = dialog
        dialog.isVisible = true
    }

    private fun reloadNodes() {
        scheduleNodesRefresh()
    }

    private fun scheduleNodesRefresh(delayMs: Int = 120) {
        if (!::nodeListPanel.isInitialized) return
        nodesRefreshTimer?.stop()
        nodesRefreshTimer = Timer(delayMs) { _ ->
            nodesRefreshTimer = null
            if (isDisplayable) refreshNodesNow()
        }.apply {
            isRepeats = false
            start()
        }
    }

    private fun refreshNodesNow() {
        if (!::nodesSummary.isInitialized) return
        val prefs = DesktopStore.loadPrefs()
        if (::autoButton.isInitialized) {
            autoButton.isSelected = prefs.autoSelect
            autoButton.text = if (prefs.autoSelect) {
                "自动选择：开（速度优先）"
            } else {
                "自动选择：关（手动锁定中）"
            }
            nodesToolbar.revalidate()
        }
        val sub = DesktopStore.activeSubscription()
        if (sub == null) {
            nodesSummary.text = "当前没有订阅\n请先到“订阅管理”添加订阅。"
            updateCountBadges(0, 0, 0, 0, 0, 0)
            nodeListPanel.updateData(null, System.currentTimeMillis())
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
        val summary = catalog.summary
        val modeText = if (prefs.autoSelect) "自动选择" else "手动锁定"
        val currentEntry = catalog.items(NodeDisplayGroup.POOL).firstOrNull { it.active || it.nodeKey == currentKey }
        val currentName = currentEntry?.node?.name ?: state.activeNodeName.ifBlank { "未选择" }
        val healthText = when {
            !state.running -> "未连接"
            state.lastHealthHealthy -> "健康正常"
            else -> "健康异常（等待复检/回退）"
        }
        nodesSummary.text = "订阅：${sub.name} · 模式：$modeText · 当前节点：$currentName\n" +
            "连接：${if (state.running) "已连接" else "未连接"} · 当前健康：$healthText"
        nodesSummary.parent?.revalidate()
        updateCountBadges(
            summary.poolCount,
            summary.admittedCount,
            summary.pendingCount,
            summary.testedCount,
            summary.untestedCount,
            summary.totalCandidates,
        )
        nodeListPanel.updateData(catalog, nowMs)

        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        val pendingGeoIps = LinkedHashSet<String>()
        for (item in poolItems) {
            if (DesktopLocationServices.ipLocation.cached(item.node.server) == null) {
                pendingGeoIps.add(item.node.server)
            }
        }
        if (pendingGeoIps.isNotEmpty()) {
            DesktopLocationServices.ipLocation.resolveAsync(pendingGeoIps) {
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

    private fun updateCountBadges(
        pool: Int,
        admitted: Int,
        pending: Int,
        tested: Int,
        untested: Int,
        total: Int,
    ) {
        poolBadge.text = "进池 $pool"
        admittedBadge.text = "待测 $admitted"
        pendingBadge.text = "待筛选 $pending"
        testedBadge.text = "已测 $tested"
        untestedBadge.text = "未测 $untested"
        totalBadge.text = "合计 $total"
        nodesCountsRow.revalidate()
        nodesCountsRow.repaint()
    }

    private fun showNodeDetailDialog(item: NodeDisplayItem) {
        val now = System.currentTimeMillis()
        val extra = NodeDisplayText.detailExtra(item)
        val decisionAt = item.lastDecisionAtMs.takeIf { it > 0L } ?: item.sampledAtMs
        val decisionSpeed = item.lastDecisionSpeedMbps.takeIf { it > 0.0 } ?: item.speedMbps
        val decisionLatency = item.lastDecisionLatencyMs.takeIf { it > 0L } ?: item.latencyMs
        val decisionLabel = item.lastDecisionLabel.ifBlank { item.label }.ifBlank { "--" }
        val rankingUpdated = item.rankingUpdatedAtMs.takeIf { it > 0L }
            ?: item.lastTestedAtMs.takeIf { it > 0L }
            ?: item.sampledAtMs
        val speedText = if (item.rankingSpeedMbps > 0.0) "${NodeUiFormat.speedMbps(item.rankingSpeedMbps)} Mbps" else "--"
        val rankingText = if (item.rankingSampleCount > 0) {
            "$speedText（${item.rankingSampleCount} 样本，更新 ${NodeUiFormat.nodeTime(rankingUpdated)}）"
        } else if (item.rankingSpeedMbps > 0.0) {
            "历史速度 $speedText（无有效排名样本，更新 ${NodeUiFormat.nodeTime(rankingUpdated)}）"
        } else {
            "无有效排名样本"
        }
        val decisionText = buildString {
            append("[$decisionLabel] ")
            append(if (decisionSpeed > 0.0) "${NodeUiFormat.speedMbps(decisionSpeed)} Mbps" else "--")
            append(" · ${if (decisionLatency > 0L) "$decisionLatency ms" else "--"}")
            append("（${NodeUiFormat.sampleKindLabel(item.lastDecisionKind)}")
            append(" · ${NodeUiFormat.sampleBytes(item.lastDecisionSampleBytes)}")
            append(" · ${NodeUiFormat.nodeTime(decisionAt)}）")
            if (item.lastDecisionStale) append(" [历史样本]")
        }
        val activeRefText = item.activeRefSpeedMbps?.let { refSpeed ->
            "${NodeUiFormat.speedMbps(refSpeed)} Mbps（${NodeUiFormat.activeRefSourceLabel(item.activeRefSource)}" +
                " · ${NodeUiFormat.nodeTime(item.activeRefMeasuredAtMs)}）"
        } ?: if (item.active) "暂无当前基准" else "无（仅当前节点提供）"
        val exitCached = DesktopLocationServices.exitRegion.cached(item.node)
        val ipCached = DesktopLocationServices.ipLocation.cached(item.node.server)
        val exitText = buildString {
            append("出口：")
            append(exitCached?.label ?: if (DesktopLocationServices.exitRegion.isRunning()) "检测中..." else "未检测")
            if (!exitCached?.ip.isNullOrBlank()) append("（${exitCached?.ip}）")
            append(" · 节点 IP 归属：")
            append(ipCached ?: "查询中...")
        }
        val quarantineParts = ArrayList<String>()
        if (item.quarantineUntilMs > now) {
            quarantineParts.add("隔离至 ${NodeUiFormat.nodeTime(item.quarantineUntilMs)}")
        } else if (item.quarantineUntilMs > 0L) {
            quarantineParts.add("隔离已结束")
        }
        if (item.retestAfterMs > now) {
            quarantineParts.add("复测等待至 ${NodeUiFormat.nodeTime(item.retestAfterMs)}")
        }
        if (item.screenedLatencyMs != null) {
            quarantineParts.add("延迟筛选 ${item.screenedLatencyMs} ms")
        }
        val quarantineText = quarantineParts.joinToString(" · ").ifBlank { "无" }
        val endpoint = "${item.node.server}:${item.node.port}"

        val fields = listOf(
            "节点名称" to item.node.name.ifBlank { endpoint },
            "状态" to item.status,
            "附加详情" to extra.ifBlank { "—" },
            "所属分组" to item.group.title,
            "调度排名" to rankingText,
            "最近决策" to decisionText,
            "当前基准（activeRef）" to activeRefText,
            "绝对评分参考" to "${item.label.ifBlank { "-" }} ${NodeUiFormat.score(item.scoreValue)}（仅展示，不参与调度）",
            "端点 / 来源" to "$endpoint · 来源：${NodeUiFormat.nodeSourceLabel(item.source)}",
            "出口 / 节点 IP（如可得）" to exitText,
            "隔离 / 复测" to quarantineText,
        )

        val content = Ui.panel()
        val copyText = buildString {
            fields.forEach { (title, value) -> append("$title：$value\n") }
        }
        var dialogRef: JDialog? = null
        val copyRow = Ui.flowRow(8)
        var copyButtonRef: JButton? = null
        val copyButton = Ui.button("复制全部详情") {
            runCatching {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(copyText), null)
                copyButtonRef?.text = "已复制"
            }
        }
        copyButtonRef = copyButton
        val closeButton = Ui.button("关闭") { dialogRef?.dispose() }
        copyRow.add(copyButton)
        copyRow.add(closeButton)
        content.add(copyRow)
        content.add(Ui.spacer(8))
        fields.forEach { (title, value) ->
            content.add(Ui.label(title, 13, Ui.MUTED, true))
            content.add(Ui.wrapText(value, 13, Ui.TEXT, selectable = true))
            content.add(Ui.spacer(8))
        }
        val dialog = Ui.responsiveDialog(this, "节点详情", content)
        dialogRef = dialog
        dialog.isVisible = true
    }

    private fun taskStatusText(state: DesktopState): String {
        val current = if (state.updateRunning) {
            state.updateCurrent.ifBlank { state.updateStatus }.ifBlank { "执行中..." }
        } else {
            "空闲"
        }
        val previous = state.updatePrevious.ifBlank { "暂无已完成任务" }
        val detail = state.updateDetail.ifBlank { "调度：等待任务" }
        return "后台任务：$current\n上一条：$previous\n$detail"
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
                reloadNodes()
            } else if (activeMetricsChanged || healthChanged) {
                reloadNodes()
            }
        }
    }

    private fun renderState(state: DesktopState) {
        if (!::statusLabel.isInitialized) return
        statusLabel.text = when {
            state.running -> "● 已连接"
            state.connecting -> "◌ 连接中..."
            else -> "○ ${state.statusText}"
        }
        statusLabel.foreground = when {
            state.running -> Ui.GREEN
            state.connecting -> Ui.WARNING
            else -> Ui.ACCENT
        }
        subLabel.text = "当前订阅：${state.subscriptionName.ifBlank { "无" }}"
        val endpoint = if (state.activeServer.isNotBlank()) "（${state.activeServer}:${state.activePort}）" else ""
        nodeLabel.text = if (state.activeNodeName.isBlank()) "当前节点：未选择" else "当前节点：${state.activeNodeName}$endpoint"

        val prefs = DesktopStore.loadPrefs()
        val mode = if (prefs.autoSelect) "自动选择" else "手动锁定"
        homeNodeNameLabel.text = if (state.activeNodeName.isBlank()) "未选择" else state.activeNodeName
        homeNodeEndpointLabel.text = if (state.activeServer.isBlank()) "端点：--" else "端点：${state.activeServer}:${state.activePort}"
        homeNodeModeLabel.text = "模式：$mode"

        val rankSpeed = state.activeRankingSpeedMbps
        val rankSamples = state.activeRankingSampleCount
        rankingSpeedLabel.text = when {
            rankSpeed > 0.0 -> "${NodeUiFormat.speedMbps(rankSpeed)} Mbps"
            rankSamples > 0 -> "--"
            else -> "--"
        }
        rankingSpeedLabel.foreground = if (rankSpeed > 0.0 && rankSamples > 0) Ui.TEXT else Ui.MUTED
        rankingSampleLabel.text = when {
            rankSamples > 0 -> "样本数：$rankSamples"
            rankSpeed > 0.0 -> "无有效排名样本"
            else -> "样本数：0"
        }

        val refText = state.activeRefSpeedMbps?.let { refSpeed ->
            "${NodeUiFormat.speedMbps(refSpeed)} Mbps（${NodeUiFormat.activeRefSourceLabel(state.activeRefSource)}" +
                " · ${NodeUiFormat.nodeTime(state.activeRefMeasuredAtMs)}）"
        } ?: "--"
        activeRefLabel.text = "当前基准：$refText"
        val speedText = if (state.activeSpeedMbps > 0) "${NodeUiFormat.speedMbps(state.activeSpeedMbps)} Mbps" else "--"
        val latencyText = if (state.activeLatencyMs > 0) "${state.activeLatencyMs} ms" else "--"
        recentDecisionLabel.text = "最近决策：[${state.activeLabel}] $speedText · $latencyText"
        scoreLabel.text = "辅助参考：综合等级 ${state.activeLabel} · 下载 $speedText · 延迟 $latencyText"

        val activeSub = DesktopStore.activeSubscription()
        val activePool = activeSub?.let { DesktopStore.loadPool(it.id) }
        val activeNode = activePool?.nodes?.firstOrNull { it.uniqueKey() == state.activeNodeKey }
        val exitCached = activeNode?.let { DesktopLocationServices.exitRegion.cached(it) }
        exitLabel.text = when {
            !state.running -> "出口IP/地区：--"
            exitCached != null -> "出口IP/地区：${exitCached.label}"
            else -> "出口IP/地区：检测中..."
        }
        if (state.running && activeSub != null && !activePool?.nodes.isNullOrEmpty()) {
            DesktopLocationServices.exitRegion.detectAsync(activePool!!.nodes, forceRefresh = false) {
                SwingUtilities.invokeLater { if (isDisplayable) renderState(DesktopRuntime.state()) }
            }
        }
        updateLabel.text = taskStatusText(state)
        errorLabel.text = state.lastError?.let { "提示：$it" } ?: ""
        val showError = errorLabel.text.isNotBlank()
        if (errorLabel.isVisible != showError) {
            errorLabel.isVisible = showError
            errorLabel.parent?.revalidate()
            errorLabel.parent?.repaint()
        }
        localProxyLabel.text = "本地代理：SOCKS5 127.0.0.1:${prefs.socksPort} · HTTP 127.0.0.1:${prefs.httpPort}"
        systemProxyStatusLabel.text = if (state.systemProxyEnabled) "系统代理：已开启" else "系统代理：未开启"
        connectButton.text = if (state.running) "断开连接" else "连接"
        connectButton.isEnabled = !state.connecting
        refreshButton.isEnabled = !state.updateRunning
        updatingProxy = true
        proxyCheck.isSelected = state.systemProxyEnabled
        proxyCheck.isEnabled = state.running || state.systemProxyEnabled
        updatingProxy = false
        proxyHint.text = if (state.systemProxyEnabled) {
            "已打开系统代理 → 127.0.0.1:${prefs.httpPort}；断开连接或退出时会自动恢复原设置。"
        } else {
            "默认关闭。Chrome 插件管理代理时不用打开；偶尔需要系统代理时再勾选。"
        }
        if (::subsStatus.isInitialized) subsStatus.text = taskStatusText(state)
        lastStatusText = state.updateStatus
        if (::homeRoot.isInitialized) homeRoot.revalidate()
    }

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
            if ((extendedState and Frame.ICONIFIED) != 0) {
                extendedState = extendedState and Frame.ICONIFIED.inv()
            }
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
        nodeFeedbackTimer?.stop()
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
