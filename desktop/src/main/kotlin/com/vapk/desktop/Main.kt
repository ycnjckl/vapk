package com.vapk.desktop

import com.vapk.core.config.AboutInfo
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.model.RuleMode
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.core.scheduler.NodeDisplayClassifier
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeSource
import com.vapk.core.scheduler.SampleKind
import java.text.SimpleDateFormat
import java.util.Date
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics2D
import java.awt.GridLayout
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import java.io.File
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.border.LineBorder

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
        val window = MainWindow(startMinimized = args.contains("--minimized"))
        window.start()
    }
}

private class MainWindow(private val startMinimized: Boolean) : JFrame(), DesktopListener {
    private val cardLayout = CardLayout()
    private val centerPanel = JPanel(cardLayout).apply { background = Ui.BG }
    private val navButtons = LinkedHashMap<String, javax.swing.JButton>()

    private lateinit var statusLabel: JLabel
    private lateinit var subLabel: JLabel
    private lateinit var nodeLabel: JLabel
    private lateinit var scoreLabel: JLabel
    private lateinit var exitLabel: JLabel
    private lateinit var updateLabel: JLabel
    private lateinit var errorLabel: JLabel
    private lateinit var proxyHint: JLabel
    private lateinit var localProxyLabel: JLabel
    private lateinit var connectButton: javax.swing.JButton
    private lateinit var refreshButton: javax.swing.JButton
    private lateinit var proxyCheck: JCheckBox
    private var updatingProxy = false

    private lateinit var subsStatus: JLabel
    private lateinit var subsListPanel: JPanel
    private lateinit var nodesHeader: JLabel
    private lateinit var autoButton: JToggleButton
    private lateinit var nodesListPanel: JPanel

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
    private lateinit var ruleUpdatedLabel: JLabel
    private lateinit var settingsMessage: JLabel
    private lateinit var advancedPanel: JPanel
    private lateinit var advancedToggle: JCheckBox

