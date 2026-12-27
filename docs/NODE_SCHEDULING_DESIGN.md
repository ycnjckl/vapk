# Vapk 自适应节点巡检、调度与诊断设计（评审修订版 v2.1）

日期：2026-12-27  
状态：设计修订版 v2.1（第一轮独立审核 + 第二轮精简复核 P1/P2 已吸收，尚未实现代码）  
适用范围：Android TV/手机端、Windows 桌面端共享 `core` 调度、采样、切换与诊断逻辑；平台层只做适配器。  
审计记录：`docs/reviews/2026-12-27-node-scheduling-review.md`。

## 1. 背景与问题

现行刷新是一条同步链路：

`拉订阅 → 全部节点 65KB 快速下载（4 并发）→ 前 8 名 1MB 持续下载（3 并发）→ 当前节点与 Top 稳定复测 → 一次性覆盖 pool/scores 并热切换`。

实测和代码审查暴露的关键问题：

1. **批量同步采样被同一抖动窗口污染**：几十秒内测完一批，抖动时整批都低，随后一次性覆盖原来好的池。
2. **65KB 快速测速口径偏差**：`< 256000` 字节使用 `responseDurationMs`（包含首字节/TTFB），CF 节点天然被压到约 2Mbps，JMS 曾整组 0.81~1.67Mbps，而 1MB 持续测速可到 6~10Mbps。
3. **当前节点被打扰**：全量刷新会让当前节点参与下载/稳定性复测，占用正在使用的有限带宽。
4. **样本口径混用与兜底误入池**：只有前 8 快速成绩进入 1MB 复测，未进入短名单的节点可能带着 65KB 分数进入低速兜底池。
5. **多订阅/网络/profile/限额/Doze/取消缺少统一状态机**：容易出现错 profile 写入、在途结果回写、删除后重建、预算超支。
6. **Android 诊断不可回溯**：`VapkProbe` 只在 logcat，没有持久化结构化样本；无法回答“为什么没切/为什么全组低/为什么暂停”。

本设计的目标是：**拉取便宜、测速错峰、当前节点少打扰、候选持续收敛、任何决策可诊断**。

## 2. 目标与非目标

### Goals

- 有缓存立即用缓存连接；无缓存/首次安装以可测的冷启动快路径在数秒~十几秒内连上首个可用节点。
- 常态每 5 分钟只测 1 个非当前节点，256KB 小样本，单飞串行，避免整组同时落进抖动窗口。
- 好的历史节点保留并跨时间复测；新批次不一次性清空旧池；候选必须经过确认和迟滞门槛才热切换。
- 网络切换、订阅切换、多订阅快速切换、手动刷新/锁定、删除订阅、限额、计量网络、Doze/休眠、进程死亡、时钟跳变都有确定的取消与恢复语义。
- 提供可开关的诊断（标准 JSONL + 显式限时深度抓取），且绝不写入订阅 URL/token/节点凭据等敏感信息。
- 全部策略、默认值、诊断 schema 位于 `core`；Android/Windows 不产生算法分叉。

### Non-Goals

- 本阶段不改代码、不改变 Xray 协议/路由语义、不做云端测速/同步。
- 不新增 Android 定位/SSID 权限；不依赖跨平台不可用的“播放视频检测”。
- 不保证无网络、订阅源不可达、系统杀进程时仍保持 VPN 可用。

## 3. 现有实现约束（实现前必须知道）

| 约束 | 现状 | 对本设计的影响 |
|---|---|---|
| 同步探针 | `SharedProbeSession`/`SocksHttpClient` 同步阻塞；无 cancellation token | 取消只能关闭 socket/中断 deadline；需要新增可取消接口和 generation 提交守卫 |
| 请求超时 | `SocksHttpClient` 重定向每跳独立获得完整 `timeoutMs` | 必须改为单请求总 deadline，避免重定向链放大到分钟级 |
| 小样本口径 | `ProbeCalculator`：`bytes < 256000` 用 response；`body >= 50ms` 才用 body，否则回退 response | 新 routine/confirm 统一用 body 计时，修复 256KB 在高速网络 <50ms 回退偏差 |
| 网络画像空值 | Android `NetworkProfileResolver`、Desktop `DesktopNetworkProfile` 无网络/解析失败返回 `DEFAULT_PROFILE_ID` | 运行中禁止用 `DEFAULT_PROFILE_ID` 表达“无网络/解析失败”，否则误加载/误写默认 profile |
| 取消/切换 | Android 热切换通过 gRPC，新节点需 `reloadCoreWithPool`；Windows 重启 Xray 进程 | 切换需验证新路径健康、失败回滚、冷却和最小驻留 |
| 探针隔离 | Android 临时 Libv2ray 核心；Windows 临时 Xray 进程；探针必须绕开当前 VPN/TUN | 平台需保证探针走底层网络（Android 自身应用排除在 VPN 外），否则会经当前节点测候选 |
| 当前节点选点 | 现有自动模式会 `setManualNodeKey(selectedKey)` 且假定池 #1 = 当前节点 | 新模型需拆分手动锁/自动选中/当前节点，并同步 `StartupPlanner`、`NodePoolCurator` |
| 限额 | `QuotaGuard` 仅对 `quotaLimited=true` 生效；现有日预算只在整轮完成时累计 | 新模型逐请求记账，明确限额订阅/非限额订阅语义 |
| ActivePathChecker | 只返回 Boolean，无延迟 | 环境基线与诊断需要改为结构化结果（healthy/latencyMs/error） |

## 4. 术语与统一数据模型

### 4.1 作用域与时钟

- **Subscription（订阅）**：`subscriptionId`；订阅 URL、凭据、名称等属于订阅配置。
- **Network Profile**：现有 `NetworkProfile` 指纹；每个 `(subscriptionId, profileId)` 独立保存池、评分、队列与调度状态。
- **FetchBatch**：一次订阅拉取结果（可能 6、16、50+ 节点）；只更新 catalog，按准入策略进入候选队列。
- **Probe Slot**：一个时间槽，只选一个非当前节点；常规 routine 后若满足挑战条件可在同槽追加一次 confirm。
- **Bootstrap Wave**：冷启动/无可用缓存时的小并发快速波次（仅未连接/首连阶段允许并发）。
- **Generation 分层**（所有异步提交前校验，避免过期写入）：
  1. `coordinatorEpoch`（全局）：VPN 启停、服务重建、活跃订阅切换时递增。
  2. `subscriptionEpoch`（订阅级）：订阅 URL/凭据变更、删除/重建时递增；**不**包含 autoSelect/manual 变更（它们只递增独立的 `selectionVersion`，不废弃样本）。
  3. `profileGeneration`（订阅+profile）：profile 进入/离开且确认 profileId 改变、测速配置（latencyUrl/speedUrl/样本大小/重试策略）变化时递增；无网络/未 validated 不递增、不清池/分数。
  4. `configVersion`：算法参数/阈值/诊断模式版本；影响样本可比性时随 `profileGeneration` 一并递增。
  5. `fetchGeneration`：每次订阅拉取独立递增；正常拉取新节点**不**使在途检测样本失效。
  6. `selectionVersion`：用户 autoSelect/manual 锁定变更时递增；样本可继续 COMMITTED，但切换前必须重新校验。
  7. `slotToken`：每个在途 slot 唯一 token；取消时标记 token 失效，结果提交前校验 token + 活跃 profile/sub + 上述代际（网络丢失只需失效当前 token，不递增 profileGeneration）。
- **时钟规则**：
  - 运行期间隔/timeout 使用单调时钟（Android `elapsedRealtime()`，Windows `System.nanoTime()`）。
  - 落盘时间戳保存 `wallMs + elapsedMs + bootId/bootCount`；重启后以 wall 时间恢复并做 sanity clamp。
  - 每日预算日键记录 `dayKey + dayStartWallMs + dayStartElapsedMs`；检测到墙钟回拨/单次跳变 > 10 分钟时，不立即重置预算日；仅当单调推进跨过 20 小时且本地日期实际变化才切日。

### 4.2 采样状态与枚举

```text
SampleOutcome = COMMITTED | DISCARDED_ABORTED | DISCARDED_STALE
```
- `DEFERRED` 不进 `probe-samples`（没有发出请求），只写 `scheduler-events` 的 `slot_deferred`。
- `EXPIRED` 不设样本 outcome；进程死亡通过恢复事件 `slot_recovered_abandoned` 表达。

```text
SampleKind = LATENCY_SCREEN | LATENCY_SLOT | ROUTINE | CONFIRM | ACTIVE_CALIBRATION | DEEP_DIAGNOSTIC
NodeSource = FRESH | SCREENED_PENDING | HISTORICAL | SEED | CATALOG | ACTIVE
Environment = OK | DEGRADED | UNKNOWN
ErrorClass = NONE | INVALID_URL | DNS_FAIL | SOCKS_CONNECT_FAIL | TLS_FAIL |
             PROXY_HTTP_STATUS | TIMEOUT_LATENCY | TIMEOUT_TRANSFER | TRUNCATED_BODY |
             CONNECTION_RESET | CANCELLED | PROBE_CORE_START_FAIL | OTHER
```
- `LATENCY_SCREEN` 只做 HTTP 204，不产生速度分；`LATENCY_SLOT` 是每个 slot 内的延迟测量，记录在样本的 latency 段。
- `ROUTINE`：常规 256000 字节下载；`CONFIRM`：挑战确认 1MiB（`1048576` 字节）下载。
- `ACTIVE_CALIBRATION`：仅用户启用“按需校准当前节点”时的一次性 256000 字节决策采样（默认关闭）。
- `DEEP_DIAGNOSTIC`：仅 DEEP 诊断窗口内当前节点 256000 字节采样，不参与任何切换/淘汰。
- 统一下载口径：`bytes >= 256000` 的 ROUTINE/CONFIRM/校准/诊断均用 **bodyDurationMs** 计算速度（要求核心修改 `ProbeCalculator`：不再因 `bodyDurationMs < 50ms` 回退到 `responseDurationMs`；改为记录 `shortBodyMs` 标记，必要时追加 confirm；`<256000` 的旧逻辑只兼容旧 quick/legacy）。实际速度 = `bytesRead * 8 / (bodyDurationMs * 1000)`。
- 截断判定：
  - 客户端主动达到 `sampleBytes` 上限：成功（`truncatedByLimit=true`）；
  - 服务端 `Content-Length` 存在且完整读完 `contentLength`：成功；
  - `Content-Length` 未知（chunked/无长度）且读取达到上限或正常 EOF：成功；提前 connection reset/EOF 未达上限：`TRUNCATED_BODY` 失败；
  - `bytesRead` 仅 >0 不足以成功；最小有效样本为达到上限或完整 EOF。

### 4.3 NodeCandidateState

每个节点只对当前 profile 的候选/池节点保存历史（不保存 catalog 400 节点的完整样本）：

```text
NodeCandidateState {
  nodeKey, nodeId(加盐HMAC), nodeName, endpointHash/endpoint, source
  provisional: Boolean
  samplesValid: List<NodeSample>          # 最近最多 3 条有效速度样本（不重复同一 slot）
  recentOutcomes: List<COMMITTED|FAILED|DEGRADED>  # 最近 5 次尝试窗口
  routineMedianSpeedMbps, routineMedianLatencyMs  # 由最近 3 条有效 ROUTINE 中位数
  confirmSpeedMbps, confirmScore                 # 最近 1 条有效 CONFIRM（若无则 null）
  lastDecisionSampleKind, lastDecisionScore, lastEligible, lastStable
  lastTestedAtWallMs, lastTestedAtElapsedMs, lastTestedSlotId
  lowStreak, failStreak, quarantineUntilWallMs
  lastSwitchFailureAtWallMs, lastSwitchSuccessAtWallMs
}
```

- 中位数定义：有效样本排序后，奇数取中间，偶数取中间两项平均。
- `successRate`：最近 5 次实际请求尝试（不含 `DEGRADED`、不含取消/网络切换中止；`DISCARDED_*` 不计入失败也不计入成功）；`FAILED` 包含 timeout/status/truncate/connect 错误。
- `stable`（时间稳定性）：
  - 仅由 **不同 slot 的 ROUTINE 有效样本** 计算，至少 2 个不同 slot；CONFIRM 不充当时间稳定性轮次（避免同 slot 的两次下载假冒两轮）。
  - 复用现有阈值：`successRate >= 0.60`、最近中位延迟 `<= 2000ms`、延迟抖动比 `<= 0.80`、速度保持率 `>= 0.40`（最多看最近 3 条有效 ROUTINE）。
  - 候选明显更快时可走 `clearlyFaster` 分支（见 6.4），不强制时间两轮。
- `provisional`：冷启动首连时达到 `status 2xx + 样本完整 + speed >= BOOTSTRAP_MIN_SPEED_MBPS=1.0` 但 `speed < 2.0` 的节点标为 `provisional=true, eligible=false`；它可进入池作为首连/故障兜底，但不参与普通自动切换的“最佳 eligible”竞争；出现真正 eligible 候选后可正常切换。

### 4.4 评分与池兼容快照

- `ScoringEngine` 公式与等级不变：`speedA=20/B=8/C=2 Mbps`，`latencyA=300/B=800/C=2000ms`，`switchMargin=5`。
- UI/现有存储的 `NodeScoreRecord` 由调度状态派生：`speedMbps/latencyMs/score/label/timestamp` 来自最近一次 `COMMITTED` 的决策样本（优先 CONFIRM，否则最近有效 ROUTINE；无样本用历史 seed/legacy）；`stable` 取时间稳定性；`eligible` 取当前最近决策样本的 ScoringEngine 结果（Bootstrap provisional 单独有 `provisional` 标记，不污染普通 eligible 判定）。
- 增量池维护（解决 P1-2）：
  - 池容量 `POOL_MAX=8`；**当前 active 节点固定保留在池中**，池排序用于 failover：active 排第一（保持 `StartupPlanner`/UI“当前节点在池首”语义），其余最多 7 个按有效分/稳定性排序。
  - slot 提交时更新候选状态与派生分数；若该节点已是池成员且分数变化，重排非 active 部分；若不在池中，仅当其确认分进入非 active 前 7 且未被 quarantine 时替换最差非 active 节点。
  - quarantine 节点从活跃池移出但保留在 catalog/候选状态，quarantine 到期后以低优先级重测；真正失败（健康失败）节点经 failover 成功后移入 quarantine，不立即删除 catalog。
  - 成功热切换后重写池：新 active 置首；旧 active 保留在池/候选（若切换因当前不健康，则旧 active 进入 quarantine）；更新 `lastGoodNodeKey`。
  - 手动字段拆分：`manualNodeKey` 只存用户锁定；新增 `autoSelectedNodeKey`（自动选择结果）；`lastGoodNodeKey` 独立。迁移：升级时若 `autoSelect=true`，旧 `manual_node_*` 视为自动选中迁移到 `autoSelectedNodeKey` 并清空 `manualNodeKey`；若 `autoSelect=false`，保留为手动锁。

