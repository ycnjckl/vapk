# Vapk 架构说明

版本：1.0（2026-12-29，对齐当前 2.0.9 代码）

## 1. 模块划分

```text
core (纯 Kotlin/JVM，Android / Windows 共用)
  model/        ProxyNode / ProxyGroup / RoutingRule / SubscriptionConfig / CandidatePool / NodeScoreRecord / 评分模型
  parser/       ClashYamlParser
  subscription/ 订阅拉取（直连 IPv4-only）、多组刷新合并、去重、NodeCatalog、NodePoolCurator、NodePoolMaintenance
  profile/      NetworkProfile ID/子网工具、ProfileResolution、ProfileRetention（每订阅最多 12 个 profile LRU）、
                ProfileRefreshCooldown
  scoring/      下载速度优先评分、等级、迟滞切换（NodeSelector）、稳定性评估（旧 RefreshEngine 使用）
  rules/        gfwlist 解析、DirectDomainRules 直连域名解析、Clash 规则到 Xray 路由转换、RuleAssetUpdater 下载校验与原子替换
  config/       Xray JSON 配置生成（Android TUN/SOCKS/FakeDNS/API、Windows HTTP/SOCKS、探针池）、
                AppDefaults、PreferenceMigrations、SimpleJson、XudpKey
  probe/        SharedProbeSession、ProbeCalculator、CancellationSignal、ProbeCoreMutex、LocalProbePorts、
                ProbeDiagnostic、ProbeResult
  refresh/      RefreshStore / RefreshRuntime / ProbeSession 平台边界；RefreshEngine 仅保留兼容与测试用途
  scheduler/    SchedulerCoordinator（当前唯一运行时调度入口）、SchedulerEngine、IncrementalSwitchPolicy、
                SchedulerSnapshot/Codec、FileSchedulerStateStore、Diagnostics/FileWriter/Exporter
  net/          SocksHttpClient（含 IPv4-only 直连）、IpLocationService、ExitRegionService
  startup/      StartupPlanner（冷启动缓存选点）

app (Android TV / 手机)
  ui/           首页、订阅管理、节点与评分、设置（原生 View + 遥控器焦点）
  data/         订阅/偏好/节点池/评分/调度快照/catalog 存储（SharedPreferences + JSON）
  net/          Android 网络画像解析、归属地/出口服务适配
  probe/        AndroidProbeSession（临时 Libv2ray SOCKS 池，委托 core SharedProbeSession）
  update/       调度线程、周期 tick、诊断开关、规则更新 Android 适配
  service/      VapkRuntime、VpnService + Libv2ray CoreController、周期健康检查、有序池 failover
  xray/         Xray 初始化/资源、gRPC balancer 热切换客户端、ActivePathChecker

desktop (Windows)
  Main / Ui     Swing UI
  DesktopStore  Properties/二进制本地存储、profile/catalog/调度快照/诊断适配
  DesktopController  connect/tick/周期健康检查/有序池 failover/手动切换/系统代理/诊断与规则更新
  DesktopProbeSession / ProbeService  临时 Xray 进程 + 日志（探测委托 core SharedProbeSession）
  DesktopNetworkProfile / DesktopLocationServices  网络画像与归属地/出口适配
  WindowsProxyManager / XrayProcess  系统代理开关与 Xray 进程管理
```

### 1.1 core-first 约束

- 两端共用的业务逻辑必须放在 `core/`，平台层只做存储、计时/网络状态、探针核心宿主、运行时切换与 UI。
- 当前运行时刷新/采样/切换由 `core/scheduler/SchedulerCoordinator.kt` 统一驱动；`RefreshEngine` 仅供旧测试/兼容调用，不再是平台主路径。
- 节点测速统一由 `SharedProbeSession` + `ProbeCalculator` 完成；Android/Windows 只负责启动临时 Xray/Libv2ray 核心并提供每节点本地 SOCKS 端口。
- 节点页/首页指标分类统一由 `core/scheduler/NodeDisplayClassifier`（`NodeDisplayItem` / `NodeDisplayCatalog`）生成；Android 与 Windows 共享同一分类器与 UI 指标口径（排名速度/样本数/时间、最近决策样本、当前基准 `activeRef`、绝对评分参考、样本类型/字节/时间），平台层不自行拼接字段。
- 默认值、迁移规则、调度参数集中在 `core/config/AppDefaults.kt` 与 `PreferenceMigrations.kt`。
- 规则下载校验由 `core/rules/RuleAssetUpdater.kt` 统一处理；节点池失败降级由 `NodePoolMaintenance` 处理；订阅长期目录由 `NodeCatalog` 处理。
- 诊断 schema、脱敏、文件写入与导出均在 `core/scheduler/`；平台只提供目录、版本与设备元数据。

