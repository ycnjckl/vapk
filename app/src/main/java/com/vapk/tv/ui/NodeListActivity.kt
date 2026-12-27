package com.vapk.tv.ui

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.core.scheduler.NodeDisplayClassifier
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeSource
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.ExitRegionResolver
import com.vapk.tv.net.IpLocationResolver
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.update.BackgroundUpdateManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class NodeListActivity : Activity() {
    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView
    private lateinit var autoButton: Button
    private lateinit var exitButton: Button
    private val timeOnly = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateTime = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        reload()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun buildUi(): ScrollView {
        val root = UiKit.container(this)
        root.addView(UiKit.textView(this, "节点与评分", 30f, UiKit.TEXT, bold = true))
        header = UiKit.textView(this, "", 16f, UiKit.TEXT).apply { setLineSpacing(0f, 1.15f) }
        root.addView(header)
        root.addView(UiKit.textView(
            this,
            "按调度状态分类：进池=当前/优选池；待测=队列中；待筛选=延迟筛选通过；已测=历史测速未进池；未测=新候选。",
            14f,
            UiKit.MUTED,
        ))
        root.addView(UiKit.dividerSpace(this, 6))
        autoButton = UiKit.actionButton(this, "自动选择：开") {}
        root.addView(autoButton)
        exitButton = UiKit.actionButton(this, "检测全部节点出口IP/地区") {}
        root.addView(exitButton)
        root.addView(UiKit.dividerSpace(this, 8))
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listContainer)
        root.addView(UiKit.dividerSpace(this, 12))
        root.addView(UiKit.actionButton(this, "返回") { finish() })
        return ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            addView(root)
        }
    }

    private fun reload() {
        val sub = AppRepository.activeSubscription()
        val prefs = AppRepository.loadPreferences()
        val runtime = VapkRuntime.state()
        autoButton.text = if (prefs.autoSelect) {
            "自动选择：开（速度优先；点进池节点可手动锁定地区）"
        } else {
            "自动选择：关（手动锁定中；点击恢复自动选择）"
        }
        autoButton.setOnClickListener {
            val p = AppRepository.loadPreferences()
            if (p.autoSelect) {
                // Freeze the current active node as the manual lock target.
                val activeKey = VapkRuntime.state().activeNodeKey
                AppRepository.savePreferences(p.copy(autoSelect = false))
                if (sub != null && activeKey != null) {
                    AppRepository.setManualNodeKey(sub.id, activeKey)
                    BackgroundUpdateManager.recordManualSwitch(sub.id, activeKey)
                }
                Toast.makeText(this, "已切换为手动锁定模式", Toast.LENGTH_SHORT).show()
            } else {
                AppRepository.savePreferences(p.copy(autoSelect = true))
                if (sub != null) {
                    AppRepository.setManualNodeKey(sub.id, null)
                    VapkRuntime.state().activeNodeKey?.let { key ->
                        BackgroundUpdateManager.recordManualSwitch(sub.id, key)
                    }
                }
                Toast.makeText(this, "已恢复自动选择，刷新/重连后按测速结果自动切换", Toast.LENGTH_SHORT).show()
            }
            reload()
        }
        exitButton.text = if (ExitRegionResolver.isRunning()) {
            "正在检测出口IP/地区..."
        } else {
            "检测全部节点出口IP/地区（重新探测）"
        }
        exitButton.setOnClickListener {
            val nodes = AppRepository.loadPool(AppRepository.activeSubscription()?.id ?: "")?.nodes.orEmpty()
            if (nodes.isEmpty()) {
                Toast.makeText(this, "暂无节点", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val started = ExitRegionResolver.detectAsync(nodes, forceRefresh = true) {
                runOnUiThread { if (!isFinishing) reload() }
            }
            Toast.makeText(
                this,
                if (started) "后台检测出口IP/地区中..." else "检测已在进行或暂不可用",
                Toast.LENGTH_SHORT
            ).show()
            reload()
        }
        listContainer.removeAllViews()
        if (sub == null) {
            header.text = "当前没有订阅"
            return
        }
        val pool = AppRepository.loadPool(sub.id)
        val poolNodes = pool?.nodes.orEmpty()
        val scores = AppRepository.loadScores(sub.id)
        val snapshot = runCatching {
            AppRepository.schedulerStateStore().loadSchedulerSnapshot(sub.id, AppRepository.currentProfileId())
        }.getOrNull()
        val currentKey = runtime.activeNodeKey ?: AppRepository.getManualNodeKey(sub.id)
        val nowMs = System.currentTimeMillis()
        val catalog = NodeDisplayClassifier.classify(
            snapshot = snapshot,
            pool = pool,
            scores = scores,
            activeKey = currentKey,
            manualKey = AppRepository.getManualNodeKey(sub.id),
            autoSelect = prefs.autoSelect,
            nowMs = nowMs,
        )
        val summary = catalog.summary
        val modeText = if (prefs.autoSelect) "自动选择" else "手动锁定"
        val currentEntry = catalog.items(NodeDisplayGroup.POOL).firstOrNull { it.active || it.nodeKey == currentKey }
        val healthText = when {
            !runtime.connected -> "未连接"
            runtime.lastHealthHealthy -> "健康正常"
            else -> "健康异常（等待复检/回退）"
        }
        header.text = buildString {
            append("${sub.name} · $modeText · 当前节点：${currentEntry?.node?.name ?: "未选择"}\n")
            append("进池 ${summary.poolCount} · 待测 ${summary.admittedCount} · 待筛选 ${summary.pendingCount} · 已测候选 ${summary.testedCount} · 未测 ${summary.untestedCount} · 候选合计 ${summary.totalCandidates}\n")
            append("连接：${if (runtime.connected) "已连接" else "未连接"} · 当前健康：$healthText")
        }
        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        val pendingGeoIps = LinkedHashSet<String>()
        if (poolNodes.isEmpty() && poolItems.isEmpty()) {
            listContainer.addView(UiKit.textView(this, "暂无节点，请到订阅管理执行“刷新测试”。", 17f, UiKit.MUTED))
            return
        }
        for (group in NodeDisplayGroup.values()) {
            val items = catalog.items(group)
            listContainer.addView(UiKit.textView(
                this,
                "${group.title}（${items.size}）",
                22f,
                UiKit.ACCENT,
                bold = true,
            ).apply { setPadding(0, UiKit.dp(this@NodeListActivity, 12), 0, 0) })
            if (items.isEmpty()) {
                listContainer.addView(UiKit.textView(this, "暂无", 15f, UiKit.MUTED))
                continue
            }
            items.forEach { item ->
                val isPool = group == NodeDisplayGroup.POOL
                val quarantined = item.quarantineUntilMs > nowMs
                val titleColor = when {
                    item.active -> UiKit.ACCENT
                    quarantined -> UiKit.DANGER
                    else -> UiKit.TEXT
                }
                val grade = item.label.ifBlank { if (item.lastTestedAtMs > 0L) "--" else "未测" }
                val title = buildString {
                    if (item.active) append("● ")
                    else if (isPool) append("#${item.poolRank ?: 0} ")
                    else append("· ")
                    append("[$grade]  ")
                    append(if (item.speedMbps > 0.0) String.format(Locale.US, "%.1f Mbps", item.speedMbps) else "--")
                    append(" · ${if (item.latencyMs > 0L) "${item.latencyMs} ms" else "--"}")
                    append(" · ${item.node.name}")
                    if (item.stable) append(" [稳定]")
                    if (item.manualLocked) append(" [手动]")
                }
                val statusLine = buildString {
                    append("状态：${item.status}")
                    if (item.detail.isNotBlank()) append("（${item.detail}）")
                    append(" · 测速时间：${if (item.sampledAtMs > 0L) formatTime(item.sampledAtMs) else "未测速"}")
                    if (quarantined) append(" · 隔离至 ${formatTime(item.quarantineUntilMs)}")
                    if (item.retestAfterMs > nowMs) append(" · 复测等待至 ${formatTime(item.retestAfterMs)}")
                }
                val endpoint = "${item.node.server}:${item.node.port}"
                val regionLine = if (isPool) {
                    val cachedRegion = IpLocationResolver.cached(item.node.server)
                    if (cachedRegion == null) pendingGeoIps.add(item.node.server)
                    val region = cachedRegion ?: "查询中..."
                    val exitCached = ExitRegionResolver.cached(item.node)
                    val regionExit = exitCached?.label ?: if (ExitRegionResolver.isRunning()) "检测中..." else "未检测"
                    "出口：$regionExit · 节点IP：$region · $endpoint"
                } else {
                    val sourceLabel = when (item.source) {
                        NodeSource.FRESH -> "新订阅"
                        NodeSource.ACTIVE -> "历史活跃"
                        NodeSource.LEGACY -> "历史"
                        NodeSource.SCREENED_PENDING -> "延迟筛选"
                        NodeSource.HISTORICAL -> "历史候选"
                        NodeSource.CATALOG -> "节点目录"
                        NodeSource.SEED -> "种子"
                        null -> "未知"
                    }
                    "节点：$endpoint · 来源：$sourceLabel"
                }
                val subtitle = "$statusLine\n$regionLine"
                val card = UiKit.nodeCard(
                    context = this,
                    title = title,
                    subtitle = subtitle,
                    titleColor = titleColor,
                    clickable = isPool,
                    onClick = if (isPool) {
                        {
                            val wasAuto = AppRepository.loadPreferences().autoSelect
                            if (wasAuto) {
                                AppRepository.savePreferences(AppRepository.loadPreferences().copy(autoSelect = false))
                            }
                            AppRepository.setManualNodeKey(sub.id, item.nodeKey)
                            val switched = BackgroundUpdateManager.switchManualNode(item.nodeKey)
                            if (switched) BackgroundUpdateManager.recordManualSwitch(sub.id, item.nodeKey)
                            val regionNow = IpLocationResolver.cached(item.node.server) ?: "属地加载中"
                            val exitNow = ExitRegionResolver.cached(item.node)?.label ?: "出口未检测"
                            val prefix = if (wasAuto) "已切换为手动锁定；" else ""
                            Toast.makeText(
                                this,
                                if (switched) "${prefix}已热切换到 ${item.node.name} · 出口：$exitNow · 节点：$regionNow · $endpoint"
                                else "${prefix}已锁定 ${item.node.name} · 出口：$exitNow · 节点：$regionNow · $endpoint，连接/重连后生效",
                                Toast.LENGTH_LONG
                            ).show()
                            reload()
                        }
                    } else null,
                )
                listContainer.addView(card)
            }
        }
        listContainer.addView(UiKit.textView(
            this,
            "说明：进池=当前/优选池，可点击手动切换；待测/待筛选=调度队列状态；已测=历史测速未进池；未测=新候选。测速时间为最近一次决策样本时间；出口IP/地区约 30 分钟缓存，节点IP为 Anycast 注册地仅供参考。",
            13f,
            UiKit.MUTED,
        ).apply { setPadding(0, UiKit.dp(this@NodeListActivity, 10), 0, 0) })
        if (pendingGeoIps.isNotEmpty()) {
            IpLocationResolver.resolveAsync(pendingGeoIps) {
                runOnUiThread { if (!isFinishing) reload() }
            }
        }
        // Auto-detect egress regions for pool nodes while connected; avoids probing all historical
        // candidates (which can be 100+ rotated endpoints).
        if (poolItems.isNotEmpty()) {
            ExitRegionResolver.detectAsync(poolItems.map { it.node }, forceRefresh = false) {
                runOnUiThread { if (!isFinishing) reload() }
            }
        }
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return "--"
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = ms }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        return (if (sameDay) timeOnly else dateTime).format(Date(ms))
    }
}