## 5. 调度架构与状态机

### 5.1 顶层状态机（修订）

统一定义：`IDLE` = VPN 未连接/服务停止（不探测）；`PAUSED(holdReason)` = 已连接但被原因阻塞，`holdReason ∈ {NO_NETWORK, UNVALIDATED, AUTH_REQUIRED, OTHER_VPN, QUOTA_EXHAUSTED, METERED_LIMIT, ROAMING_LIMIT, DOZE, USER_PAUSED}`（旧文中的 `NETWORK_HOLD`/`QUOTA_HOLD`/`METERED_HOLD`/`AUTH_HOLD` 分别对应对应 holdReason，不再作为独立顶层状态；后文出现的 `NETWORK_HOLD` 均指 `PAUSED(NO_NETWORK/UNVALIDATED)`）；`IDLE_NO_CANDIDATES` = 已连接且有可用池但队列为空、等待拉取；`BOOTSTRAP_FAILED` 为显式失败态。授权失败/其他 VPN 占用只进入 `PAUSED(AUTH_REQUIRED/OTHER_VPN)`，绝不伪装成无订阅。

```mermaid
stateDiagram-v2
    [*] --> NO_SUBSCRIPTION
    NO_SUBSCRIPTION --> IDLE: 添加/启用且已授权
    NO_SUBSCRIPTION --> PAUSED: 已添加但授权/被其他VPN占用
    IDLE --> PAUSED: 网络丢失/未validated/授权丢失/用户连接被阻塞
    IDLE --> FETCHING: 连接且无可用池或到元数据拉取时间
    IDLE --> PROBING: 连接且有可用池/到槽时间
    IDLE --> BOOTSTRAP: 连接且无缓存需首连
    IDLE --> IDLE_NO_CANDIDATES: 有可用池但暂无候选

    PAUSED --> IDLE: 条件恢复且未连接/VPN断开
    PAUSED --> FETCHING: 条件恢复且无会话/需要拉取
    PAUSED --> BOOTSTRAP: 条件恢复且无可用池需首连
    PAUSED --> PROBING: 条件恢复且已有队列
    PAUSED --> IDLE_NO_CANDIDATES: 条件恢复且队列暂空

    FETCHING --> SCREENING: 拉取成功有新候选
    FETCHING --> IDLE: 拉取失败/无新节点/仅元数据且无需连接
    FETCHING --> BOOTSTRAP: 当前profile无任何可用池/seed
    FETCHING --> BOOTSTRAP_FAILED: 无可用节点且拉取失败
    FETCHING --> PAUSED: 网络丢失/未validated/授权/其他VPN

    SCREENING --> BOOTSTRAP: 无缓存且未连接
    SCREENING --> WARMUP: 已有缓存但首轮未完成
    SCREENING --> PROBING: 已有缓存且稳态
    SCREENING --> PAUSED: 网络丢失/未validated/取消

    BOOTSTRAP --> WARMUP: 首个可用节点连接成功
    BOOTSTRAP --> BOOTSTRAP_FAILED: 整波/全部候选不可用
    BOOTSTRAP --> PAUSED: 网络/授权中断
    BOOTSTRAP_FAILED --> BOOTSTRAP: 退避后重试/手动重试/网络变化
    BOOTSTRAP_FAILED --> IDLE: 用户取消/停止VPN
    BOOTSTRAP_FAILED --> PAUSED: 网络/授权中断

    WARMUP --> PROBING: 预热槽结束
    WARMUP --> PAUSED: 网络/授权/预算/计量/Doze
    PROBING --> WARMUP: 首轮未完成
    PROBING --> PROBING: 下一槽
    PROBING --> IDLE_NO_CANDIDATES: 队列空/全quarantine
    IDLE_NO_CANDIDATES --> FETCHING: 允许拉取或手动刷新
    IDLE_NO_CANDIDATES --> PROBING: 复测到期/队列恢复
    PROBING --> PAUSED: 限额/计量/漫游/Doze/无网络/授权
    PROBING --> FETCHING: 手动刷新/URL或profile切换需拉取
    PAUSED --> NO_SUBSCRIPTION: 订阅被删除/禁用
    IDLE --> NO_SUBSCRIPTION: 订阅被删除/禁用
    PROBING --> NO_SUBSCRIPTION: 订阅被删除/禁用
```

全局中断转移表（适用于 `FETCHING/SCREENING/BOOTSTRAP/BOOTSTRAP_FAILED/WARMUP/PROBING/IDLE_NO_CANDIDATES` 任一状态）：

| 事件 | 目标状态 | 动作 |
|---|---|---|
| 订阅被删除/最后订阅禁用 | `NO_SUBSCRIPTION` | 取消全部 slot/fetch；tombstone；保存状态 |
| 切换活跃订阅 | 按目标评估：`FETCHING`/`BOOTSTRAP`/`IDLE`/`PROBING` | 取消旧任务；加载目标 profile；不等待旧 fetch |
| 网络丢失/未 validated | `PAUSED(NO_NETWORK/UNVALIDATED)` | 失效当前 slotToken（不递增 profileGeneration，不清池/分数）；保持 lastConfirmedProfile |
| 网络恢复且 profile 未变 | 原状态或 `PROBING/IDLE_NO_CANDIDATES` | 稳定窗后重排下一槽；补健康确认 |
| 网络恢复且 profile 改变 | `PAUSED`→ `IDLE/FETCHING/BOOTSTRAP` 按新 profile 缓存评估 | profile 流程，旧 profile 保存 |
| VPN 断开/停止服务 | `IDLE` | 保存队列；不探测；不扣节点 |
| 授权丢失/其他 VPN 占用 | `PAUSED(AUTH_REQUIRED/OTHER_VPN)` | 不探测；保留池/队列 |
| 预算耗尽/计量/漫游限制/Doze | `PAUSED(对应 holdReason)` | 按 8.4 规则暂停下载；健康检查可保留 |
| 用户暂停/关闭自动连接 | `PAUSED(USER_PAUSED)`/`IDLE` | 停止下载探针 |


### 5.2 冷启动快路径（修订）

```mermaid
flowchart TD
    A["需要连接且当前profile无可用缓存"] --> B{"有seed/catalog可用节点?"}
    B -- "是" --> C["先用seed/catalog候选尝试连接(与拉取并发,不阻塞)"]
    B -- "否" --> D["发起拉取(可取消,目标≤15s)"]
    C --> D
    D --> E{"拉取成功?"}
    E -- "否" --> F["保留seed/旧状态; BOOTSTRAP_FAILED; 退避重试"]
    E -- "是" --> G["更新catalog; 取最多16个新候选"]
    G --> H["HTTP 204延迟筛选: 5s/节点, 4并发, 总窗口≤8s"]
    H --> I["取延迟最优4个; 超时/未完成留待下次"]
    I --> J["2路并行 256KB下载(timeout 12s)"]
    J --> K{"首个完整可用?"}
    K -- "是" --> L["立即连接/切换; 取消其余未完成下载"]
    L --> M["同波次已完成结果收回; 转入WARMUP单飞"]
    M --> N["剩余候选进入错峰队列; 进入稳态"]
    K -- "否" --> O{"还有下一组4个且未超总预算?"}
    O -- "是" --> J
    O -- "否" --> P["BOOTSTRAP_FAILED: 退避/提示用户/不惩罚节点"]
```

- 冷启动串行预算目标（参考 WiFi、订阅源可达）：拉取 p95 ≤15s（超时 15s 取消）；延迟筛选墙钟 ≤8s；首下载 2 路 256KB 单请求超时 `BOOTSTRAP_SAMPLE_TIMEOUT_MS=12000`；首连目标 **典型 ≤10s、p95 ≤15s、最坏约 30~40s**（含重试/多波次），不承诺绝对 10s。
- 首连门槛：`status 2xx + 样本完整（见 4.2 截断规则）+ speed >= 1.0 Mbps` 记为 provisional 节点；`>=2.0 Mbps` 才 `eligible=true`。provisional 节点可连接并保留池中，但普通自动切换优先 eligible；若整网仅能到 provisional，则使用最佳 provisional 维持连接。
- 首连成功后立即取消未完成的 Bootstrap 下载；只收回已经完成的同波次结果，剩余全部转单飞 WARMUP/稳态，保证“当前连接后不再有并发下载”。
- `seed/catalog` 作为首连候选时：
  - seed 历史分数按其来源 profile 可用，但比较时只作低置信度：`seedEffectiveScore = seedScore × 0.7`（无分数=0）；seed 不写入当前 profile 自有池，除非它随后在当前 profile 通过确认采样或用户手动固定；
  - seed 连接失败/超时不阻塞 fresh 拉取与筛选；seed 节点若同时出现在 fresh 批次，复用它已有节点元数据，测速样本仍仅在它不再是当前节点或明确允许校准时获取。
- 预算不足时：若 `quotaLimited=true` 且 `remainingBudget < BOOTSTRAP_MIN_RESERVE`（定义见第 8 节）则禁止下载，仅使用缓存/seed；若 `quotaLimited=false` 不受预算限制。不采用“预算不足就无条件 Bootstrap”的模糊表述。

### 5.3 稳态调度与队列准入（容量自洽）

**解耦两个速率：订阅元数据拉取节奏 vs 候选准入测速节奏。**

- 元数据拉取：保留现有 `refreshIntervalMinutes`（默认 60 分钟）和手动刷新；正常拉取只更新 catalog/groups/rules，不直接覆盖 pool/queue，也不使在途 slot 失效（仅更新 `fetchGeneration`）。
- 候选准入与队列层级（解决 P1-4 分层冲突）：
  - `SCREENED_PENDING`（上限 `SCREENED_PENDING_MAX=24`）保存通过 204 延迟筛选、尚未测速的节点元数据（按延迟/`screenedAt`/公平游标排序）；`newQueue` 是其中**已准入当前轮**的逻辑子集（`newQueue ⊂ SCREENED_PENDING`，上限 `NEW_QUEUE_MAX=10`），不是另一份独立缓冲。
  - 每批从 catalog 公平选最多 16 个候选（优先未见过/最久未筛选 + 稳定 hash 游标）进入 204 筛选；筛选通过的节点填入 `SCREENED_PENDING` 空位（上限 24；满则回写 catalog `lastScreenedAt/lastLatencyMs` 留待下次公平轮转，不丢弃）。
  - 调度器从 `SCREENED_PENDING` 中未标记 `admitted` 的节点按最旧筛选/公平游标提升最多 10 个进入 `newQueue`（标记为当前轮）；已测节点离开 PENDING 进入候选历史。`newQueue` 低于 `NEW_QUEUE_LOW_WATER=2` 时，若 PENDING 有未准入节点则补足到 10；否则触发预取（见下）。PENDING 已满时新筛选结果不抢占已准入的 newQueue，只回写 catalog 等待，保证无饿死/无无限堆积。
  - 预取触发：当 `newQueue <= 2` 且距上次拉取 ≥ `MIN_FETCH_INTERVAL_MS=30 分钟`，后台拉取下一批并执行筛选；预取结果进入 PENDING，当前轮结束后衔接，不空窗。预取失败按 1/5/15 分钟退避（封顶 30 分钟），不阻塞当前连接。
- 槽位比例（解决历史节点饿死）：
  - 稳态 slot 间隔 5 分钟（±15 秒随机抖动）；
  - 当 `newQueue` 非空：每 3 个槽中预留 1 个给 retest/flex（2 新 : 1 复测/兜底），即新节点占 2/3 槽位；
  - 当 `newQueue` 为空：全部槽用于历史/池中非当前节点复测、低分兜底、quarantine 到期；
  - `confirm` 附在触发它的 routine 槽内，不单独占槽，但受单槽最大时长/总预算约束；因此一轮 10 个新节点约 `10/(2/3)=15` 槽 ≈75 分钟，其中约 5 个复测槽覆盖池内 7 个非当前节点（约 2 轮内全部复测）；`MAX_RETEST_AGE=180 分钟` 作为目标值而非硬保证，超过后提升为最高优先级。
- 队列容量与空队列：
  - `SCREENED_PENDING` 满 24 时新通过筛选节点回写 catalog（保留延迟信息）等待公平轮转，不抢占已准入 `newQueue`；
  - `newQueue` 为空且没有到期复测/低分/quarantine 节点时进入 `IDLE_NO_CANDIDATES`，不产生空槽定时风暴；有当前连接时仅保留每 2 分钟健康检查，直到下一次允许拉取或手动刷新；
  - 队列选节点排除：当前 active、当前手动锁定 active、在途 slot、quarantine 未到期节点；历史高优节点超过 `MAX_RETEST_AGE` 强制插队一次复测。
- 预取筛选的互斥与预算（解决与单飞冲突）：筛选 phase 是一次独立 **probe phase**，内部可 4 并发 204，但全程通过全局 `probeCoreMutex/probeMutex` 与稳态下载 slot 互斥；安排在当前 slot 完成后的间隙（≤ `SCREEN_WALL_DEADLINE_MS=8s`，通常距下一槽还有约 4 分钟），若距下一槽不足 8s 则顺延到下一槽后；不并发执行筛选与下载。限额订阅筛选也按每次 204 请求 `4096` overhead 记账（`SCREEN_RESERVE_BYTES=16*(4096)` 预留，不足则跳过筛选/仅用缓存）。
- 下一槽时间：取 `nextDue = max(slotStartMs + SLOT_INTERVAL_MS, slotEndMs + 5_000) + jitter`；若某槽超时超过间隔则跳过错过的槽，不补跑；`PAUSED`/休眠恢复后从 `now` 重新排下一槽，不追赶历史槽。

### 5.4 槽内执行流程（修订）

```mermaid
sequenceDiagram
    participant C as Coordinator
    participant Q as Queue
    participant P as ProbeCore
    participant R as Runtime/VPN
    participant D as Diagnostics

    C->>Q: 选择slot节点(非当前/非quarantine)
    C->>D: slot_scheduled(slotId,generation,dueAt,jitter,priority)
    C->>C: 记录探针前ActiveHealth基线(结构化latency)
    C->>P: 启动短生命周期探针核心(单节点或批次筛选)
    C->>D: slot_started(slotId,nodeId,testKind,envState)
    C->>P: LATENCY_SLOT 204 + ROUTINE 256KB
    alt 环境异常/取消/网络变化
        P-->>C: result或abort
        C->>D: sample_discarded(outcome,reason)
    else 正常样本
        P-->>C: sample(latency段+download段)
        C->>Q: 提交样本/更新状态/安排下次复测
        alt routine满足挑战预筛且预算可用
            C->>P: CONFIRM 1MB(同槽单飞)
            P-->>C: confirm sample
            C->>R: 满足门槛则热切换并验证/回滚
            C->>D: switch_decision(inputs,decisionCode,result)
        else 不满足或预算不足
            C->>D: switch_decision(REJECTED/DEFERRED)
        end
        C->>D: slot_finished
    end
```

