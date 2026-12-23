package com.vapk.tv.ui

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import com.vapk.tv.data.AppRepository
import com.vapk.tv.xray.XrayNative
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {
    private lateinit var autoStart: CheckBox
    private lateinit var autoConnect: CheckBox
    private lateinit var autoSelect: CheckBox
    private lateinit var concurrency: EditText
    private lateinit var speedBytes: EditText
    private lateinit var latencyUrl: EditText
    private lateinit var speedUrl: EditText
    private lateinit var gfwUrl: EditText
    private lateinit var geositeUrl: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        load()
    }

    private fun buildUi(): ScrollView {
        val root = UiKit.container(this)
        root.addView(UiKit.textView(this, "设置", 28f, UiKit.TEXT, bold = true))
        root.addView(UiKit.textView(this, "Xray 核心：${XrayNative.version()}", 15f, UiKit.MUTED))
        val updated = AppRepository.getRuleUpdatedAt()
        val updatedText = if (updated > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(updated)) else "尚未更新（使用内置回退）"
        root.addView(UiKit.textView(this, "规则更新时间：$updatedText", 15f, UiKit.MUTED))
        root.addView(UiKit.dividerSpace(this, 12))

        autoStart = checkBox("开机自动启动")
        autoConnect = checkBox("启动后自动连接")
        autoSelect = checkBox("自动选择节点（下载速度优先，延迟为门槛）")
        root.addView(autoStart)
        root.addView(autoConnect)
        root.addView(autoSelect)
        root.addView(UiKit.dividerSpace(this, 8))

        concurrency = edit("测速并发数（建议 1，首次逐个测）", InputType.TYPE_CLASS_NUMBER)
        speedBytes = edit("单节点下载测试字节数", InputType.TYPE_CLASS_NUMBER)
        latencyUrl = edit("延迟测试 URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        speedUrl = edit("下载测速 URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        gfwUrl = edit("gfwlist 更新 URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        geositeUrl = edit("geosite 更新 URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        listOf(concurrency, speedBytes, latencyUrl, speedUrl, gfwUrl, geositeUrl).forEach { root.addView(it) }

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

    private fun checkBox(label: String): CheckBox = CheckBox(this).apply {
        text = label
        textSize = 18f
        setTextColor(UiKit.TEXT)
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(0, UiKit.dp(this@SettingsActivity, 6), 0, UiKit.dp(this@SettingsActivity, 6))
    }

    private fun edit(hintText: String, inputTypeValue: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = inputTypeValue
        textSize = 16f
        setTextColor(UiKit.TEXT)
        setHintTextColor(UiKit.MUTED)
        setPadding(UiKit.dp(this@SettingsActivity, 12), UiKit.dp(this@SettingsActivity, 8), UiKit.dp(this@SettingsActivity, 12), UiKit.dp(this@SettingsActivity, 8))
    }

    private fun load() {
        val p = AppRepository.loadPreferences()
        autoStart.isChecked = p.autoStart
        autoConnect.isChecked = p.autoConnect
        autoSelect.isChecked = p.autoSelect
        concurrency.setText(p.testConcurrency.toString())
        speedBytes.setText(p.speedTestBytes.toString())
        latencyUrl.setText(p.latencyTestUrl)
        speedUrl.setText(p.speedTestUrl)
        gfwUrl.setText(p.gfwlistUrl)
        geositeUrl.setText(p.geositeUrl)
    }

    private fun save() {
        val old = AppRepository.loadPreferences()
        val p = old.copy(
            autoStart = autoStart.isChecked,
            autoConnect = autoConnect.isChecked,
            autoSelect = autoSelect.isChecked,
            testConcurrency = concurrency.text.toString().toIntOrNull()?.coerceIn(1, 4) ?: old.testConcurrency,
            speedTestBytes = speedBytes.text.toString().toIntOrNull()?.coerceIn(20_000, 20_000_000) ?: old.speedTestBytes,
            latencyTestUrl = latencyUrl.text.toString().trim().ifBlank { old.latencyTestUrl },
            speedTestUrl = speedUrl.text.toString().trim().ifBlank { old.speedTestUrl },
            gfwlistUrl = gfwUrl.text.toString().trim().ifBlank { old.gfwlistUrl },
            geositeUrl = geositeUrl.text.toString().trim().ifBlank { old.geositeUrl },
        )
        AppRepository.savePreferences(p)
    }
}
