# Vapk 开发指南

本文档面向参与 Vapk 开发的工程师与贡献者。需求/范围见 [REQUIREMENTS.md](REQUIREMENTS.md)，架构见 [ARCHITECTURE.md](ARCHITECTURE.md)，调度设计见 [NODE_SCHEDULING_DESIGN.md](NODE_SCHEDULING_DESIGN.md) 与 [RELATIVE_TOP8_SCHEDULING_DESIGN.md](RELATIVE_TOP8_SCHEDULING_DESIGN.md)。

## 1. 项目结构

```text
core/       纯 Kotlin/JVM 共享核心（解析、订阅、评分、规则、Xray 配置、共享探针、增量调度、profile、诊断）
app/        Android TV / 手机客户端（VpnService + AndroidLibXrayLite + 原生 View UI）
desktop/    Windows 桌面客户端（Swing UI + 独立 Xray 进程 + 可选系统代理）
docs/       需求、架构、设计、平台、隐私与第三方组件说明
scripts/    拉取/打包脚本（libv2ray AAR、Xray Windows、安装包暂存目录）
prototype/  Python 早期验证原型
.github/    GitHub Actions 构建/发布工作流
```

模块边界原则：

- **业务逻辑进 `core`**：订阅拉取/合并、节点目录与池维护、评分、共享探针、增量调度 `SchedulerCoordinator`、规则更新、配置生成、网络画像与诊断都在 `core`。
- **平台层只做适配**：
  - Android：`AppRepository` / `NetworkProfileResolver` / `VapkRuntime` / `VapkVpnService` / `AndroidProbeSession` / `BackgroundUpdateManager` / Xray gRPC 客户端
  - Windows：`DesktopStore` / `DesktopNetworkProfile` / `DesktopController` / `DesktopProbeSession` / `XrayProcess` / `WindowsProxyManager`
- 不要在两个平台各自复制刷新、测速或选点逻辑；`RefreshEngine` 仅保留旧测试/兼容用途，新功能接入 `SchedulerCoordinator` + `SchedulerEngine`。

## 2. 环境要求

- JDK 17
- Gradle 8.14.1（推荐使用仓库自带 `./gradlew`）
- Android SDK：platform 35、build-tools 35.0.0（仅 Android 构建需要）
- Python 3（仅 `scripts/fetch-xray-windows.sh` / `scripts/build-windows-stage.sh` 解压资源需要）

### 可选：Docker 构建环境

如果本机没有安装 JDK / Android SDK，可以在 Linux 主机上用 Docker 运行完整验证（将 `/path/to/...` 替换为本机实际路径）：

```bash
docker run --rm --network host \
  -v /path/to/vapk:/work \
  -v /path/to/android-sdk:/sdk \
  -v /path/to/gradle-8.14.1:/gradle \
  -v /path/to/gradle-home:/gradle-home \
  -v /path/to/android-home:/root/.android \
  -v /path/to/xray-linux:/xray-linux:ro \
  -e ANDROID_HOME=/sdk -e ANDROID_SDK_ROOT=/sdk \
  -e VAPK_XRAY_BIN=/xray-linux/xray \
  -e GRADLE_USER_HOME=/gradle-home \
  -w /work eclipse-temurin:17-jdk \
  /gradle/gradle-8.14.1/bin/gradle \
  :core:test :desktop:test :desktop:fatJar :app:testDebugUnitTest :app:assembleDebug \
  --no-daemon --console=plain
```

> 若已有 JDK 17 / Android SDK，可直接把上面的 `gradle` 命令替换为 `./gradlew`。

## 3. 首次准备

```bash
# 拉取 AndroidLibXrayLite AAR（约 63MB，未纳入 git）
bash scripts/fetch-libv2ray.sh

# 下载 Windows Xray 运行文件到 desktop/runtime/（未纳入 git）
bash scripts/fetch-xray-windows.sh
```

## 4. 常用构建与测试命令