- 探针前基线：槽开始前读取最近一次 ActiveHealth；若超过 60 秒则执行一次结构化 204（无 body）记录 `baselineRttMs`，不通过候选节点。
- 环境判定（解决 P1-3）：
  - `NETWORK_HOLD`（无 validated 非 VPN 网络）不启动 slot；
  - 基线超时、或 `baselineRttMs > max(3000ms, 2.5 × 最近5次健康延迟中位数)`、或 `ActivePathChecker` 最近一次失败 → 本次 slot **延后**（记录 `slot_deferred reason=ENV_DEGRADED`），不写候选失败；
  - 连续延后累计超过 `DEGRADED_MAX_DEFER=15 分钟`：允许继续采样但在样本上标 `environment=DEGRADED`，不参与淘汰/切换，直到基线恢复正常；
  - 候选请求失败且触发时基线已 DEGRADED → 记 `environment=DEGRADED`，`failStreak` 不增加；基线 OK 的失败才计节点失败。
  - 多节点同时间低分但当前路径（active）正常，不一律判环境异常；可能是候选线路问题，按节点/订阅真实结果处理并保留跨时间确认。
- 探针窗口与健康检查（统一超时，解决 P1-1）：
  - slot 内每阶段单请求总 deadline 严格封顶：`LATENCY_SLOT_TIMEOUT_MS=8000`；`ROUTINE_TIMEOUT_MS=15000`；仅非 timeout 失败允许一次重试 `ROUTINE_RETRY_TIMEOUT_MS=8000`；`CONFIRM_TIMEOUT_MS=20000` 且**不重试**（失败即记录，下一槽/预算恢复后重试 CONFIRM）；Bootstrap 首下载 `BOOTSTRAP_SAMPLE_TIMEOUT_MS=12000`。
  - 整槽探针窗口租约 `PROBE_WINDOW_MAX_MS=60000`（覆盖 latency+download+一次性重试+confirm 的总时长；实际通常 <5s）；到 60s 无论阶段立即取消剩余请求/取消未开始 confirm，下一槽重新安排。实现需修 `SocksHttpClient` 重定向共享总 deadline。
  - 窗口内 `ActivePathChecker` 首次失败：不立即 failover、不增加 `healthFailures`；窗口结束立即复检；仍失败按现有有序池应急 failover；若窗口内收到网络 lost/VPN revoke 则立即 abort 候选并优先处理当前连接。
  - 该窗口租约同样覆盖 CONFIRM、AUTO_CALIBRATION、DEEP 采样；所有租约共享 `PROBE_WINDOW` 互斥，不嵌套。
- 单飞定义：常规稳态同一时刻最多一个 **probe phase/download**（LATENCY_SLOT/ROUTINE/CONFIRM/CALIBRATION/DEEP 与筛选 phase 共享全局 `probeCoreMutex/probeMutex`，禁止重叠）；Bootstrap 阶段在“尚未连接”时允许 2 路下载；连接建立后立即回到单飞。筛选 204 是独立单飞 phase（内部4并发），仅在 `FETCH`/`BOOTSTRAP`/预取间隙执行，不与稳态下载重叠（详见 5.3）。

## 6. 采样、评分与切换决策（冻结口径）

### 6.1 淘汰旧的 `NodeSelector.decideWithStability` 直接用法

**明确：增量调度不直接复用现有 `NodeSelector.decideWithStability`。** 旧函数把 `!currentStable`/`!currentEligible` 当作立即切换条件，而新模型中当前节点不测速、`stable`/`eligible` 会过期，若原样复用会把“未知/过期”误当“不稳定/不可用”。

新增 `IncrementalSwitchPolicy`，输入：

```text
current: lastKnownScore, lastKnownSpeed, lastKnownLatency, lastSampleKind,
         lastEligible, lastStable, scoreAgeMs, scoreSource(ACTIVE_HISTORY|SEED|LEGACY|NONE),
         currentHealthy (来自 ActivePathChecker)
candidate: routineMedian, routineEligible, confirmSpeed, confirmScore, confirmValid,
           temporalStable, successRate, consecutiveLow/Fail
policy: switchMargin=5, speedRatio=1.20, confidence曲线, cooldown/dwell
```

Effective Score 精确定义：

```text
confidence(age):
  age <= 30m                    -> 1.00
  30m < age < 120m             -> 1.00 - 0.30 * (age - 30m) / 90m   # 线性到 0.70
  120m <= age < 360m           -> 0.70 - 0.20 * (age - 120m) / 240m # 线性到 0.50
  age >= 360m                  -> 0.50
currentEffectiveScore = lastKnownScore * confidence(age) * sourceFactor
  sourceFactor = 1.0 (ACTIVE_HISTORY) / 1.0 (none, score=0) / 0.7 (SEED) / 0.8 (LEGACY)
currentReferenceSpeed = lastKnownSpeed * confidence(age) * sourceFactor
currentStableEffective = UNKNOWN if age > ACTIVE_STATE_TTL(120m) else lastStable
currentEligibleEffective = UNKNOWN if age > ACTIVE_STATE_TTL(120m) else lastEligible
```

- `UNKNOWN` 不作为“当前不可用/不稳定”的切换理由；只有 `currentHealthy=false`、`currentEligibleEffective=FALSE`（在 TTL 内明确不合格且有后续 failover 条件）才走健康/故障切换路径。
- `SEED` 来源的 `sourceFactor=0.7`、`LEGACY` 来源 `sourceFactor=0.8`（无历史分数按 0 计，样本类型标 legacy）；上述公式已含来源折算，**不要重复相乘**；首次获得当前版本新样本覆盖后 `sourceFactor=1.0`。
- 当前没有可用速度样本（`scoreSource=NONE` 或 `lastKnownScore<=0` 或 `lastKnownSpeed<=0`，含 seed 无分/legacy 缺失）时：`currentEffectiveScore=0`，**显式豁免 `speedRatio` 与 `temporalStable` 条件**；候选仅需 `confirmValid=true + ScoringEngine eligible=true + 分数/速度达到 C 线` 且无 manual 锁/dwell/cooldown，即可切换并记录 `SWITCH_ACCEPTED reason=NO_CURRENT_BASELINE`。

### 6.2 采样窗口与中位数/稳定性

- `samplesValid` 最多 3 条有效速度样本（`ROUTINE` 或 `CONFIRM`，不同 slotId，非 DEGRADED，outcome=COMMITTED）；每条保留测试来源、sampleBytes、URL 版本。
- `routineMedian`：最近 3 条有效 `ROUTINE` 的速度中位数、延迟中位数；用于挑战预筛和稳定性；`CONFIRM` 单独存 `confirmSpeed/confirmScore`，不混入 `routineMedian` 的均值。
- 不同 `configVersion`（URL/样本口径变化）的旧样本不进入新中位数；旧池分数保留作为历史/低置信参考并安排复测。
- 时间稳定性 `temporalStable`：至少 2 个不同 slot 的有效 ROUTINE；`successRate >= 0.60`、中位延迟 ≤2000ms、延迟抖动 ≤0.80、速度保持率 ≥0.40；最多取最近 3 条 ROUTINE。`STABILITY` 不再作为单独 testKind/额外下载轮次（旧 `StabilityPlanner` 删除或仅服务旧 RefreshEngine 兼容）。
- 低分淘汰：连续 2 个不同 slot 的**非 DEGRADED**有效样本 speed <2Mbps（或 `ROUTINE/CONFIRM` 非 2xx/截断/超时累计失败 2 次）→ `quarantine` 30 分钟（写入原因、保留样本）；单次低分标 `LOW_SUSPECT`，进入优先复测；quarantine 到期后低优先级复测 1 次，恢复成功则解除，否则继续延长（指数退避封顶 2 小时）。
- 失败分类：`PROBE_CORE_START_FAIL`、`CANCELLED`、`DEGRADED` 不进入失败 streak；`TIMEOUT_*`/status/truncate/connect 错误在环境 OK 时计入。

### 6.3 两阶段挑战与切换门槛

1. **ROUTINE 阶段**（256KB）：
   - 结果完整且 `speed >= 2.0Mbps` 且 `ScoringEngine eligible=true`：进入挑战预筛；
   - 若 `speed <2.0`：标记 provisional/LOW，不发起 CONFIRM；连续两次才降权；Bootstrap 首连例外见 5.2。
2. **CONFIRM 触发**（仅用于正常候选替换；当前 `currentHealthy=false` 不走此路径，见 6.4 有序池应急 failover）：满足任一条件且预算可预留：
   - `routineScore >= currentEffectiveScore + switchMargin`（正常候选）；
   - 或 `routineSpeed >= currentReferenceSpeed × 1.20` 且 `routineScore >= currentEffectiveScore`（明显更快预筛；无当前 baseline 时豁免，见下）；
   - 无当前 baseline（`scoreSource=NONE` 或 `currentReferenceSpeed<=0`）时：`routineEligible=true` 即可触发 CONFIRM，无需 margin/ratio 预筛。
   - 预算不足以 CONFIRM：候选保持 `PENDING_CONFIRM` 高优先级，下一可用槽/预算恢复后先做 CONFIRM；**不切换**，记录 `REJECT_CONFIRM_DEFERRED_BUDGET`。
3. **CONFIRM 阶段**（1MiB，同槽或下一优先级槽）：
   - 完整、`ScoringEngine eligible=true`；写 `confirmSpeed/confirmScore`，不混入 routine 中位数；记录 `candidateConfirm` 与 routine。
   - 切换判定（`IncrementalSwitchPolicy`；与 6.4 的 ordered-pool failover 互斥）：
     - `currentHealthy=false`（且网络已 validated）：**先走 6.4 有序池应急 failover（不需要 CONFIRM/margin）**；只有有序池全部不可用/均失败时，才允许将当前候选作为应急替换（可免 CONFIRM、记录 `FAILOVER_NO_CONFIRM`，不再并行执行候选 CONFIRM）。
     - `currentEligibleEffective==FALSE`（TTL 内明确不合格）→ 候选 confirm eligible 且 (`temporalStable` 或 `confirmSpeed >= currentReferenceSpeed × 1.20` 或无 baseline) 则切换。
     - 正常路径（当前有效、可健康）：
       - `confirmScore >= currentEffectiveScore + switchMargin` **且**
       - 若存在当前 baseline（`scoreSource!=NONE && currentReferenceSpeed>0`）：(`confirmSpeed >= currentReferenceSpeed × 1.20` **或** `temporalStable==true`)；
         若无当前 baseline：**豁免 ratio/stable**，仅要求 confirm eligible 且达到 C 线（speed>=2Mbps）；
       - 不处于 dwell/cooldown、不是 manual 锁模式；
       - 满足则 `ACCEPTED`，否则 `REJECT_*`（margin/not stable/cooldown/manual/etc）。
     - 当前从无样本（seed 无分/legacy 缺失）：`currentEffectiveScore=0`，`currentReferenceSpeed=0`，按“无 baseline”豁免处理；seed 若有分数则 `sourceFactor=0.7` 参与比较。
4. **当前节点默认不测速**：常规队列永不含 active；当前节点健康只做 204。`ACTIVE_CALIBRATION` **默认关闭**，只有当用户显式启用“允许必要时校准当前节点”时，且满足：年龄 > `ACTIVE_CALIBRATION_AFTER=120m`、当前健康正常、无其他探针在途、候选已通过 CONFIRM、且当前旧分阻塞候选，才可做一次 256KB 校准（记录为 `AUTO_CALIBRATION`，可更新当前分数，不参与淘汰）。严格模式（默认）完全不做当前节点下载测速，依靠 effectiveScore 衰减、健康检查和候选优势判定。
5. **切换执行、验证、回滚与驻留**（见 6.4）：
   - 成功切换后 `MIN_DWELL_MS=10 分钟` 内不因分数优势切换（仅当前不健康可切换）；
   - 失败切换/回滚后 `SWITCH_FAIL_COOLDOWN=2 分钟`（连续失败递增到 10 分钟）；
   - 旧 active 节点回到候选队列，优先级别低，`retestAfter=切换后 15 分钟`，保留其最后有效样本；若旧 active 因健康失败被切换则进入 quarantine 30 分钟。

### 6.4 热切换流程（解决 P1-8）

```text
1. 校验 generation/profile/sub/selectionVersion（manual模式/autoSelect）仍一致
2. 校验 candidate confirm 有效、eligible、stable/clearlyFaster、dwell/cooldown
3. 平台执行：
   - Android：节点已在当前核心配置 -> gRPC OverrideBalancerTarget；否则 reloadCoreWithPool（保留 TUN）
   - Windows：XrayProcess 切换/重启，记录耗时
4. 验证：ActivePathChecker.check(3000) 走新路径 204 健康；失败则回滚旧节点/旧配置并验证旧路径
5. 成功：更新 active/autoSelected/lastGood、池排序（新active置首）、冷却/驻留、同步UI；
   失败：保持旧节点，candidate 记 switchFailed，冷却，不覆盖池/分数
6. 切换期间禁止并发 slot/fetch 写入；切换中发生网络/profile/订阅变化 -> 终止验证、丢弃结果，
   按新环境重新执行且不把切换失败归罪节点（除非旧节点健康也失败）
```

- 故障 failover（唯一入口）：仅当 `ActivePathChecker` 在探针窗口外（或窗口结束复检）确认当前节点健康连续失败且网络 validated 时，走 ordered-pool 应急：按池顺序尝试候选（**无需 CONFIRM/margin**，记录 `failover_attempt`/`FAILOVER_ACCEPTED`）；成功验证新路径后旧节点进入 quarantine；failover 成功后 10 分钟驻留；优先使用池中 eligible/provisional 节点；若池全部失败，才允许 6.3 中的候选应急替换（`FAILOVER_NO_CONFIRM`）。候选正常替换绝不绕过 CONFIRM。
- 手动锁与手动点击：
  - 用户手动点击节点（立即切换）：切换动作与候选 slot 互斥，因此先取消/中止当前在途 slot（outcome `DISCARDED_ABORTED`，不计失败），递增 `selectionVersion`，再按 6.4 平台切换并验证/回滚；`manualNodeKey` 独立保存；该节点从常规队列排除；写诊断 `manual_switch`。
  - `autoSelect=false` 或仅有手动锁定（未点击新节点）：不取消当前 slot，样本可正常 COMMITTED 更新评分，但不自动切换；切换步骤检查 `selectionVersion` 后跳过 auto 切换。
  - 手动节点不在当前 profile 池：临时使用池第 1（现有行为），保留 manual；当网络回到包含 manual 的 profile 时按现有启动优先级恢复 manual，不自动覆盖。
  - 手动节点健康失败时允许临时 failover 到池节点，但 manual key 不变，不把 manual 节点永久删除；不会自动从 failover 结果写入 manual/autoSelected 以外的用户锁。

