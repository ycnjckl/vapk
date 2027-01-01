package com.vapk.tv.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.vapk.tv.data.AppRepository
import com.vapk.tv.data.VpnAppMode
import com.vapk.tv.data.VpnBypassRules
import com.vapk.tv.service.VapkRuntime
import java.text.Collator
import java.util.Locale

/**
 * App picker shared by both VPN app-routing modes:
 *  - ALL_APPS_EXCEPT_BYPASS: select LAN-service apps that must bypass the VPN;
 *  - ONLY_SELECTED: select apps that should use the VPN while all others go direct.
 *
 * A full-tunnel VpnService otherwise routes replies of every VPN-covered app into the TUN
 * device and may bind their listeners to the VPN interface, making LAN services unreachable.
 */
class VpnAppPickerActivity : Activity() {
    private data class AppEntry(val packageName: String, val label: String)

    private val mode: VpnAppMode
        get() = VpnAppMode.fromStored(intent?.getStringExtra(EXTRA_MODE))

    private lateinit var listContainer: LinearLayout
    private lateinit var summaryView: TextView
    private lateinit var quickActionButton: Button
    private val selected = LinkedHashSet<String>()
    private val checkboxes = LinkedHashMap<String, CheckBox>()
    private val visiblePackages = LinkedHashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = AppRepository.loadPreferences()
        selected.addAll(
            if (mode == VpnAppMode.ONLY_SELECTED) prefs.vpnProxyPackages else prefs.vpnBypassPackages,
        )
        setContentView(buildUi())
        populate()
    }

    private fun buildUi(): ScrollView {
        val onlySelected = mode == VpnAppMode.ONLY_SELECTED
        val root = UiKit.container(this)
        root.addView(
            UiKit.textView(
                this,
                if (onlySelected) "走代理的应用" else "绕过 VPN 的应用",
                28f,
                UiKit.TEXT,
                bold = true,
            ),
        )
        val description = if (onlySelected) {
            "仅勾选的应用经过 Vapk 代理；未勾选的应用（以及它们的局域网服务）直接使用当前 Wi-Fi/有线网络。\n" +
                "需要代理的应用请全部勾选，新安装的应用需要回来补充；保存后重新连接 VPN 生效。"
        } else {
            "勾选需要局域网访问的应用（投屏接收、文件共享、本地遥控、本地 HTTP 服务等）。\n" +
                "这些应用不经过 Vapk 代理，其互联网流量也会直接走当前 Wi-Fi/有线网络；" +
                "保存后需要重新连接 VPN 生效。"
        }
        root.addView(
            UiKit.textView(this, description, 14f, UiKit.MUTED).apply { setLineSpacing(0f, 1.15f) },
        )
        summaryView = UiKit.textView(this, "", 16f, UiKit.ACCENT)
        root.addView(summaryView)
        root.addView(UiKit.actionButton(this, "保存并返回") { saveAndFinish() })
        quickActionButton = UiKit.actionButton(this, "") {
            if (mode == VpnAppMode.ONLY_SELECTED) selectAllVisible() else resetRecommended()
        }
        quickActionButton.text = if (onlySelected) "全选当前列表" else "恢复推荐选择"
        root.addView(quickActionButton)
        if (onlySelected) {
            root.addView(UiKit.actionButton(this, "清空选择") {
                selected.clear()
                checkboxes.values.forEach { it.isChecked = false }
                updateSummary()
            })
        }
        root.addView(UiKit.dividerSpace(this, 6))
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listContainer)
        root.addView(UiKit.dividerSpace(this, 10))
        root.addView(UiKit.actionButton(this, "不保存返回") { finish() })
        return ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            addView(root)
        }
    }

    private fun populate() {
        listContainer.removeAllViews()
        checkboxes.clear()
        visiblePackages.clear()
        val entries = installedEntries()
        entries.forEach { visiblePackages.add(it.packageName) }
        if (entries.isEmpty()) {
            listContainer.addView(UiKit.textView(this, "没有可选的应用", 16f, UiKit.MUTED))
            updateSummary()
            return
        }
        entries.forEach { entry ->
            val box = CheckBox(this).apply {
                text = "${entry.label}\n${entry.packageName}"
                textSize = 16f
                setTextColor(UiKit.TEXT)
                setLineSpacing(0f, 1.1f)
                isFocusable = true
                isFocusableInTouchMode = false
                background = UiKit.focusableBackground(this@VpnAppPickerActivity)
                setPadding(
                    UiKit.dp(this@VpnAppPickerActivity, 14),
                    UiKit.dp(this@VpnAppPickerActivity, 8),
                    UiKit.dp(this@VpnAppPickerActivity, 14),
                    UiKit.dp(this@VpnAppPickerActivity, 8),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = UiKit.dp(this@VpnAppPickerActivity, 6) }
                isChecked = entry.packageName in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(entry.packageName) else selected.remove(entry.packageName)
                    updateSummary()
                }
                setOnFocusChangeListener { _, hasFocus ->
                    setTextColor(if (hasFocus) 0xFFFFFFFF.toInt() else UiKit.TEXT)
                }
            }
            checkboxes[entry.packageName] = box
            listContainer.addView(box)
        }
        updateSummary()
        checkboxes.values.firstOrNull()?.requestFocus()
    }

    private fun installedEntries(): List<AppEntry> {
        val pm = packageManager
        val byPackage = LinkedHashMap<String, AppEntry>()
        val launcherIntents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
        )
        for (intent in launcherIntents) {
            val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
            for (info in resolved) {
                val app = info.activityInfo?.applicationInfo ?: continue
                addEntry(byPackage, app, runCatching { info.loadLabel(pm).toString() }.getOrNull())
            }
        }
        // Keep packages that are already selected even if they have no launcher activity, so
        // they can be reviewed and unchecked here; skip missing/uninstalled ones.
        for (pkg in selected) {
            if (pkg == packageName || byPackage.containsKey(pkg)) continue
            val info = runCatching { pm.getPackageInfo(pkg, 0).applicationInfo }.getOrNull() ?: continue
            val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrNull()
            addEntry(byPackage, info, label)
        }
        val collator = Collator.getInstance(Locale.getDefault())
        return byPackage.values.sortedWith { a, b ->
            val byLabel = collator.compare(a.label, b.label)
            if (byLabel != 0) byLabel else a.packageName.compareTo(b.packageName)
        }
    }

    private fun addEntry(
        out: MutableMap<String, AppEntry>,
        app: ApplicationInfo,
        rawLabel: String?,
    ) {
        val pkg = app.packageName
        if (pkg.isBlank() || pkg == packageName) return
        // System/shared UID packages (uid 1000 etc.) must not be listed: excluding one package
        // affects its whole shared UID, including Android system components.
        if (app.uid < Process.FIRST_APPLICATION_UID) return
        val label = rawLabel?.takeIf { it.isNotBlank() } ?: pkg
        out.putIfAbsent(pkg, AppEntry(pkg, label))
    }

    private fun updateSummary() {
        val checkedVisible = visiblePackages.count { it in selected }
        summaryView.text = "已勾选 $checkedVisible 个应用（共 ${visiblePackages.size} 个可选）"
    }

    private fun resetRecommended() {
        selected.clear()
        selected.addAll(VpnBypassRules.RECOMMENDED_PACKAGES)
        checkboxes.forEach { (pkg, box) -> box.isChecked = pkg in selected }
        updateSummary()
    }

    private fun selectAllVisible() {
        selected.addAll(visiblePackages)
        checkboxes.forEach { (pkg, box) -> box.isChecked = pkg in selected }
        updateSummary()
        Toast.makeText(this, "已勾选列表内全部应用", Toast.LENGTH_SHORT).show()
    }

    private fun saveAndFinish() {
        val old = AppRepository.loadPreferences()
        if (mode == VpnAppMode.ONLY_SELECTED) {
            if (selected.none { it in visiblePackages }) {
                Toast.makeText(this, "请至少选择一个已安装的应用", Toast.LENGTH_LONG).show()
                return
            }
            AppRepository.savePreferences(
                old.copy(vpnProxyPackages = VpnBypassRules.sanitize(selected)),
            )
        } else {
            AppRepository.savePreferences(
                old.copy(vpnBypassPackages = VpnBypassRules.sanitize(selected)),
            )
        }
        val message = if (VapkRuntime.state().connected) {
            "已保存，请断开后重新连接 VPN 生效"
        } else {
            "已保存，下次连接 VPN 生效"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        const val EXTRA_MODE = "vpn_app_mode"
    }
}
