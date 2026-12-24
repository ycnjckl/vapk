package com.vapk.tv.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.tv.data.AppRepository
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.update.BackgroundUpdateManager
import java.util.UUID

class SubscriptionActivity : Activity() {
    private lateinit var listContainer: LinearLayout
    private lateinit var emptyView: TextView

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
        root.addView(UiKit.textView(this, "订阅管理", 28f, UiKit.TEXT, bold = true))
        root.addView(UiKit.textView(this, "支持 Clash YAML 订阅；默认刷新 3 组去重后测试节点。", 15f, UiKit.MUTED))
        root.addView(UiKit.dividerSpace(this, 12))
        emptyView = UiKit.textView(this, "暂无订阅，点击下方“添加订阅”。", 18f, UiKit.MUTED)
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(emptyView)
        root.addView(listContainer)
        root.addView(UiKit.dividerSpace(this, 14))
        root.addView(UiKit.actionButton(this, "＋ 添加订阅") { showEditDialog(null) })
        root.addView(UiKit.actionButton(this, "返回首页") { finish() })
        return ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            addView(root)
        }
    }

    private fun reload() {
        val subs = AppRepository.loadSubscriptions()
        val activeId = AppRepository.getActiveSubscriptionId() ?: subs.firstOrNull()?.id
        listContainer.removeAllViews()
        emptyView.visibility = if (subs.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        subs.forEach { sub ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(UiKit.dp(this@SubscriptionActivity, 14), UiKit.dp(this@SubscriptionActivity, 10), UiKit.dp(this@SubscriptionActivity, 14), UiKit.dp(this@SubscriptionActivity, 10))
                background = UiKit.focusableBackground(this@SubscriptionActivity)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = UiKit.dp(this@SubscriptionActivity, 10) }
            }
            val activeMark = if (sub.id == activeId) "【当前】" else if (!sub.enabled) "【已禁用】" else ""
            val title = UiKit.textView(
                this,
                "$activeMark${sub.name} · ${sub.ruleMode.name} · 刷新${sub.refreshCount}组" +
                    if (sub.quotaLimited) " · 限额${sub.dailyTestBudgetMb}MB/日" else "",
                18f, if (sub.id == activeId) UiKit.ACCENT else UiKit.TEXT, bold = true
            )
            val url = UiKit.textView(this, maskUrl(sub.url), 13f, UiKit.MUTED)
            box.addView(title)
            box.addView(url)
            val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row1.addView(UiKit.smallButton(this, if (sub.id == activeId) "当前订阅" else "设为当前") {
                if (!sub.enabled) {
                    Toast.makeText(this, "请先启用该订阅", Toast.LENGTH_SHORT).show()
                } else {
                    AppRepository.setActiveSubscriptionId(sub.id)
                    AppRepository.setManualNodeKey(sub.id, null)
                    VapkRuntime.refreshSubscriptionInfo()
                    Toast.makeText(this, "已切换到 ${sub.name}，重连后使用", Toast.LENGTH_SHORT).show()
                    reload()
                }
            })
            row1.addView(UiKit.smallButton(this, "刷新测试") {
                Toast.makeText(this, "后台更新 ${sub.name}（${sub.refreshCount}组）", Toast.LENGTH_SHORT).show()
                BackgroundUpdateManager.refresh(applicationContext, sub.id) { outcome ->
                    runOnUiThread {
                        val msg = if (outcome.error != null) "更新失败：${outcome.error}" else outcome.message
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            })
            box.addView(row1)
            val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row2.addView(UiKit.smallButton(this, "编辑") { showEditDialog(sub) })
            row2.addView(UiKit.smallButton(this, if (sub.enabled) "禁用" else "启用") {
                AppRepository.upsertSubscription(sub.copy(enabled = !sub.enabled))
                if (sub.enabled && AppRepository.getActiveSubscriptionId() == sub.id) {
                    AppRepository.setActiveSubscriptionId(AppRepository.loadSubscriptions().firstOrNull { it.enabled && it.id != sub.id }?.id)
                }
                VapkRuntime.refreshSubscriptionInfo()
                reload()
            })
            row2.addView(UiKit.smallButton(this, "删除") { confirmDelete(sub) })
            box.addView(row2)
            listContainer.addView(box)
        }
    }

    private fun maskUrl(url: String): String {
        return runCatching {
            val uri = java.net.URI(url)
            val host = uri.host ?: ""
            val scheme = uri.scheme ?: "https"
            if (host.isBlank()) "$scheme://***" else "$scheme://$host/***"
        }.getOrElse { "订阅 URL 已隐藏" }
    }

    private fun showEditDialog(existing: SubscriptionConfig?) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@SubscriptionActivity, 24), UiKit.dp(this@SubscriptionActivity, 8), UiKit.dp(this@SubscriptionActivity, 24), 0)
        }
        val nameEdit = EditText(this).apply {
            hint = "名称"
            setText(existing?.name ?: "")
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        val urlEdit = EditText(this).apply {
            hint = "订阅 URL（Clash YAML）"
            setText(existing?.url ?: "")
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val refreshEdit = EditText(this).apply {
            hint = "刷新组数（默认 3）"
            setText((existing?.refreshCount ?: 3).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        val intervalEdit = EditText(this).apply {
            hint = "限额订阅缓存节奏（小时，仅限额保护生效）"
            setText((existing?.updateIntervalHours ?: 12).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        val ruleModes = listOf(RuleMode.EDGETUNNEL_BUILTIN, RuleMode.GFWLIST_GEOSITE, RuleMode.CUSTOM)
        val ruleSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SubscriptionActivity,
                android.R.layout.simple_spinner_dropdown_item,
                ruleModes.map {
                    when (it) {
                        RuleMode.EDGETUNNEL_BUILTIN -> "edgetunnel 内置规则"
                        RuleMode.GFWLIST_GEOSITE -> "gfwlist + geosite"
                        RuleMode.CUSTOM -> "自定义/保留规则"
                    }
                },
            )
            setSelection(ruleModes.indexOf(existing?.ruleMode ?: RuleMode.GFWLIST_GEOSITE).coerceAtLeast(0))
        }
        val quotaCheck = CheckBox(this).apply {
            text = "限额订阅保护（减少重复刷新/测速）"
            isChecked = existing?.quotaLimited ?: false
            setTextColor(UiKit.TEXT)
        }
        val budgetEdit = EditText(this).apply {
            hint = "每日测速流量预算（MB，默认 100）"
            setText((existing?.dailyTestBudgetMb ?: 100).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        val preserveCheck = CheckBox(this).apply {
            text = "保留服务商分流规则"
            isChecked = existing?.preserveProviderRules ?: true
            setTextColor(UiKit.TEXT)
        }
        listOf(nameEdit, urlEdit, refreshEdit, intervalEdit, UiKit.textView(this, "规则模式", 15f, UiKit.MUTED), ruleSpinner, quotaCheck, budgetEdit, preserveCheck).forEach { form.addView(it) }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加订阅" else "编辑订阅")
            .setView(form)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val name = nameEdit.text.toString().trim().ifBlank { "订阅" }
                val url = urlEdit.text.toString().trim()
                if (url.isBlank()) {
                    Toast.makeText(this, "订阅 URL 不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val refresh = refreshEdit.text.toString().toIntOrNull()?.coerceIn(SubscriptionConfig.MIN_REFRESH_COUNT, SubscriptionConfig.MAX_REFRESH_COUNT) ?: 3
                val interval = intervalEdit.text.toString().toIntOrNull()?.coerceIn(1, 168) ?: 12
                val config = (existing ?: SubscriptionConfig(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    url = url,
                )).copy(
                    name = name,
                    url = url,
                    refreshCount = refresh,
                    updateIntervalHours = interval,
                    ruleMode = ruleModes[ruleSpinner.selectedItemPosition.coerceIn(0, ruleModes.size - 1)],
                    quotaLimited = quotaCheck.isChecked,
                    dailyTestBudgetMb = budgetEdit.text.toString().toIntOrNull()?.coerceIn(1, 2000) ?: 100,
                    preserveProviderRules = preserveCheck.isChecked,
                )
                AppRepository.upsertSubscription(config)
                if (AppRepository.getActiveSubscriptionId() == null) {
                    AppRepository.setActiveSubscriptionId(config.id)
                }
                VapkRuntime.refreshSubscriptionInfo()
                BackgroundUpdateManager.maybeRefreshIfStale(config.id)
                if (existing == null) {
                    Toast.makeText(this, "订阅已保存，正在后台寻找可用节点", Toast.LENGTH_SHORT).show()
                }
                reload()
            }
            .show()
    }

    private fun confirmDelete(sub: SubscriptionConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除订阅")
            .setMessage("确定删除 ${sub.name} 吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                AppRepository.deleteSubscription(sub.id)
                VapkRuntime.refreshSubscriptionInfo()
                reload()
            }
            .show()
    }
}