## 7. 网络切换、profile、订阅与多订阅

### 7.1 网络采集与防默认 profile 陷阱

- Android：通过 `ConnectivityManager.NetworkCallback`（onAvailable/onLost/onCapabilitiesChanged/onLinkPropertiesChanged）监听；注册/回调阶段过滤 `TRANSPORT_VPN` 与自身 VPN、要求 `INTERNET`；回调投递到单一串行 executor，与现有 2 分钟周期检查合并去重；网络事件 debounce 300~500ms，等 `VALIDATED` 且稳定 `STABILIZE_DELAY=2~5s` 后才开始 probe。
- Windows：保留 `DesktopNetworkProfile` 2s 缓存 + 周期检查；增加休眠/唤醒检测（墙钟/单调差 > 阈值视为 resume，重置稳定窗、重新计算 profile、不补跑 missed slot）；`route print`/`ip route` 解析失败不映射默认 profile。
- **新平台 API 约定**：`currentProfileIdOrNull(): ProfileResolution`：
  - `NoNetwork`（无 validated 非 VPN 网络）→ 不重算 profile，保持 `lastConfirmedProfileId` 与 `NETWORK_HOLD`；禁止加载/写 `DEFAULT_PROFILE_ID`。
  - `Resolved(profileId)` → 只有在稳定窗后且与 `lastConfirmedProfileId` 不同才切换 profile。
  - `ResolutionFailed` → 保持当前 profile 与连接，写 `network_resolve_failed` 诊断，不切换/不写默认 profile；待下次成功解析再比较。
  - 仅在真正首次启动且从未确认过 profile、且当前有网络解析结果时才允许默认 profile 作为新 profile 的初始值；无网络时初始化为 `PROFILE_UNRESOLVED` 并等待网络。
- Android API 兼容：minSdk 24；roaming 判断在低版本/无权限时记录 `roaming=UNKNOWN`，不因 UNKNOWN 暂停或误判断；`VALIDATED` 不替代真实流量验证，captive portal/未 validated 视为 `NETWORK_HOLD`。
- 访问 WiFi/蜂窝状态不新增定位/SSID 权限。

### 7.2 网络/profile 变化流程

```mermaid
flowchart TD
    A["网络回调或周期检测"] --> B{"当前有探针/拉取?"}
    B -- "是" --> C["取消当前操作: 结果 DISCARDED_ABORTED/STALE; 已读字节记账"]
    B -- "否" --> D["等待 debounce/稳定窗"]
    C --> D
    D --> E{"获得 validated 非VPN网络?"}
    E -- "否" --> F["NETWORK_HOLD: 保留lastConfirmedProfileId与池; 不计算/不加载默认profile"]
    E -- "是" --> G["计算 ProfileResolution"]
    G --> H{"解析失败?"}
    H -- "是" --> I["保持当前profile/连接; 记录network_resolve_failed; 维持hold不写"]
    H -- "否" --> J{"profileId 与 lastConfirmed 相同?"}
    J -- "是" --> K["同profile: 保留池/分数; 重置基线/healthFailures; 稳定窗后重排nextSlot"]
    J -- "否" --> L["暂停旧profile调度并持久化; lastConfirmed=new"]
    L --> M{"新profile有自有池?"}
    M -- "是" --> N["立即用新profile缓存/reload连接"]
    M -- "否" --> O{"有可用seed/catalog?"}
    O -- "是" --> P["seed临时连接(低置信); 启动Bootstrap/SCREENING"]
    O -- "否" --> Q["启动无缓存Bootstrap"]
    N --> R["稳定窗后恢复PROBING/WARMUP"]
    P --> R
    Q --> R
```

- 同 profile 断线重连/瞬态事件：保留池/分数/队列；取消在途 slot 不计失败；`healthFailures=0`、基线重置；稳定窗后如果当前连接健康否则 failover。
- 新 profile：旧 profile 状态完整保存；新 profile 无池时 seed 只做临时桥接，不写自有池；新 profile 自有结果产生后替换。
- 网络丢失/未 validated：`NETWORK_HOLD`，不启动探测、不扣节点分、不加载默认 profile、不发起拉取重试风暴；恢复后按最新状态。
- 计量/漫游属性变化（同 profile）：不重置池/分数，更新调度参数（见第 8/9 节）并写诊断事件。

### 7.3 订阅切换与多订阅

1. 每个 `(subscriptionId, profileId)` 独立持久化 `queue/samples/schedulerMeta/pool/scores`；切换订阅不销毁旧状态。
2. 全局只允许当前活跃订阅+当前 profile 的调度器运行下载探针；其他订阅 `PAUSED_INACTIVE`，不做下载测速，只保留状态（是否做元数据拉取默认否，仅激活/手动刷新时检查过期）。
3. 切换流程：
   - 立即取消在途 slot/fetch（结果 `DISCARDED_ABORTED`，若晚到校验失败 `DISCARDED_STALE`）；递增 `coordinatorEpoch` 与旧/新订阅相关 `profileGeneration`；
   - 持久化旧订阅队列；不等待旧 fetch 不可取消地完成（旧 fetch 结果校验失败即丢弃，不阻塞 UI/目标连接）；
   - 目标订阅有池：立即用缓存连接/热切换，并在稳定窗后恢复其队列；
   - 目标无池：按 cold start/seed 流程；目标订阅若已有同 profile seed 先用 seed 连接并 Bootstrap；
   - 不复用旧订阅的环境基线、healthFailures、nextDueAt；目标订阅的判断重新从 `now+stabilize` 开始。
4. 快速切换 A→B→A→C：latest-write-wins；中间目标结果全部 stale/aborted；200~500ms debounce 合并极快 UI 切换；写诊断 `subscription_switch`。
5. 正常订阅刷新（fetch 新节点/相同节点）**不**递增 `profileGeneration`，不取消在途 slot（除非用户修改 URL/凭据，见第 8/10 节）；实现里区分 `fetchGeneration` 与 profile generation。
6. 同一 endpoint 在不同订阅：`nodeKey` 存储按订阅隔离；分数不跨订阅复用；诊断带 `subscriptionIdHash`。
7. 禁用/删除订阅：当前 active 被禁用/删除时切换下一个可用订阅或停止 VPN；删除写 tombstone/期望 epoch，所有存储写事务校验订阅仍存在且 epoch 匹配，晚到 fetch/样本/切换回调不得重建数据；诊断全局 JSONL 保留策略见第 11 节（可按订阅 hash 过滤/用户清除，不在并发写时重写其他订阅行）。
8. URL/凭据变更（含 token 变化）：视为订阅源更换；递增 `subscriptionEpoch`，取消在途 fetch/slot，清空该订阅旧 catalog/queue/pool/scores（用户配置变更后首次重新拉取），防止旧来源节点/凭据与新源混用；写诊断只记录“URL hash changed”，不记录 URL/token。

## 8. 限额、计量、预算与切换/取消规则

### 8.1 预算语义（明确现有实现边界）

- 保留现有语义：仅 `subscription.quotaLimited=true` 的订阅受 `dailyTestBudgetMb` 约束；非限额订阅不强制预算上限（仍受每次 slot 流量控制）。本设计新增的所有下载（含 ROUTINE/CONFIRM/Bootstrap/校准/DEEP）对限额订阅都必须逐请求记账并受预算保护。
- 记账公式（每个 HTTP 请求，无论成功/失败/取消，只要已发送请求即记账）：
  ```
  charge = bytesReadBody + REQUEST_OVERHEAD_BYTES(4096)
  ```
  - 包含 204 延迟请求（body=0 + overhead 4096）、重定向每一跳、重试每一次尝试；
  - 在请求结束时立即扣除（含取消时的已读字节），不再等整轮完成才累计；
  - 预算不足时在发送请求前拦截并 `slot_deferred reason=BUDGET`。
- 预留（planning；超时/重试数按 §12 冻结值计算）：
  ```
  LATENCY_RESERVE = 2 * (0 + 4096)                    # latency 204 最多1次+1次重试开销
  ROUTINE_RESERVE = 2 * (256000 + 4096)               # routine 最多2次尝试（timeout不重试）
  CONFIRM_RESERVE = 1 * (1048576 + 4096)              # confirm 不重试，1次尝试
  SCREEN_RESERVE = 16 * (0 + 4096)                    # 16个204筛选请求开销
  BOOTSTRAP_MIN_RESERVE = 2 * (256000 + 4096)         # 2路首波
  DEEP_WINDOW_RESERVE = 8 * (256000 + 4096)           # 15分钟窗口最多8次当前节点诊断采样
  ```
  - slot 启动前检查 `remaining >= LATENCY_RESERVE + ROUTINE_RESERVE` 才执行；CONFIRM 前检查 `remaining >= CONFIRM_RESERVE`；筛选 phase 前检查 `remaining >= SCREEN_RESERVE`（不足则跳过筛选，仅元数据/缓存）；Bootstrap 前检查 `remaining >= BOOTSTRAP_MIN_RESERVE`（否则降到 1 路需 `1*(256000+4096)+LATENCY_RESERVE`；仍不足则只能缓存/seed，无下载）。
  - 若请求实际花费低于预留，余额继续可用（预占只是准入检查，不预先扣死）。
- 预算日切分按 4.1 规则；单日最坏（限额订阅）受预算配置封顶，且每请求结束按实际记账；非限额按默认调度估算：
  - 稳态：12 槽/小时 × 256000 ≈3.07MB/h ≈73.7MB/天（另加每次请求 4096 开销约 1.2MB/天）；WARMUP 额外 4 槽 ≈1MB/连接；Bootstrap 最坏每波 4 槽；CONFIRM 每次 1.05MB（未限额订阅理论最坏每槽都挑战 ≈360MB/天，实际受确认门槛/切换冷却/预算/预算建议限制；UI 诊断记录实际日流量，建议后续提供设备级软预算，见 §15）。
  - 校准默认关闭；DEEP 显式 15 分钟窗口按 slot 单飞、最多 8 次 ×(256000+4096)=2,080,768 字节 ≈1.98MiB，计入同一预算（见 11 节）；限额订阅启动 DEEP 前要求 `remaining >= DEEP_WINDOW_RESERVE`。
- `speedTestBytes` 迁移：旧设置默认 1048576 保留为 `confirmSampleBytes`；新增 `routineSampleBytes=256000`，旧 `speedTestBytes` 值若被用户改过用于确认样本；样本口径变更递增 config/profile generation 并标旧样本 stale。

### 8.2 事件-动作矩阵（解决 P0-6 矛盾）

| 事件 | 取消在途 slot/fetch | 样本 outcome | 递增作用域 | 备注 |
|---|---|---|---|---|
| 网络丢失/未 validated | 取消 slot、取消/忽略 fetch | DISCARDED_ABORTED（已提交时 STALE） | **仅失效当前 slotToken；不递增 profileGeneration/subscriptionEpoch，不清池/分数** | 保持 lastConfirmedProfile；不加载默认 profile；不扣节点分 |
| 网络/profile 变化（validated） | 取消 slot、忽略旧 fetch | DISCARDED_ABORTED / STALE | coordinatorEpoch++；新 profile 初始化其 profileGeneration；旧 profile 数据保存 | 旧 profile 被离开时不清池/不重置；已读字节记账 |
| 活跃订阅切换 | 取消 slot、取消/忽略 fetch | DISCARDED_ABORTED / STALE | coordinatorEpoch++ + 目标订阅/profile 初始化；旧订阅保存 | 不阻塞目标连接 |
| 订阅删除 | 取消该订阅全部任务 | DISCARDED_ABORTED / STALE | coordinatorEpoch++ + subscription tombstone epoch | 禁止晚到重建目录/池/索引 |
| 订阅 URL/凭据变更 | 取消 slot/fetch | DISCARDED_ABORTED / STALE | subscriptionEpoch++ + profileGeneration++ + configVersion++ | 清空该订阅旧来源数据 |
| 正常订阅 fetch 返回新节点 | **不取消** slot/fetch | 无影响 | 仅 fetchGeneration++ | 只更新 catalog/队列；提交校验订阅存在/epoch |
| 手动立即刷新（已连接） | 取消当前 scheduled slot | DISCARDED_ABORTED | **仅失效 slotToken；不递增 profileGeneration/不废弃已完成样本；fetchGeneration++** | 拉取新批+单飞优先队列，不使用 2 路 Bootstrap |
| 手动立即刷新（未连接/空池） | 取消现有 slot/fetch | DISCARDED_ABORTED/STALE | 同上（配置不变不废弃旧样本） | 可走 Bootstrap Wave（未连接例外） |
| 手动锁定节点 / autoSelect 切换（非立即点击） | **不取消**当前 slot | 可正常 COMMITTED | selectionVersion++，不递增样本 generation | 结果可写参与节点评分；切换步骤检查最新 selectionVersion，手动模式不自动切换 |
| 用户手动点击节点立即切换 | **取消当前 slot** | DISCARDED_ABORTED | selectionVersion++；仅失效 slotToken | 切换与候选 slot 互斥；先 abort 在途 slot 再执行手动切换+验证/回滚 |
| 修改 test URL/sampleBytes/latencyUrl | 取消当前 slot | DISCARDED_ABORTED | profileGeneration++ + configVersion++ | 旧样本标 stale_source，不跨 URL 比较；新配置下一槽生效 |
| 修改并发/refreshInterval/诊断开关 | 不取消 | 可 COMMITTED | configVersion（非样本口径）或仅调度版本 | 仅影响后续调度；诊断关闭不删已有文件 |
| VPN 停止/onRevoke | 取消 slot/fetch | DISCARDED_ABORTED | coordinatorEpoch++ | 保存队列；进入 IDLE（VPN_DISCONNECTED） |
| 当前节点健康失败 | 先暂缓计数；窗口结束复检失败则 abort 候选 slot/fetch | DISCARDED_ABORTED（若已被中止） | coordinatorEpoch/selectionVersion（如切换） | 优先 ordered-pool failover；不因探针窗口单次失败误切换 |
| 进程被杀/重启 | 无显式取消 | 无样本；写 slot_recovered_abandoned 事件 | 启动时 epoch 重建 | 不扣节点；不补跑过期槽 |
| 配置/手动操作快速重复 | 合并/覆盖最新目标 | 过期结果 STALE | 最新作用域递增 | 只允许最新合法结果提交 |