## 2. 当前调度与刷新流程

### 2.1 启动与连接

- Android 启动/连接：`VapkVpnService` 解析当前 `ProfileResolution`；优先加载当前 profile 自有 `pool`，否则用 `loadSeedSnapshot`（其他 profile / legacy / catalog）作为临时桥接，`StartupPlanner` 按手动锁 → lastGood → 缓存评分选择首节点；启动健康检查失败时按持久化优选池顺序快速回退并降级失败节点。
- Windows 启动/连接：`DesktopController.connectNow` 同样按 profile 缓存/seed + 持久化顺序回退；种子池只作桥接，新 profile 仍会安排自有刷新（带 5 分钟 per-profile 冷却）。
- 连接后两端进入周期循环：Android 连接服务每 1 分钟 tick（另注册 validated 非 VPN 网络回调），Windows 每 1 分钟周期任务；同时触发 `maybeRefreshIfStale` 与健康检查。

### 2.2 稳态增量调度

详细策略见 `docs/NODE_SCHEDULING_DESIGN.md`，概要：

1. 拉取：当到达配置刷新间隔（默认 60 分钟，最小 30 分钟）或手动刷新时，拉取 1 组订阅并合并进订阅级 `NodeCatalog`（fresh-first，保护 active/manual/lastGood，容量 400）；拉取失败按 1/5/15 分钟退避。
2. 筛选：对候选做 HTTP 204 延迟筛选（`probeLatency`，4 并发、8s 时间预算，阈值 max(3s, 3×中位数)）；通过者进入 `screenedPending`（最多 24）与待测队列 `admittedKeys`（最多 10，新节点优先）。
3. 槽位：稳态每次 tick 最多启动一个非当前节点槽位（5 分钟 + ±15s 抖动；WARMUP 前 4 槽 2 分钟；计量网络降为 15 分钟），单飞并受全局 `ProbeCoreMutex` 约束；当前节点不参与常规下载测速。
4. 两阶段样本：先 ROUTINE 256KB（15s，超时/网络错误重试一次 8s），若满足触发条件则同槽追加 CONFIRM 1MiB（20s 不重试）；下载速度统一按 bodyDuration 计算（`ProbeCalculator`）。
5. 评分与切换：`SchedulerEngine`/`IncrementalSwitchPolicy` 维护最近 3 条有效样本、最近 5 次尝试、中位数、成功率、时间稳定性、低分/失败 streak、隔离、切换冷却与驻留；候选需 CONFIRM eligible、超过当前节点 effective score + 5 分（或速度 ≥1.2× 等分支）且不在驻留/冷却期才热切换；驻留/冷却拒绝的已确认候选会保留 `retestAfterMs`，到期优先复评。
6. 池维护：每次槽位提交后 `buildPool` 生成最多 8 个节点的池：active 固定排首，其余按 eligible/score/stable/速度/时间排序；隔离节点移出活跃池但保留 catalog/候选状态。切换成功先落盘新池/评分再请求平台切换，失败回滚池与 active。
7. 手动路径：
   - 手动刷新（`manualRefresh`）：保留新拉取节点在筛选与队列中的优先权，单节点订阅可回测 active；
   - 全量刷新（`manualFullRefresh`）：拉取一次后对「新节点 + 现有优选池（含隔离可恢复）+ active/manual/lastGood」逐节点 ROUTINE 测速，不清空原池/队列，完成后恢复滚动调度；
   - 点击节点立即切换：取消在途槽位、校验新路径，失败回滚并记录 `selectionVersion`。

### 2.3 冷启动与首次连接

- 无可用缓存或未连接时走 Bootstrap：拉取订阅 → 延迟筛选 → 最多 4 个候选、并发 2（已连接/计量/单节点时降为 1）的 ROUTINE 测速波次；首个完整样本 ≥1.0 Mbps 即停止剩余并发并选中（未连接时）；≥1.0 Mbps 但 <2.0 Mbps 的样本标记 `provisional`，不参与普通最佳 eligible 竞争。
- 首个可用节点写入 pool/scores/lastGood 并触发平台连接/切换，随后进入 WARMUP（4 槽加速复测）；未连接时点击“连接”会进入等待并在找到节点后自动连接。
- 详情见 `docs/TV_STARTUP_AND_STABILITY.md`。

