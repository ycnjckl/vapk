# Contributing to Vapk

感谢你愿意参与 Vapk！本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)，提交贡献即表示你同意以相同许可证发布你的贡献，并确认你拥有相应版权或授权。

## 开发环境

先阅读 `docs/DEVELOPMENT.md`。项目使用：

- Kotlin / JVM 17 + Gradle 8.14.1（`./gradlew`）
- Android SDK 35（仅 Android 模块构建需要）
- 共享 `core/` 模块承载全部平台无关逻辑

首次构建前需准备未纳入 git 的二进制依赖：

```bash
bash scripts/fetch-libv2ray.sh          # app/libs/libv2ray.aar
bash scripts/fetch-xray-windows.sh      # desktop/runtime/（仅 Windows 打包需要）
```

## 工作流程

1. 从 `main` 创建聚焦的分支。
2. 较大改动请先在 `docs/` 或 Issue 中说明设计/计划。
3. 共享逻辑放进 `core/`；Android / Windows 平台层保持薄适配。
4. 为 `core` / 刷新 / 规则 / 存储 / 调度行为补充或更新测试。
5. 提交前运行：

```bash
./gradlew :core:test
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

6. 行为或架构变化同步更新相关文档（`docs/ARCHITECTURE.md`、`docs/WINDOWS.md`、`README.md` 等）。
7. 使用 Conventional Commits 提交，例如 `fix: ...`、`feat: ...`、`docs: ...`、`test: ...`、`refactor: ...`。

## 架构约定

- 不要在 `desktop/` 再写一套刷新/测速/规则更新流水线；扩展 `core/` 并在平台层适配。
- 共享默认值放在 `core/config/AppDefaults.kt`；旧默认值迁移放在 `core/config/PreferenceMigrations.kt`。
- 平台适配层只负责 UI、存储格式、运行时进程 / `VpnService` 与原生探针传输。
- 如果 Android 与 Windows 需要同一个非 UI 功能，先抽取到 `core/` 并补充 core 测试。
- 运行时调度统一走 `SchedulerCoordinator`；`RefreshEngine` 仅用于兼容/旧测试。

## 安全与发布卫生

- 绝不提交 keystore、密码、token、真实订阅链接、节点凭据、`dist/` 产物、APK、AAR、打包的 Xray 二进制或本地 Agent 状态。
- 发布 Release 只上传 APK / Windows 安装包；不要把源码压缩包作为 Release 资产。
- 签名密钥只通过 GitHub Secrets / 环境变量注入。
- 不要复用任何已泄露或硬编码的凭证。
- 诊断相关改动必须经过 `DiagnosticsPrivacy` 白名单/脱敏，不记录订阅 URL、token、节点凭据、header、SSID 等敏感信息。
- 安全问题请按 [SECURITY.md](SECURITY.md) 私密报告。

## 代码风格

- 遵循 `.editorconfig` 与仓库现有 Kotlin 风格。
- 保持改动小而聚焦，避免在同一提交中混入无关格式化/重构。
- 只在行为不明显处添加清晰的中文/英文注释（尤其是 edgetunnel / Xray 相关细节）。
- 第三方依赖或许可证变化需同步更新 `docs/THIRD_PARTY.md` 与 `NOTICE.md`。
