# Vapk 开发指南

本文档面向参与 Vapk 开发的工程师与 AI Agent。需求见 `docs/REQUIREMENTS.md`，架构见 `docs/ARCHITECTURE.md`。

## 1. 项目结构

```text
core/      纯 Kotlin/JVM 共享核心（解析、评分、稳定性、刷新引擎、规则、Xray 配置、归属地/出口检测）
app/       Android TV / 手机客户端（VpnService + AndroidLibXrayLite + 原生 View UI）
desktop/   Windows 桌面客户端（Swing UI + 独立 Xray 进程 + 可选系统代理）
docs/      需求、架构、开发计划、平台说明、审核记录
scripts/   拉取/打包脚本（libv2ray AAR、Xray Windows、安装包暂存目录）
prototype/ Python 验证原型
.github/   GitHub Actions 构建/发布工作流
```

模块边界原则：

- **业务逻辑进 `core`**：Android 与 Windows 共用同一套订阅刷新、评分、稳定性、节点池裁剪、规则更新和配置生成逻辑。
- **平台层只做适配**：
  - Android：`AppRepository` / `VapkRuntime` / `VapkVpnService` / `NodeProbe`
  - Windows：`DesktopStore` / `DesktopRuntime` / `DesktopController` / `DesktopProbeSession` / `XrayProcess`
- 不要在两个平台各自复制一套 `doRefresh` 或探针结果模型。

## 2. 环境要求

- JDK 17
- Gradle 8.14.1（推荐使用仓库自带 `./gradlew`）
- Android SDK：platform 35、build-tools 35.0.0（仅 Android 构建需要）
- Python 3（仅 `scripts/fetch-xray-windows.sh` / `scripts/build-windows-stage.sh` 解压资源需要）

### 本机 Docker 构建环境（已有缓存）

```text
镜像：eclipse-temurin:17-jdk
Android SDK：/home/user/android-build/sdk
Gradle：/home/user/android-build/gradle/gradle-8.14.1/bin/gradle
缓存：/home/user/.gradle-vapk
Xray 校验二进制：/home/user/android-build/xray-linux/xray
```

示例（以 Docker 执行完整验证）：

```bash
docker run --rm --network host \
  -v /home/user/vapk:/work \
  -v /home/user/android-build/sdk:/sdk \
  -v /home/user/android-build/gradle:/gradle \
  -v /home/user/.gradle-vapk:/gradle-home \
  -v /home/user/android-build/android-home:/root/.android \
  -v /home/user/android-build/xray-linux:/xray-linux:ro \
  -e ANDROID_HOME=/sdk -e ANDROID_SDK_ROOT=/sdk \
  -e VAPK_XRAY_BIN=/xray-linux/xray \
  -e GRADLE_USER_HOME=/gradle-home \
  -w /work eclipse-temurin:17-jdk \
  /gradle/gradle-8.14.1/bin/gradle \
  :core:test :desktop:fatJar :app:testDebugUnitTest :app:assembleDebug \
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
# 核心逻辑单测（不需要 Android SDK）
./gradlew :core:test

# 桌面端编译与 fat jar
./gradlew :desktop:compileKotlin :desktop:fatJar

# Android 单测与 debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug

# 发布产物（需要 release keystore 环境变量）
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

桌面端本地自测（需要真实订阅链接）：

```bash
java -jar desktop/build/libs/vapk-desktop.jar --selftest --sub=https://example.com/sub
```

## 5. 代码检索：CodeGraph MCP

项目根目录已初始化 `.codegraph/`，并生成局部 `opencode.json`：

```json
{
  "mcp": {
    "servers": {
      "codegraph": {
        "type": "local",
        "command": ["codegraph", "serve", "--mcp"]
      }
    }
  }
}
```

- 查符号/调用链/架构时，优先用 CodeGraph（`codegraph_explore` 等 MCP 工具）。
- 手工维护时可用 CLI：
  - `codegraph init`：创建 `.codegraph/` 并建索引
  - `codegraph sync`：增量同步
  - `codegraph status`：查看索引状态
- `.codegraph/` 内的数据库和日志为本地文件，已被 `.gitignore` 忽略。

## 6. 配置与数据目录

- Android：应用私有 `filesDir`（订阅池、评分、规则文件）；SharedPreferences 存配置。
- Windows：`%APPDATA%\Vapk`（`settings.properties`、`subscriptions.properties`、`state.properties`、`pool_*.bin`、`scores_*.bin`、`ip-geo.properties`、`exit-geo.properties`、Xray 日志）。
- 所有网络/测速默认值统一在 `core/src/main/kotlin/com/vapk/core/config/AppDefaults.kt`，旧默认值迁移在 `PreferenceMigrations.kt`；不要在平台层另写一份默认 URL。

## 7. 发布与安全

- 公开下载仓库：`ycnjckl/vapk-releases`，只允许上传 APK / Windows 安装包；**禁止上传源码或源码压缩包**。
- 源码仓库保持私有；Release 页面显示 GitHub 自动生成的 “Source code” 入口无法关闭，但不得把应用源码放入公开仓库。
- 禁止提交：`*.apk`、`*.aab`、`*.jar`、`app/libs/*.aar`、`desktop/runtime/`、`dist/`、`build/`、`.gradle/`、`.codegraph/`、`.workbuddy/`、签名文件和 keystore。
- 签名密钥只通过 GitHub Secrets 环境变量注入（见 README 与 workflows）。
- 发布前至少通过 `:core:test`、`:desktop:fatJar`、`:app:testDebugUnitTest`、`:app:assembleDebug`。

## 8. 常见问题

- **edgetunnel 延迟探测超时**：默认延迟地址是 `http://cp.cloudflare.com/generate_204`，不要改回 HTTPS；edgetunnel Worker 会拦截 TLS 请求。
- **测速不可用**：快速筛选用 `AppDefaults.QUICK_SPEED_URL`，持续测速用 `AppDefaults.SPEED_TEST_URL`；不要用 `speed.cloudflare.com`（无响应体）。
- **Windows 与 Android 行为不一致**：先检查是否漏用了 `core/refresh/RefreshEngine`、`core/config/AppDefaults` 或 `core/net/*Service`，不要先改平台层。
- **CodeGraph 索引为空/过期**：在项目根执行 `codegraph sync`；必要时删除 `.codegraph/` 后 `codegraph init`。