### 2.4 健康检查与有序池回退

- 连接状态下周期检查本地代理健康（Android 3s，Windows 5s），连续 2 次失败才触发回退，单次失败仅 `retry_pending`；刷新/测速进行中不执行健康回退，避免测速负载误判。
- 回退按当前 profile 持久化优选池顺序切换下一个可用节点，成功后降级/移出失败节点并调用 `SchedulerCoordinator.recordHealthFailover` 隔离旧 active、重排池；若回退到较弱节点，`enqueueBestChallenger` 会把明显更优的已确认候选插回队列优先复测确认。
- 健康回退不要求 CONFIRM；候选自动替换必须走 CONFIRM 与迟滞策略。

### 2.5 网络画像、预算与环境门控

- Android 使用 transport + 接口 + IPv4/IPv6 子网 + 默认网关（过滤 VPN/tun/ppp/wg，不使用 DNS）；Windows 使用接口 + MAC + 子网 + 默认网关（`route print -4` / `ip route`，支持 `VAPK_NETWORK_PROFILE` 覆盖）。
- `ProfileResolution` 区分 `Resolved / NoNetwork / Failed`，无网络或解析失败不会折叠成默认 profile 写状态；网络变化/已验证状态丢失会取消在途槽位并暂停调度。
- 订阅级日测速预算只对 `quotaLimited=true` 的订阅强制生效；预算按请求逐次记账（实际字节 + 每请求 4096B 开销，含重定向/重试/204），跨日使用单调时钟 + 墙钟 + 本地日键防时钟跳变。
- 计量网络默认 `METERED_MODE=REDUCE`（槽间隔 15 分钟），漫游默认 `ROAMING_MODE=PAUSE_PROBES`（暂停常规探测）；Bootstrap 在计量/漫游下默认允许（受预算约束），DEEP 默认拒绝。
- 配置指纹（延迟/测速 URL、样本大小等）变化递增 `configVersion/profileGeneration`，清空旧速度样本并重测；订阅 URL 变更通过 `subscriptionEpoch` 丢弃旧拉取结果；删除订阅写 tombstone，阻止迟到写回重建数据。

### 2.6 UI 指标口径与 active 状态发布

- **共享分类器**：`NodeDisplayClassifier` 是 Android/Windows 唯一的节点展示分类逻辑；`NodeDisplayItem` 显式区分 `rankingSpeedMbps/rankingSampleCount/rankingUpdatedAtMs`（TTL 内有效 ROUTINE 中位数/数量/最新时间）、`lastDecision*`（最近决策样本 label/speed/latency/score/kind/bytes/time/stale）与 `activeRef*`（当前基准速度/测量时间/来源）。完整口径见 `docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md` §8.1。
- **同源延迟**：标题行的 label/speed/score 与延迟同源于最近决策样本；动态 `latencyMs` 不得取 `routineMedianLatencyMs` 跨样本拼接。`routineMedianLatencyMs` 仅作为独立参考字段暴露。旧 `NodeScoreRecord` 无样本类型，hydrate 时 `lastDecisionKind=null` 并显示为“历史记录”，不伪标 `ROUTINE`。
- **active 指标原子发布**：调度器通过 `RefreshRuntime.updateActiveMetrics(profileId, record, rankingSpeedMbps, rankingSampleCount, activeRefSpeedMbps, activeRefMeasuredAtMs, activeRefSource)` 将 active 节点的评分记录、调度排名与 `activeRef` 一次发布到平台运行时（Android `RuntimeState`/`VapkRuntime`、Windows `DesktopState`/`DesktopController`）；切换、回退、手动选点、bootstrap、全量刷新与 active 校准后均走该路径，避免首页沿用上一节点的速度/分数。默认实现回退 `updateActiveScore` 兼容测试 fake。`activeRef` 由校准、手动全量刷新对 active 的 ROUTINE、CONFIRM 命中 active、切换/bootstrap 等路径更新，不等同于 `lastDecision*`。
- **跨端数据差异**：Android 与 Windows 各自在各自计划/手动时机拉取订阅，订阅返回的端点可能轮换，因此两端候选集合与端点可能不同（即便使用同一订阅）；跨端对比需核对节点 `server:port` 与测速时间，而不是仅比较节点名称。两端 UI 均提示该差异。