```bash
# 核心逻辑单测（不需要 Android SDK；VAPK_XRAY_BIN 可启用真实 Xray 配置校验）
./gradlew :core:test

# 桌面端单测、编译与 fat jar
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar

# Android 单测与 debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 发布产物（需要 release keystore 环境变量）
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

桌面端本地自测（需要真实订阅链接）：

```bash
java -jar desktop/build/libs/vapk-desktop.jar --selftest --sub=https://example.com/sub
```

当前版本：Android `versionName 1.0.47 / versionCode 48`，Windows `DesktopStore.APP_VERSION 1.0.47`；两者需同步递增，tag `v*` 工作流会校验一致。

## 5. 代码检索：CodeGraph MCP（可选）

项目可选使用 CodeGraph MCP 建立本地代码索引；`.codegraph/` 数据库和日志已被 `.gitignore` 忽略。仓库根目录提供了 `opencode.json` 示例配置，可按需使用 `codegraph init` / `codegraph sync` / `codegraph status`。不依赖 CodeGraph 也可以正常开发与构建。

## 6. 配置与数据目录

- Android：应用私有 `filesDir`（`profiles/<subId>/` 下按 profile 保存 `pool_*.json`、`scheduler_*.json`、`catalog.json` 与 tombstone/epoch；诊断位于 `filesDir/diagnostics`）；SharedPreferences 存订阅、偏好、评分与状态键。
- Windows：`%APPDATA%\Vapk`（`settings.properties`、`subscriptions.properties`、`state.properties`、`profiles\<subId>\*`、`diagnostics\`、`probe-results.log`、Xray 日志）；可用 `vapk.dataDir` / `VAPK_DESKTOP_DATA` 覆盖数据目录，`vapk.runtimeDir` / `VAPK_DESKTOP_RUNTIME` 覆盖运行文件目录，`VAPK_NETWORK_PROFILE` 强制指定网络画像（仅测试/排障）。
- 所有网络/测速/调度默认值与旧值迁移统一在 `core/src/main/kotlin/com/vapk/core/config/AppDefaults.kt` 与 `PreferenceMigrations.kt`；不要在平台层另写一份默认 URL 或阈值。

## 7. 修改约定

- 改调度/评分/池维护时先看 [NODE_SCHEDULING_DESIGN.md](NODE_SCHEDULING_DESIGN.md)、[RELATIVE_TOP8_SCHEDULING_DESIGN.md](RELATIVE_TOP8_SCHEDULING_DESIGN.md) 与 [NETWORK_PROFILE_DESIGN.md](NETWORK_PROFILE_DESIGN.md)，把共享策略放 `core/scheduler` 或 `core/scoring` 并补单测。
- 平台层只负责：计时/网络状态采集、存储实现、临时探针核心启动、运行时热切换与 UI；涉及状态写入必须遵守 `ProfileResolution` 与 `subscriptionEpoch/tombstone` 守卫。
- 诊断字段变更必须经过 `DiagnosticsPrivacy` 白名单/脱敏，不记录订阅 URL、token、节点凭据、header、SSID 等敏感信息。
- 提交信息遵循 Conventional Commits：`feat:` / `fix:` / `docs:` / `test:` / `chore:` / `refactor:`。
- 第三方依赖/许可证变化同步更新 [THIRD_PARTY.md](THIRD_PARTY.md) 与仓库根目录 `NOTICE.md`。

## 8. 发布与安全

- 源码在本仓库公开；安装包通过本仓库 GitHub Releases 发布，只上传 APK / Windows 安装包，不发布源码压缩包。
- 禁止提交：`*.apk`、`*.aab`、`app/libs/*.aar`、`desktop/runtime/`、`dist/`、`build/`、`.gradle/`、`.codegraph/`、`.workbuddy/`、签名文件和 keystore。
- 签名密钥只通过 GitHub Secrets 环境变量注入（见 `.github/workflows/`）；release 同时启用 v1+v2+v3 签名（兼容卓易通等安装器）。
- 发布前至少通过 `:core:test`、`:desktop:test`、`:desktop:fatJar`、`:app:testDebugUnitTest`、`:app:assembleDebug`。
- 安全问题请按 [SECURITY.md](../SECURITY.md) 私密报告。

## 9. 常见问题

- **edgetunnel 延迟/测速**：默认延迟地址 `http://cp.cloudflare.com/generate_204`（Worker 会拦截 TLS，不要改回 HTTPS）；测速 URL 必须返回真实响应体，不要用 `speed.cloudflare.com`；默认快速/确认样本由 `SharedProbeSession` 使用 `AppDefaults.ROUTINE_SAMPLE_BYTES`（256KB）、`CONFIRM_SAMPLE_BYTES`（1MiB）与配置的测速 URL。
- **订阅拉取失败**：订阅拉取为直连 IPv4-only、不使用系统代理；与规则下载（必须经本地代理）不同，不要混用配置。
- **Windows 与 Android 行为不一致**：先检查是否漏用了 `core/scheduler/SchedulerCoordinator`、`core/probe/SharedProbeSession`、`core/config/AppDefaults` 或 `core/net/*Service`，不要先改平台层。
- **诊断没有文件**：默认关闭；需在设置中开启“诊断日志”，关闭状态下不创建目录。
- **CodeGraph 索引为空/过期**：在项目根执行 `codegraph sync`；必要时删除 `.codegraph/` 后 `codegraph init`。
