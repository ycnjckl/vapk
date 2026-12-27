package com.vapk.tv.ui

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.core.model.ProxyNode
import com.vapk.tv.data.AppRepository
import com.vapk.tv.data.StoredScore
import com.vapk.tv.net.ExitRegionResolver
import com.vapk.tv.net.IpLocationResolver
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import com.vapk.tv.update.BackgroundUpdateManager
import java.util.Locale

class NodeListActivity : Activity() {
    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView
    private lateinit var autoButton: android.widget.Button
    private lateinit var exitButton: android.widget.Button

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
        root.addView(UiKit.textView(this, "节点与评分", 28f, UiKit.TEXT, bold = true))
        header = UiKit.textView(this, "", 16f, UiKit.MUTED)
        root.addView(header)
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
        autoButton.text = if (prefs.autoSelect) {
            "自动选择：开（速度优先；点下方节点可手动锁定地区）"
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
        val scores = AppRepository.loadScores(sub.id)
        val scoreByKey = scores.associateBy { it.nodeKey }
        val poolNodes = AppRepository.loadPool(sub.id)?.nodes.orEmpty()
        // Keep the persisted curated pool order exactly. Auto-selection promotes rank #1 to the
        // active node, and health failover removes failed nodes so the list and current node agree.
        val nodeItems: List<Pair<ProxyNode, StoredScore?>> =
            poolNodes.map { node -> node to scoreByKey[node.uniqueKey()] }
        val currentKey = VapkRuntime.state().activeNodeKey ?: AppRepository.getManualNodeKey(sub.id)
        val currentEntry = nodeItems.firstOrNull { it.first.uniqueKey() == currentKey }
        val modeText = if (prefs.autoSelect) "自动选择" else "手动锁定"
        header.text = "${sub.name} · 优选池 ${nodeItems.size} 个节点（按综合评分排序）· ${modeText} · 当前节点 ${currentEntry?.first?.name ?: "未选择"}"
        if (nodeItems.isEmpty()) {
            listContainer.addView(UiKit.textView(this, "暂无节点，请到订阅管理执行“刷新测试”。", 17f, UiKit.MUTED))
            return
        }
        if (scores.isNotEmpty()) {
            listContainer.addView(UiKit.textView(this, "自动选择时当前节点始终是优选池第 1 名；点击其他节点会切换为手动锁定并立即生效。", 14f, UiKit.MUTED))
        } else {
            listContainer.addView(UiKit.textView(this, "节点尚未测速，可直接点击节点手动锁定并连接。", 14f, UiKit.MUTED))
        }
        val pendingGeoIps = LinkedHashSet<String>()
        nodeItems.forEachIndexed { index, (node, s) ->
            val key = node.uniqueKey()
            val speed = if (s != null) String.format(Locale.US, "%.1f Mbps", s.speedMbps) else "--"
            val latency = if (s != null && s.latencyMs > 0) "${s.latencyMs} ms" else "--"
            val grade = if (s != null) "[${s.label}]" else "[未测]"
            val mark = if (key == currentKey) "● " else ""
            val rank = "#${index + 1}"
            val stableTag = if (s?.stable == true) " [稳定]" else ""
            val manualTag = if (!prefs.autoSelect && key == currentKey) " [手动]" else ""
            val endpoint = "${node.server}:${node.port}"
            val reason = if (s != null && !s.eligible) "  (${s.reason})" else ""
            val cachedRegion = IpLocationResolver.cached(node.server)
            if (cachedRegion == null) pendingGeoIps.add(node.server)
            val region = cachedRegion ?: "查询中..."
            val exitCached = ExitRegionResolver.cached(node)
            val regionExit = exitCached?.label ?: if (ExitRegionResolver.isRunning()) "检测中..." else "未检测"
            val title = "$mark$rank$manualTag$stableTag$grade  $speed  $latency  ${node.name}$reason"
            val subtitle = "出口：$regionExit\n节点IP：$region · $endpoint"
            listContainer.addView(UiKit.twoLineRowButton(this, title, subtitle) {
                val wasAuto = AppRepository.loadPreferences().autoSelect
                if (wasAuto) {
                    AppRepository.savePreferences(AppRepository.loadPreferences().copy(autoSelect = false))
                }
                AppRepository.setManualNodeKey(sub.id, key)
                val switched = BackgroundUpdateManager.switchManualNode(key)
                if (switched) BackgroundUpdateManager.recordManualSwitch(sub.id, key)
                val regionNow = IpLocationResolver.cached(node.server) ?: "属地加载中"
                val exitNow = ExitRegionResolver.cached(node)?.label ?: "出口未检测"
                val prefix = if (wasAuto) "已切换为手动锁定；" else ""
                Toast.makeText(
                    this,
                    if (switched) "${prefix}已热切换到 ${node.name} · 出口：$exitNow · 节点：$regionNow · $endpoint"
                    else "${prefix}已锁定 ${node.name} · 出口：$exitNow · 节点：$regionNow · $endpoint，连接/重连后生效",
                    Toast.LENGTH_LONG
                ).show()
                reload()
            })
        }
        listContainer.addView(UiKit.textView(
            this,
            "出口IP/地区 = 经该节点访问外部网站时的实际出口 IP（连通后自动检测，约 30 分钟缓存）；节点IP为 Anycast 注册地，仅供参考。",
            12f,
            UiKit.MUTED,
        ))
        if (pendingGeoIps.isNotEmpty()) {
            IpLocationResolver.resolveAsync(pendingGeoIps) {
                runOnUiThread { if (!isFinishing) reload() }
            }
        }
        // Auto-detect egress regions for uncached nodes while connected (or always; probe uses
        // its own temporary core and does not require the VPN service to be connected).
        val exitNodes = nodeItems.map { it.first }
        if (exitNodes.isNotEmpty()) {
            ExitRegionResolver.detectAsync(exitNodes, forceRefresh = false) {
                runOnUiThread { if (!isFinishing) reload() }
            }
        }
    }
}
