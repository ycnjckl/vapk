# Vapk

Android TV 代理客户端（Xray 核心，Clash 订阅，edgetunnel + gfwlist/geosite，下载速度优先自动选择）。

## 文档

- [需求规格](docs/REQUIREMENTS.md)
- [开发计划](docs/DEV_PLAN.md)
- [架构说明](docs/ARCHITECTURE.md)
- [第三方组件](docs/THIRD_PARTY.md)

## 模块

- `core/`：纯 JVM 核心逻辑（解析、去重、规则转换、评分、Xray 配置生成），可独立单测；
- `app/`：Android TV 应用（VpnService + AndroidLibXrayLite + 原生 TV UI）。

## 构建与测试

```bash
# 获取预编译 Xray Android 库（app/libs/libv2ray.aar，未纳入 git）
bash scripts/fetch-libv2ray.sh

# 仅核心逻辑测试（不需要 Android SDK）
VAPK_CORE_ONLY=1 gradle :core:test

# Android 构建（需要 Android SDK 与 JDK 17）
gradle :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions 工作流位于 `.github/workflows/android-build.yml`，推送或手动触发后会运行核心测试、Android 单测并产出 debug APK artifact。

## 当前状态

MVP 开发中：核心解析/评分/规则/配置生成、TV UI、VpnService 基础接入、后台刷新测速与 balancer 热切换接口已实现基础版本，后续按开发计划补充测试与实机验证。
