package com.vapk.tv.ui

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.core.scheduler.ActiveRefSource
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.ExitRegionResolver
import com.vapk.tv.service.RuntimeListener
import com.vapk.tv.service.RuntimeState
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import com.vapk.tv.update.BackgroundUpdateManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun activeRefSourceLabel(source: ActiveRefSource?): String = when (source) {
    ActiveRefSource.CALIBRATION -> "自动校准"
    ActiveRefSource.ROUTINE -> "ROUTINE 测速"
    ActiveRefSource.CONFIRM -> "CONFIRM 确认"
    ActiveRefSource.LEGACY_STALE -> "历史旧值"
    ActiveRefSource.UNKNOWN -> "来源未知"
    null -> "未知"
}

class MainActivity : Activity(), RuntimeListener {
    private lateinit var statusView: TextView
    private lateinit var subView: TextView
    private lateinit var nodeView: TextView
    private lateinit var scoreView: TextView
    private lateinit var exitView: TextView
    private lateinit var updateView: TextView
    private lateinit var errorView: TextView
    private lateinit var connectButton: Button
    private var autoConnectChecked = false
    private var connectWhenReady = false
    private val timeOnly = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VapkRuntime.refreshSubscriptionInfo()
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        VapkRuntime.addListener(this)
        VapkRuntime.refreshSubscriptionInfo()
        render(VapkRuntime.state())
        maybeAutoConnect()
        AppRepository.activeSubscription()?.let {
            BackgroundUpdateManager.maybeRefreshIfStale(it.id)
        }
    }

    override fun onPause() {
        VapkRuntime.removeListener(this)
        super.onPause()
    }

    private fun maybeAutoConnect(): Boolean {
        if (autoConnectChecked && !connectWhenReady) return false
        val prefs = AppRepository.loadPreferences()
        val sub = AppRepository.activeSubscription() ?: return false
        if (!prefs.autoConnect && !connectWhenReady) {
            autoConnectChecked = true
            return false
        }
        if (AppRepository.loadPool(sub.id)?.nodes.isNullOrEmpty()) return false
        if (VapkRuntime.state().connected) {
            autoConnectChecked = true
            connectWhenReady = false
            return false
        }
        autoConnectChecked = true
        connectWhenReady = false
        val consent = VpnService.prepare(this)
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN)
        } else {
            startVpnService()
        }
        return true
    }

    private fun buildUi(): ScrollView {
        val root = UiKit.container(this)
        val title = UiKit.textView(this, "Vapk · Android TV", 30f, UiKit.TEXT, bold = true)
        val subtitle = UiKit.textView(this, "自动连接 · 自动选节点 · 智能分流", 15f, UiKit.MUTED)
        root.addView(title)
        root.addView(subtitle)
        root.addView(UiKit.dividerSpace(this, 14))

        statusView = UiKit.textView(this, "", 26f, UiKit.ACCENT, bold = true)
        subView = UiKit.textView(this, "", 18f, UiKit.TEXT)
        nodeView = UiKit.textView(this, "", 18f, UiKit.TEXT)
        scoreView = UiKit.textView(this, "", 18f, UiKit.TEXT)
        exitView = UiKit.textView(this, "", 16f, UiKit.TEXT)
        updateView = UiKit.textView(this, "", 16f, UiKit.MUTED).apply {
            setLineSpacing(0f, 1.15f)
        }
        errorView = UiKit.textView(this, "", 15f, UiKit.DANGER)
        listOf(statusView, subView, nodeView, scoreView, exitView, updateView, errorView).forEach { root.addView(it) }
        root.addView(UiKit.dividerSpace(this, 14))

        val firstRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        connectButton = UiKit.smallButton(this, "连接") { toggleConnection() }
        val refreshButton = UiKit.smallButton(this, "立即刷新") { refreshActive() }
        val fullRefreshButton = UiKit.smallButton(this, "全量刷新") { refreshActive(fullScan = true) }
        firstRow.addView(connectButton)
        firstRow.addView(refreshButton)
        firstRow.addView(fullRefreshButton)
        root.addView(firstRow)

        root.addView(UiKit.actionButton(this, "订阅管理") {
            startActivity(Intent(this, SubscriptionActivity::class.java))
        })
        root.addView(UiKit.actionButton(this, "节点与评分") {
            startActivity(Intent(this, NodeListActivity::class.java))
        })
        root.addView(UiKit.actionButton(this, "设置") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        root.addView(UiKit.actionButton(this, "更新分流规则（一般不用点）") {
            Toast.makeText(this, "规则更新已在后台开始", Toast.LENGTH_SHORT).show()
            BackgroundUpdateManager.updateRules(applicationContext) { result ->
                runOnUiThread {
                    Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                    render(VapkRuntime.state())
                }
            }
        })
        return ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFocusable = true
            addView(root)
        }
    }

    private fun toggleConnection() {
        if (VapkRuntime.state().connected) {
            startService(Intent(this, VapkVpnService::class.java).setAction(VapkVpnService.ACTION_STOP))
            return
        }
        val sub = AppRepository.activeSubscription()
        if (sub == null) {
            Toast.makeText(this, "请先添加订阅", Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, SubscriptionActivity::class.java))
            return
        }
        if (AppRepository.loadPool(sub.id)?.nodes.isNullOrEmpty()) {
            connectWhenReady = true
            autoConnectChecked = false
            if (VapkRuntime.state().updateRunning) {
                Toast.makeText(this, "正在刷新订阅，找到可用节点后将自动连接", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "正在寻找可用节点，找到后将自动连接", Toast.LENGTH_SHORT).show()
                BackgroundUpdateManager.refresh(applicationContext, sub.id)
            }
            return
        }
        val consent = VpnService.prepare(this)
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        autoConnectChecked = true
        connectWhenReady = false
        startService(Intent(this, VapkVpnService::class.java).setAction(VapkVpnService.ACTION_START))
        Toast.makeText(this, "正在后台启动 Xray...", Toast.LENGTH_SHORT).show()
    }

    private fun refreshActive(fullScan: Boolean = false) {
        val sub = AppRepository.activeSubscription()
        if (sub == null) {
            Toast.makeText(this, "请先添加订阅", Toast.LENGTH_SHORT).show()
            return
        }
        if (fullScan) {
            Toast.makeText(
                this,
                "全量刷新 ${sub.name}：逐个测速全部节点，预计 1~3 分钟，完成后恢复滚动刷新",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            Toast.makeText(this, "后台刷新 ${sub.name}，当前连接保持服务", Toast.LENGTH_SHORT).show()
        }
        BackgroundUpdateManager.refresh(applicationContext, sub.id, fullScan = fullScan) { outcome ->
            runOnUiThread {
                render(VapkRuntime.state())
                val msg = if (outcome.error != null) "更新失败：${outcome.error}" else outcome.message
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) {
            startVpnService()
        }
    }

    override fun onRuntimeChanged(state: RuntimeState) {
        runOnUiThread {
            render(state)
            if (!state.connected) maybeAutoConnect()
        }
    }

    private fun render(state: RuntimeState) {
        val sub = AppRepository.activeSubscription()
        val prefs = AppRepository.loadPreferences()
        statusView.text = if (state.connected) "● 已连接" else "○ ${state.statusText}"
        statusView.setTextColor(if (state.connected) 0xFF7ADFA0.toInt() else UiKit.ACCENT)
        subView.text = "当前订阅：${sub?.name ?: "无"}" + if (sub != null) "（${sub.ruleMode.name}）" else ""
        val nodeName = state.activeNodeName.ifBlank { "未选择" }
        nodeView.text = if (prefs.autoSelect) "当前节点：$nodeName（自动）" else "当前节点：$nodeName（手动锁定）"
        val speed = if (state.activeSpeedMbps > 0) String.format(Locale.US, "%.1f Mbps", state.activeSpeedMbps) else "--"
        val latency = if (state.activeLatencyMs > 0) "${state.activeLatencyMs} ms" else "--"
        val rankText = if (state.activeRankingSpeedMbps > 0.0) {
            String.format(
                Locale.US,
                "%.1f Mbps（%d 样本）",
                state.activeRankingSpeedMbps,
                state.activeRankingSampleCount.coerceAtLeast(0),
            )
        } else {
            "--"
        }
        val refSpeed = state.activeRefSpeedMbps
        val refSource = state.activeRefSource
        val refText = if (refSpeed != null && refSpeed > 0.0 && refSource != null) {
            val measuredAt = if (state.activeRefMeasuredAtMs > 0L) {
                timeOnly.format(Date(state.activeRefMeasuredAtMs))
            } else {
                "--"
            }
            String.format(Locale.US, "%.2f Mbps（%s，%s）", refSpeed, activeRefSourceLabel(refSource), measuredAt)
        } else {
            "--"
        }
        scoreView.text = buildString {
            append("综合等级：${state.activeLabel}   下载：$speed   延迟：$latency")
            appendLine()
            append("调度排名：$rankText")
            appendLine()
            append("当前基准：$refText")
        }
        val activeNode = state.activePool?.nodes?.firstOrNull { it.uniqueKey() == state.activeNodeKey }
        val exitCached = activeNode?.let { ExitRegionResolver.cached(it) }
        exitView.text = when {
            !state.connected -> "出口IP/地区：--"
            exitCached != null -> "出口IP/地区：${exitCached.label}"
            else -> "出口IP/地区：检测中..."
        }
        if (state.connected && state.activePool?.nodes?.isNotEmpty() == true) {
            val nodes = state.activePool.nodes
            ExitRegionResolver.detectAsync(nodes, forceRefresh = false) {
                runOnUiThread { if (!isFinishing) render(VapkRuntime.state()) }
            }
        }
        updateView.text = buildString {
            val current = if (state.updateRunning) {
                state.updateCurrent.ifBlank { state.updateStatus }.ifBlank { "执行中..." }
            } else {
                "空闲"
            }
            append("后台任务：")
            appendLine(current)
            append("上一条：${state.updatePrevious.ifBlank { "暂无已完成任务" }}")
            appendLine()
            append(state.updateDetail.ifBlank { "调度：等待任务" })
        }
        errorView.text = state.lastError?.let { "提示：$it" } ?: ""
        connectButton.text = if (state.connected) "断开连接" else "连接"
        if (!state.connected && state.updateRunning) {
            connectButton.text = "连接（后台更新中）"
        }
        connectButton.invalidate()
    }

    companion object {
        private const val REQ_VPN = 1001
    }
}
