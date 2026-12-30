package com.vapk.core.config

/**
 * Shared About/legal metadata for all clients. Keep developer, project URL, license and
 * third-party notices in one place so Android and Windows never drift apart.
 */
object AboutInfo {
    const val APP_NAME = "Vapk"
    const val DEVELOPER = "ycnjckl"
    const val COPYRIGHT = "Copyright (c) 2026 ycnjckl"
    const val PROJECT_URL = "https://github.com/ycnjckl/vapk"
    const val LICENSE_NAME = "MIT + NO CLAUDE License (MITNC-1.0)"
    const val LICENSE_SPDX = "LicenseRef-MITNC-1.0"
    const val LICENSE_URL = "$PROJECT_URL/blob/main/LICENSE"
    const val NOTICE_URL = "$PROJECT_URL/blob/main/NOTICE.md"
    const val PRIVACY_URL = "$PROJECT_URL/blob/main/docs/PRIVACY.md"

    val THIRD_PARTY_NOTICES = listOf(
        "Xray-core (XTLS/Xray-core) — MPL-2.0",
        "AndroidLibXrayLite (2dust/AndroidLibXrayLite) — LGPL-3.0",
        "v2rayNG (2dust/v2rayNG) — GPL-3.0（仅参考架构与配置格式）",
        "SnakeYAML — Apache-2.0",
        "gRPC Java / OkHttp — Apache-2.0",
        "Eclipse Temurin — GPLv2 with Classpath Exception（Windows 内置 JRE 17）",
        "gfwlist / v2fly domain-list-community / v2fly geoip — 规则数据，按其仓库说明使用",
    )

    fun versionLine(versionName: String, versionCode: Int? = null): String =
        if (versionCode != null) {
            "$APP_NAME $versionName（versionCode $versionCode）"
        } else {
            "$APP_NAME $versionName"
        }

    fun aboutSummary(versionName: String, versionCode: Int? = null): String = buildString {
        appendLine(versionLine(versionName, versionCode))
        appendLine("开发者：$DEVELOPER")
        appendLine("项目主页：$PROJECT_URL")
        appendLine("许可证：$LICENSE_NAME")
        appendLine("SPDX：$LICENSE_SPDX")
        append(COPYRIGHT)
    }

    fun licenseDialogText(versionName: String, versionCode: Int? = null): String = buildString {
        appendLine(versionLine(versionName, versionCode))
        appendLine("开发者：$DEVELOPER")
        appendLine("项目主页：$PROJECT_URL")
        appendLine()
        appendLine("许可证：$LICENSE_NAME")
        appendLine("SPDX：$LICENSE_SPDX")
        appendLine("版权：$COPYRIGHT")
        appendLine("许可说明：基于 MIT；明确排除 Anthropic 及其关联方/系统使用本项目（source-available）。完整条款：$LICENSE_URL")
        appendLine()
        appendLine("隐私：无账号系统、无遥测/统计/广告 SDK，不向项目作者上传使用数据。诊断日志默认关闭，开启后仅在本机脱敏保存（最多 7 天 / 20MB）。")
        appendLine()
        appendLine("第三方组件：")
        for (item in THIRD_PARTY_NOTICES) appendLine("· $item")
        appendLine()
        appendLine("完整第三方声明：$NOTICE_URL")
        append("隐私说明：$PRIVACY_URL")
    }
}
