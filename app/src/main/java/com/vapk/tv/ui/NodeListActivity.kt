package com.vapk.tv.ui

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.tv.data.AppRepository
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import java.util.Locale

class NodeListActivity : Activity() {
    private lateinit var listContainer: LinearLayout
    private lateinit var header: TextView
    private lateinit var autoButton: android.widget.Button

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
        autoButton.text = "自动选择：${if (prefs.autoSelect) "开（下载速度优先）" else "关（手动锁定）"}"
        autoButton.setOnClickListener {
            val p = AppRepository.loadPreferences()
            AppRepository.savePreferences(p.copy(autoSelect = !p.autoSelect))
            reload()
        }
        listContainer.removeAllViews()
        if (sub == null) {
            header.text = "当前没有订阅"
            return
        }
        val scores = AppRepository.loadScores(sub.id).sortedWith(
            compareByDescending<com.vapk.tv.data.StoredScore> { it.eligible }
                .thenByDescending { it.score }
                .thenByDescending { it.speedMbps }
                .thenBy { it.latencyMs }
        )
        val currentKey = VapkRuntime.state().activeNodeKey ?: AppRepository.getManualNodeKey(sub.id)
        header.text = "${sub.name} · 已测试 ${scores.size} 个节点 · 当前节点 ${scores.firstOrNull { it.nodeKey == currentKey }?.nodeName ?: "未选择"}"
        if (scores.isEmpty()) {
            listContainer.addView(UiKit.textView(this, "暂无测速结果，请到订阅管理执行“刷新测试”。", 17f, UiKit.MUTED))
            return
        }
        scores.forEach { s ->
            val speed = String.format(Locale.US, "%.1f Mbps", s.speedMbps)
            val latency = if (s.latencyMs > 0) "${s.latencyMs} ms" else "--"
            val mark = if (s.nodeKey == currentKey) "● " else "  "
            val label = "$mark[${s.label}]  $speed  $latency  ${s.nodeName}" + if (!s.eligible) "  (${s.reason})" else ""
            listContainer.addView(UiKit.rowButton(this, label) {
                AppRepository.setManualNodeKey(sub.id, s.nodeKey)
                val switched = VapkVpnService.switchNode(s.nodeKey)
                Toast.makeText(
                    this,
                    if (switched) "已热切换到 ${s.nodeName}" else "已选择 ${s.nodeName}，连接/重连后生效",
                    Toast.LENGTH_SHORT
                ).show()
                reload()
            })
        }
    }
}