预算/时间/取消实现前提：

- `SharedProbeSession` 新增 `probeLatency(node)`、`probeRoutine(node, bytes)`、`probeConfirm(node, bytes)`、`probeActiveCalibration`；接口带 `CancellationSignal`；平台适配器在取消时关闭当前 socket/core 请求并返回 `CANCELLED`；`cancel()` 后不再发新请求，最长停止时延目标 ≤1s（以关闭 socket 时间为准）。
- `HttpSubscriptionFetcher` 增加取消/中止能力（至少断开连接/关闭流）；若平台无法立即中断阻塞读，协调器不得等待其返回才切换目标，旧 fetch 结果凭 generation 丢弃。
- `SocksHttpClient` 每个 `requestOnce`/完整请求使用单一总 deadline（重定向各跳共享剩余时间），任何超时/取消都关闭 socket；重定向上限 4 跳，总耗时受 `timeoutMs` 限制。
- `ActivePathChecker.checkStructured(timeout)` 返回 `{healthy, latencyMs, errorClass}`；`ActivePathChecker.check()` 可保留 Boolean 兼容包装。

### 8.3 失败/回滚/删除/seed 细节

- 切换失败回滚：保持/恢复旧节点并验证健康；候选记 `switchFailed`；冷却递增（2→5→10 分钟）；不覆盖候选已有确认速度，但下次尝试需冷却后新采样。
- 删除订阅 tombstone：存储层提供 `isSubscriptionAlive(id, epoch)`；`saveNodeCatalog/saveProfilePool/saveScores/saveSchedulerState` 事务内校验；删除后任何晚到提交被丢弃并写诊断 `discarded_stale reason=subscription_deleted`；诊断全局行保留但不重建数据。
- 同一订阅内容重复 fetch：仅当节点样本年龄超过 `NODE_SAMPLE_TTL=2h` 或该节点从未测过/进入新一轮 admission 才重新排队；最近的样本不重复测。
- 不可能事件兜底：候选全部被排除/队列空 → `IDLE_NO_CANDIDATES`；全部节点 quarantine → 仅保留当前节点健康检查，按最老 quarantine 到期优先级恢复，不空转。

### 8.4 计量网络与漫游策略（解决 P1-8）

- 判定来源：Android `NetworkCapabilities`（`NOT_METERED`、`NOT_ROAMING`；低 API/无权限时 roaming=UNKNOWN）；Desktop/未知平台默认按 `METERED=UNKNOWN` 视为不计费（不额外惩罚），配置可覆盖。
- 默认策略（参数见 §12）：
  - **Metered 非漫游**（`METERED_MODE=REDUCE`）：常规 slot 间隔延长到 `METERED_SLOT_INTERVAL_MS=900000`（15 分钟）；仍做 ROUTINE 256KB；CONFIRM 仍允许但必须通过预算/冷却（不强制禁用）；Bootstrap 允许（连接优先，最多 1 波、2 路 → 用户可配置）；筛选按正常；写 `paused/metered` 事件记录策略生效但并非完全暂停（等价 `holdReason=METERED_LIMIT` 仅用于下载受限时的 UI 状态说明）。
  - **Roaming**（`ROAMING_MODE=PAUSE_PROBES`）：常规/确认下载暂停（`PAUSED(ROAMING_LIMIT)`，只保留 204 健康检查）；**冷启动 Bootstrap 仍允许**（否则无法在漫游下首次连接），但只允许单路 256KB 首波并需预算允许；用户手动刷新可显式确认后执行一次（写诊断）。
  - **计量 + 限额预算不足**：优先按预算拒绝/暂停下载；Bootstrap 若剩余不足则按 8.1 降级到 1 路/仅缓存。
  - **DEEP 诊断**：`DEEP_ALLOWED_ON_METERED=false`、`DEEP_ALLOWED_ON_ROAMING=false` 默认——计量/漫游下拒绝启动且自动停止现有窗口；用户若显式确认可覆盖（UI 二次确认并记录 override）。
  - **非限额订阅**：Metered/roaming 策略仍生效（作为省流保护，不仅依赖 quotaLimited）；不改变池/分数；恢复不计费/WiFi 后按 now 重新排槽，不补跑。

## 9. 平台适配与生命周期

### 9.1 探针核心与并发模型（解决 P1-4）

- 默认策略：**短生命周期探针核心**，按阶段创建/关闭：
  - FETCH 后延迟筛选：创建一个包含最多 16 个筛选节点的临时核心，筛选/墙钟窗口结束即关闭；
  - Bootstrap Wave：一个波次（≤4 候选）临时核心，波次结束/首个连接取消时关闭；
  - 稳态每个 slot：启动单节点（或当前 slot 节点+confirm 同一节点）临时核心，slot 结束即关闭。每个核心启动/关闭耗时纳入 `probeCoreStartMs/closeMs` 诊断；若实机测试显示 TV 32 位内存/启动开销不可接受，再评估批次内复用（必须作为单独基准测试决策，不允许默认长驻）。
- 临时核心与活跃核心：Android `VapkCore` 临时核心与当前 VPN `CoreController` 并存；`reloadCoreWithPool`、`ExitRegionResolver`、`IpLocationResolver` 的临时核心必须共享全局 `probeCoreMutex` 或显式优先级队列，避免端口冲突/内存峰值/切换并发；候选 slot 期间不主动 reload 活跃核心（健康 failover 需先 abort/等待，见 5.4）；诊断记录 `probe_core_started/closed/failed`，启动失败/异常退出不惩罚节点，连续 3 次暂停调度并暴露错误状态。
- 探针流量必须绕开当前 TUN/VPN：Android 在 `VpnService.Builder` 保持自身应用 disallowed（现有实现/需测试断言），Windows 探针 Xray/Java socket 不走系统代理并只连本地临时端口；增加测试验证“候选测速不被当前节点捕获/不经过当前 TUN”。
- `ProbeCoreStartFail` 重试退避 5~15 分钟（不占每日测速预算，只记 overhead 请求预算如果发送）。

### 9.2 Android 适配约束

- `VapkVpnService` 前台服务持有 coordinator；`NetworkCallback` 回调/定时/UI 手动动作都投递到单一串行 executor（core coordinator 线程模型统一）。
- Android 12+ FGS 启动限制、`BootReceiver`：仅当已授权 VPN 且当前 profile 有可用缓存时自动启动；无网络/存储未解锁时保持 hold，不计算默认 profile；首次安装/无缓存由用户打开 App 后走 Bootstrap。
- Doze/后台限制：不承诺 Doze 期间 5 分钟精准执行；调度器在可运行时执行，恢复后只按 `now` 安排下一槽，不补跑；诊断记录 `lifecycle_doze/background_restricted`（可用平台 API 尽力检测）。
- 播放视频检测：**不实现跨平台不可靠的播放检测**；WARMUP 加速使用 256KB 单飞，默认最多 4 槽；若用户反馈播放敏感，提供设置开关 `WARMUP_ACCELERATION_ENABLED`（默认开）关闭加速。不引入 AudioManager 逻辑作为必需路径。
- `NetworkCapabilities` roaming：API 28+ 使用 `NOT_ROAMING` 能力；低版本/无信息记录 `UNKNOWN`，不因未知暂停；不新增权限。

### 9.3 Windows 适配约束

- 保留 `DesktopNetworkProfile`（2s 缓存；接口解析失败返回 `ResolutionFailed` 不返回默认 profile）；检测睡眠/唤醒/锁屏/用户退出：进程退出保存状态，恢复/重开后不补跑，重新校准。
- 探针核心默认每 slot 单节点临时 Xray 进程；可实测后决定是否复用，复用策略必须不影响活跃 Xray 切换；切换/验证失败回滚旧进程/旧配置。
- 保留 `probe-results.log` 作为兼容摘要，同时写结构化诊断 JSONL；不再双写冲突字段。

## 10. 组合场景矩阵（细化版）

> 所有未特别说明的组合都遵循 8.2 事件-动作矩阵；`→` 表示随后发生，`+` 表示同时发生。矩阵覆盖原文并补齐审核新增项。

### 10.1 启动/缓存/迁移

| 编号 | 组合场景 | 行为 |
|---|---|---|
| C01 | 首次安装+无订阅 | 不启动调度，UI 引导添加订阅 |
| C02 | 首次安装+有订阅+无缓存无 seed | 拉取→204筛选→2路256KB波次→首可用连（provisional/eligible）→WARMUP→稳态 |
| C03 | 首次安装+拉取失败+无缓存 | `BOOTSTRAP_FAILED`，1/5/15min退避（封顶30min），不扣节点分；允许手动重试 |
| C04 | 升级/重装保留 catalog 无 pool | catalog 作为候选来源；按最久未测/hash轮转选候选；先筛/测；不覆盖旧 catalog |
| C05 | 有缓存+缓存健康 | 立即用缓存连接；后台按队列槽巡检 |
| C06 | 有缓存+过期>refreshInterval | 先连缓存；异步拉取元数据/新候选；不阻塞连接；新节点按准入入队 |
| C07 | 有缓存+缓存全部不可达 | 有序池短健康尝试→失败不永久清池；从catalog/seed/新fetch走Bootstrap；旧节点LOW/quarantine跨时间确认 |
| C08 | 其他profile seed+当前无pool | seed折价比较/临时连接；Bootstrap/筛选新候选；自有结果才写当前profile；seed不写自有池 |
| C09 | 有缓存+当前节点健康但分数陈旧 | 不做常规下载测速；effectiveScore随年龄衰减；候选确认后按门槛挑战 |
| C10 | 冷启动+计量/移动数据 | 连接优先；按 8.4：metered 允许单波/2路或降1路 Bootstrap（限额预算允许时）；roaming 仅允许单路256KB必要首连；常规槽按策略延长/暂停；记录METERED/LIMITED |
| C11 | 冷启动+限额预算不足 | 预算足够BOOTSTRAP_MIN_RESERVE才下载；否则仅缓存/seed；无缓存则提示预算耗尽，不超支 |
| C12 | 冷启动+手动锁定节点 | 优先尝试manual节点（若在池/profile可用）；保留manual；不可用时临时池#1，不覆盖manual |
| C13 | 单节点订阅/仅剩当前节点/全部非当前被排除 | 进入`IDLE_NO_CANDIDATES`；不空转、不重复调度当前；保留健康检查等待拉取/手动 |
| C14 | 旧版本升级（有pool/scores/catalog，无新scheduler状态） | 迁移旧分数为legacy低置信+样本；旧manual按autoSelect拆分；启动后直接缓存连接+WARMUP，不走Bootstrap覆盖 |
| C15 | seed成为当前节点 | seed分数×0.7/无分按0；新候选confirm eligible后可挑战；seed节点不进regular队列；用户锁定时尊重 |
| C16 | 订阅返回>16节点/重复相同集合 | catalog保留全部（上限400）；每次公平选≤16筛选；已测且样本<2h不重复排队；重复节点更新元数据 |
| C17 | Bootstrap全部失败/预算耗尽 | `BOOTSTRAP_FAILED`退避/UI提示；不扣节点；记录attempt/原因；可手动重试 |
| C18 | 无VPN权限/用户拒绝弹窗/其他VPN占用 | 不启动真实连接/Bootstrap下载；状态显示权限/被占用，保留池；授权后恢复 |
| C19 | 开机无网络/存储未解锁 | BootReceiver不启动/等待解锁；不读默认profile；有缓存但无网络时NETWORK_HOLD |
| C20 | 调度状态损坏，pool/catalog分别损坏 | 逐文件校验：调度状态损坏→从pool/scores重建队列并WARMUP；pool损坏→seed/catalog；catalog损坏→重新拉取；保留可读文件 |

### 10.2 运行中事件/并发

