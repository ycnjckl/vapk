# Vapk 项目开发说明（AI Agent / 开发者必读）

## 先读文档

开始任何代码修改前，至少阅读：

1. `docs/DEVELOPMENT.md`：开发环境、构建、测试与代码组织约定
2. `docs/ARCHITECTURE.md`：模块边界与数据流
3. `docs/NODE_SCHEDULING_DESIGN.md` / `docs/NETWORK_PROFILE_DESIGN.md`：增量调度器与多网络画像设计
4. 与当前任务相关的 `docs/REQUIREMENTS.md` / `docs/TV_STARTUP_AND_STABILITY.md`

## CodeGraph MCP（代码检索优先）

本项目已初始化 `.codegraph/` 索引，并在 `opencode.json` 中配置局部 MCP：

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

规则：

- 理解代码、查符号/调用链/影响面时，优先使用 CodeGraph MCP（`codegraph_explore` / `codegraph_search` / `codegraph_callers`），不要把文件探索委托给读文件子代理。
- `.codegraph/` 是本地索引目录，**不要提交数据库文件**（根 `.gitignore` 已忽略）。
- 新克隆仓库或索引损坏时，在项目根执行 `codegraph init` 或 `codegraph sync`；查看状态用 `codegraph status`。
- 编辑后如果工具返回 staleness 提示，以提示里列出的文件为准直接读取最新内容。

## 架构铁律：core-first，不做双线开发

- `core/` 承载与平台无关的业务逻辑：解析、评分、订阅刷新、增量调度器（`SchedulerCoordinator`）、节点池裁剪/目录、多网络画像、规则编译/更新、Xray 配置、共享探针、诊断与归属地/出口检测服务。
- `app/`（Android）与 `desktop/`（Windows）只做平台适配：
  - 存储适配（`AppRepository` / `DesktopStore`）
  - 运行时控制（`VapkVpnService` / `XrayProcess`）
  - 探针传输适配（`AndroidProbeSession` / `DesktopProbeSession`，探测逻辑复用 core `SharedProbeSession`）
  - UI（Android View / Swing）
- 新功能如果两端都需要，先抽到 `core`；不要在 `desktop/` 再复制一份 `BackgroundUpdateManager` 式流水线。
- 共享默认值、迁移规则、探针常量只能放在 `core/config/AppDefaults.kt`、`PreferenceMigrations.kt` 或对应 core 模块中。

## 本地开发环境

需要 JDK 17、Android SDK 35（仅 Android 构建）与 Gradle 8.14.1（仓库自带 `./gradlew`）。首次准备与通用构建命令见 `docs/DEVELOPMENT.md`。

## 提交前必须验证

```bash
./gradlew :core:test
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

- 提交信息遵循 Conventional Commits：`feat:` / `fix:` / `docs:` / `test:` / `chore:` / `refactor:`。
- 不要提交构建产物、`dist/`、`app/libs/*.aar`、`desktop/runtime/`、`.gradle/`、`.codegraph/`、`.workbuddy/`、密钥与签名文件。
- Release 只上传 APK / Windows 安装包，不要上传源码压缩包；不要把构建产物、密钥或本地 Agent 状态提交到仓库。
- 不要复用对话中泄露的 token；凭证只通过环境变量或 GitHub Secrets 注入。
- 安全问题按 `SECURITY.md` 私密报告，不要在公开 Issue 附带真实订阅/节点凭据。

## 文档与记录

- 功能/架构变化同步更新 `docs/ARCHITECTURE.md`、`docs/WINDOWS.md` 或相关专题文档。
- 较大改动在 `.workbuddy/memory/YYYY-MM-DD.md`（本地、不入库）留下简短摘要，必要时更新对应设计文档。
- 计划类工作先写清计划文档，再按阶段实现并更新勾选状态；内部过程文档不要提交到公开仓库。