    private var trayIcon: TrayIcon? = null
    private var lastUpdateRunning = false
    private var lastNodeKey: String? = null
    private var lastRunning = false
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
        minimumSize = Dimension(900, 680)
        setSize(1000, 760)
        setLocationRelativeTo(null)
        try { iconImage = createTrayImage(64) } catch (_: Throwable) {}
        contentPane.background = Ui.BG
        val root = JPanel(BorderLayout()).apply { background = Ui.BG }
        contentPane = root
        root.add(buildSidebar(), BorderLayout.WEST)
        centerPanel.add(paddedScroll(buildHomeCard()), "首页")
        centerPanel.add(paddedScroll(buildSubscriptionsCard()), "订阅管理")
        centerPanel.add(paddedScroll(buildNodesCard()), "节点与评分")
        centerPanel.add(paddedScroll(buildSettingsCard()), "设置")
        root.add(centerPanel, BorderLayout.CENTER)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) = onCloseRequest()
        })
        setupTray()
        DesktopRuntime.addListener(this)
        DesktopController.initialize()
        loadSettingsUi()
        reloadSubscriptions()
        reloadNodes()
        renderState(DesktopRuntime.state())
        showCard(if (startMinimized && trayIcon != null) "首页" else "首页")
        if (startMinimized && trayIcon != null) {
            isVisible = false
        } else {
            isVisible = true
            toFront()
        }
    }

    private fun buildSidebar(): JPanel {
        val side = JPanel(BorderLayout()).apply {
            preferredSize = Dimension(210, 0)
            background = Ui.SIDEBAR
            border = EmptyBorder(24, 16, 16, 16)
        }
        val top = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        top.add(Ui.label("Vapk", 28, Ui.TEXT, true))
        top.add(Ui.label("Windows 桌面版", 12, Ui.MUTED))
        top.add(Ui.spacer(26))
        listOf("首页", "订阅管理", "节点与评分", "设置").forEach { name ->
            val b = Ui.fullButton(name) { showCard(name) }.apply {
                maximumSize = Dimension(Int.MAX_VALUE, 42)
                preferredSize = Dimension(0, 42)
                horizontalAlignment = javax.swing.JButton.LEFT
            }
            navButtons[name] = b
            top.add(b)
            top.add(Ui.spacer(8))
        }
        side.add(top, BorderLayout.NORTH)
        val bottom = Ui.label("版本 ${DesktopStore.APP_VERSION}", 11, Ui.MUTED)
        side.add(bottom, BorderLayout.SOUTH)
        return side
    }

    private fun paddedScroll(content: JComponent): JScrollPane {
        val wrapper = JPanel(BorderLayout()).apply {
            background = Ui.BG
            border = EmptyBorder(22, 26, 26, 26)
            add(content, BorderLayout.NORTH)
        }
        return JScrollPane(wrapper).apply {
            border = null
            viewport.background = Ui.BG
            background = Ui.BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = 18
        }
    }

    private fun buildHomeCard(): JPanel {
        val root = Ui.panel()
        root.add(Ui.label("Vapk", 26, Ui.TEXT, true))
        root.add(Ui.label("自动连接 · 自动选节点 · 智能分流", 13, Ui.MUTED))
        root.add(Ui.spacer(14))

        val statusCard = Ui.card()
        statusLabel = Ui.label("○ 未连接", 26, Ui.ACCENT, true)
        subLabel = Ui.label("当前订阅：无", 15, Ui.TEXT)
        nodeLabel = Ui.label("当前节点：未选择", 15, Ui.TEXT)
        scoreLabel = Ui.label("综合等级：--   下载：--   延迟：--", 15, Ui.TEXT)
        exitLabel = Ui.label("出口IP/地区：--", 15, Ui.TEXT)
        updateLabel = Ui.label("后台任务：空闲", 13, Ui.MUTED)
        errorLabel = Ui.label("", 13, Ui.DANGER)
        localProxyLabel = Ui.label("", 13, Ui.TEXT)
        listOf(statusLabel, subLabel, nodeLabel, scoreLabel, exitLabel, updateLabel, errorLabel, localProxyLabel).forEach {
            it.alignmentX = Component.LEFT_ALIGNMENT
            statusCard.add(it)
        }
        root.add(statusCard)
        root.add(Ui.spacer(12))

        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        connectButton = Ui.button("连接", primary = true) { DesktopController.toggleConnection() }.apply {
            preferredSize = Dimension(140, 42)
        }
        refreshButton = Ui.button("立即刷新") { DesktopController.refreshActive() }.apply {
            preferredSize = Dimension(150, 42)
        }
        buttons.add(connectButton)
        buttons.add(refreshButton)
        root.add(buttons)
        root.add(Ui.spacer(12))

        val proxyCard = Ui.card()
        proxyCheck = Ui.checkBox("设为 Windows 系统代理")
        proxyCheck.addActionListener {
            if (!updatingProxy) {
                DesktopController.setSystemProxyEnabled(proxyCheck.isSelected)
            }
        }
        proxyHint = Ui.label("", 12, Ui.MUTED)
        proxyHint.alignmentX = Component.LEFT_ALIGNMENT
        proxyCard.add(proxyCheck)
        proxyCard.add(proxyHint)
        root.add(proxyCard)
        root.add(Ui.spacer(12))

        val tip = Ui.label(
            "使用方式：通常由 Chrome 代理插件选择 127.0.0.1 的 SOCKS5 / HTTP 端口；" +
                "只有本机程序需要跟随系统代理时，再打开上面的开关。",
            13, Ui.MUTED
        )
        tip.alignmentX = Component.LEFT_ALIGNMENT
        root.add(tip)
        return root
    }

    private fun buildSubscriptionsCard(): JPanel {
        val root = Ui.panel()
        root.add(Ui.label("订阅管理", 24, Ui.TEXT, true))
        root.add(Ui.label("添加订阅后会自动寻找可用节点并连接，不需要手动测速。", 13, Ui.MUTED))
        subsStatus = Ui.label("后台任务：空闲", 12, Ui.MUTED)
        subsStatus.alignmentX = Component.LEFT_ALIGNMENT
        root.add(subsStatus)
        root.add(Ui.spacer(8))
        root.add(Ui.fullButton("＋ 添加订阅", primary = true) { showSubscriptionDialog(null) })
        root.add(Ui.spacer(10))
        subsListPanel = Ui.panel()
        root.add(subsListPanel)
        return root
    }

    private fun buildNodesCard(): JPanel {
        val root = Ui.panel()
        root.add(Ui.label("节点与评分", 24, Ui.TEXT, true))
        nodesHeader = Ui.label("", 13, Ui.MUTED)
        nodesHeader.alignmentX = Component.LEFT_ALIGNMENT
        root.add(nodesHeader)
        root.add(Ui.spacer(6))
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        autoButton = Ui.toggle("自动选择", true) {
            val enabled = !DesktopStore.loadPrefs().autoSelect
            DesktopController.setAutoSelect(enabled)
            reloadNodes()
        }
        autoButton.preferredSize = Dimension(320, 40)
        val refreshNodes = Ui.button("重新测速") {
            DesktopController.refreshActive()
        }.apply { preferredSize = Dimension(120, 40) }
        val detectExit = Ui.button("检测出口IP/地区") {
            val sub = DesktopStore.activeSubscription()
            val nodes = sub?.let { DesktopStore.loadPool(it.id) }?.nodes.orEmpty()
            if (nodes.isEmpty()) {
                JOptionPane.showMessageDialog(this, "暂无节点")
            } else {
                val started = DesktopLocationServices.exitRegion.detectAsync(nodes, forceRefresh = true) {
                    SwingUtilities.invokeLater { if (isDisplayable) reloadNodes() }
                }
                JOptionPane.showMessageDialog(
                    this,
                    if (started) "后台检测节点出口IP/地区中..." else "检测已在进行或暂不可用",
                )
            }
        }.apply { preferredSize = Dimension(170, 40) }
        row.add(autoButton)
        row.add(refreshNodes)
        row.add(detectExit)
        root.add(row)
        root.add(Ui.label("点击任意节点会切换为手动锁定并立即生效。", 12, Ui.MUTED))
        root.add(Ui.hint("分组：进池=优选池；待测=待测队列；待筛选=延迟筛选；已测=已测候选（未进池）；未测=未测候选。"))
        root.add(Ui.hint("口径：调度排名速度=TTL 内有效 ROUTINE 样本中位数（用于调度）；测速时间=最近决策样本时间；绝对评分仅供参考，不参与调度。"))
        root.add(Ui.hint("最近决策：按样本类型/字节/时间单独展示，过期标记[历史样本]；无类型历史记录显示“历史记录”。"))
        root.add(Ui.hint("当前基准（activeRef）：当前节点最近校准/决策速度基准，展示来源与时间（仅 active 节点）。"))
        root.add(Ui.hint("跨端提示：Android / Windows 各自拉取订阅端点可能轮换，候选集合与端点可能不同；跨端对比请核对 server:port 与测速时间。"))
        root.add(Ui.spacer(8))
        nodesListPanel = Ui.panel()
        root.add(nodesListPanel)
        return root
    }

    private fun buildSettingsCard(): JPanel {
        val root = Ui.panel()
        root.add(Ui.label("设置", 24, Ui.TEXT, true))
        root.add(Ui.label("日常使用只需要打开上面的开关，高级选项一般不用改。", 13, Ui.MUTED))
        root.add(Ui.spacer(8))

        setAutoConnect = Ui.checkBox("打开软件后自动连接")
        setAutoSelect = Ui.checkBox("自动选择最快的节点")
        setMinimizeTray = Ui.checkBox("关闭窗口时最小化到托盘")
        root.add(setAutoConnect)
        root.add(setAutoSelect)
        root.add(setMinimizeTray)
        root.add(Ui.hint("关闭“自动选择”后，可以在“节点与评分”里手动指定节点。"))
        root.add(Ui.spacer(10))

        advancedPanel = Ui.panel().apply { isVisible = false }
        advancedPanel.add(Ui.hint("本地代理端口默认 12808 / 12809，与旧 Xray 脚本习惯一致。"))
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
        ruleUpdatedLabel = Ui.label("", 12, Ui.MUTED)
        advancedPanel.add(Ui.fieldBlock("SOCKS5 端口", setSocksPort, "本地 SOCKS5 监听端口，默认 12808。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("HTTP 代理端口", setHttpPort, "本地 HTTP 代理监听端口，默认 12809。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("自动刷新间隔（分钟）", setRefreshInterval, "连接后超过这个时间会自动更新节点，默认 60。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("后台测速并发数", setConcurrency, "持续下载测速并发，默认 3（1-3 生效）；快速筛选固定 4 路并行，稳定性复测最多 2 路。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("单个节点测速下载量（字节）", setSpeedBytes, "测速时每个节点下载的数据量，默认 1048576（约 1MB）。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("延迟测试地址", setLatencyUrl, "用来判断节点是否能连通，默认即可。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("下载测速地址", setSpeedUrl, "用来测试节点下载速度，默认即可。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("gfwlist 规则地址", setGfwUrl, "智能分流规则来源，默认即可。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("geosite 规则地址", setGeositeUrl, "用于识别国内/国外网站，默认即可。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fieldBlock("geoip 规则地址", setGeoipUrl, "用于识别 IP 归属地，默认即可。"))
        advancedPanel.add(Ui.spacer(4))
        setDiagnosticsEnabled = Ui.checkBox("启用诊断日志（本地 JSONL，默认关闭）")
        setDiagnosticsDeepEnabled = Ui.checkBox("允许深度诊断抓取（需手动启动 15 分钟窗口）")
        advancedPanel.add(setDiagnosticsEnabled)
        advancedPanel.add(setDiagnosticsDeepEnabled)
        advancedPanel.add(Ui.hint("诊断日志仅保存在本机，不记录订阅链接/节点凭据；默认关闭，开启后本地最多保留 7 天且总量上限 20MB（4MB 分片滚动），关闭后不再写入新事件。"))
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("导出诊断包（脱敏）") {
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
            JOptionPane.showMessageDialog(
                this,
                if (ok) "已导出到：\n${out.absolutePath}" else "导出失败：暂无诊断文件或写入失败",
                "导出诊断包",
                JOptionPane.INFORMATION_MESSAGE,
            )
        })
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("清除全部诊断数据") {
            val ok = DesktopController.clearDiagnostics()
            JOptionPane.showMessageDialog(
                this,
                if (ok) "诊断数据已清除" else "清除失败：部分文件可能仍被占用",
                "诊断",
                JOptionPane.INFORMATION_MESSAGE,
            )
        })
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("开始深度诊断（15分钟，仅当前节点）") {
            val confirm = JOptionPane.showConfirmDialog(
                this,
                "将在 15 分钟内每 2 分钟采样一次当前节点（约 256KB/次，预计最多约 2MB 流量），并自动停止。\n需要先开启“诊断日志”和“深度诊断抓取”。是否继续？",
                "开始深度诊断",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.QUESTION_MESSAGE,
            )
            if (confirm == JOptionPane.OK_OPTION) {
                JOptionPane.showMessageDialog(
                    this,
                    DesktopController.startDeepDiagnostics(),
                    "深度诊断",
                    JOptionPane.INFORMATION_MESSAGE,
                )
            }
        })
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("停止深度诊断") {
            DesktopController.stopDeepDiagnostics()
            JOptionPane.showMessageDialog(this, "已停止深度诊断", "深度诊断", JOptionPane.INFORMATION_MESSAGE)
        })
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("查看 Xray 日志") {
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
            val area = JTextArea(chunks.joinToString("\n"), 18, 80).apply {
                isEditable = false
                setText(chunks.joinToString("\n"))
            }
            val scroll = JScrollPane(area).apply {
                preferredSize = Dimension(760, 420)
                verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS
                horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
            }
            JOptionPane.showMessageDialog(this, scroll, "Xray 日志", JOptionPane.INFORMATION_MESSAGE)
        })
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(ruleUpdatedLabel)
        advancedPanel.add(Ui.spacer(4))
        advancedPanel.add(Ui.fullButton("更新分流规则") { DesktopController.updateRules() })
        root.add(advancedPanel)

        advancedToggle = Ui.checkBox("高级选项（一般不用改）")
        advancedToggle.addActionListener {
            advancedPanel.isVisible = advancedToggle.isSelected
            root.revalidate()
            root.repaint()
        }
        root.add(advancedToggle)
        root.add(Ui.spacer(10))
        root.add(Ui.label("关于", 20, Ui.TEXT, true))
        root.add(Ui.label("${AboutInfo.APP_NAME} 版本 ${DesktopStore.APP_VERSION}", 13, Ui.TEXT))
        root.add(Ui.label("开发者：${AboutInfo.DEVELOPER}", 12, Ui.MUTED))
        root.add(Ui.label("许可证：${AboutInfo.LICENSE_NAME}", 12, Ui.MUTED))
        root.add(Ui.label("项目主页：${AboutInfo.PROJECT_URL}", 12, Ui.MUTED))
        root.add(Ui.fullButton("查看许可协议与第三方声明") { showAboutDialog() })
        root.add(Ui.spacer(8))
        settingsMessage = Ui.label("", 13, Ui.MUTED)
        settingsMessage.alignmentX = Component.LEFT_ALIGNMENT
        root.add(settingsMessage)
        root.add(Ui.spacer(4))
        root.add(Ui.fullButton("保存设置", primary = true) { saveSettings() }.apply {
            maximumSize = Dimension(200, 42)
            preferredSize = Dimension(160, 42)
        })
        return root
    }

    private fun showAboutDialog() {
        val area = JTextArea(AboutInfo.licenseDialogText(DesktopStore.APP_VERSION), 22, 76).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }
        val scroll = JScrollPane(area).apply {
            preferredSize = Dimension(760, 460)
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        JOptionPane.showMessageDialog(this, scroll, "许可协议与第三方声明", JOptionPane.INFORMATION_MESSAGE)
    }

    private fun showCard(name: String) {
        cardLayout.show(centerPanel, name)
        navButtons.forEach { (k, b) ->
            b.background = if (k == name) Ui.ACCENT else Ui.CARD
            b.foreground = if (k == name) Color.WHITE else Ui.TEXT
        }
        when (name) {
            "订阅管理" -> reloadSubscriptions()
            "节点与评分" -> reloadNodes()
            "设置" -> loadSettingsUi()
        }
    }

    private fun loadSettingsUi() {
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
        setDiagnosticsEnabled.isSelected = p.diagnosticsEnabled
        setDiagnosticsDeepEnabled.isSelected = p.diagnosticsDeepEnabled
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
            diagnosticsEnabled = setDiagnosticsEnabled.isSelected,
            diagnosticsDeepEnabled = setDiagnosticsDeepEnabled.isSelected,
            allowActiveCalibration = old.allowActiveCalibration,
            relativeTop8Enabled = old.relativeTop8Enabled,
            activeAutoCalibrationEnabled = old.activeAutoCalibrationEnabled,
        )
        DesktopController.savePreferences(newPrefs)
        if (!newPrefs.diagnosticsEnabled) DesktopController.stopDeepDiagnostics()
        settingsMessage.foreground = Ui.GREEN
        settingsMessage.text = "设置已保存"
        loadSettingsUi()
        settingsMessage.foreground = Ui.GREEN
        settingsMessage.text = "设置已保存"
    }

    private fun reloadSubscriptions() {
        if (!::subsListPanel.isInitialized) return
        subsListPanel.removeAll()
        val subs = DesktopStore.loadSubscriptions()
        val activeId = DesktopStore.activeSubscription()?.id
        if (subs.isEmpty()) {
            subsListPanel.add(Ui.hint("还没有订阅，点击上面的“＋ 添加订阅”开始。"))
        }
        subs.forEach { sub ->
            val card = Ui.card()
            val activeMark = if (sub.id == activeId) "【当前】" else if (!sub.enabled) "【已禁用】" else ""
            val rule = ruleLabel(sub.ruleMode, sub.preserveProviderRules)
            val extra = if (sub.quotaLimited) " · 省流量模式" else ""
            card.add(Ui.label("$activeMark${sub.name} · $rule$extra", 16, if (sub.id == activeId) Ui.ACCENT else Ui.TEXT, true))
            card.add(Ui.label(DesktopController.maskUrl(sub.url), 12, Ui.MUTED))
            val row1 = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply { isOpaque = false; alignmentX = Component.LEFT_ALIGNMENT }
            row1.add(Ui.smallButton(if (sub.id == activeId) "当前订阅" else "设为当前") {
                if (!sub.enabled) {
                    JOptionPane.showMessageDialog(this, "请先启用该订阅")
                } else {
                    DesktopController.setActiveSubscription(sub.id)
                    reloadSubscriptions()
                    reloadNodes()
                }
            })
            row1.add(Ui.smallButton("刷新节点") {
                DesktopController.refreshSubscription(sub.id, notifyIfRunning = true)
            })
            row1.add(Ui.smallButton("全量刷新") {
                DesktopController.refreshSubscription(sub.id, notifyIfRunning = true, fullScan = true)
            })
            row1.add(Ui.smallButton("编辑") { showSubscriptionDialog(sub) })
            row1.add(Ui.smallButton(if (sub.enabled) "禁用" else "启用") {
                DesktopController.setSubscriptionEnabled(sub, !sub.enabled)
                reloadSubscriptions()
                reloadNodes()
            })
            row1.add(Ui.smallButton("删除") {
                val confirm = JOptionPane.showConfirmDialog(this, "确定删除 ${sub.name} 吗？", "删除订阅", JOptionPane.OK_CANCEL_OPTION)
                if (confirm == JOptionPane.OK_OPTION) {
                    DesktopController.deleteSubscription(sub.id)
                    reloadSubscriptions()
                    reloadNodes()
                }
            })
            card.add(row1)
            card.maximumSize = Dimension(Int.MAX_VALUE, card.preferredSize.height)
            subsListPanel.add(card)
            subsListPanel.add(Ui.spacer(10))
        }
        subsListPanel.revalidate()
        subsListPanel.repaint()
    }

    private fun ruleLabel(mode: RuleMode, preserve: Boolean): String = when {
        mode == RuleMode.GFWLIST_GEOSITE -> "智能分流"
        preserve -> "订阅规则"
        else -> "全部走代理"
    }

    private fun showSubscriptionDialog(existing: com.vapk.core.model.SubscriptionConfig?) {
        val dialog = JDialog(this, if (existing == null) "添加订阅" else "编辑订阅", true)
        dialog.defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
        val form = Ui.panel().apply { border = EmptyBorder(16, 18, 8, 18) }
        form.add(Ui.hint("不知道选什么就保持默认，填好订阅链接后点“保存”即可。"))

        val nameField = Ui.field(existing?.name ?: "")
        val urlField = Ui.field(existing?.url ?: "")
        form.add(Ui.label("名称", 13, Ui.TEXT, true))
        nameField.toolTipText = "给订阅起个名字，例如：我的订阅"
        form.add(nameField)
        form.add(Ui.label("订阅链接", 13, Ui.TEXT, true))
        urlField.toolTipText = "把服务商提供的订阅链接粘贴到这里"
        form.add(urlField)
        form.add(Ui.hint("保存后会自动刷新并连接，无需再手动测速。"))

        form.add(Ui.label("分流规则", 13, Ui.TEXT, true))
        val ruleOptions = listOf("智能分流（推荐）", "使用订阅自带规则", "全部走代理")
        val initialRule = when {
            existing == null -> 0
            existing.ruleMode == RuleMode.GFWLIST_GEOSITE -> 0
            existing.preserveProviderRules -> 1
            else -> 2
        }
        val ruleCombo = Ui.combo(ruleOptions, initialRule)
        val ruleDesc = Ui.textArea("")
        ruleDesc.rows = 2
        ruleDesc.maximumSize = Dimension(Int.MAX_VALUE, 56)
        fun updateRuleDesc(pos: Int) {
            ruleDesc.text = when (pos) {
                0 -> "国内网站直连，国外网站自动走代理。不知道选哪个就保持这个。"
                1 -> "按照订阅里服务商提供的规则分流；适合规则完整、自带分流规则的订阅。"
                else -> "所有网站都走代理，速度可能更慢、流量消耗更大，一般不用选。"
            }
        }
        updateRuleDesc(initialRule)
        ruleCombo.addActionListener { updateRuleDesc(ruleCombo.selectedIndex) }
        form.add(ruleCombo)
        form.add(ruleDesc)
        form.add(Ui.spacer(4))

        val advanced = Ui.panel().apply { isVisible = false }
        val refreshField = Ui.field((existing?.refreshCount ?: 1).toString())
        val quotaCheck = Ui.checkBox("这是按流量计费的订阅（省流量模式）", existing?.quotaLimited ?: false)
        val budgetField = Ui.field((existing?.dailyTestBudgetMb ?: 100).toString())
        val quotaPanel = Ui.panel()
        quotaPanel.add(Ui.fieldBlock("每日测速流量上限（MB）", budgetField, "省流量模式下，每天用于测速的流量上限，默认 100 MB；刷新周期以设置中的自动刷新间隔为准。"))
        quotaPanel.isVisible = quotaCheck.isSelected
        quotaCheck.addActionListener {
            quotaPanel.isVisible = quotaCheck.isSelected
            advanced.revalidate()
            advanced.repaint()
        }
        advanced.add(Ui.fieldBlock("刷新次数", refreshField, "每轮向服务商请求的次数。优选池会保留历史最优节点并逐轮合并测试，一般保持 1 即可。"))
        advanced.add(Ui.spacer(4))
        advanced.add(quotaCheck)
        advanced.add(Ui.hint("开启后会降低刷新/测速频率并受每日测速预算保护，更省流量；没有流量限制的订阅不要开启。拉取周期在“设置”里统一控制。"))
        advanced.add(quotaPanel)

        val advancedToggle = Ui.checkBox("更多选项（一般不用改）")
        advancedToggle.addActionListener {
            advanced.isVisible = advancedToggle.isSelected
            form.revalidate()
            form.repaint()
        }
        form.add(advancedToggle)
        form.add(advanced)

        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 8)).apply { isOpaque = false }
        val cancel = Ui.button("取消") { dialog.dispose() }
        val save = Ui.button(if (existing == null) "保存并连接" else "保存", primary = true) {
            val name = nameField.text.trim().ifBlank { "订阅" }
            val url = urlField.text.trim()
            if (url.isBlank()) {
                JOptionPane.showMessageDialog(dialog, "请先填写订阅链接")
                return@button
            }
            val ruleMode: RuleMode
            val preserve: Boolean
            when (ruleCombo.selectedIndex) {
                1 -> { ruleMode = RuleMode.EDGETUNNEL_BUILTIN; preserve = true }
                2 -> { ruleMode = RuleMode.CUSTOM; preserve = false }
                else -> { ruleMode = RuleMode.GFWLIST_GEOSITE; preserve = true }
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
            dialog.dispose()
            reloadSubscriptions()
            reloadNodes()
        }
        buttons.add(cancel)
        buttons.add(save)

        val scroll = JScrollPane(form).apply {
            border = null
            viewport.background = Ui.BG
            background = Ui.BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        dialog.contentPane.background = Ui.BG
        dialog.add(scroll, BorderLayout.CENTER)
        dialog.add(buttons, BorderLayout.SOUTH)
        dialog.setSize(620, 640)
        dialog.setLocationRelativeTo(this)
        dialog.isVisible = true
    }

    private fun reloadNodes() {
        if (!::nodesListPanel.isInitialized) return
        val sub = DesktopStore.activeSubscription()
        val prefs = DesktopStore.loadPrefs()
        val pool = sub?.let { DesktopStore.loadPool(it.id) }
        val scores = sub?.let { DesktopStore.loadScores(it.id) }.orEmpty()
        val state = DesktopRuntime.state()
        val currentKey = state.activeNodeKey ?: DesktopStore.getManualNodeKey(sub?.id.orEmpty())
        nodesListPanel.removeAll()
        if (sub == null) {
            nodesHeader.text = "当前没有订阅"
            autoButton.text = "自动选择：${if (prefs.autoSelect) "开" else "关"}"
            nodesListPanel.add(Ui.hint("请先到“订阅管理”添加订阅。"))
            nodesListPanel.revalidate()
            nodesListPanel.repaint()
            return
        }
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
        val currentName = currentEntry?.node?.name ?: "未选择"
        val healthText = when {
            !state.running -> "未连接"
            state.lastHealthHealthy -> "健康正常"
            else -> "健康异常（等待复检/回退）"
        }
        nodesHeader.text = "<html><b>${escapeHtml(sub.name)}</b> · $modeText · 当前节点：${escapeHtml(currentName)}<br>" +
            "进池 ${summary.poolCount} · 待测 ${summary.admittedCount} · 待筛选 ${summary.pendingCount} · " +
            "已测候选 ${summary.testedCount} · 未测 ${summary.untestedCount} · 候选合计 ${summary.totalCandidates}<br>" +
            "连接：${if (state.running) "已连接" else "未连接"} · 当前健康：$healthText</html>"
        nodesHeader.font = Ui.font(13)
        autoButton.text = if (prefs.autoSelect) "自动选择：开（速度优先）" else "自动选择：关（手动锁定中）"
        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        if (poolItems.isEmpty() && summary.totalCandidates == 0) {
            nodesListPanel.add(Ui.hint("暂无节点，请先刷新订阅。"))
        } else {
            val pendingGeoIps = LinkedHashSet<String>()
            for (group in NodeDisplayGroup.values()) {
                val items = catalog.items(group)
                nodesListPanel.add(Ui.spacer(8))
                nodesListPanel.add(Ui.label("${group.title}（${items.size}）", 16, Ui.ACCENT, true))
                if (items.isEmpty()) {
                    nodesListPanel.add(Ui.hint("暂无"))
                    continue
                }
                items.forEach { item ->
                    val isPool = group == NodeDisplayGroup.POOL
                    val quarantined = item.quarantineUntilMs > nowMs
                    val grade = item.label.ifBlank { if (item.lastTestedAtMs > 0L) "--" else "未测" }
                    val title = buildString {
                        if (item.active) append("● ")
                        else if (isPool) append("#${item.poolRank ?: 0} ")
                        else append("· ")
                        if (item.active) append("[当前] ")
                        else if (isPool) append("[优选池] ")
                        append("[$grade]  ")
                        append(item.node.name)
                        if (item.stable) append(" [稳定]")
                        if (item.manualLocked) append(" [手动]")
                    }
                    val decisionAt = item.lastDecisionAtMs.takeIf { it > 0L } ?: item.sampledAtMs
                    val statusLine = buildString {
                        append("状态：${item.status}")
                        if (item.detail.isNotBlank()) append("（${item.detail}）")
                        append(" · 测速时间：${formatNodeTime(decisionAt)}")
                        if (quarantined) append(" · 隔离至 ${formatNodeTime(item.quarantineUntilMs)}")
                        if (item.retestAfterMs > nowMs) append(" · 复测等待至 ${formatNodeTime(item.retestAfterMs)}")
                    }
                    val rankingLine = when {
                        item.rankingSampleCount > 0 -> {
                            val rankSpeed = if (item.rankingSpeedMbps > 0.0) {
                                "${formatSpeedMbps(item.rankingSpeedMbps)} Mbps"
                            } else {
                                "--"
                            }
                            "调度排名：$rankSpeed（${item.rankingSampleCount} 样本，更新 ${formatNodeTime(item.rankingUpdatedAtMs)}）"
                        }
                        item.rankingSpeedMbps > 0.0 ->
                            "历史速度 ${formatSpeedMbps(item.rankingSpeedMbps)} Mbps（无有效排名样本）"
                        else -> "调度排名：--（无有效排名样本）"
                    }
                    val decisionSpeed = item.lastDecisionSpeedMbps.takeIf { it > 0.0 } ?: item.speedMbps
                    val decisionLatency = item.lastDecisionLatencyMs.takeIf { it > 0L } ?: item.latencyMs
                    val decisionLabel = item.lastDecisionLabel.ifBlank { item.label }.ifBlank { "--" }
                    val decisionLine = buildString {
                        append("最近决策：[$decisionLabel] ")
                        append(if (decisionSpeed > 0.0) "${formatSpeedMbps(decisionSpeed)} Mbps" else "--")
                        append(" · ${if (decisionLatency > 0L) "${decisionLatency} ms" else "--"}")
                        append("（${sampleKindLabel(item.lastDecisionKind)} · ${formatSampleBytes(item.lastDecisionSampleBytes)}")
                        append(" · ${formatNodeTime(decisionAt)}）")
                        if (item.lastDecisionStale) append(" [历史样本]")
                    }
                    val sourceLabel = nodeSourceLabel(item.source)
                    val metricLines = ArrayList<String>()
                    metricLines.add(statusLine)
                    metricLines.add(rankingLine)
                    metricLines.add(decisionLine)
                    if (item.active && item.activeRefSpeedMbps != null) {
                        metricLines.add(
                            "当前基准：${formatSpeedMbps(item.activeRefSpeedMbps ?: 0.0)} Mbps" +
                                "（${activeRefSourceLabel(item.activeRefSource)} · ${formatNodeTime(item.activeRefMeasuredAtMs)}）",
                        )
                    }
                    metricLines.add(
                        "绝对评分参考：${item.label.ifBlank { "-" }} ${formatScore(item.scoreValue)}（仅展示，不参与调度）",
                    )
                    val endpoint = "${item.node.server}:${item.node.port}"
                    val detailLine = if (isPool) {
                        val cachedRegion = DesktopLocationServices.ipLocation.cached(item.node.server)
                        if (cachedRegion == null) pendingGeoIps.add(item.node.server)
                        val region = cachedRegion ?: "查询中..."
                        val exitCached = DesktopLocationServices.exitRegion.cached(item.node)
                        val regionExit = exitCached?.label
                            ?: if (DesktopLocationServices.exitRegion.isRunning()) "检测中..." else "未检测"
                        "出口：$regionExit | 节点IP：$region · $endpoint · 来源：$sourceLabel"
                    } else {
                        "节点：$endpoint · 来源：$sourceLabel"
                    }
                    metricLines.add(detailLine)
                    val titleColor = when {
                        item.active -> "#7ADFA0"
                        quarantined -> "#E06C75"
                        else -> "#F2F5F8"
                    }
                    val detailHtml = metricLines.joinToString("<br>") { escapeHtml(it) }
                    val html = "<html><b><span style='font-size:15px;color:$titleColor;'>${escapeHtml(title)}</span></b><br>" +
                        "<span style='font-size:11px;color:#AAB6C3;'>$detailHtml</span></html>"
                    val card = Ui.nodeCard(html, onClick = if (isPool) {
                        {
                            DesktopController.selectNode(item.nodeKey)
                            reloadNodes()
                        }
                    } else null)
                    val cardHeight = (50 + metricLines.size * 16).coerceAtLeast(92)
                    card.maximumSize = Dimension(Int.MAX_VALUE, cardHeight)
                    card.preferredSize = Dimension(0, cardHeight)
                    nodesListPanel.add(card)
                    nodesListPanel.add(Ui.spacer(6))
                }
            }
            val poolNodes = poolItems.map { it.node }
            if (pendingGeoIps.isNotEmpty()) {
                DesktopLocationServices.ipLocation.resolveAsync(pendingGeoIps) {
                    SwingUtilities.invokeLater { if (isDisplayable) reloadNodes() }
                }
            }
            if (poolNodes.isNotEmpty()) {
                DesktopLocationServices.exitRegion.detectAsync(poolNodes, forceRefresh = false) {
                    SwingUtilities.invokeLater { if (isDisplayable) reloadNodes() }
                }
            }
        }
        nodesListPanel.revalidate()
        nodesListPanel.repaint()
    }

    private fun formatNodeTime(ms: Long): String {
        if (ms <= 0L) return "--"
        val now = java.util.Calendar.getInstance()
        val then = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        val sameDay = now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
            now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
        val pattern = if (sameDay) "HH:mm:ss" else "MM-dd HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
    }

    private fun formatSpeedMbps(value: Double): String = String.format(Locale.US, "%.1f", value)

    private fun formatScore(value: Double): String = String.format(Locale.US, "%.1f", value)

    private fun formatSampleBytes(bytes: Long): String = when {
        bytes <= 0L -> "--"
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }

    private fun sampleKindLabel(kind: SampleKind?): String = when (kind) {
        null -> "历史记录"
        SampleKind.ROUTINE -> "ROUTINE 256KB"
        SampleKind.CONFIRM -> "CONFIRM 1MiB"
        SampleKind.ACTIVE_CALIBRATION -> "CALIBRATION"
        SampleKind.DEEP_DIAGNOSTIC -> "DEEP_DIAGNOSTIC"
        SampleKind.LATENCY_SCREEN -> "LATENCY_SCREEN"
        SampleKind.LATENCY_SLOT -> "LATENCY_SLOT"
    }

    private fun activeRefSourceLabel(source: ActiveRefSource?): String = source?.name ?: "--"

    private fun nodeSourceLabel(source: NodeSource?): String = when (source) {
        NodeSource.FRESH -> "新订阅"
        NodeSource.ACTIVE -> "历史活跃"
        NodeSource.LEGACY -> "历史"
        NodeSource.SCREENED_PENDING -> "延迟筛选"
        NodeSource.HISTORICAL -> "历史候选"
        NodeSource.CATALOG -> "节点目录"
        NodeSource.SEED -> "种子"
        null -> "未知"
    }

    override fun onStateChanged(state: DesktopState) {
        SwingUtilities.invokeLater {
            renderState(state)
            val structureChanged = (lastUpdateRunning && !state.updateRunning) ||
                lastNodeKey != state.activeNodeKey || lastRunning != state.running || lastSubId != state.subscriptionId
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
            } else if (activeMetricsChanged) {
                reloadNodes()
            }
        }
    }

    private fun renderState(state: DesktopState) {        if (!::statusLabel.isInitialized) return
        statusLabel.text = when {
            state.running -> "● 已连接"
            state.connecting -> "◌ 连接中..."
            else -> "○ ${state.statusText}"
        }
        statusLabel.foreground = if (state.running) Ui.GREEN else Ui.ACCENT
        subLabel.text = "当前订阅：${state.subscriptionName.ifBlank { "无" }}"
        val endpoint = if (state.activeServer.isNotBlank()) "（${state.activeServer}:${state.activePort}）" else ""
        nodeLabel.text = if (state.activeNodeName.isBlank()) "当前节点：未选择" else "当前节点：${state.activeNodeName}$endpoint"
        val speed = if (state.activeSpeedMbps > 0) String.format(Locale.US, "%.1f Mbps", state.activeSpeedMbps) else "--"
        val latency = if (state.activeLatencyMs > 0) "${state.activeLatencyMs} ms" else "--"
        val rankingText = when {
            state.activeRankingSpeedMbps <= 0.0 && state.activeRankingSampleCount <= 0 -> "--"
            state.activeRankingSampleCount > 0 -> {
                val rankSpeed = if (state.activeRankingSpeedMbps > 0.0) {
                    "${formatSpeedMbps(state.activeRankingSpeedMbps)} Mbps"
                } else "--"
                "$rankSpeed（${state.activeRankingSampleCount} 样本）"
            }
            else -> "${formatSpeedMbps(state.activeRankingSpeedMbps)} Mbps（无有效排名样本）"
        }
        val refText = state.activeRefSpeedMbps?.let { refSpeed ->
            "${formatSpeedMbps(refSpeed)} Mbps（${activeRefSourceLabel(state.activeRefSource)} · ${formatNodeTime(state.activeRefMeasuredAtMs)}）"
        } ?: "--"
        scoreLabel.text = "<html>综合等级：${escapeHtml(state.activeLabel)}   下载：$speed   延迟：$latency<br>" +
            "调度排名：$rankingText<br>" +
            "当前基准：$refText</html>"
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
        updateLabel.text = taskStatusHtml(state)
        errorLabel.text = state.lastError?.let { "提示：$it" } ?: ""
        val prefs = DesktopStore.loadPrefs()
        localProxyLabel.text = "本地代理：SOCKS5 127.0.0.1:${prefs.socksPort} · HTTP 127.0.0.1:${prefs.httpPort}"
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
        if (::subsStatus.isInitialized) subsStatus.text = taskStatusHtml(state)
        if (::nodesHeader.isInitialized && lastStatusText != state.updateStatus) {
            // Node list header is refreshed by transitions; keep a light hint in the update label.
        }
        lastStatusText = state.updateStatus
    }

    private fun taskStatusHtml(state: DesktopState): String {
        val current = if (state.updateRunning) {
            state.updateCurrent.ifBlank { state.updateStatus }.ifBlank { "执行中..." }
        } else {
            "空闲"
        }
        val previous = state.updatePrevious.ifBlank { "暂无已完成任务" }
        val detail = state.updateDetail.ifBlank { "调度：等待任务" }
        return "<html><b>后台任务：${escapeHtml(current)}</b><br>" +
            "上一条：${escapeHtml(previous)}<br>" +
            "${escapeHtml(detail)}</html>"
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
            val icon = TrayIcon(createTrayImage(32), "Vapk", popup).apply {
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
            extendedState = java.awt.Frame.NORMAL
            toFront()
            requestFocus()
        }
    }

    private fun onCloseRequest() {
        val prefs = DesktopStore.loadPrefs()
        if (trayIcon != null && prefs.minimizeToTray) {
            isVisible = false
        } else {
            exitApp()
        }
    }

    private fun exitApp() {
        runCatching { DesktopController.shutdown() }
        trayIcon?.let { runCatching { SystemTray.getSystemTray().remove(it) } }
        dispose()
        System.exit(0)
    }

    private fun createTrayImage(size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics() as Graphics2D
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Ui.ACCENT
        g.fillRoundRect(1, 1, size - 2, size - 2, size / 4, size / 4)
        g.color = Color.WHITE
        g.font = Ui.font((size * 0.62).toInt(), true)
        val fm = g.fontMetrics
        val x = (size - fm.stringWidth("V")) / 2
        val y = (size - fm.height) / 2 + fm.ascent
        g.drawString("V", x, y)
        g.dispose()
        return img
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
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