## 3. 存储与数据布局

### Android（`AppRepository`）

```text
filesDir/profiles/<subId>/pool_<profileId>.json
filesDir/profiles/<subId>/scheduler_<profileId>.json     # SchedulerSnapshot（原子写）
filesDir/profiles/<subId>/catalog.json                   # NodeCatalogSnapshot
filesDir/profiles/<subId>/...                            # tombstones/、epoch 由 FileSchedulerStateStore 管理
filesDir/diagnostics/...                                 # 诊断 JSONL（开启后）
SharedPreferences:
  scores_<subId>_<profileId>, last_update_<subId>_<profileId>,
  manual_node_<subId>, auto_node_<subId>, last_good_<subId>,
  test_date/test_bytes_<subId>, subscriptions/preferences 等
legacy（只读 seed 兼容）: pool_<subId>.json + 旧 prefs 键
```

### Windows（`DesktopStore`）

```text
%APPDATA%\Vapk（可用 vapk.dataDir / VAPK_DESKTOP_DATA 覆盖）
settings.properties / subscriptions.properties / state.properties
profiles\<subId>\pool_<profileId>.bin
profiles\<subId>\scores_<profileId>.bin
profiles\<subId>\catalog.bin
profiles\<subId>\scheduler_<profileId>.json
diagnostics\...（开启后）
probe-results.log / probe-xray.log / xray-run.log（排障日志）
```

## 4. 规则系统与 Xray 配置

- 订阅规则模式：
  - `GFWLIST_GEOSITE`：私网直连 + 自定义直连域名 + gfwlist 代理（含例外直连）+ geosite:cn / geoip:cn 直连 + MATCH 代理；
  - `EDGETUNNEL_BUILTIN` + `preserveProviderRules=true`：自定义直连域名优先，其后转换订阅自带 Clash 规则；
  - `CUSTOM` + `preserveProviderRules=false`：自定义直连域名优先，其余走代理（保留必要本地直连）。
- 自定义直连域名/后缀（`directDomains`）与直连 DNS（`directDnsServer`，默认 `223.5.5.5`）：`core/rules/DirectDomainRules` 统一解析校验；路由层优先直连，Android FakeDNS 下同时生成独立 `vapk-direct-dns` DNS 组（`domains` 命中自定义直连域名，不加 `geoip:cn` 期望过滤以兼容私网地址）并让该 DNS 查询直连；Windows 无 FakeDNS 时同样为该组配置直连 DNS 与路由。详见 [DIRECT_DOMAIN_DESIGN.md](DIRECT_DOMAIN_DESIGN.md)。
- 规则编译支持连续域名批处理、`DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD/IP-CIDR/IP-CIDR6/GEOIP/GEOSITE/MATCH`，`PROCESS-NAME` 在 TUN 下降级并告警。
- gfwlist / geosite / geoip 由 `RuleAssetUpdater` 通过当前本地 SOCKS 代理下载（未连接时 Android 明确提示先连接），临时文件 + 大小/文件头校验后原子替换；失败保留旧文件或内置回退。
- 订阅拉取完全直连、IPv4-only、不读取系统代理；节点归属地查询直连按 IP 查 API；出口地区检测通过临时 Xray/每节点本地 SOCKS 端口查询真实出口。
- Android 配置：原生 TUN + 本地 SOCKS(10808) + 各节点 outbound + direct/block/dns-out + `active` balancer + gRPC API(10815)；默认启用 FakeDNS（198.18.0.0/15）+ 国内 DNS 223.5.5.5，配置自定义直连域名时额外加入 `vapk-direct-dns` 真实解析组；block UDP/443 强制 QUIC 回落 TCP。
- Android 应用级 VPN 路由（局域网服务）：全量 TUN 下所有被 VPN 覆盖的 App 其局域网入站应答都会被策略路由送回 tun0，且监听地址可能绑定到 tun 地址，因此投屏接收（DLNA/AirPlay/Cast+）、文件共享（FTP/SMB）、本地遥控/HTTP 服务等普通 App 在 VPN 开启时不可达。`AppPreferences.vpnAppMode` 提供两种模式，由 `VapkVpnService.applyVpnAppSelection()` 在 `establish()` 前应用：
  - `ALL_APPS_EXCEPT_BYPASS`（默认）：所有 App 走 VPN，仅 `vpnBypassPackages`（`VpnBypassRules` 校验、默认推荐 `com.dangbei.screencast` / `com.tv.filemanager.os` / `app.orchard.tv`）加自身包逐个 `addDisallowedApplication`；被排除 App 的监听与应答回到物理网卡，其互联网流量也直接走底层网络。
  - `ONLY_SELECTED`（高级）：仅 `vpnProxyPackages` 逐个 `addAllowedApplication` 走 VPN，其余 App（含其局域网服务）直连；列表为空或没有已安装的有效应用时连接报错，自身包永不加入允许列表。
  - 设置页高级选项“VPN 应用范围”切换模式并显示当前列表数量；`VpnAppPickerActivity` 按模式复用应用选择页（列出可启动或已选且 uid>=10000 的应用；共享系统 UID 的 uid 1000 等应用不可选；`ONLY_SELECTED` 提供全选/清空），保存后重连生效。
