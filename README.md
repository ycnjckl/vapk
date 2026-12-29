# Vapk

Android TV / Android 手机（含卓易通兼容层）与 Windows 桌面端代理客户端。

- 基于 **Xray** 核心，支持 **Clash YAML** 订阅（VLESS / Shadowsocks 等常见节点）
- 智能分流：`gfwlist + geosite/geoip`、订阅自带规则、全部走代理三种模式
- 速度优先的自动选点：后台低打扰巡检、两阶段测速、稳定性与迟滞保护后热切换
- Android 与 Windows 共用纯 Kotlin/JVM `core` 核心模块，平台层只做薄适配

当前版本：**1.0.47**（Android `versionCode 48`，Windows `1.0.47`）

[English README](README.en.md)

> **许可说明**：本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)。这是基于 MIT 的 **source-available** 许可（非 OSI 开源定义），明确排除 Anthropic 及其关联方/系统使用本项目。详见 [许可证说明](#许可证)。

## 目录

- [功能特性](#功能特性)
- [下载安装](#下载安装)
- [快速开始](#快速开始)
- [自动选点与调度](#自动选点与调度)
- [隐私与安全](#隐私与安全)
- [项目结构](#项目结构)
- [从源码构建](#从源码构建)
- [文档](#文档)
- [贡献与反馈](#贡献与反馈)
- [许可证](#许可证)
- [免责声明](#免责声明)

## 功能特性

### 代理与协议

- 多订阅管理：添加/编辑/删除、启用/禁用、切换当前订阅；支持刷新次数、规则模式、限额标记、每日测速预算、User-Agent、下载通道等配置。
- 协议支持：**VLESS**（WS/TLS、TCP/TLS、Reality、Vision）与 **Shadowsocks**。
- 订阅拉取直连、IPv4-only，不使用系统代理；规则资产（gfwlist / geosite / geoip）下载校验后原子替换，失败保留旧文件与内置回退。

### 分流规则

- **智能分流（默认）**：`gfwlist` 代理 + `geosite:cn` / `geoip:cn` / 私网直连 + `MATCH` 代理。
- **使用订阅自带规则**：转换 Clash 规则（`DOMAIN` / `DOMAIN-SUFFIX` / `DOMAIN-KEYWORD` / `IP-CIDR` / `IP-CIDR6` / `GEOIP` / `GEOSITE` / `MATCH`）。
- **全部走代理**：仅保留必要本地直连规则。
- Android：原生 `VpnService` + TUN 全局代理，FakeDNS + 国内直连 DNS，屏蔽 UDP/443 强制 QUIC 回落 TCP。
- Windows：本地 SOCKS5（默认 `127.0.0.1:12808`）与 HTTP（默认 `127.0.0.1:12809`）代理，可选系统代理开关，默认关闭。

### 自动选点与稳定性

- **速度优先评分**：以真实下载速度为主、延迟为门槛与修正；每个候选保留多槽位历史样本并做中位数/成功率/时间稳定性聚合。
- **增量调度**：稳态每 5 分钟只测一个非当前节点（256KB ROUTINE，必要时同槽 1MiB CONFIRM），不打扰当前连接；保留 8 节点优选池，active 置顶。
- **迟滞与保护**：候选需确认并满足分数差/速度倍率/时间稳定性/驻留/冷却门槛才热切换；被延迟的已确认候选会到期自动复评。
- **冷启动快路径**：优先使用当前网络缓存直接连接；无缓存时延迟筛选 + 小样本测速，首个可用节点先连上，再后台继续选优。
- **多网络画像**：按本地网络指纹（接口/子网/网关，不含 DNS 与定位/SSID）独立保存每个网络的优选池、评分与调度状态；订阅级节点目录长期保留。
- **健康检查与有序回退**：连续两次健康失败才触发有序池回退；切换后校验，失败自动回滚。
- **相对 Top 8 调度**与当前节点 active 自动校准（当前默认且唯一的调度策略），详见 [相对 Top 8 调度实现说明](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md)。

### 流量与环境感知

- 限额订阅支持每日测速预算，按请求实际字节 + 开销记账。
- 计量网络自动降频（REDUCE），漫游网络暂停常规探测（PAUSE_PROBES）。
- 网络变化/断网/未验证时取消在途探测并暂停调度，不折叠写入默认网络画像。

### 诊断

- 默认关闭，不创建目录、不写事件、不联网上报。
- 开启后仅在本机写入脱敏 JSONL（4MiB 分片、20MiB 总量、保留 7 天），不记录订阅 URL、token、UUID、密码、私钥、header、SSID 等敏感字段。
- 支持 15 分钟显式深度诊断窗口与脱敏 ZIP 导出，可一键清除。

## 下载安装

安装包通过本仓库 GitHub Releases 发布：<https://github.com/ycnjckl/vapk/releases>

| 平台 | 产物 | 说明 |
| --- | --- | --- |
| Android TV / 手机 | `Vapk-<版本>-*.apk` | `minSdk 24`（Android 7.0+），包含 `armeabi-v7a` 与 `arm64-v8a`；同时启用 v1+v2+v3 签名以兼容卓易通等安装器 |
| Windows x64 | `Vapk-Setup-<版本>-win64.exe` | 安装包内置 Temurin 17 JRE、Xray 内核与规则资源，默认安装到 `%LOCALAPPDATA%\Programs\Vapk` |

发布资产只包含安装包，不包含源码压缩包；源码即本仓库。

## 快速开始

### Android TV / 手机

1. 安装 APK 并打开 Vapk。
2. 在“订阅管理”添加 Clash 订阅链接（默认“智能分流”即可）。
3. 返回首页点击“连接”；首次无缓存会自动拉取订阅、筛选节点并连接可用节点，随后在后台继续选优。
4. 设置中可开启“开机自启 / 打开自动连接 / 自动选择”，并查看当前节点、评分、出口地区与调度状态。

### Windows 桌面版

1. 运行 `Vapk-Setup-<版本>-win64.exe` 完成安装（无需管理员权限）。
2. 在“订阅管理”添加订阅链接，选择规则模式。
3. 将需要代理的软件/插件指向：
   - SOCKS5：`127.0.0.1:12808`
   - HTTP：`127.0.0.1:12809`
4. 仅当需要跟随系统代理时，在首页打开“设为 Windows 系统代理”。关闭窗口默认最小化到托盘。

## 自动选点与调度

连接后由共享的 `SchedulerCoordinator` 在后台运行：

1. **拉取**：按刷新间隔（默认 60 分钟，最小 30 分钟）拉取一组订阅并合并进订阅级 `NodeCatalog`；失败按 1/5/15 分钟退避。
2. **筛选**：HTTP 204 延迟筛选过滤明显不可达节点，通过者进入待测队列。
3. **单槽探测**：稳态单飞，每次只测一个非当前节点；ROUTINE 256KB，满足条件时同槽追加 CONFIRM 1MiB。
4. **决策与切换**：连续样本聚合与稳定性判定通过后热切换，切换后做健康校验，失败回滚；默认开启 8 节点优选池与隔离恢复机制。
5. **冷启动**：无可用缓存时走 Bootstrap，快速找到可连接节点，再进入 WARMUP 加速复测。

详细设计与默认参数以代码 `core/src/main/kotlin/com/vapk/core/config/AppDefaults.kt` 与以下文档为准：

- [自适应节点巡检与调度设计](docs/NODE_SCHEDULING_DESIGN.md)
- [相对 Top 8 调度实现说明](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md)
- [多网络画像与节点目录设计](docs/NETWORK_PROFILE_DESIGN.md)
- [TV 冷启动与后台调度规范](docs/TV_STARTUP_AND_STABILITY.md)

## 隐私与安全

- **无账号、无遥测、无广告**，不向项目作者或第三方上报使用数据。
- 订阅、节点、评分、调度快照、诊断日志均只保存在本机应用数据目录。
- 节点归属地查询会直接访问公开 IP 查询服务；出口地区检测经临时代理查询；测速会访问配置的延迟/下载 URL。
- 诊断默认关闭；开启后写入本地脱敏 JSONL，并支持导出与清除。
- 详细数据流见 [隐私说明](docs/PRIVACY.md)。

## 项目结构

```text
core/       纯 Kotlin/JVM 共享核心：订阅解析/合并、节点目录与池维护、评分、共享探针、
            增量调度器、多网络画像、规则编译/更新、Xray 配置、诊断与脱敏
app/        Android TV / 手机客户端：VpnService + AndroidLibXrayLite + 原生 View UI
desktop/    Windows 桌面端：Swing UI + 独立 Xray 进程 + 可选系统代理
docs/       需求、架构、调度设计、平台说明、隐私与第三方组件说明
scripts/    拉取/打包脚本（Android AAR、Windows Xray/JRE、安装包暂存）
prototype/  Python 早期验证原型
.github/    GitHub Actions 构建与发布工作流
```

## 从源码构建

环境要求：JDK 17、Gradle（推荐使用仓库自带 `./gradlew`，Gradle 8.14.1）、Android SDK 35（仅 Android 构建需要）、Python 3（仅下载/解压 Windows 资源脚本需要）。

```bash
# 1. 获取 Android 预编译依赖（app/libs/libv2ray.aar，未纳入 git）
bash scripts/fetch-libv2ray.sh

# 2. 仅核心逻辑测试（不需要 Android SDK）
./gradlew :core:test

# 3. 桌面端测试、编译与 fat jar
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar

# 4. Android 单元测试与 debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Windows 安装包构建、数据目录与排障参数见 [Windows 说明](docs/WINDOWS.md) 与 [开发指南](docs/DEVELOPMENT.md)。

## 文档

- [开发指南](docs/DEVELOPMENT.md)
- [架构说明](docs/ARCHITECTURE.md)
- [需求与当前功能范围](docs/REQUIREMENTS.md)
- [自适应节点巡检与调度设计](docs/NODE_SCHEDULING_DESIGN.md)
- [相对 Top 8 调度实现说明](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md)
- [多网络画像与节点目录设计](docs/NETWORK_PROFILE_DESIGN.md)
- [TV 冷启动与后台调度规范](docs/TV_STARTUP_AND_STABILITY.md)
- [Windows 桌面版说明](docs/WINDOWS.md)
- [隐私说明](docs/PRIVACY.md)
- [第三方组件与许可证](docs/THIRD_PARTY.md)
- [贡献说明](CONTRIBUTING.md)
- [安全策略](SECURITY.md)

## 贡献与反馈

欢迎提交 Issue 与 Pull Request。开始前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)；提交前至少通过：

```bash
./gradlew :core:test
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## 许可证

- 本项目源码采用 **[MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)**（`LicenseRef-MITNC-1.0`）。
- 它是基于 MIT 的 **source-available** 许可，不是 OSI 定义的开源许可证：除被排除方（Anthropic, PBC 及其关联方/代理人/系统）外，其他主体可自由使用、修改、分发、商用与再许可，但衍生分发须保留同样的 Anthropic 排除条款。
- 第三方组件遵循各自许可证：AndroidLibXrayLite（LGPL-3.0）、Xray-core（MPL-2.0）、SnakeYAML（Apache-2.0）、OkHttp/gRPC（Apache-2.0）、Temurin（GPLv2 + Classpath Exception）等，详见 [NOTICE.md](NOTICE.md) 与 [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md)。

## 免责声明

本项目仅供学习、研究与个人合法使用。请遵守所在国家/地区的法律法规及网络服务条款，不得用于任何违法用途。软件按“现状”提供，不提供任何明示或暗示担保；使用风险由使用者自行承担。