| 编号 | 组合场景 | 行为 |
|---|---|---|
| R01 | 稳态slot进行中→切换订阅 | 取消slot/fetch，outcome ABORTED/STALE；启动目标订阅；旧队列保存；不重叠探针 |
| R02 | 快速切换A→B→A→C | latest-write-wins/debounce；中间结果全丢弃；诊断记录每次epoch/gen |
| R03 | slot进行中→WiFi掉线/网络切换 | 取消slot不计失败；NETWORK_HOLD或新profile流程；已读字节记账 |
| R04 | slot进行中→回连同profile | 取消旧slot；重置healthFailures/基线；稳定窗后继续；当前连接健康确认 |
| R05 | slot进行中→手动立即刷新（已连接） | 取消当前scheduled slot；拉取新批；单飞优先测试新批（不使用2路并发）；不覆盖旧池；重复点击合并 |
| R06 | slot进行中→手动锁定/关闭autoSelect（未点击新节点） | 不取消当前slot；样本可提交评分；切换步骤检查selectionVersion后跳过自动切换；锁定节点移出队列 |
| R06B | slot进行中→用户手动点击节点立即切换 | **先取消在途slot=ABORTED/不计失败**；selectionVersion++并失效slotToken；再执行手动切换+验证/回滚；与候选slot互斥 |
| R07 | slot进行中→删除当前订阅 | 取消全部任务+tombstone；晚到结果不得重建文件；切下一个订阅或无订阅停止VPN |
| R08 | slot进行中→当前健康失败 | 窗口内首次不计数，窗口后复检；仍失败 abort候选并failover；网络lost立即abort/failover |
| R09 | slot进行中→预算将尽 | 单请求严格准入/逐请求记账；CONFIRM被延后不切换；达限进QUOTA_HOLD；不超支 |
| R10 | slot进行中→Doze/后台受限 | 暂停/延迟执行；恢复后in-flight记abandoned不扣节点；不补跑多槽；最多恢复后立即1槽 |
| R11 | slot进行中→进程被杀/重启 | 持久化队列/样本；恢复写`slot_recovered_abandoned`；无样本/无失败；按now重排 |
| R12 | slot进行中→系统时间前跳/回拨/时区变更 | 运行间隔用monotonic；持久化恢复re-anchor；预算日不重复重置；写clock_event诊断 |
| R13 | slot进行中→修改测速URL/大小/延迟URL | abort当前slot=ABORTED；profileGeneration/configVersion递增；旧样本stale_source；新配置后续生效 |
| R14 | slot进行中→修改并发/refresh/诊断开关 | 不取消当前slot；后续调度使用新配置；诊断开关只影响新写入 |
| R15 | slot进行中→订阅拉取正常返回新节点 | 不取消slot；fetchGeneration递增；catalog原子更新；新候选入pending；不使在途样本失效 |
| R16 | slot进行中→fetch失败/超时/半截 | 保留旧池/队列；退避1/5/15min；不扣节点；诊断记录errorClass |
| R17 | slot进行中→fetch返回0节点/重复/格式警告 | 不覆盖旧池；只更新警告元数据；重复节点不重复入队 |
| R18 | slot进行中→用户断开VPN/停止服务 | 立即取消slot/fetch，保存状态，PAUSED/VPN_DISCONNECTED；不后台耗流 |
| R19 | slot进行中→重新连接VPN | 缓存立即连接；按now排下一槽；不补跑休眠期槽 |
| R20 | slot进行中→切换目标订阅无缓存 | 取消旧任务；目标订阅Bootstrap/seed；旧订阅paused |
| R21 | 切换回旧订阅且旧连接/profile缓存可用 | 恢复旧队列/池；先校验当前profile；可立即连接/继续；不继承旧环境基线 |
| R22 | Bootstrap Wave进行中→切换订阅/网络/删除/锁定/预算耗尽 | 取消未完成下载；已连结果按各自规则；已发请求记账；不启动新并发；Bootstrap结束后按目标状态 |
| R23 | 手动立即刷新在PAUSED状态 | NetworkHold/Doze/VPN断开：先按当前状态解除hold/连接才允许下载；QUOTA_HOLD：仅拉取元数据不下载；连续点击合并 |
| R24 | 候选/CONFIRM/校准/DEEP进行中→当前健康失败/网络lost | 共享PROBE_WINDOW租约：按5.4/8.2；网络lost立即abort+failover；窗口失败复检；不误扣候选 |
| R25 | CONFIRM进行中→切换订阅/锁定/关闭autoSelect/删除/改配置 | 按8.2矩阵：切换/删除/改URL abort/STALE；锁定/autoSelect不abort但切换步骤重新校验selectionVersion |
| R26 | A→B→A 最终回原订阅且原连接健康 | 目标切换若连接仍健康，避免不必要的 runtime reload；恢复队列；只在profile/节点确实不同才切换 |
| R27 | 删除非活动订阅/重建同ID/URL变更但ID不变/凭证轮换 | 删除写tombstone；同ID重建新epoch；URL变更清旧来源数据；凭证轮换成新nodeKey去重，旧清理 |
| R28 | 节点切换/reload过程中发生profile变化/网络掉线 | generation校验使异步reload结果失效；中止验证/恢复旧路径；不把失败归罪候选 |
| R29 | 时钟跳变/跨午夜/设备重启后队列恢复 | 见4.1/7/8；墙钟回拨不重置预算；重启re-anchor；过期槽不补跑 |
| R30 | Windows休眠/唤醒/锁屏/退出应用进行中slot；Android Doze进出 | 休眠/退出暂停并保存；唤醒恢复稳定窗；不补跑；写lifecycle事件 |
| R31 | 用户播放视频/屏幕/充电变化发生在WARMUP或DEEP | 不依赖播放检测；WARMUP可设置关闭；DEEP由用户显式计时窗口，可手动停止；无默认额外当前节点下载 |
| R32 | 探针核心启动失败/崩溃/OOM/端口冲突；活跃核心reload并发 | 记probe_core错误不扣节点；全局probeCoreMutex串行；连续失败暂停调度并退避；reload优先按5.4/failover |
| R33 | 预算在延迟/下载/重试/CONFIRM前跨越上限 | 每个请求前检查剩余，不足则deferred；已发请求按实际记账；不超支；CONFIRM可延后 |
| R34 | 订阅fetch重定向/超时/被取消 | 单请求总deadline；超时/取消不阻塞目标切换；旧结果STALE丢弃不写半成品 |
| R35 | 修改URL/大小+同时网络切换/CONFIRM | 按generation优先级：所有旧结果STALE；新环境/新配置下一槽重新开始 |

### 10.3 网络/profile/平台

| 编号 | 组合场景 | 行为 |
|---|---|---|
| P01 | WiFi→移动数据+新profile有缓存 | 取消旧slot；新profile缓存立即连接；旧profile保存；新profile队列恢复 |
| P02 | WiFi→移动数据+新profile无缓存有seed | seed低置信连接；后台Bootstrap；自有池生成后替换；不改旧profile |
| P03 | 新profile无缓存无seed无catalog | Bootstrap Wave；首连provisional/eligible；不借用无关profile分数 |
| P04 | 同WiFi断线重连（profile同） | 取消在途slot不扣分；healthFailures/基线重置；稳定窗后继续；当前健康确认 |
| P05 | 同SSID但网段/网关变（profile变） | 按新profile；不复用旧分数；诊断记录profile变更 |
| P06 | IPv4消失/IPv6变化/profile指纹变 | 按profile变处理；网络事件记录；不删除旧profile池 |
| P07 | metered属性变化（同profile） | 同profile按8.4：METERED_MODE=REDUCE槽间隔15min/预算/CONFIRM允许；保留池/分数；不重置；写事件 |
| P08 | 飞行模式/无网络 | NETWORK_HOLD；不计算/加载默认profile；不探测不扣分；恢复后按validated和profile比较 |
| P09 | 多profile快速A→B→A→B | latest目标生效；每次取消旧slot；最终只运行最新profile；跨profile分数不合并 |
| P10 | profile间seed交叉引用 | 现有LRU/来源规则；seed不写当前自有池；诊断记录sourceProfileIdHash |
| P11 | 当前profile全部失效+切到有seed的profile | 先failover失败/取消；切后seed临时连接+Bootstrap；不覆盖源profile |
| P12 | 周期检查+NetworkCallback同时触发profile变化 | debounce+去重；只一个有效profile变化事件；epoch只增一次 |
| P13 | 无网络/未validated/captive portal | 见7.1：不重算/不使用DEFAULT_PROFILE_ID；保持NETWORK_HOLD/lastConfirmedProfile |
| P14 | 自身VPN网络回调触发 | 回调过滤TRANSPORT_VPN/自身；不当作物理网络变化 |
| P15 | 计量WiFi热点同profile、漫游变化 | 同profile按8.4切换策略（计量15min槽/漫游PAUSE_PROBES）；DEEP默认拒绝；低API roaming=UNKNOWN不暂停 |
| P16 | 超过12个profile LRU淘汰时旧profile正在暂停/作为seed/当前上下文 | 当前profile与正在使用的seed源保护；淘汰前持久化必要索引；不删除当前连接/队列 |
| P17 | Windows route解析失败/无默认网关 | ResolutionFailed保持lastConfirmedProfile；不映射DEFAULT_PROFILE_ID |
| P18 | 同profile短暂断线重连 | 清理healthFailures/基线/nextSlot；当前健康确认；旧队列继续 |
| P19 | 切换profile时旧连接保留或立即重连 | 优先用新profile缓存快速reload；切换窗口尽量短；维持现有VPN接口不中断；失败保留旧连接并回退 |

### 10.4 节点/评分/限额/诊断

| 编号 | 组合场景 | 行为 |
|---|---|---|
| N01 | routine高但confirm低 | 不切换；记录CONFIRM失败/UNSTABLE；不覆盖当前；候选低置信/复测 |
| N02 | 连续两次低分但同期ActiveHealth异常/DEGRADED | 不淘汰；标记DEGRADED不计失败；环境恢复后复测 |
| N03 | 连续两次低分且ActiveHealth正常 | 单次低分=降权保留池最后位置(LOW_SUSPECT)；连续两次不同slot低分→quarantine 30min并移出活跃池，保留catalog/候选状态，到期低优复测 |
| N04 | 首次SocketTimeout | 单次不淘汰；按环境基线判断DEGRADED或失败；下次复测 |
| N05 | 200但bytes不足/中途断开 | 区分客户端主动截断（成功）与服务端提前截断（TRUNCATED_BODY失败） |
| N06 | DNS轮换到不可达IP | 记录nodeName/server/errorClass；跨时间确认失败；不整组淘汰 |
| N07 | 候选分数接近当前（如 48.0 vs 当前有效 45.0，margin=5） | 未过 margin 不切；记录 decisionCode=REJECT_MARGIN 与输入快照 |
| N08 | 当前0.3Mbps、候选2.0Mbps稳定 | 当前健康但分数陈旧/低置信：按effectiveScore衰减与confirm门槛切换；默认不做active校准 |
| N09 | 当前健康但分数陈旧>2h | confidence 0.7→0.5衰减；不因旧高分永久阻塞；确认候选可挑战 |
| N10 | 手动锁定节点比候选慢 | 不自动切换；候选采样/池更新继续；手动点击节点立即切换（先取消在途slot=ABORTED，再切换验证） |
| N11 | 同名不同uniqueKey / 同uniqueKey不同名 | 按uniqueKey去重；fresh元数据覆盖名称；不重复测同key |
| N12 | 同 endpoint 不同订阅 | nodeKey按订阅隔离；分数不跨订阅共享；诊断sub hash区分 |
| N13 | CONFIRM通过但切换API失败/reload失败/回滚 | 回滚旧节点并验证；候选switchFailed；失败冷却2→5→10min；不覆盖旧池 |
| N14 | 当前旧分高/低×候选confirm高/低×健康/不健康×stale stable | 按6.1/6.3决策矩阵：UNKNOWN不触发不稳定分支；输出decisionCode与输入快照 |
| N15 | 测速URL重定向/文件小于预期/慢启动 | 单请求总deadline；redirect逐跳记账；样本按完整/截断规则判定；记录各跳/errorClass |
| N16 | 全部非当前节点quarantine/池全不可用 | `IDLE_NO_CANDIDATES`或failover失败提示；不空转；到期优先复测；可手动刷新/切订阅 |
| N17 | 订阅凭据轮换`uniqueKey`变/名称同 | 新节点独立测；旧节点留在catalog/历史，样本过期后清理；不误迁移分数 |
| N18 | 冷启动1.0~1.9Mbps兜底节点 | provisional=true可连接/兜底；普通自动切换优先eligible≥2Mbps；持续低分跨槽确认后降权 |
| N19 | 成功切换后多节点交替领先 | MIN_DWELL 10min内不切（除不健康）；失败冷却；旧active回队列延迟复测防乒乓 |
| L11 | DEEP窗口+计量/漫游/限额/播放/候选探针/切换/网络/订阅/进程死亡/时钟 | DEEP为显式限时单飞slot；计量/漫游默认拒绝/自动停止（8.4）；限额不足剩< DEEP_WINDOW_RESERVE拒绝；节点/profile/网络/订阅变化自动停止；进程死亡不续；时钟跳变按单调到期；见11 |
| L12 | 诊断磁盘满/滚动/导出并发/关闭/清除 | 有界队列丢弃计数；不阻塞主流程；关闭不删已有除非用户清除；导出快照/临时文件清理 |
| L13 | 写pool/scores/scheduler状态中间被杀 | 调度状态单文件原子替换+派生快照commitSeq；恢复以调度状态为准，不一致可重建；无半写生效 |

## 11. 诊断功能规范（开关、数据、隐私、分析）

### 11.1 开关与模式

| 配置 | 默认 | 说明 |
|---|---|---|
| `diagnosticsEnabled` | false | 开启写标准 JSONL（scheduler/probe/decision/network/health/events）；关闭不写新事件（已有文件按保留策略保留，除非用户清除） |
| `diagnosticsDeepEnabled` | false（能力开关） | 允许“深度抓取”；实际每次必须用户显式点击开始 15 分钟窗口 |
| `diagnosticsDeepUntilWallMs` | 0 | 深度窗口结束墙钟时间；同时在内存/状态保存 monotonic 到期；到期自动停止 |
| `diagnosticsDeepIncludeXray` | false | 仅在 DEEP 窗口且用户再次确认后，导出最近 N 行 Xray access/error（默认不含，因为含访问域名） |
| `diagnosticsKeepDays` | 7 | 本地诊断文件按天滚动保留 |
| `diagnosticsMaxBytes` | 20 MiB 总量 | 目录总大小上限（非单文件），超限删最旧按日文件 |
| `diagnosticsExportRedact` | true | 导出默认脱敏节点名/endpoint/URL；本地文件按本地隐私说明保存 |

DEEP 规则（解决 D1）：

- 只有用户显式启动才创建窗口；作为 **高优先级单飞 slot 类型**（`DEEP_DIAGNOSTIC`）与常规 slot/CONFIRM/校准共享 `probeMutex`，不得与常规下载并发；启动写 `deep_window_started`，窗口结束/停止写 `deep_window_stopped(reason,bytesUsed,samples)`。
- 窗口内每 2 分钟对当前节点做一次 256KB `DEEP_DIAGNOSTIC`（单次尝试，不重试，timeout 10s）；只记录诊断，不参与评分/切换/淘汰；计入限额订阅预算与计量策略；**计量/漫游默认拒绝启动并自动停止现有窗口**（`DEEP_ALLOWED_ON_METERED=false` / `DEEP_ALLOWED_ON_ROAMING=false`）；限额订阅启动前需 `remaining >= DEEP_WINDOW_RESERVE=8*(256000+4096)=2,080,768` 字节，否则拒绝并提示预算不足；用户显式 override 仅允许非限额/明确确认场景并写诊断 `override=true`。
- 自动停止条件：15 分钟到期（单调时钟）、用户手动停止、当前节点发生变化（热切换/failover/manual 切换）、profile/网络变化、订阅切换/删除、VPN 停止/服务重启、进程死亡/设备重启、预算/计量/漫游限制触发、诊断开关关闭；停止时写 `deep_window_stopped`。
- 15 分钟窗口最多 7~8 次 × (256000+4096) = 1.8~2.0 MiB（`DEEP_WINDOW_RESERVE` 按 8 次预留 2,080,768 字节 ≈1.98 MiB）；不重试；UI 显示预计流量并让用户确认。
- `AUTO_CALIBRATION`（默认关闭，`ALLOW_ACTIVE_CALIBRATION=false`）与 `DEEP_DIAGNOSTIC` 分开：前者仅在需要决策时一次、可更新当前有效分；后者仅诊断绝不更新分数；诊断 `testKind` 与 `kind` 区分两者。

### 11.2 文件布局、写入模型与保留

```text
diagnostics/                          # Android: filesDir/diagnostics；Windows: 数据目录/diagnostics
  meta.json                           # 当前会话/版本/配置快照/schemaVersion；启动/配置变化/升级原子替换
  scheduler-events.jsonl
  probe-samples.jsonl
  decisions.jsonl
  network-events.jsonl
  health.jsonl
  exports/                            # 用户主动导出的 zip 与 manifest
```

