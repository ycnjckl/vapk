# Vapk

Android TV / 手机（卓易通）与 Windows 桌面端代理客户端（Xray 核心，Clash 订阅，edgetunnel + gfwlist/geosite，下载速度优先自动选择）。

Android 与 Windows 共用 `core` 核心模块，平台层只负责 UI、存储、运行时与原生探针适配。

## 文档

- [开发指南](docs/DEVELOPMENT.md)
- [贡献说明](CONTRIBUTING.md)
- [架构说明](docs/ARCHITECTURE.md)
- [需求规格](docs/REQUIREMENTS.md)
- [开发计划](docs/DEV_PLAN.md)
- [Windows 桌面版说明](docs/WINDOWS.md)
- [Windows/Android 核心收敛计划](docs/WINDOWS_CORE_ALIGNMENT_PLAN.md)
- [TV 冷启动与稳定性规范](docs/TV_STARTUP_AND_STABILITY.md)
- [第三方组件](docs/THIRD_PARTY.md)
- [项目交接说明](docs/HANDOFF.md)

## 模块

- `core/`：纯 JVM 核心逻辑（解析、去重、规则转换、评分、Xray 配置生成、订阅刷新引擎、归属地/出口检测），可独立单测；
- `app/`：Android TV / 手机应用（VpnService + AndroidLibXrayLite + 原生 TV UI）；
- `desktop/`：Windows 桌面版（Swing UI + 独立 Xray 进程，SOCKS5/HTTP 本地代理，可选系统代理开关，可打成安装包）。

## 构建与测试

```bash
# 获取预编译 Xray Android 库（app/libs/libv2ray.aar，未纳入 git）
bash scripts/fetch-libv2ray.sh

# 仅核心逻辑测试（不需要 Android SDK）
./gradlew :core:test

# Android 单元测试与 debug APK（需要 Android SDK 与 JDK 17）
./gradlew :app:testDebugUnitTest :app:assembleDebug

# Windows 桌面端（需要 JDK 17；安装包构建见 docs/WINDOWS.md）
./gradlew :desktop:compileKotlin :desktop:fatJar
```

> 本机/CI 若没有全局 Gradle，可使用仓库自带的 `./gradlew`（Gradle 8.14.1 wrapper）。

## 代码检索：CodeGraph MCP

项目根已初始化 `.codegraph/`，并在 `opencode.json` 中配置局部 CodeGraph MCP server：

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

新环境可执行 `codegraph init` / `codegraph sync` 建立或更新索引；详见 `docs/DEVELOPMENT.md`。

## GitHub Actions 工作流

位于 `.github/workflows/`：

- `android-build.yml`：推送或手动触发运行核心测试、Android 单测并产出 debug APK artifact；
- `release-apk.yml`：推送 `v*` tag 构建签名 release APK 并发布到公开仓库；
- `release-windows.yml`：推送 `v*` tag 或手动触发构建 Windows 安装包并发布到公开仓库。

公开 Release 只上传安装包，不发布源码。
