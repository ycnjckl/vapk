package com.vapk.tv.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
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
        root.addView(UiKit.textView(this, "添加订阅后会自动寻找可用节点并连接，不需要手动测速。", 15f, UiKit.MUTED))
        root.addView(UiKit.dividerSpace(this, 12))
        emptyView = UiKit.textView(this, "还没有订阅，点击下面的“添加订阅”开始。", 18f, UiKit.MUTED)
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

    private fun ruleLabel(mode: RuleMode, preserveProviderRules: Boolean): String = when {
        mode == RuleMode.GFWLIST_GEOSITE -> "智能分流"
        preserveProviderRules -> "订阅规则"
        else -> "全部走代理"
    }

    private fun reload() {
        val subs = AppRepository.loadSubscriptions()
        val activeId = AppRepository.getActiveSubscriptionId() ?: subs.firstOrNull()?.id
        listContainer.removeAllViews()
        emptyView.visibility = if (subs.isEmpty()) View.VISIBLE else View.GONE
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
            val extras = ArrayList<String>()
            if (sub.quotaLimited) extras.add("省流量模式")
            val suffix = if (extras.isEmpty()) "" else " · ${extras.joinToString(" · ")}"
            val title = UiKit.textView(
                this,
                "$activeMark${sub.name} · ${ruleLabel(sub.ruleMode, sub.preserveProviderRules)}$suffix",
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
                    val previousId = AppRepository.getActiveSubscriptionId()
                    BackgroundUpdateManager.stopDeepDiagnostics("subscription_switch")
                    BackgroundUpdateManager.cancelScheduler("subscription_switch")
                    AppRepository.setActiveSubscriptionId(sub.id)
                    AppRepository.setManualNodeKey(sub.id, null)
                    VapkRuntime.refreshSubscriptionInfo()
                    BackgroundUpdateManager.emitDiagnostic(
                        "scheduler-events/1", "subscription_switch",
                        mapOf(
                            "fromSubscriptionIdHash" to (previousId?.let {
                                com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(it)
                            } ?: ""),
                            "toSubscriptionIdHash" to com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(sub.id),
                        ),
                    )
                    if (!VapkRuntime.state().connected) BackgroundUpdateManager.maybeRefreshIfStale(sub.id)
                    Toast.makeText(this, "已切换到 ${sub.name}，重连后使用", Toast.LENGTH_SHORT).show()
                    reload()
                }
            })
            row1.addView(UiKit.smallButton(this, "刷新节点") {
                Toast.makeText(this, "正在后台更新 ${sub.name}", Toast.LENGTH_SHORT).show()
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
        }.getOrElse { "订阅地址已隐藏" }
    }

    private fun showEditDialog(existing: SubscriptionConfig?) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@SubscriptionActivity, 24), UiKit.dp(this@SubscriptionActivity, 8), UiKit.dp(this@SubscriptionActivity, 24), 0)
        }
        fun fieldLabel(text: String): TextView =
            UiKit.textView(this, text, 15f, UiKit.TEXT, bold = true).apply {
                setPadding(0, UiKit.dp(this@SubscriptionActivity, 8), 0, 0)
            }
        fun helper(text: String): TextView = UiKit.textView(this, text, 13f, UiKit.MUTED)

        form.addView(helper("不知道选什么就保持默认，填好订阅链接后点“保存”即可。"))
        form.addView(fieldLabel("名称"))
        val nameEdit = EditText(this).apply {
            hint = "给订阅起个名字，例如：我的订阅"
            setText(existing?.name ?: "")
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        form.addView(nameEdit)

        form.addView(fieldLabel("订阅链接"))
        val urlEdit = EditText(this).apply {
            hint = "把服务商提供的订阅链接粘贴到这里"
            setText(existing?.url ?: "")
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        form.addView(urlEdit)
        form.addView(helper("保存后会自动刷新并连接，无需再手动点测速。"))

        form.addView(fieldLabel("分流规则"))
        val ruleOptions = listOf(
            "智能分流（推荐）",
            "使用订阅自带规则",
            "全部走代理",
        )
        val initialRuleOption = when {
            existing == null -> 0
            existing.ruleMode == RuleMode.GFWLIST_GEOSITE -> 0
            existing.preserveProviderRules -> 1
            else -> 2
        }
        val ruleSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SubscriptionActivity,
                android.R.layout.simple_spinner_dropdown_item,
                ruleOptions,
            )
            setSelection(initialRuleOption)
        }
        val ruleDesc = helper("")
        fun showRuleDesc(position: Int) {
            ruleDesc.text = when (position) {
                0 -> "国内网站直连，国外网站自动走代理。不知道选哪个就保持这个。"
                1 -> "按照订阅里服务商提供的规则分流；适合规则完整、自带分流规则的订阅。"
                else -> "所有网站都走代理，速度可能更慢、流量消耗更大，一般不用选。"
            }
        }
        showRuleDesc(initialRuleOption)
        ruleSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                showRuleDesc(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        form.addView(ruleSpinner)
        form.addView(ruleDesc)

        val advanced = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val advancedToggle = CheckBox(this).apply {
            text = "更多选项（一般不用改）"
            textSize = 15f
            setTextColor(UiKit.MUTED)
            isFocusable = true
            isFocusableInTouchMode = false
            background = UiKit.focusableBackground(this@SubscriptionActivity)
            setPadding(UiKit.dp(this@SubscriptionActivity, 12), UiKit.dp(this@SubscriptionActivity, 8), UiKit.dp(this@SubscriptionActivity, 12), UiKit.dp(this@SubscriptionActivity, 8))
            setOnFocusChangeListener { _, focused -> setTextColor(if (focused) 0xFFFFFFFF.toInt() else UiKit.MUTED) }
        }
        advancedToggle.setOnCheckedChangeListener { _, checked ->
            advanced.visibility = if (checked) View.VISIBLE else View.GONE
        }
        form.addView(UiKit.dividerSpace(this, 6))
        form.addView(advancedToggle)

        advanced.addView(fieldLabel("刷新次数"))
        val refreshEdit = EditText(this).apply {
            hint = "默认 1"
            setText((existing?.refreshCount ?: 1).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        advanced.addView(refreshEdit)
        advanced.addView(helper("每轮向服务商请求的次数。优选池会保留历史最优节点并逐轮合并测试，一般保持 1 即可。"))

        val quotaCheck = CheckBox(this).apply {
            text = "这是按流量计费的订阅（省流量模式）"
            isChecked = existing?.quotaLimited ?: false
            textSize = 15f
            setTextColor(UiKit.TEXT)
            isFocusable = true
            isFocusableInTouchMode = false
            background = UiKit.focusableBackground(this@SubscriptionActivity)
            setPadding(UiKit.dp(this@SubscriptionActivity, 12), UiKit.dp(this@SubscriptionActivity, 8), UiKit.dp(this@SubscriptionActivity, 12), UiKit.dp(this@SubscriptionActivity, 8))
            setOnFocusChangeListener { _, focused -> setTextColor(if (focused) 0xFFFFFFFF.toInt() else UiKit.TEXT) }
        }
        advanced.addView(quotaCheck)
        advanced.addView(helper("开启后会减少重复刷新和测速，更省流量；没有流量限制的订阅不要开启。"))

        val quotaFields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (quotaCheck.isChecked) View.VISIBLE else View.GONE
        }
        quotaFields.addView(fieldLabel("缓存刷新间隔（小时）"))
        val intervalEdit = EditText(this).apply {
            hint = "默认 12"
            setText((existing?.updateIntervalHours ?: 12).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        quotaFields.addView(intervalEdit)
        quotaFields.addView(helper("开启省流量模式后，多久才重新拉取一次订阅，默认 12 小时。"))

        quotaFields.addView(fieldLabel("每日测速流量上限（MB）"))
        val budgetEdit = EditText(this).apply {
            hint = "默认 100"
            setText((existing?.dailyTestBudgetMb ?: 100).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(UiKit.TEXT)
            setHintTextColor(UiKit.MUTED)
        }
        quotaFields.addView(budgetEdit)
        quotaFields.addView(helper("省流量模式下，每天用于测速的流量上限，默认 100 MB。"))
        advanced.addView(quotaFields)
        quotaCheck.setOnCheckedChangeListener { _, checked ->
            quotaFields.visibility = if (checked) View.VISIBLE else View.GONE
        }
        form.addView(advanced)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加订阅" else "编辑订阅")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val name = nameEdit.text.toString().trim().ifBlank { "订阅" }
                val url = urlEdit.text.toString().trim()
                if (url.isBlank()) {
                    Toast.makeText(this, "请先填写订阅链接", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val refresh = refreshEdit.text.toString().toIntOrNull()?.coerceIn(SubscriptionConfig.MIN_REFRESH_COUNT, SubscriptionConfig.MAX_REFRESH_COUNT) ?: 1
                val interval = intervalEdit.text.toString().toIntOrNull()?.coerceIn(1, 168) ?: 12
                val ruleMode: RuleMode
                val preserveProviderRules: Boolean
                when (ruleSpinner.selectedItemPosition) {
                    1 -> {
                        ruleMode = RuleMode.EDGETUNNEL_BUILTIN
                        preserveProviderRules = true
                    }
                    2 -> {
                        ruleMode = RuleMode.CUSTOM
                        preserveProviderRules = false
                    }
                    else -> {
                        ruleMode = RuleMode.GFWLIST_GEOSITE
                        preserveProviderRules = true
                    }
                }
                val config = (existing ?: SubscriptionConfig(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    url = url,
                )).copy(
                    name = name,
                    url = url,
                    refreshCount = refresh,
                    updateIntervalHours = interval,
                    ruleMode = ruleMode,
                    quotaLimited = quotaCheck.isChecked,
                    dailyTestBudgetMb = budgetEdit.text.toString().toIntOrNull()?.coerceIn(1, 2000) ?: 100,
                    preserveProviderRules = preserveProviderRules,
                )
                val urlChanged = existing != null && existing.url != url
                if (urlChanged) {
                    BackgroundUpdateManager.cancelScheduler("subscription_url_changed")
                    AppRepository.resetSubscriptionSources(config.id)
                }
                AppRepository.upsertSubscription(config)
                if (AppRepository.getActiveSubscriptionId() == null) {
                    AppRepository.setActiveSubscriptionId(config.id)
                }
                BackgroundUpdateManager.emitDiagnostic(
                    "scheduler-events/1",
                    if (existing == null) "subscription_created" else "subscription_updated",
                    mapOf(
                        "subscriptionIdHash" to com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(config.id),
                        "urlChanged" to urlChanged,
                    ),
                )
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
                BackgroundUpdateManager.stopDeepDiagnostics("subscription_deleted")
                BackgroundUpdateManager.cancelScheduler("subscription_deleted")
                BackgroundUpdateManager.emitDiagnostic(
                    "scheduler-events/1", "subscription_deleted",
                    mapOf("subscriptionIdHash" to com.vapk.core.scheduler.DiagnosticsPrivacy.stableShortHash(sub.id)),
                )
                AppRepository.deleteSubscription(sub.id)
                BackgroundUpdateManager.clearProfileCooldowns(sub.id)
                VapkRuntime.refreshSubscriptionInfo()
                reload()
            }
            .show()
    }
}