- 写入模型：单 writer 线程 + 有界队列（容量 1024；溢出丢弃最旧并累加 dropCount，写一次 `diagnostics_dropped` 汇总事件）；调用方项目构建/入队不阻塞主线程/探针线程；每 1 秒或 64 条批量 flush；`meta.json` 原子写（temp+rename）。
- 文件滚动：`<name>-YYYYMMDD-partNN.jsonl`；按本地日期或单文件 `DIAGNOSTICS_SEGMENT_BYTES=4194304`（4MiB）切分，即使同一天超过 4MiB 也生成新分片，避免单日文件无限增长；目录总大小超过 `diagnosticsMaxBytes` 时按时间删除最旧完整分片/日期文件，当前写入分片不在写入中截断；写失败只在内存/限频一次 `diagnostics_write_error`（写 stderr/logcat/内存 flag，不再递归写 JSONL），不得递归恶化；诊断关闭后不写新事件，已有文件仍按保留期限清理（用户可“清除全部诊断”立即删除）。
- JSONL 一行一 UTF-8 JSON，无多行；损坏半行解析器跳过。每条事件大小上限 8KB（超长错误摘要截断）。
- `meta.json` 包含：`schemaVersion`, `generatedAt`, `appVersion`, `platform`, `osApi`, `deviceModel`, `sessionId`, `configVersion`, `diagnosticsEnabled`, `diagnosticsDeep`, `params`（白名单参数）、`redaction` 说明。**不包含**订阅 URL/token、UUID/password、私钥、自定义 header、节点凭据。
- 导出：用户点击“导出诊断包”→ 一致性快照（先 flush，收集文件+manifest），zip 包含 manifest（`schemaVersion/buildTime/files/redactionApplied/excludedXray/subscriptionNameRedacted`）；默认按 `diagnosticsExportRedact=true` 脱敏节点名/endpoint/URL **及 subscriptionName**（用 subscriptionIdHash 替代，本地 `meta` 保留原值但不进导出包，除非用户显式关闭脱敏）；Android 使用 FileProvider 临时目录/让用户保存到 Download 后清理临时文件；Windows 保存到用户选择目录；导出失败清理临时文件；删除订阅不清空全局 JSONL（保留诊断历史/按用户清除；导出可排除已删除订阅 hash）。

### 11.3 统一字段与 Schema（解决 D2）

通用头（所有事件必须包含；`subscriptionIdHash/subscriptionName/profileId/generation` 等订阅/画像上下文仅在事件相关时必填，全局事件写 `null` 并在 `scope="global|subscription|profile"` 标明）：

```json
{
  "v": 1,
  "schema": "probe-samples/1",
  "eventId": "uuid/递增seq",
  "relatedEventId": "",
  "ts": 1798331800123,
  "monoMs": 12345678,
  "event": "probe_sample",
  "platform": "android|windows",
  "appVersion": "1.0.29",
  "sessionId": "短随机ID",
  "subscriptionIdHash": "本地盐HMAC短ID",
  "subscriptionName": "edgetunnel",
  "profileId": "16hex",
  "generation": 7,
  "configVersion": 3
}
```

- 字段 `platform` 替代旧 `source`；节点来源统一 `nodeSource`；请求尝试数统一 `attempts`。
- 统一 `errorClass` 枚举见 4.2；`errorMessage` 只保存脱敏后的短文本（异常类/状态码/脱敏 host），不得含 query/header/凭据。

#### scheduler-events.jsonl

事件：`scheduler_state_changed`、`subscription_switch`、`subscription_deleted/created/updated`、`manual_switch`、`settings_changed`（白名单配置）、`fetch_started/finished`（含 fetchGeneration/httpStatus/errorClass/durationMs/nodeCount/newCount/duplicateCount/warningsCount/retainedCount）、`queue_admitted`（候选数/公平游标/跳过原因）、`queue_deferred`、`queue_empty`、`slot_scheduled`（slotId/nodeId/nodeName/priority/dueAtWall/mono/jitterMs）、`slot_started`、`slot_deferred`（reason/env）、`slot_skipped`、`slot_finished`、`slot_cancelled`、`slot_recovered_abandoned`、`bootstrap_started/wave/connected/failed`、`probe_core_started/closed/failed`（nodeCount/startMs/error）、`paused/resumed`（holdReason）、`quota_state`、`kernel_clock_event`、`lifecycle_event`（doze/resume/network）、`deep_window_started/stopped`（trigger,until,reason,bytesUsed,samples,override）、`diagnostics_exported/cleared`。

#### probe-samples.jsonl

只记录实际发出请求的样本（延迟筛选/延迟槽/routine/confirm/校准/诊断）；`outcome` 仅 `COMMITTED|DISCARDED_ABORTED|DISCARDED_STALE`。

```json
{
  "v": 1,
  "event": "probe_sample",
  "eventId": "…",
  "relatedEventId": "slot-123",
  "ts": 1798331800123,
  "monoMs": 12345678,
  "platform": "android",
  "subscriptionIdHash": "…",
  "subscriptionName": "edgetunnel",
  "profileId": "…",
  "generation": 7,
  "configVersion": 3,
  "slotId": "slot-123",
  "nodeId": "local-salt-hmac-12",
  "nodeSource": "FRESH|SCREENED_PENDING|HISTORICAL|SEED|CATALOG|ACTIVE",
  "nodeName": "CF移动优选16",
  "endpointHash": "…",
  "endpoint": "104.26.15.101:443",
  "testKind": "LATENCY_SCREEN|LATENCY_SLOT|ROUTINE|CONFIRM|ACTIVE_CALIBRATION|DEEP_DIAGNOSTIC",
  "sampleBytesExpected": 256000,
  "speedUrlKey": "sha256-12",
  "latencyUrlKey": "sha256-12",
  "probeCoreStartMs": 180,
  "outcome": "COMMITTED",
  "outcomeReason": "",
  "environment": "OK|DEGRADED|UNKNOWN",
  "baselineRttMs": 950,
  "degradedReason": "",
  "latency": {
    "attempts": 1,
    "status": 204,
    "durationMs": 950,
    "timeoutMs": 8000,
    "errorClass": "NONE"
  },
  "download": {
    "attempts": 1,
    "status": 200,
    "expectedBytes": 256000,
    "contentLength": 1048576,
    "bytesRead": 256000,
    "truncatedByLimit": true,
    "truncatedByServer": false,
    "totalMs": 1500,
    "responseMs": 420,
    "bodyMs": 380,
    "speedMbps": 5.39,
    "retries": 0,
    "errorClass": "NONE",
    "errorMessage": ""
  },
  "scoreBefore": 41.3,
  "scoreAfter": 47.6,
  "eligibleAfter": true,
  "provisionalAfter": false,
  "stableAfter": false,
  "lowStreak": 0,
  "failStreak": 0
}
```

- `speedUrlKey/latencyUrlKey`：对测试 URL 去 query/userinfo 后 hash（默认 URL 也 hash）；自定义 URL 的完整 path/query 不落盘，诊断仅凭 key 区分及本地 `meta` 白名单默认 host。
- `LATENCY_SCREEN` 的 download 段为 `null`；`LATENCY_SLOT` 与下载同一条样本；延迟/下载错误分别记录，`totalMs` 为整个请求（含重试合计字段另存 `attempts`、`download.totalMs` 为最后一次/合计需明确：统一定义 `download.totalMs` 为所有尝试累计，`lastAttemptMs` 记录最后一次）。
- `readyAt`/`slotId`/`relatedEventId` 关联调度上下文；slot 内节点尝试与 `slot_started` 可关联。

#### decisions.jsonl

包含结构化 `decisionCode`（`SWITCH_ACCEPTED`、`REJECT_NOT_ELIGIBLE`、`REJECT_MARGIN`、`REJECT_NOT_STABLE`、`REJECT_COOLDOWN`、`REJECT_DWELL`、`REJECT_MANUAL_LOCK`、`REJECT_CONFIRM_DEFERRED_BUDGET`、`FAILOVER_ACCEPTED`、`FAILOVER_NO_CONFIRM`、`ROLLBACK`）与输入：

```json
{
  "v": 1,
  "event": "switch_decision",
  "eventId": "…",
  "relatedEventId": "slot-123",
  "ts": 1798331800123,
  "subscriptionIdHash": "…",
  "profileId": "…",
  "generation": 7,
  "mode": "auto|manual|bootstrap|failover",
  "decisionCode": "REJECT_MARGIN",
  "current": {
    "nodeId": "…", "nodeName": "…", "lastScore": 55.0,
    "scoreSource": "ACTIVE_HISTORY|SEED|LEGACY|NONE",
    "scoreAgeMs": 3600000, "confidenceFactor": 0.90,
    "sourceFactor": 1.0, "referenceSpeedMbps": 5.5,
    "effectiveScore": 49.5, "lastSpeedMbps": 6.1,
    "stableEffective": "TRUE|FALSE|UNKNOWN", "eligibleEffective": "TRUE|FALSE|UNKNOWN",
    "healthy": true
  },
  "candidate": {
    "nodeId": "…", "nodeName": "…",
    "routineMedianSpeedMbps": 8.9, "routineScore": 48.1,
    "confirmSpeedMbps": 9.7, "confirmScore": 51.9,
    "confirmValid": true, "temporalStable": true, "confidence": 1.0
  },
  "thresholds": {"switchMargin": 5.0, "speedRatio": 1.20},
  "decision": "REJECTED",
  "reason": "confirmScore 51.9 < currentEffectiveScore 49.5 + switchMargin 5.0 = 54.5 (REJECT_MARGIN)",
  "switchResult": "SKIPPED|SUCCESS|FAILED|ROLLED_BACK",
  "switchDurationMs": 0,
  "cooldownUntilWallMs": 0
}
```

另记录事件：`node_quarantined`（原因、连续低分/失败、到期）、`node_restored`、`failover_attempt`、`seed_selected`、`pool_rebuilt`（commitSeq/被淘汰节点）、`dns_rotation_suspect`（同 hostname 连续不同解析/失败）。

#### network-events.jsonl / health.jsonl

- network：`eventId/ts/platform/profileIdBefore/After/resolutionStatus(RESOLVED|NO_NETWORK|FAILED)/transport/validated/metered/roaming(TRUE|FALSE|UNKNOWN)/callbackKind/debounceMs/stabilizeUntilWallMs/source(android_callback|desktop_poll|lifecycle_resume)`；与 scheduler 事件用同 `eventId`/ts 关联。
- health：`eventId/relatedSlotId`、`profileId`、`activeNodeId/Name`、`healthy`、`latencyMs`、`timeoutMs`、`errorClass`、`duringProbeWindow`、`baselineMedianMs`、`consecutiveFailures`、`action`（`none|failover_started|suppressed_during_probe|recheck_after_probe|delayed_degraded`）、`reason`。

### 11.4 隐私与安全（解决 D3）

- **绝对禁止写入**：订阅完整 URL/query/token、订阅自定义 header/User-Agent 中的敏感值、节点 UUID/password/cipher/Reality 私钥/ShortId、VPN/TLS 密钥、设备序列号/手机号/定位/SSID/BSSID、系统代理凭据。
- 允许写入：
  - `subscriptionIdHash`、`profileId`、`nodeId=HMAC-SHA256(installSalt, uniqueKey)` 截短（installSalt 本地随机生成，卸载重置；导出不包含 salt）；
  - `nodeName`、`endpoint` 在本地标准日志中可按开关记录（默认记录便于本地诊断），导出默认脱敏（`endpointHash`/`nodeNameHash` 或用户确认保留原值）；提供预览/脱敏导出。
  - `latencyUrlKey/speedUrlKey` 仅 hash；`errorMessage` 仅白名单脱敏字段（异常名/状态码/host 脱敏，截断 256 字符）。
  - 不记录响应 body/内容。
- Xray access/error 日志含访问目标域名：DEEP 默认**不**采集；只有 `diagnosticsDeepIncludeXray=true` 且用户再次确认时，单独文件、仅保留当前 15 分钟窗口尾部、导出默认剔除；写 `meta` 记录该状态。
- 诊断文件本地明文存储，设置页说明位置/隐私/导出风险；提供“清除全部诊断数据”和关闭诊断；关闭不自动删除已有文件（用户可选清除）；Android 导出使用 FileProvider/临时目录并清理；Windows 导出目录权限遵循用户配置。
- 删除订阅：清理该订阅调度/池/目录文件；诊断全局 JSONL 不重写其他订阅行，保留为历史（保留期满清理）；提供按订阅 hash 导出排除/清除全部诊断。

### 11.5 诊断写入可靠性与分析用法（解决 D4/D5）

- 写入线程/队列/溢出/flush/滚动/导出 manifest/关闭清除策略见 11.2；诊断写失败最多每 10 分钟尝试记一次 `diagnostics_write_error` 到内存日志，不能阻塞调度；磁盘满时丢弃诊断但不丢业务状态。
- 导出包 manifest：`schemaVersion`、`exportedAt`、`appVersion`、`platform`、`files[]`、`redactionApplied`、`deepWindowIncluded`、`xrayIncluded=false`、`buildInfo`。
- 分析对齐查询（对应 5 个诊断目标）：

```bash
# 1) 某时段所有失败/丢弃/延后（含环境原因/预算/取消）
jq -c 'select(.event=="probe_sample" and .outcome!="COMMITTED")' probe-samples.jsonl
jq -c 'select(.event=="slot_deferred" or .event=="slot_cancelled" or .event=="paused")' scheduler-events.jsonl

# 2) 按时间查看测速趋势（区分 routine/confirm/DEEP 与字节数）
jq -r 'select(.event=="probe_sample") | [.ts,.slotId,.nodeName,.testKind,.environment,.outcome,(.download.speedMbps // 0),(.download.bytesRead // 0),(.download.bodyMs // 0),(.download.errorClass // "")] | @tsv' probe-samples.jsonl | sort -n

# 3) 为什么切/没切
jq -c 'select(.event=="switch_decision") | {ts,decisionCode,decision,reason,current,candidate,switchResult}' decisions.jsonl

# 4) 对齐网络/健康/槽窗口
jq -r 'select(.event=="network_event" or .event=="active_health" or .event=="slot_deferred" or .event=="slot_cancelled") | [.ts,.event,(.profileId // ""),(.reason // .action // .resolutionStatus // "")] | @tsv' network-events.jsonl health.jsonl scheduler-events.jsonl | sort -n

# 5) 按 10 分钟窗口看是否整组低速/环境抖动
jq -r 'select(.event=="probe_sample" and .testKind=="ROUTINE") | [.ts,.profileId,.nodeId,.download.speedMbps,.environment] | @tsv' probe-samples.jsonl
```

必须能回答：为何没测/没切/暂停（队列/预算/环境/锁定/失败）；单节点低分 vs 环境低分（对照 health/network/同窗口多节点）；当前节点掉速时 DEEP 曲线与切换/健康动作的因果关系；预算是否被 CONFIRM/DEEP/重试/取消超支。验收时用模拟诊断包跑通这些查询。

