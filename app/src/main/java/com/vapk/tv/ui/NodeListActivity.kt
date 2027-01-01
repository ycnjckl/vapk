package com.vapk.tv.ui

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.scheduler.NodeDisplayCatalog
import com.vapk.core.scheduler.NodeDisplayClassifier
import com.vapk.core.scheduler.NodeDisplayGroup
import com.vapk.core.scheduler.NodeDisplayItem
import com.vapk.core.scheduler.NodeSource
import com.vapk.core.scheduler.SampleKind
import com.vapk.tv.data.AppPreferences
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.ExitRegionResolver
import com.vapk.tv.net.IpLocationResolver
import com.vapk.tv.service.RuntimeState
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.update.BackgroundUpdateManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class NodeListActivity : Activity() {
    private data class NodeListData(
        val sub: SubscriptionConfig?,
        val prefs: AppPreferences,
        val runtime: RuntimeState,
        val catalog: NodeDisplayCatalog?,
        val poolNodes: List<ProxyNode>,
        val nowMs: Long,
    )

    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView
    private lateinit var autoButton: Button
    private lateinit var exitButton: Button
    private val timeOnly = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateTime = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private var loadSeq = 0L
    private var lastData: NodeListData? = null
    private val expandedLimits = HashMap<NodeDisplayGroup, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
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

    /**
     * Loads/classifies the node list off the UI thread. Snapshot JSON and the classifier can be
     * expensive when historical candidates are numerous; rendering is additionally chunked in
     * [renderList] so opening the page never blocks on thousands of card views.
     */
    private fun reload() {
        val quickPrefs = AppRepository.loadPreferences()
        autoButton.text = if (quickPrefs.autoSelect) {
            "自动选择：开（速度优先；点进池节点可手动锁定地区）"
        } else {
            "自动选择：关（手动锁定中；点击恢复自动选择）"
        }
        exitButton.text = if (ExitRegionResolver.isRunning()) {
            "正在检测出口IP/地区..."
        } else {
            "检测全部节点出口IP/地区（重新探测）"
        }
        if (lastData == null) header.text = "正在加载节点列表..."
        val seq = ++loadSeq
        Thread({
            val data = runCatching { loadNodeListData(quickPrefs) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || seq != loadSeq) return@runOnUiThread
                if (data == null) {
                    header.text = "加载节点列表失败，请返回重试"
                    return@runOnUiThread
                }
                lastData = data
                bindData(data)
            }
        }, "vapk-nodelist-load").apply { isDaemon = true }.start()
    }

    private fun loadNodeListData(prefs: AppPreferences): NodeListData {
        val sub = AppRepository.activeSubscription()
        val runtime = VapkRuntime.state()
        val nowMs = System.currentTimeMillis()
        if (sub == null) {
            return NodeListData(null, prefs, runtime, null, emptyList(), nowMs)
        }
        val profileId = AppRepository.currentProfileId()
        val pool = AppRepository.loadPool(sub.id)
        val poolNodes = pool?.nodes.orEmpty()
        val scores = AppRepository.loadScores(sub.id)
        val snapshot = runCatching {
            AppRepository.schedulerStateStore().loadSchedulerSnapshot(sub.id, profileId)
        }.getOrNull()
        val manualKey = AppRepository.getManualNodeKey(sub.id)
        val currentKey = runtime.activeNodeKey ?: manualKey
        val catalog = NodeDisplayClassifier.classify(
            snapshot = snapshot,
            pool = pool,
            scores = scores,
            activeKey = currentKey,
            manualKey = manualKey,
            autoSelect = prefs.autoSelect,
            nowMs = nowMs,
        )
        return NodeListData(sub, prefs, runtime, catalog, poolNodes, nowMs)
    }

    private fun bindData(data: NodeListData) {
        val sub = data.sub
        val catalog = data.catalog
        if (sub == null || catalog == null) {
            header.text = "当前没有订阅"
            listContainer.removeAllViews()
            return
        }
        val prefs = data.prefs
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
                if (activeKey != null) {
                    AppRepository.setManualNodeKey(sub.id, activeKey)
                    BackgroundUpdateManager.recordManualSwitch(sub.id, activeKey)
                }
                Toast.makeText(this, "已切换为手动锁定模式", Toast.LENGTH_SHORT).show()
            } else {
                AppRepository.savePreferences(p.copy(autoSelect = true))
                AppRepository.setManualNodeKey(sub.id, null)
                VapkRuntime.state().activeNodeKey?.let { key ->
                    BackgroundUpdateManager.recordManualSwitch(sub.id, key)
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
                runOnUiThread { if (!isFinishing && !isDestroyed) reload() }
            }
            Toast.makeText(
                this,
                if (started) "后台检测出口IP/地区中..." else "检测已在进行或暂不可用",
                Toast.LENGTH_LONG
            ).show()
            reload()
        }
        val runtime = data.runtime
        val summary = catalog.summary
        val modeText = if (prefs.autoSelect) "自动选择" else "手动锁定"
        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        val currentKey = runtime.activeNodeKey ?: AppRepository.getManualNodeKey(sub.id)
        val currentEntry = poolItems.firstOrNull { it.active || it.nodeKey == currentKey }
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
        if (data.poolNodes.isEmpty() && poolItems.isEmpty()) {
            listContainer.removeAllViews()
            listContainer.addView(UiKit.textView(this, "暂无节点，请到订阅管理执行“刷新测试”。", 17f, UiKit.MUTED))
            return
        }
        renderList(data)
    }

    private fun renderList(data: NodeListData) {
        val sub = data.sub ?: return
        val catalog = data.catalog ?: return
        listContainer.removeAllViews()
        val nowMs = data.nowMs
        val pendingGeoIps = LinkedHashSet<String>()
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
            val defaultLimit = when (group) {
                NodeDisplayGroup.TESTED, NodeDisplayGroup.UNTESTED -> DEFAULT_GROUP_VISIBLE
                else -> Int.MAX_VALUE
            }
            val limit = expandedLimits[group] ?: defaultLimit
            val shownItems = if (items.size > limit) items.take(limit) else items
            shownItems.forEach { item ->
                val isPool = group == NodeDisplayGroup.POOL
                val quarantined = item.quarantineUntilMs > nowMs
                val titleColor = when {
                    item.active -> UiKit.ACCENT
                    quarantined -> UiKit.DANGER
                    else -> UiKit.TEXT
                }
                val title = buildString {
                    if (item.active) {
                        append("● ")
                        if (isPool && item.poolRank != null) append("#${item.poolRank} ")
                    } else if (isPool) {
                        append("#${item.poolRank ?: 0} ")
                    } else {
                        append("· ")
                    }
                    append(item.node.name)
                    if (item.active) append(" [当前]")
                    if (item.stable) append(" [稳定]")
                    if (item.manualLocked) append(" [手动]")
                }
                // Metric lines below are rendered explicitly from the dedicated fields; shared
                // helper drops duplicated legacy detail segments so cards never repeat metrics.
                val detailExtra = com.vapk.core.scheduler.NodeDisplayText.detailExtra(item)
                val statusLine = buildString {
                    append("状态：${item.status}")
                    if (detailExtra.isNotBlank()) append("（$detailExtra）")
                    append(" · 测速时间：${if (item.sampledAtMs > 0L) formatTime(item.sampledAtMs) else "未测速"}")
                    if (quarantined) append(" · 隔离至 ${formatTime(item.quarantineUntilMs)}")
                    if (item.retestAfterMs > nowMs) append(" · 复测等待至 ${formatTime(item.retestAfterMs)}")
                }
                val rankingLine = when {
                    item.rankingSpeedMbps > 0.0 && item.rankingSampleCount > 0 ->
                        "调度排名：${String.format(Locale.US, "%.1f Mbps", item.rankingSpeedMbps)}" +
                            "（${item.rankingSampleCount} 样本，更新 ${formatTime(item.rankingUpdatedAtMs)}）"
                    item.rankingSpeedMbps > 0.0 ->
                        "调度排名：历史速度 ${String.format(Locale.US, "%.1f Mbps", item.rankingSpeedMbps)}（无有效排名样本）"
                    else -> "调度排名：无有效排名样本"
                }
                val decisionLabel = item.lastDecisionLabel.ifBlank { item.label }.ifBlank { "--" }
                val decisionSpeed = item.lastDecisionSpeedMbps.takeIf { it > 0.0 } ?: item.speedMbps
                val decisionLatency = item.lastDecisionLatencyMs.takeIf { it > 0L } ?: item.latencyMs
                val decisionAt = item.lastDecisionAtMs.takeIf { it > 0L } ?: item.sampledAtMs
                val hasDecision = decisionAt > 0L || decisionSpeed > 0.0 ||
                    item.lastDecisionLabel.isNotBlank() || item.label.isNotBlank() ||
                    item.lastDecisionKind != null
                val decisionLine = if (!hasDecision) {
                    "最近决策：--"
                } else {
                    buildString {
                        append("最近决策：[$decisionLabel] ")
                        append(if (decisionSpeed > 0.0) String.format(Locale.US, "%.1f Mbps", decisionSpeed) else "--")
                        append(" · ")
                        append(if (decisionLatency > 0L) "${decisionLatency} ms" else "--")
                        append("（")
                        append(sampleKindLabel(item.lastDecisionKind))
                        append(" · ")
                        append(formatSampleBytes(item.lastDecisionSampleBytes))
                        append(" · ")
                        append(formatTime(decisionAt))
                        append("）")
                        if (item.lastDecisionStale) append(" [历史样本]")
                    }
                }
                val activeRefLine = if (item.active) {
                    val refSpeed = item.activeRefSpeedMbps
                    val refSource = item.activeRefSource
                    if (refSpeed != null && refSpeed > 0.0 && refSource != null) {
                        "当前基准：" + String.format(
                            Locale.US,
                            "%.2f Mbps（%s · %s）",
                            refSpeed,
                            activeRefSourceLabel(refSource),
                            formatTime(item.activeRefMeasuredAtMs),
                        )
                    } else {
                        "当前基准：--"
                    }
                } else {
                    null
                }
                val absoluteScoreLine = if (item.label.isNotBlank() || item.scoreValue > 0.0) {
                    "绝对评分参考：${item.label.ifBlank { "-" }} ${String.format(Locale.US, "%.1f", item.scoreValue)}"
                } else {
                    null
                }
                val metricLines = listOfNotNull(
                    rankingLine,
                    decisionLine,
                    activeRefLine,
                    absoluteScoreLine,
                ).joinToString("\n")
                val endpoint = "${item.node.server}:${item.node.port}"
                val sourceLabel = nodeSourceLabel(item.source)
                val regionLine = if (isPool) {
                    val cachedRegion = IpLocationResolver.cached(item.node.server)
                    if (cachedRegion == null) pendingGeoIps.add(item.node.server)
                    val region = cachedRegion ?: "查询中..."
                    val exitCached = ExitRegionResolver.cached(item.node)
                    val regionExit = exitCached?.label ?: if (ExitRegionResolver.isRunning()) "检测中..." else "未检测"
                    "出口：$regionExit · 节点IP：$region · $endpoint · 来源：$sourceLabel"
                } else {
                    "节点：$endpoint · 来源：$sourceLabel"
                }
                val subtitle = "$statusLine\n$metricLines\n$regionLine"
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
                                else "${prefix}已锁定 ${item.node.name} · 出口：$exitNow · 节点：${regionNow}，连接/重连后生效",
                                Toast.LENGTH_LONG
                            ).show()
                            reload()
                        }
                    } else null,
                )
                listContainer.addView(card)
            }
            if (items.size > shownItems.size) {
                val remaining = items.size - shownItems.size
                listContainer.addView(UiKit.actionButton(
                    this,
                    "显示更多（剩余 $remaining 个，已显示 ${shownItems.size}/${items.size}）",
                ) {
                    expandedLimits[group] = (shownItems.size + GROUP_PAGE_SIZE).coerceAtMost(items.size)
                    lastData?.let { renderList(it) }
                })
            }
        }
        listContainer.addView(UiKit.textView(
            this,
            "说明：进池=当前/优选池，可点击手动切换；待测/待筛选=调度队列状态；已测=历史测速未进池；未测=新候选。\n" +
                "指标口径：测速时间=最近一次决策样本时间；调度排名速度=TTL 内有效 ROUTINE 样本中位数（用于调度排名与切换）；" +
                "最近决策=最近一次决策样本（含样本类型/字节数/时间，超期为历史样本）；当前基准=active 校准/切换参考速度（仅当前节点）；" +
                "绝对评分仅参考，不代表调度排名。\n" +
                "跨端提示：Android/Windows 各自拉取订阅，端点可能轮换，候选集合与节点端点可能不同；" +
                "跨端对比请核对 server:port 与测速/检测时间。\n" +
                "出口IP/地区约 30 分钟缓存，节点IP为 Anycast 注册地仅供参考。",
            13f,
            UiKit.MUTED,
        ).apply { setPadding(0, UiKit.dp(this@NodeListActivity, 10), 0, 0) })
        if (pendingGeoIps.isNotEmpty()) {
            IpLocationResolver.resolveAsync(pendingGeoIps) {
                runOnUiThread { if (!isFinishing && !isDestroyed) reload() }
            }
        }
        // Auto-detect egress regions for pool nodes while connected; avoids probing all historical
        // candidates (which can be rotated endpoints).
        val poolItems = catalog.items(NodeDisplayGroup.POOL)
        if (poolItems.isNotEmpty()) {
            ExitRegionResolver.detectAsync(poolItems.map { it.node }, forceRefresh = false) {
                runOnUiThread { if (!isFinishing && !isDestroyed) reload() }
            }
        }
    }

    private fun sampleKindLabel(kind: SampleKind?): String = when (kind) {
        SampleKind.ROUTINE -> "ROUTINE 256KB"
        SampleKind.CONFIRM -> "CONFIRM 1MiB"
        SampleKind.ACTIVE_CALIBRATION -> "CALIBRATION"
        null -> "历史记录"
        else -> kind.name
    }

    private fun formatSampleBytes(bytes: Long): String = when {
        bytes <= 0L -> "字节未知"
        bytes >= 1024L * 1024L -> {
            val mib = bytes / (1024.0 * 1024.0)
            if (mib == mib.toLong().toDouble()) "${mib.toLong()}MiB" else String.format(Locale.US, "%.1fMiB", mib)
        }
        bytes >= 1024L -> {
            val kb = bytes / 1024.0
            if (kb == kb.toLong().toDouble()) "${kb.toLong()}KB" else String.format(Locale.US, "%.1fKB", kb)
        }
        else -> "${bytes}B"
    }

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

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return "--"
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = ms }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        return (if (sameDay) timeOnly else dateTime).format(Date(ms))
    }

    companion object {
        private const val DEFAULT_GROUP_VISIBLE = 10
        private const val GROUP_PAGE_SIZE = 30
    }
}
