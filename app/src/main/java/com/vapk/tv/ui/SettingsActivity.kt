package com.vapk.tv.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.tv.data.AppRepository
import com.vapk.tv.data.VpnAppMode
import com.vapk.core.config.AboutInfo
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.rules.DirectDomainRules
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.xray.XrayNative
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {
    private lateinit var autoStart: CheckBox
    private lateinit var autoConnect: CheckBox
    private lateinit var autoSelect: CheckBox
    private lateinit var refreshInterval: EditText
    private lateinit var concurrency: EditText
    private lateinit var speedBytes: EditText
    private lateinit var latencyUrl: EditText
    private lateinit var speedUrl: EditText
    private lateinit var gfwUrl: EditText
    private lateinit var geositeUrl: EditText
    private lateinit var directDomains: EditText
    private lateinit var directDns: EditText
    private lateinit var onlyProxySelected: CheckBox
    private lateinit var appPickerButton: Button
    private lateinit var appPickerHelper: TextView
    private lateinit var diagnosticsEnabled: CheckBox
    private lateinit var diagnosticsDeepEnabled: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        load()
        autoStart.post { if (!isFinishing) autoStart.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        if (::onlyProxySelected.isInitialized) updateVpnAppSelectionUi()
    }

    private fun updateVpnAppSelectionUi() {
        if (!::onlyProxySelected.isInitialized || !::appPickerButton.isInitialized) return
        val only = onlyProxySelected.isChecked
        val prefs = AppRepository.loadPreferences()
        val count = if (only) prefs.vpnProxyPackages.size else prefs.vpnBypassPackages.size
        appPickerButton.text = if (only) "走代理的应用：$count 个" else "绕过 VPN 的应用：$count 个"
        appPickerHelper.text = if (only) {
            "仅勾选的应用经过 Vapk 代理；其他应用（包括其局域网服务）直接走本地网络。" +
                "需要代理的应用请全部勾选，新装应用需要回来补充。保存后重新连接 VPN 生效。"
        } else {
            "默认所有应用经过 Vapk 代理；仅需勾选投屏接收、文件共享、本地遥控等需要局域网访问的应用。" +
                "这些应用不经过代理，其互联网流量也会直接走本地网络。保存后重新连接 VPN 生效。"
        }
    }

    private fun buildUi(): ScrollView {
        val root = UiKit.container(this)
        root.addView(UiKit.textView(this, "设置", 28f, UiKit.TEXT, bold = true))
        root.addView(helper("日常使用只需要打开下面的开关，高级选项一般不用改。"))
        root.addView(UiKit.dividerSpace(this, 8))

        autoStart = checkBox("开机自动启动")
        autoConnect = checkBox("打开 App 后自动连接")
        autoSelect = checkBox("自动选择最快的节点")
        root.addView(autoStart)
        root.addView(autoConnect)
        root.addView(autoSelect)
        root.addView(helper("关闭“自动选择”后，可以在“节点与评分”里手动指定节点。"))
        root.addView(UiKit.dividerSpace(this, 12))

        val advancedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val advancedToggle = checkBox("高级选项（一般不用改）").apply {
            setTextColor(UiKit.MUTED)
            setOnCheckedChangeListener { _, checked ->
                advancedContainer.visibility = if (checked) View.VISIBLE else View.GONE
            }
        }
        root.addView(advancedToggle)
        root.addView(advancedContainer)

        val updated = AppRepository.getRuleUpdatedAt()
        val updatedText = if (updated > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(updated))
        } else {
            "尚未更新（使用内置规则）"
        }
        advancedContainer.addView(helper("Xray 核心：${XrayNative.version()}"))
        advancedContainer.addView(helper("分流规则更新时间：$updatedText"))

        advancedContainer.addView(advancedFieldLabel("自动刷新间隔（分钟）"))
        refreshInterval = edit("例如 60", InputType.TYPE_CLASS_NUMBER)
        advancedContainer.addView(refreshInterval)
        advancedContainer.addView(helper("连接后超过这个时间会自动更新节点，默认 60 分钟。"))

        advancedContainer.addView(advancedFieldLabel("后台测速并发数"))
        concurrency = edit("默认 3", InputType.TYPE_CLASS_NUMBER)
        advancedContainer.addView(concurrency)
        advancedContainer.addView(helper("快速筛选固定 4 路并行；持续下载测速默认 3 路（最高 3 路），稳定性复测最高 2 路。设为 1 可恢复串行测速。"))

        advancedContainer.addView(advancedFieldLabel("单个节点测速下载量（字节）"))
        speedBytes = edit("默认 1048576", InputType.TYPE_CLASS_NUMBER)
        advancedContainer.addView(speedBytes)
        advancedContainer.addView(helper("测速时每个节点下载多少数据，默认 1048576（约 1MB），一般不用改。"))

        advancedContainer.addView(advancedFieldLabel("延迟测试地址"))
        latencyUrl = edit("默认即可", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        advancedContainer.addView(latencyUrl)
        advancedContainer.addView(helper("用来判断节点是否能连通，默认地址可用，一般不用改。"))

        advancedContainer.addView(advancedFieldLabel("下载测速地址"))
        speedUrl = edit("默认即可", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        advancedContainer.addView(speedUrl)
        advancedContainer.addView(helper("用来测试节点下载速度，默认地址可用，一般不用改。"))

        advancedContainer.addView(advancedFieldLabel("gfwlist 规则地址"))
        gfwUrl = edit("默认即可", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        advancedContainer.addView(gfwUrl)
        advancedContainer.addView(helper("智能分流使用的规则来源之一，默认即可。"))

        advancedContainer.addView(advancedFieldLabel("geosite 规则地址"))
        geositeUrl = edit("默认即可", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        advancedContainer.addView(geositeUrl)
        advancedContainer.addView(helper("用来识别国内/国外网站，默认即可。"))

        advancedContainer.addView(advancedFieldLabel("直连域名/后缀（多个用逗号分隔）"))
        directDomains = edit("例如 xiang1tech.com, full:mail.example.com", InputType.TYPE_CLASS_TEXT)
        advancedContainer.addView(directDomains)
        advancedContainer.addView(helper("这些域名始终直连并绕过 FakeDNS：默认后缀匹配子域名，*.example.com 同样按后缀处理，full: 前缀仅匹配完整域名。"))

        advancedContainer.addView(advancedFieldLabel("直连域名解析 DNS"))
        directDns = edit("默认 223.5.5.5，可填路由器 DNS", InputType.TYPE_CLASS_TEXT)
        advancedContainer.addView(directDns)
        advancedContainer.addView(helper("用于解析上面的直连域名；局域网自建服务可填路由器 DNS（如 192.168.1.1）。保存后重新连接生效。"))

        advancedContainer.addView(advancedFieldLabel("VPN 应用范围"))
        onlyProxySelected = checkBox("仅勾选应用走代理（其他应用直连）")
        advancedContainer.addView(onlyProxySelected)
        appPickerButton = UiKit.actionButton(this, "绕过 VPN 的应用") {
            val mode = if (onlyProxySelected.isChecked) {
                VpnAppMode.ONLY_SELECTED
            } else {
                VpnAppMode.ALL_APPS_EXCEPT_BYPASS
            }
            startActivity(
                Intent(this, VpnAppPickerActivity::class.java)
                    .putExtra(VpnAppPickerActivity.EXTRA_MODE, mode.storedValue),
            )
        }
        advancedContainer.addView(appPickerButton)
        appPickerHelper = helper("")
        advancedContainer.addView(appPickerHelper)
        onlyProxySelected.setOnCheckedChangeListener { _, _ -> updateVpnAppSelectionUi() }
        updateVpnAppSelectionUi()

        advancedContainer.addView(UiKit.dividerSpace(this, 8))
        diagnosticsEnabled = checkBox("启用诊断日志（本地 JSONL，默认关闭）")
        diagnosticsDeepEnabled = checkBox("允许深度诊断抓取（需手动启动 15 分钟窗口）")
        advancedContainer.addView(diagnosticsEnabled)
        advancedContainer.addView(diagnosticsDeepEnabled)
        advancedContainer.addView(helper("诊断日志仅保存在本机，不记录订阅链接/节点凭据；默认关闭，开启后本地最多保留 7 天且总量上限 20MB（4MB 分片滚动），关闭后不再写入新事件。"))
        advancedContainer.addView(UiKit.actionButton(this, "导出诊断包（脱敏）") {
            com.vapk.tv.update.BackgroundUpdateManager.flushDiagnostics()
            val dir = java.io.File(filesDir, "diagnostics")
            val out = java.io.File(getExternalFilesDir(null) ?: filesDir, "vapk-diagnostics-${System.currentTimeMillis()}.zip")
            val appVersion = runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
            val ok = com.vapk.core.scheduler.DiagnosticsExporter.exportZip(
                diagnosticsDir = dir,
                outFile = out,
                platform = "android",
                appVersion = appVersion,
            )
            if (ok) {
                com.vapk.tv.update.BackgroundUpdateManager.emitDiagnostic(
                    "scheduler-events/1", "diagnostics_exported",
                    mapOf("redactionApplied" to true, "fileSize" to out.length()),
                )
            }
            AlertDialog.Builder(this)
                .setTitle("导出诊断包")
                .setMessage(if (ok) "已导出到：\n${out.absolutePath}" else "导出失败：暂无诊断文件或写入失败")
                .setPositiveButton("关闭", null)
                .show()
        })
        advancedContainer.addView(UiKit.actionButton(this, "清除全部诊断数据") {
            val ok = com.vapk.tv.update.BackgroundUpdateManager.clearDiagnostics()
            Toast.makeText(
                this,
                if (ok) "诊断数据已清除" else "清除失败：部分文件可能仍被占用",
                Toast.LENGTH_SHORT,
            ).show()
        })
        advancedContainer.addView(UiKit.actionButton(this, "开始深度诊断（15分钟，仅当前节点）") {
            AlertDialog.Builder(this)
                .setTitle("开始深度诊断")
                .setMessage("将在 15 分钟内每 2 分钟采样一次当前节点（约 256KB/次，预计最多约 2MB 流量），并自动停止。需要先开启“诊断日志”和“深度诊断抓取”。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开始") { _, _ ->
                    Toast.makeText(
                        this,
                        com.vapk.tv.update.BackgroundUpdateManager.startDeepDiagnostics(),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                .show()
        })
        advancedContainer.addView(UiKit.actionButton(this, "停止深度诊断") {
            com.vapk.tv.update.BackgroundUpdateManager.stopDeepDiagnostics()
            Toast.makeText(this, "已停止深度诊断", Toast.LENGTH_SHORT).show()
        })
        advancedContainer.addView(UiKit.actionButton(this, "查看诊断日志") { showXrayLogs() })

        val (versionName, versionCode) = packageVersion()
        root.addView(UiKit.dividerSpace(this, 12))
        root.addView(UiKit.textView(this, "关于", 20f, UiKit.TEXT, bold = true))
        root.addView(UiKit.textView(this, AboutInfo.aboutSummary(versionName, versionCode), 14f, UiKit.TEXT))
        root.addView(UiKit.actionButton(this, "查看许可协议与第三方声明") {
            showAboutDialog(versionName, versionCode)
        })
        root.addView(UiKit.dividerSpace(this, 12))
        root.addView(UiKit.actionButton(this, "保存设置") {
            save()
            Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
            finish()
        })
        root.addView(UiKit.actionButton(this, "取消") { finish() })
        return ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            addView(root)
        }
    }

    private fun helper(text: String): TextView = UiKit.textView(this, text, 13f, UiKit.MUTED)

    private fun packageVersion(): Pair<String, Int?> {
        val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val name = info?.versionName?.takeIf { it.isNotBlank() } ?: "unknown"
        @Suppress("DEPRECATION")
        val code = info?.versionCode
        return name to code
    }

    private fun showAboutDialog(versionName: String, versionCode: Int?) {
        val view = TextView(this).apply {
            text = AboutInfo.licenseDialogText(versionName, versionCode)
            textSize = 13f
            setTextColor(UiKit.TEXT)
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("许可协议与第三方声明")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun advancedFieldLabel(text: String): TextView =
        UiKit.textView(this, text, 15f, UiKit.TEXT, bold = true).apply {
            setPadding(0, UiKit.dp(this@SettingsActivity, 10), 0, 0)
        }

    private fun checkBox(label: String): CheckBox = CheckBox(this).apply {
        text = label
        textSize = 18f
        setTextColor(UiKit.TEXT)
        isFocusable = true
        isFocusableInTouchMode = false
        // Android TV does not draw a clear focus state for a bare CheckBox; use the same
        // high-contrast card + accent border as buttons so D-pad position is always obvious.
        background = UiKit.focusableBackground(this@SettingsActivity)
        setPadding(
            UiKit.dp(this@SettingsActivity, 14),
            UiKit.dp(this@SettingsActivity, 8),
            UiKit.dp(this@SettingsActivity, 14),
            UiKit.dp(this@SettingsActivity, 8),
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = UiKit.dp(this@SettingsActivity, 6) }
        setOnFocusChangeListener { _, hasFocus ->
            setTextColor(if (hasFocus) 0xFFFFFFFF.toInt() else UiKit.TEXT)
        }
    }

    private fun edit(hintText: String, inputTypeValue: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = inputTypeValue
        textSize = 16f
        setTextColor(UiKit.TEXT)
        setHintTextColor(UiKit.MUTED)
        background = UiKit.focusableBackground(this@SettingsActivity)
        setPadding(
            UiKit.dp(this@SettingsActivity, 14),
            UiKit.dp(this@SettingsActivity, 8),
            UiKit.dp(this@SettingsActivity, 14),
            UiKit.dp(this@SettingsActivity, 8),
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = UiKit.dp(this@SettingsActivity, 4) }
    }

    private fun load() {
        val p = AppRepository.loadPreferences()
        autoStart.isChecked = p.autoStart
        autoConnect.isChecked = p.autoConnect
        autoSelect.isChecked = p.autoSelect
        refreshInterval.setText(p.refreshIntervalMinutes.toString())
        concurrency.setText(p.testConcurrency.toString())
        speedBytes.setText(p.speedTestBytes.toString())
        latencyUrl.setText(p.latencyTestUrl)
        speedUrl.setText(p.speedTestUrl)
        gfwUrl.setText(p.gfwlistUrl)
        geositeUrl.setText(p.geositeUrl)
        directDomains.setText(DirectDomainRules.formatInline(p.directDomains))
        directDns.setText(p.directDnsServer)
        onlyProxySelected.isChecked = p.vpnAppMode == VpnAppMode.ONLY_SELECTED
        updateVpnAppSelectionUi()
        diagnosticsEnabled.isChecked = p.diagnosticsEnabled
        diagnosticsDeepEnabled.isChecked = p.diagnosticsDeepEnabled
    }

    private fun save() {
        val old = AppRepository.loadPreferences()
        if (onlyProxySelected.isChecked && old.vpnProxyPackages.isEmpty()) {
            Toast.makeText(this, "请先在“走代理的应用”中至少选择一个应用", Toast.LENGTH_LONG).show()
            return
        }
        val p = old.copy(
            autoStart = autoStart.isChecked,
            autoConnect = autoConnect.isChecked,
            autoSelect = autoSelect.isChecked,
            refreshIntervalMinutes = PreferenceMigrations.clampRefreshInterval(
                refreshInterval.text.toString().toIntOrNull() ?: old.refreshIntervalMinutes,
            ),
            testConcurrency = PreferenceMigrations.clampConcurrency(
                concurrency.text.toString().toIntOrNull() ?: old.testConcurrency,
            ),
            speedTestBytes = PreferenceMigrations.clampSpeedTestBytes(
                speedBytes.text.toString().toIntOrNull() ?: old.speedTestBytes,
            ),
            latencyTestUrl = latencyUrl.text.toString().trim().ifBlank { old.latencyTestUrl },
            speedTestUrl = speedUrl.text.toString().trim().ifBlank { old.speedTestUrl },
            gfwlistUrl = gfwUrl.text.toString().trim().ifBlank { old.gfwlistUrl },
            geositeUrl = geositeUrl.text.toString().trim().ifBlank { old.geositeUrl },
            directDomains = DirectDomainRules.sanitize(directDomains.text.toString()),
            directDnsServer = DirectDomainRules.normalizeDnsServer(directDns.text.toString()),
            vpnAppMode = if (onlyProxySelected.isChecked) {
                VpnAppMode.ONLY_SELECTED
            } else {
                VpnAppMode.ALL_APPS_EXCEPT_BYPASS
            },
            diagnosticsEnabled = diagnosticsEnabled.isChecked,
            diagnosticsDeepEnabled = diagnosticsDeepEnabled.isChecked,
            allowActiveCalibration = old.allowActiveCalibration,
            relativeTop8Enabled = old.relativeTop8Enabled,
            activeAutoCalibrationEnabled = old.activeAutoCalibrationEnabled,
        )
        AppRepository.savePreferences(p)
        if (p.diagnosticsEnabled) {
            runCatching {
                com.vapk.core.scheduler.DiagnosticsPrivacy.configureInstallSalt(AppRepository.installSalt())
            }
        }
        val activeSubId = AppRepository.getActiveSubscriptionId()
        if (activeSubId != null && old.autoSelect != p.autoSelect) {
            if (p.autoSelect) {
                AppRepository.setManualNodeKey(activeSubId, null)
            } else {
                val key = VapkRuntime.state().activeNodeKey ?: AppRepository.getAutoSelectedNodeKey(activeSubId)
                if (key != null) AppRepository.setManualNodeKey(activeSubId, key)
            }
        }
        val changedKeys = ArrayList<String>()
        if (old.autoStart != p.autoStart) changedKeys.add("autoStart")
        if (old.autoConnect != p.autoConnect) changedKeys.add("autoConnect")
        if (old.autoSelect != p.autoSelect) changedKeys.add("autoSelect")
        if (old.refreshIntervalMinutes != p.refreshIntervalMinutes) changedKeys.add("refreshIntervalMinutes")
        if (old.testConcurrency != p.testConcurrency) changedKeys.add("testConcurrency")
        if (old.speedTestBytes != p.speedTestBytes) changedKeys.add("speedTestBytes")
        if (old.latencyTestUrl != p.latencyTestUrl) changedKeys.add("latencyTestUrl")
        if (old.speedTestUrl != p.speedTestUrl) changedKeys.add("speedTestUrl")
        if (old.gfwlistUrl != p.gfwlistUrl) changedKeys.add("gfwlistUrl")
        if (old.geositeUrl != p.geositeUrl) changedKeys.add("geositeUrl")
        if (old.directDomains != p.directDomains) changedKeys.add("directDomains")
        if (old.directDnsServer != p.directDnsServer) changedKeys.add("directDnsServer")
        if (old.vpnAppMode != p.vpnAppMode) changedKeys.add("vpnAppMode")
        if (old.diagnosticsEnabled != p.diagnosticsEnabled) changedKeys.add("diagnosticsEnabled")
        if (old.diagnosticsDeepEnabled != p.diagnosticsDeepEnabled) changedKeys.add("diagnosticsDeepEnabled")
        com.vapk.tv.update.BackgroundUpdateManager.emitDiagnostic(
            "scheduler-events/1", "settings_changed",
            mapOf(
                "changedKeys" to changedKeys,
                "diagnosticsEnabled" to p.diagnosticsEnabled,
                "diagnosticsDeepEnabled" to p.diagnosticsDeepEnabled,
                "allowActiveCalibration" to p.allowActiveCalibration,
                "relativeTop8Enabled" to p.relativeTop8Enabled,
                "activeAutoCalibrationEnabled" to p.activeAutoCalibrationEnabled,
            ),
        )
        if (!p.diagnosticsEnabled) {
            com.vapk.tv.update.BackgroundUpdateManager.stopDeepDiagnostics()
        }
    }

    private fun showXrayLogs() {
        val chunks = ArrayList<String>()
        for (name in listOf("xray-error.log", "xray-access.log")) {
            val f = java.io.File(filesDir, name)
            if (f.exists()) {
                val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
                chunks.add("== $name (${lines.size} lines) ==")
                chunks.add(lines.takeLast(80).joinToString("\n"))
            } else {
                chunks.add("== $name: missing ==")
            }
        }
        val text = chunks.joinToString("\n")
        val view = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(UiKit.TEXT)
            setPadding(32, 24, 32, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Xray 日志")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("关闭", null)
            .show()
    }
}