## 12. 默认参数（冻结单值，全部入 core）

| 参数 | 默认值 | 说明 |
|---|---|---|
| `SLOT_INTERVAL_MS` | 300000（5 分钟） | 稳定期槽间隔 |
| `SLOT_JITTER_MS` | ±15000 | 随机错峰 |
| `WARMUP_SLOT_INTERVAL_MS` | 120000（2 分钟） | 首连后前 4 个槽加速（可关） |
| `WARMUP_SLOT_COUNT` | 4 | 之后回 5 分钟 |
| `SLOT_OVERFLOW_GUARD_MS` | 5000 | 槽超时后的最小间隔 |
| `BATCH_FETCH_MAX_NODES` | 16 | 每次取新候选上限（入筛选，非丢弃 catalog） |
| `NEW_QUEUE_MAX` | 10 | 当前轮准入的 newQueue 上限（newQueue ⊂ SCREENED_PENDING） |
| `NEW_QUEUE_LOW_WATER` | 2 | newQueue 低于此值触发补位/预取 |
| `SCREENED_PENDING_MAX` | 24 | 已筛选待测缓冲上限（包含被准入的 newQueue） |
| `SCREEN_CONCURRENCY` | 4 | 204 筛选并发 |
| `SCREEN_TIMEOUT_MS` | 5000 | 筛选单节点超时 |
| `SCREEN_WALL_DEADLINE_MS` | 8000 | 筛选总墙钟窗口 |
| `BOOTSTRAP_WAVE_SIZE` | 4 | 冷启动每波候选数 |
| `BOOTSTRAP_WAVE_CONCURRENCY` | 2 | 仅未连接时可并行 |
| `BOOTSTRAP_FETCH_TIMEOUT_MS` | 15000 | 冷启动订阅拉取超时 |
| `BOOTSTRAP_SAMPLE_TIMEOUT_MS` | 12000 | 冷启动首下载超时（单请求总 deadline） |
| `BOOTSTRAP_MIN_SPEED_MBPS` | 1.0 | provisional 首连门槛 |
| `ROUTINE_SAMPLE_BYTES` | 256000 | 常规巡检样本（bodyDuration 计算） |
| `CONFIRM_SAMPLE_BYTES` | 1048576 | 挑战确认样本 |
| `LATENCY_SLOT_TIMEOUT_MS` | 8000 | slot 内 204 延迟超时（含重试预留 2×(0+4096)） |
| `ROUTINE_TIMEOUT_MS` | 15000 | routine 单请求总 deadline |
| `ROUTINE_RETRY_TIMEOUT_MS` | 8000 | 仅非 timeout 失败允许一次重试 |
| `CONFIRM_TIMEOUT_MS` | 20000 | confirm 单请求总 deadline，**不重试** |
| `PROBE_WINDOW_MAX_MS` | 60000 | 整槽探针窗口租约上限（8+15+8+20=51s + 余量） |
| `RETEST_RESERVE_RATIO` | 1/3 | newQueue 非空时每 3 槽预留 1 槽复测 |
| `MIN_FETCH_INTERVAL_MS` | 1800000（30 分钟） | 两次拉取最小间隔 |
| `FETCH_BACKOFF_MS` | 1m/5m/15m，封顶30m | 拉取失败退避 |
| `MAX_RETEST_AGE_MS` | 10800000（180 分钟） | 超龄历史节点强制插队一次 |
| `NODE_SAMPLE_TTL_MS` | 7200000（2 小时） | 同节点样本在此期内不重复排队 |
| `ACTIVE_SCORE_FULL_CONF_MS` | 1800000（30 分钟） | confidence=1.0 |
| `ACTIVE_SCORE_TTL_MS` | 7200000（2 小时） | 之后 stable/eligible=UNKNOWN |
| `ACTIVE_SCORE_MAX_AGE_MS` | 21600000（6 小时） | confidence 50% 下限 |
| `SWITCH_MARGIN` | 5.0 | 继承 ScoringConfig |
| `SPEED_RATIO_THRESHOLD` | 1.20 | clearlyFaster/确认分支 |
| `MIN_DWELL_MS` | 600000（10 分钟） | 成功切换后驻留 |
| `SWITCH_FAIL_COOLDOWN_MS` | 2m→5m→10m | 失败/回滚冷却 |
| `LOW_SPEED_STREAK_DEMOTE` | 2 个不同槽 | 连续低分降权 |
| `QUARANTINE_INITIAL_MS` | 1800000（30 分钟） | 指数退避封顶 2h |
| `ALLOW_ACTIVE_CALIBRATION` | false | 默认严格不测当前节点 |
| `DEGRADED_DEFER_MAX_MS` | 900000（15 分钟） | 环境异常最长延后后标记采样 |
| `BOOTSTRAP_MIN_RESERVE_BYTES` | 2*(256000+4096) | 限额 Bootstrap 最低预算 |
| `REQUEST_OVERHEAD_BYTES` | 4096 | 每次请求记账开销估算 |
| `MAX_VALID_SAMPLES` | 3 | 有效速度样本窗口 |
| `RECENT_OUTCOMES_WINDOW` | 5 | successRate 窗口 |
| `POOL_MAX` | 8 | 池容量 |
| `METERED_MODE` | REDUCE | 计量网络策略：延长槽间隔，不禁用全部 |
| `METERED_SLOT_INTERVAL_MS` | 900000（15 分钟） | 计量网络下稳定巡检间隔 |
| `ROAMING_MODE` | PAUSE_PROBES | 漫游时暂停常规下载探针 |
| `BOOTSTRAP_ALLOWED_ON_METERED` | true | 计量网络仍允许首连 Bootstrap（单波、预算允许） |
| `BOOTSTRAP_ALLOWED_ON_ROAMING` | true | 漫游下仅允许必要首连 Bootstrap（单路 256KB） |
| `DEEP_ALLOWED_ON_METERED` | false | DEEP 默认禁止在计量网络启动/继续 |
| `DEEP_ALLOWED_ON_ROAMING` | false | DEEP 默认禁止在漫游启动/继续 |
| `DIAGNOSTICS_MAX_BYTES` | 20971520 | 目录总上限 |
| `DIAGNOSTICS_SEGMENT_BYTES` | 4194304 | 单文件同日分片上限（4MiB） |
| `DIAGNOSTICS_KEEP_DAYS` | 7 | 保留天数 |
| `DEEP_WINDOW_MINUTES` | 15 | 显式限时窗口 |
| `DEEP_WINDOW_RESERVE_BYTES` | 2080768 | 8*(256000+4096)，限额订阅启动 DEEP 的预算门槛 |
| `DEEP_SAMPLE_INTERVAL_MS` | 120000（2 分钟） | 当前节点诊断采样间隔 |
| `DEEP_SAMPLE_BYTES` | 256000 | 诊断样本大小 |
| `DEEP_SAMPLE_TIMEOUT_MS` | 10000 | 诊断采样单次超时（不重试） |

补充：现有 `refreshIntervalMinutes` 保留为订阅元数据拉取/过期检查间隔；`speedTestBytes` 迁移为 `confirmSampleBytes` 默认 1MiB；最新设置迁移由 `PreferenceMigrations` 统一处理。表中参数不再使用范围模糊值。

## 13. 与现有代码的映射（下一步实现清单，不改代码）

1. `core` 新增：
   - `model/SchedulerModels.kt`：NodeSample、NodeCandidateState、SampleOutcome/Kind/ErrorClass、SchedulerSnapshot；
   - `probe`：可取消探针接口（CancellationSignal/ProbeHandle）、`probeLatency/probeRoutine/probeConfirm`；统一 `ProbeCalculator` body 口径与单请求总 deadline；
   - `refresh/NodeScheduler` 或 `IncrementalRefreshCoordinator`：状态机、队列、准入、Bootstrap、generation 提交守卫、切换策略 `IncrementalSwitchPolicy`；
   - `diagnostics/DiagnosticsSink` + schema/序列化/脱敏器/滚动 writer；
   - `profile/NetworkProfileResolver` 接口区分 `Resolved/NoNetwork/ResolutionFailed`（平台实现返回）。
2. Android：
   - `AppRepository`/`AppPreferences` 增加 scheduler 状态存储（单文件原子 snapshot）、诊断配置、manual/autoSelected 分离迁移、`schedulerKey`；`AppRepository` 现为 SharedPreferences+JSON，需新增 profile 目录文件读写 API 与提交事务校验（订阅 alive/tombstone）；
   - `VapkVpnService`/`BackgroundUpdateManager`：替换单线程整轮刷新为 coordinator 事件驱动；NetworkCallback 回调投递；ActivePathChecker 改结构化；切换/验证/回滚适配 `switchNode`/`reloadCoreWithPool`；BootReceiver 约束；探针核心短生命周期与全局 mutex；
   - `SettingsActivity`/UI：诊断开关/深度窗口/导出/清除/状态提示；`AppDefaults` 迁移；节点列表显示当前锁定/池排序语义保持。
3. Desktop：
   - `DesktopController` 同步接入 coordinator；`ProbeService` 单 slot/波次探针生命周期与取消；`DesktopStore` 增加 scheduler 状态/诊断存储/迁移；`DesktopNetworkProfile` 支持 `ResolutionFailed/NoNetwork` 与睡眠恢复；`Main.kt` 设置 UI 诊断开关/导出；
   - Windows 切换验证/回滚（XrayProcess 重启失败恢复旧配置）。
4. 兼容迁移：
   - 旧 `RefreshEngine` 保留给“首次安装/手动刷新/旧数据迁移”兼容路径，新调度器通过同一 `SubscriptionRefreshService`/`SharedProbeSession` 能力逐步替换；旧 `pool/scores/catalog` 读入为 legacy 状态，不触发一次性覆盖；旧 `manual_node` 按 `autoSelect` 拆分；旧 `last_update` 仅用于拉取过期检查；
   - `StartupPlanner`、`NodePoolCurator`、`NodePoolMaintenance`、`Demo`/UI 节点列表需按新池语义（active 固定首）回归；旧 `StabilityPlanner` 仅在旧 RefreshEngine 兼容分支使用，新调度不再调用。

## 14. 测试与验收标准

### 14.1 单元测试（core，假时钟/假探针/假网络/故障注入）

- 队列准入/容量/轮转/反饥饿/空队列；`newQueue<=2` 预取与失败退避；
- 采样口径：256KB/1MB body 计时（含 20/50/100Mbps 边界与 <256KB legacy）、客户端截断 vs 服务端截断、重定向总 deadline；
- 生效分公式、confidence 单调、UNKNOWN stable 不触发不稳定分支、两阶段挑战决策、margin/ratio/dwell/cooldown；
- 低分两次跨槽降权/quarantine 到期恢复、DEGRADED 不计失败、provisional 首连与后续 eligible 替换；
- 事件-动作矩阵（8.2）每一行测试：取消/outcome/generation/字节记账；快速 A→B→A→C last-write-wins；删除 tombstone 晚到提交被拒；正常 fetch 不失效在途 slot；
- 预算预留/逐请求记账/取消字节/日切与时钟回拨/限额与非限额语义；
- 网络状态机：NoNetwork/ResolutionFailed 不读默认 profile；自身 VPN 回调忽略；同 profile 重连清理；多 profile LRU 保护；
- 持久化/迁移：原子快照、半写/损坏、commitSeq 重建、legacy 分数低置信、manual/autoSelected 拆分、orphan slot；
- 诊断 schema 验证（必填/枚举/关联 eventId）、滚动大小、有界队列丢弃计数、脱敏扫描（断言导出/文件中不含 token/UUID/password/query/header）。

### 14.2 集成与实机验收（量化）

- Android 24+：首次安装空池/有缓存/seed/网络切换/多订阅快速切换/删除/Doze/VPN revoke/进程被杀/BootReceiver/诊断开关与导出；参考 WiFi 下首次可用 **p95 ≤15s**（订阅源可达；超时/重试场景单列统计），常规稳态 **平均附加带宽 ≤0.05Mbps**、单次峰值 256KB 下载，当前节点常规无下载测速（默认关闭校准）。
- 电视盒子（32 位 ARM）：连续运行 ≥24h，内存/CPU/探针核心启动耗时记录；每 5 分钟槽单飞；当前节点不进队列；网络抖动注入（代理限速/丢包工具设置固定参数）时旧好池不被整批覆盖，候选仅在跨时间/确认后切换；人为制造当前节点低速时 failover/有效分决策符合预期。
- Windows：与 Android 共用同一参数/schema；休眠唤醒、route print 失败不映射默认 profile、Xray 切换失败回滚、诊断导出；
- DEEP：显式启动 15 分钟窗口，记录约 7~8 个当前节点样本，自动停止条件全部覆盖；预算/计量超限时拒绝或停止；
- 每个 §10 场景编号映射到自动化用例或真机脚本（用例 ID 如 `C01_…`/`R01_…`/`P01_…`/`N01_…`/`L11_…`），验收检查表逐项打勾。

## 15. 已冻结决策与剩余开放问题

### 已冻结（本版默认）

1. 常规巡检不测当前节点；`ALLOW_ACTIVE_CALIBRATION=false`；只保留当前节点 204 健康检查。
2. 常规样本 256KB + CONFIRM 1MiB；移除 65KB 快速速度口径；256KB/1MiB 统一 bodyDuration 口径（核心需修复边界）。
3. 稳态 5 分钟单飞槽；Bootstrap 仅未连接阶段 2 路并发，首连后立即取消剩余并发。
4. 订阅元数据拉取与候选准入解耦；候选按 16 拉取/10 准入/Pending 24 公平轮转；复测槽占 1/3（newQueue 非空时）。
5. 探针核心默认短生命周期（按筛选/波次/单槽创建关闭）；复用仅在实机基准证明必要后另立变更。
6. 网络无 validated/解析失败不重算/不写 DEFAULT_PROFILE_ID；删除订阅 tombstone 防重建。
7. 诊断默认关闭；标准 JSONL 本地 7 天/20MiB；DEEP 需用户显式点击 15 分钟窗口且单飞。

### 仍需产品/实现确认（不阻塞本文档基线）

1. 是否真的需要非限额订阅也强制设备级日测速预算（当前保留现有 `quotaLimited` 语义）。
2. WARMUP 默认开启（4 个 2 分钟槽）是否对所有电视用户可接受，还是首次启动后仅在充电/空闲时开启。
3. 允许当前节点按需校准的 UI 开关是否暴露给普通用户，或仅诊断/高级设置。
4. 是否需要在未来把订阅元数据拉取也改成显式周期任务（当前沿用 refreshIntervalMinutes 触发）。
5. 探针核心在低端手机/电视实测启动耗时后是否需要批次复用；属于实施基准后的参数调整。
