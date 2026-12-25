# Vapk 架构说明

版本：0.2（2026-12-25 更新：core 共享刷新引擎与平台适配层）

## 1. 模块划分

```text
core (纯 Kotlin/JVM，Android / Windows 共用)
  model/        ProxyNode, ProxyGroup, RoutingRule, SubscriptionConfig, NodeScoreRecord, 评分模型
  parser/       ClashYamlParser
  subscription/ 订阅拉取、多次刷新、合并去重、历史优选、节点池裁剪、限额保护、失败节点降级
  scoring/      下载速度优先评分、等级、迟滞切换、稳定性评估
  rules/        gfwlist 解析、Clash 规则到 Xray 路由转换、规则资源下载校验
  config/       Xray JSON 配置生成（TUN / SOCKS / 出站 / 路由 / API / balancer）、共享默认值与迁移
  probe/        探针结果模型与探针计算
  refresh/      RefreshEngine + 平台适配接口（存储/运行时/探针会话）
  net/          SOCKS HTTP 客户端、节点 IP 归属地服务、出口地区检测服务
  startup/      冷启动节点规划

app (Android TV / 手机)
  ui/           首页、订阅管理、节点与评分、设置（原生 View + 遥控器焦点）
  data/         订阅、偏好、节点池、评分缓存（SharedPreferences + JSON）
  net/          平台归属地/出口适配、Android 持久化适配
  probe/        Xray 原生 outbound 探测适配（复用 core ProbeResult/RefreshPreferences）
  update/       后台刷新调度、规则更新 Android 适配
  service/      VpnService + AndroidLibXrayLite CoreController + 运行时状态
  xray/         Xray 初始化、原生探针封装、gRPC balancer 热切换客户端

desktop (Windows)
  ui / store    Swing UI、Properties/二进制本地存储适配
  controller    调度与运行时适配，调用 core RefreshEngine
  probe         DesktopProbeSession（临时 Xray 进程 + core SocksHttpClient）
  locations     归属地/出口服务 Properties 缓存与临时 Xray 适配
  proxy/xray    Windows 系统代理、Xray 进程管理
```

### 1.1 共享优先原则

- 需要同时服务 Android 与 Windows 的能力必须优先放在 `core/`，平台层只做适配器。
- Android/Windows 共用的默认配置、URL、迁移规则集中维护在 `core/config/AppDefaults.kt` 与 `PreferenceMigrations.kt`。
- 订阅刷新/测速/稳定性/裁剪/选点/热切换统一由 `core/refresh/RefreshEngine.kt` 编排，平台不再各自维护 `doRefresh`。
- 规则下载校验统一由 `core/rules/RuleAssetUpdater.kt` 处理。
- 失败节点降级统一由 `core/subscription/NodePoolMaintenance.kt` 处理。

## 2. Xray 接入

- 使用 `2dust/AndroidLibXrayLite` 预编译 `libv2ray.aar`（Xray-core 衍生绑定）；
- 通过 `Libv2ray.initCoreEnv(filesDir, deviceId)` 初始化；
- `CoreController.startLoop(configJson, tunFd)` 启动 Xray，`tunFd` 来自 Android `VpnService`；
- 配置生成器生成：
  - `tun` inbound（原生 TUN）；
  - 本地 `socks` inbound（诊断）；
  - 所有候选节点 outbound；
  - `direct` / `block` / `dns-out`；
  - Xray 路由规则；
  - `api.listen=127.0.0.1:10815` 与 `routing.balancers[active]`。
- 初始节点和后续热切换通过 `RoutingService.OverrideBalancerTarget` 完成，客户端实现了一个最小的原始 protobuf gRPC 调用，避免引入 Xray proto 生成代码。

## 2.5 TV 冷启动与后台稳定性模型

- 冷启动：
  - `StartupPlanner` 从缓存选择 `lastGoodNode` / 最高优先级可用节点，并生成快速回退顺序；
  - 连接服务优先使用缓存，不阻塞等待全量测速；缓存均失败时按缓存池顺序快速回退并降级失败节点。
- 后台：
  - 连接后触发 `BackgroundUpdateManager`（Android）/ `DesktopController`（Windows），内部统一调用 `core.refresh.RefreshEngine`；
  - 每轮刷新合并新节点 + 历史优选节点，执行快速筛选、持续测速、稳定性复测；
  - 稳定性只作为标签记录，不改变按综合评分排序的优选池顺序；
  - 自动选择模式下当前节点始终等于持久化优选池第 1 名；刷新后第 1 名变化则热切换；
  - 当前节点失效时按持久化优选池顺序回退，成功后用 `NodePoolMaintenance` 移除失败节点。
- 详细规范见 `docs/TV_STARTUP_AND_STABILITY.md` 与 `docs/WINDOWS_CORE_ALIGNMENT_PLAN.md`。

## 3. 后台更新与切换

1. 用户在连接期间触发刷新 / 定时刷新 / 健康检查失败回退；
2. `RefreshEngine` 并发执行订阅刷新组（默认每轮 1 组，可配置）并合并去重；
3. 合并历史优选节点后执行：
   - 阶段 A：全部节点延迟 + 65KB 快速下载（4 路并行）；
   - 阶段 B：Top 候选持续下载测速（1–3 路，默认 3）；
   - 阶段 C：当前节点和 Top 3 候选稳定性复测（最多 2 路）；
4. `ScoringEngine` 计算综合分和 `AA/AB/AC/BB/BC` 等级；
5. `NodePoolCurator` 裁剪为当前可用的 Top 8 优选池（失败保留旧池，不覆盖）；
6. 自动模式下按优选池第 1 名选择当前节点：
   - Android：已存在节点通过 gRPC `OverrideBalancerTarget` 热切换；新节点通过保留 TUN fd 的 `reloadCoreWithPool` 生效；
   - Windows：通过 `XrayProcess` 重启本地核心切换节点；
7. 定时健康检查失败且非刷新期间，按优选池顺序尝试下一个可用节点，成功后降级失败节点并同步当前池。

## 4. 规则系统

- edgetunnel 模式：直接使用订阅返回的 Clash 规则转换；
- 通用模式：`gfwlist` 代理 + `geosite:cn` / `geoip:cn` / 私网直连 + `MATCH` 代理；
- 连续同目标的域名规则自动批处理，降低 Xray rule 数量；
- gfwlist / geosite / geoip 由 `core.rules.RuleAssetUpdater` 下载、校验后原子替换（gfwlist 解析校验、dat 大小与文件头校验）；
- 下载失败保留原有文件或回落到 APK 内置最小 gfwlist；
- `PROCESS-NAME` 在 Android TUN 场景下不保证按进程名匹配，转换时记录 warning 并跳过。

## 5. 已知限制

- TV 仅 32 位 ARM / 内存有限，后台测速与规则匹配需继续实机验证；
- 播放期间进一步测速节流、分应用代理、备份恢复、局域网配置页等仍在后续计划中；
- Windows 桌面端不使用 Android 的 gRPC 核心热切换，切换节点会短暂重启本地 Xray 进程。
