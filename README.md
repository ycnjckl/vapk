# Vapk

Android TV / 手机（卓易通）与 Windows 桌面端代理客户端（Xray 核心，Clash 订阅，edgetunnel + gfwlist/geosite，下载速度优先自动选择）。

## 文档

- [需求规格](docs/REQUIREMENTS.md)
- [开发计划](docs/DEV_PLAN.md)
- [架构说明](docs/ARCHITECTURE.md)
- [Windows 桌面版说明](docs/WINDOWS.md)
- [第三方组件](docs/THIRD_PARTY.md)

## 模块

- `core/`：纯 JVM 核心逻辑（解析、去重、规则转换、评分、Xray 配置生成），可独立单测；
- `app/`：Android TV / 手机应用（VpnService + AndroidLibXrayLite + 原生 TV UI）；
- `desktop/`：Windows 桌面版（Swing UI + 内置 Xray，SOCKS5/HTTP 本地代理，可选系统代理开关，可打成安装包）。

## 构建与测试

```bash
# 获取预编译 Xray Android 库（app/libs/libv2ray.aar，未纳入 git）
bash scripts/fetch-libv2ray.sh

# 仅核心逻辑测试（不需要 Android SDK）
VAPK_CORE_ONLY=1 gradle :core:test

# Android 构建（需要 Android SDK 与 JDK 17）
gradle :app:testDebugUnitTest :app:assembleDebug

# Windows 桌面端（需要 JDK 17；安装包构建见 docs/WINDOWS.md）
gradle :desktop:fatJar
```

GitHub Actions 工作流位于 `.github/workflows/`：
- `android-build.yml`：推送或手动触发运行核心测试、Android 单测并产出 debug APK artifact；
- `release-apk.yml`：推送 `v*` tag 构建签名 release APK 并发布到公开仓库；
- `release-windows.yml`：推送 `v*` tag 或手动触发构建 Windows 安装包并发布到公开仓库。