- 候选裁剪与节点页性能：非 CandidateScope 的历史候选在 tick/fetch/bootstrap/全量刷新后裁剪，仅保留最近测过的至多 `AppDefaults.HISTORICAL_CANDIDATES_MAX = 100` 条（未测且出域的旧候选直接丢弃），避免订阅端点轮换导致 `snapshot.candidates` 无限增长；Android `NodeListActivity` 在后台线程读取快照并运行 `NodeDisplayClassifier`，仅池/队列全量展示，已测/未测历史候选默认各显示前 10 条并可按 30 条分页加载，打开页面不再阻塞主线程渲染上千卡片。
- Windows 配置：本地 SOCKS(12808)/HTTP(12809) inbound，无 TUN/FakeDNS/API；`domainStrategy=AsIs`，代理域名为出口远程解析，本地 DNS 仅使用共享 223.5.5.5 并显式直连。
- 热切换：Android 已加载节点通过 gRPC `OverrideBalancerTarget`，新节点/池变化通过保留 TUN fd 的受控核心重载；Windows 重写配置并重启本地 Xray 进程；两端切换后都做 3s 健康校验，失败回滚。

## 5. 诊断

- 默认关闭，关闭时不创建目录、不写事件；打开后写本地 JSONL：`scheduler-events/`、`probe-samples/`、`decisions/`、`network-events/`、`health/`、`events/`，按 4MiB 分片、总量上限 20MiB、保留 7 天，单 writer + 有界队列（1024）。
- 隐私：不写订阅 URL/token/UUID/密码/私钥/header/SSID 等；文本 URL/token/Bearer/UUID/长 hex 脱敏；节点/订阅使用本机安装盐 HMAC 短 ID；单事件最大 8KB。
- “深度诊断”需同时开启诊断与深度开关，用户手动启动 15 分钟窗口：每 2 分钟仅采样当前节点 256KB（10s 不重试），计入预算，不参与评分/淘汰；计量/漫游/预算不足/断网/切换/关闭开关会拒绝或自动停止。
- 导出 ZIP 默认脱敏（nodeName/endpoint 等），包含 manifest 与 `meta.json` 白名单；支持一键清除全部诊断数据。

## 6. 已知限制

- 旧 `RefreshEngine`、`StabilityPlanner`、`NodeSelector.decideWithStability` 等代码仍在 `core` 中用于兼容/测试，运行时已不调用；后续可移除。
- 播放期间测速节流、备份恢复、局域网配置页（路由器 DNS/局域网域名预设）等仍未实现；应用级路由只有“全量代理 + 绕过列表 / 仅选应用走代理”两种全局模式，不支持按应用自定义分流规则；`ALL_APPS_EXCEPT_BYPASS` 下未列入绕过列表的内部监听服务在 VPN 开启时仍不可达。Android Doze/系统杀进程依赖平台限制，不做补跑。
- Android 探针通过临时 Libv2ray 核心启动，必须保证自身应用流量绕过 VPN/TUN 以避免自测；当前通过原生探针与互斥锁实现，仍受设备性能与 ROM 行为影响。
- Windows 无 TUN/FakeDNS，DNS 行为通过 AsIs + 共享 DNS 与 Android 对齐，不等价于系统级全局 DNS 接管。
- 手动锁定语义与自动选择已拆分（`manualNodeKey` / `autoSelectedNodeKey`），旧缓存数据的迁移仅覆盖升级路径，不保证降级兼容新格式。
