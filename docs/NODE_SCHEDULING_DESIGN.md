# Vapk 自适应节点巡检、调度与诊断设计（当前实现）

日期：2026-12-29  
状态：本文描述基础调度机制与 v1.0.44 旧基线参考（对齐 1.0.47 代码）；当前 Android / Windows 默认且唯一的调度策略是相对 Top 8 与 active 自动校准，见 [RELATIVE_TOP8_SCHEDULING_DESIGN.md](RELATIVE_TOP8_SCHEDULING_DESIGN.md)。默认参数以 `core/config/AppDefaults.kt` 为准。

## 1. 目标

- 订阅拉取、延迟筛选、速度采样与切换解耦：拉取便宜、测速错峰、当前节点少打扰。
- 稳态每 5 分钟只测 1 个非当前节点：ROUTINE 256KB 小样本，必要时同槽 CONFIRM 1MiB 确认。
- 历史好节点跨时间复测；新批次不一次清空旧池；候选必须确认并满足迟滞/驻留门槛才热切换。
- 冷启动/无可用池走 Bootstrap 快路径，首个可用节点先连上，再后台复测选优。
- 网络切换、订阅变更/删除、手动刷新/锁定、限额、计量、漫游、进程死亡、时钟跳变都有确定的状态与防护。
- 诊断默认关闭；开启后记录脱敏本地 JSONL，提供 15 分钟显式深度诊断窗口与脱敏导出。
- 所有策略、默认参数、schema 在 `core`，Android/Windows 只做适配。

## 2. 核心组成

```text
core/scheduler/
  SchedulerModels.kt         状态、样本、候选状态、快照、枚举
  SchedulerEngine.kt         队列/筛选/槽位计划/样本提交/评分决策/预算日
  IncrementalSwitchPolicy.kt 置信度衰减、CONFIRM 触发、切换门槛与决策码
  SchedulerCoordinator.kt    文件快照存储、状态机编排、拉取/筛选/Bootstrap/
                             slot/手动刷新/全量刷新/DEEP/健康 failover/手动切换
  SchedulerSnapshotCodec.kt  JSON 快照编解码
  Diagnostics.kt             DiagnosticsSink、隐私脱敏、JSONL 行生成
  DiagnosticsFileWriter.kt   单 writer、有界队列、分片滚动、meta.json
  DiagnosticsExporter.kt     脱敏 ZIP 导出与清除
  -> 默认参数：core/config/AppDefaults.kt
```

平台入口：

- Android：`BackgroundUpdateManager`（RefreshStore/RefreshRuntime 适配、调度线程、周期 tick/网络回调/Deep/诊断导出）+ `VapkVpnService`（连接、热切换/重载、健康回退）+ `AndroidProbeSession`（临时 Libv2ray 核心 + `SharedProbeSession`）。
- Windows：`DesktopController`（同职责）+ `DesktopProbeSession`（临时 Xray 进程）+ `DesktopStore`/`DesktopNetworkProfile`。
- `RefreshEngine` 不属于运行路径，仅保留旧兼容/测试；不要在新功能中调用。

## 3. 数据模型与持久化

### 3.1 快照

每个 `(subscriptionId, profileId)` 保存一个 `SchedulerSnapshot`（`scheduler_<profileId>.json`，原子 temp+rename）：

- 代际/守卫：`coordinatorEpoch`、`subscriptionEpoch`、`profileGeneration`、`configVersion/configFingerprint`、`selectionVersion`、`fetchGeneration`、`ownerBootId/ownerSessionId`。
- 状态：`state`、`holdReason`、`activeNodeKey`、`manualNodeKey`、`autoSelectedNodeKey`、`lastGoodNodeKey`。
- 队列：`screenedPending`（≤24，含 `admittedKeys` ≤10）、`admittedKeys`、`slotCounter`、`inFlight`、`nextSlotDueAtMs`、`lastFetchStartedAtMs`、`fetchFailureCount/fetchBackoffUntilMs`。
- 候选：`candidates: Map<nodeKey, NodeCandidateState>`（节点、来源、有效 ROUTINE 样本最多 3、最近尝试结果 5、routine/confirm 中位数/评分、eligibility/stable/provisional、streaks、隔离、切换冷却/驻留时间戳、screened latency、`retestAfterMs`）。
- 预算：`DailyBudgetState`（`dayKey/dayStartWallMs/dayStartElapsedMs/usedBytes/bootId`）。

`SchedulerStateStore` 实现（`FileSchedulerStateStore`）：

- 快照文件位于 `<profilesDir(subId)>/scheduler_<profileId>.json`；
- 订阅删除写 tombstone（`tombstones/deleted_<hash>.tombstone`），保存/读取快照前检查 tombstone，防止迟到写回；
- `subscriptionEpoch(subId)` 持久化在 `tombstones/epoch_<hash>`，订阅 URL/凭据变更时递增，旧拉取结果按 generation 丢弃。

### 3.2 枚举与样本

- `SchedulerState`：`NO_SUBSCRIPTION / IDLE / PAUSED / FETCHING / SCREENING / BOOTSTRAP / BOOTSTRAP_FAILED / WARMUP / PROBING / IDLE_NO_CANDIDATES`。
- `HoldReason`：`NO_NETWORK / UNVALIDATED / AUTH_REQUIRED / OTHER_VPN / QUOTA_EXHAUSTED / METERED_LIMIT / ROAMING_LIMIT / DOZE / USER_PAUSED`。
- `SampleKind`：`LATENCY_SCREEN / LATENCY_SLOT / ROUTINE / CONFIRM / ACTIVE_CALIBRATION / DEEP_DIAGNOSTIC`。
- `SampleOutcome`：`COMMITTED / DISCARDED_ABORTED / DISCARDED_STALE`。
- `NodeSource`：`FRESH / SCREENED_PENDING / HISTORICAL / SEED / LEGACY / CATALOG / ACTIVE`。
- `NodeSample` 带 `slotId/slotToken/generation/configVersion`，提交前校验订阅/profile/槽位/节点/token/generation/configVersion，过期样本记 `DISCARDED_STALE` 且不污染分数。
- 统一样本口径：`bytes >= 256000` 使用 `bodyDurationMs` 计算速度（`ProbeCalculator`）；小样本（旧 quick）使用 responseDuration；ROUTINE/CONFIRM/校准/DEEP 都使用配置的测速 URL 与实际读字节数，服务端截断/未达标不算成功。

## 4. 调度流程

### 4.1 触发与状态恢复

连接后（Android `VapkVpnService` / Windows `DesktopController`）每 1 分钟 tick；Android 还会在 validated 非 VPN 网络回调时 tick，并在断网/未验证/切网时取消当前槽位。Windows 周期任务轮询网络画像。

每次 tick：

1. 读取订阅与快照；首次从 legacy pool/scores 或 seed 水化候选、active 和 warmup 状态。
2. `recoverAbandonedSlot`：若上次进程异常退出留下 `inFlight`（owner session/bootId 不匹配），记 `slot_recovered_abandoned` 并清理。
3. 校验 `ProfileResolution`：未连接 -> IDLE；无网络/解析失败 -> `PAUSED(NO_NETWORK)`，绝不写默认 profile；当前 profile 与 tick 入参不一致 -> `profile_mismatch` 暂停。
4. 若 runtime 活跃节点与快照 active 不一致，同步为 liveActive。
5. 处理 DEEP 窗口（存在时优先并暂停常规探测）。
6. 处理环境门控：漫游暂停、配额预算不足 `PAUSED(QUOTA_EXHAUSTED)`；用户开关/网络恢复时解除暂停。
7. 若配置指纹变化（延迟/测速 URL、样本大小等），递增 `configVersion/profileGeneration`，清空旧速度样本并触发复测。
8. 到拉取时间或 `manualRefresh`：`fetchAndScreen`；随后优先处理已确认但被驻留/冷却延后的候选（`tryDeferredConfirmedSwitch`），再尝试单槽 `planNextSlot`。
9. 保存快照并刷新三行任务状态（当前执行、上一条结果、队列/池摘要）。

预算日切换规则：仅当单调推进跨过 20 小时且本地日期确实变化才切换；墙钟回拨/前跳不直接重置；`bootId` 变化 re-anchor 但同日保留已用。

### 4.2 拉取与筛选（`fetchAndScreen`）

- 拉取最小间隔 `max(refreshIntervalMinutes, 30min)`；每次只拉取 1 组订阅（`SubscriptionRefreshService.refresh(sub, 1)`）；失败按 1/5/15 分钟退避（封顶 30 分钟），成功清零。
- 拉取结果合并进订阅级 `NodeCatalog`（fresh-first、保护 active/manual/lastGood、容量 400、groups/rules 保留），并更新 profile `lastUpdated`。
- 候选选择 `SchedulerEngine.selectCandidatesForScreening`：
  - 正常模式：排除 active、已在 `screenedPending`、或样本仍在 2h TTL 内的节点；按上次筛选时间 + 稳定哈希排序，最多 16 个；
  - 手动刷新 `forceRefresh`：忽略 TTL/`screenedPending` 过滤，保留 catalog 合并顺序并把 active 排最后，自身也参与筛选（单节点订阅可重测）。
- 延迟筛选：`probeLatency` HTTP 204（8s 预算，4 并发，整批 wall deadline 8s）；有效延迟阈值 `max(3000ms, 3×中位数)`，至少保留 8 个；超时/失败记入 timedOut 并触发预算请求开销记账。
- 准入 `applyScreening`：合格者进入 `screenedPending`（≤24）并提升到 `admittedKeys`（≤10，低水位 2 时补位）；新节点优先（周期刷新用新发现节点集合，手动刷新用本次拉取节点集合），队列满时替换最旧的、非新节点/非 active/非 in-flight 的待筛项。
- 每轮成功筛选额外计入每候选 4096B 请求开销预算；限额订阅预算不足时跳过筛选并记 `screening_skipped/queue_deferred`。

### 4.3 Bootstrap（冷启动/无缓存）

- 触发：`manualRefresh` 且 `!connected || !hasUsablePool || activeNodeKey == null`。
- 拉取 1 组订阅合并 catalog → 延迟筛选 → `promoteNewQueue` → 取 `admittedKeys` 前 4 个（漫游为 1；已连接/单节点并发为 1，否则最多 2 路）。
- 限额订阅预算不足时从 2 路降级到 1 路或失败（保留缓存节点），不超额。
- 每候选做一次 ROUTINE 256KB（最多 60s 窗口，12s bootstrap 超时参数）；一旦有完整样本 `speed >= 1.0 Mbps`，取消其余探测并复用已完成结果。
- 选择规则：手动锁定的候选优先，否则速度最高满足 ≥1.0 Mbps 的节点；≥1.0 但 <2.0 Mbps 标 `provisional=true`（可首连/兜底，不参与普通最佳 eligible 竞争）。无符合者返回失败。
- 成功发布：写 active/autoSelected/lastGood、生成 pool/scores、设置 `warmupSlotsRemaining=4` 进入 WARMUP；已连接时调用平台热切换；有 `subscriptionEpoch`/profile 变化或订阅删除则丢弃并守卫撤销。

### 4.4 稳态槽位（`planNextSlot` / `executeSlot`）

- 同一时刻最多一个在途槽位（单飞），当前 active 不参与常规下载槽位。
- 槽间隔：默认 300s ±15s 抖动；WARMUP 前 4 槽 120s；计量网络 `METERED_SLOT_INTERVAL_MS=900s`；漫游暂停。
- 槽优先级（`planNextSlot`）：
  1. quarantine 到期且 `retestAfterMs` 到期的 `QUARANTINE_RETRY`；
  2. lowSuspect / failStreak > 0 的低优先级复测；
  3. 超过 `MAX_RETEST_AGE_MS=180min` 的过期复测；
  4. 每 3 槽预留 1 槽给复测（`RETEST_RESERVE_DENOMINATOR=3`）；
  5. 新队列（`admittedKeys`）优先，否则其他样本超过 2h TTL 的复测；
  6. 都无 -> `IDLE_NO_CANDIDATES`。
- 槽执行：
  1. 预算检查（latencyReserve + routineReserve）；不足则丢弃槽位并 `PAUSED(QUOTA_EXHAUSTED)`；
  2. 打开只含该节点的探针会话（`ProbeSessionFactory` + 全局 `ProbeCoreMutex`）；
  3. ROUTINE：`probeRoutine`=256KB、15s 超时、非超时失败重试一次（8s）；
  4. 提交 ROUTINE 样本；`shouldRequestConfirm` 为真且能负担 CONFIRM 预留时，保持同槽打开并执行 CONFIRM（`probeConfirm`=1MiB、20s、不重试）；
  5. 关闭会话/释放互斥锁，`completeSlot` 计算下次槽时间；
  6. 提交结果后校验订阅 tombstone/epoch、profile；然后 `decideSwitch`；失败切换回滚池/scores/active，成功先落盘再切平台并同步 active pool/score；
  7. 无论是否切换，都按新分数维护持久化 pool/scores（`buildPool`）；若被驻留/冷却拒绝且候选已确认，设置 `retestAfterMs` 供 `tryDeferredConfirmedSwitch` 到期复评；
  8. 每次槽位上报 `slot_scheduled/started/finished`、`probe_sample`、`switch_decision`、`quarantine` 等诊断事件。

### 4.5 手动路径

- **手动刷新**（“立即刷新”）：`manualRefresh`，拉取当前订阅 → 筛选（手动模式忽略 TTL）→ 已连接且已有池时立即跑一个槽位，未连接/无池走 Bootstrap；保留已确认候选与现有池，不清空队列。
- **全量刷新**：`manualFullRefresh` 一次拉取后，对「fresh 节点 + 现有 profile pool（含隔离节点可恢复）+ active/manual/lastGood 锚点」逐节点做 ROUTINE 测速（并发 `testConcurrency` 1..3，每波 60s 窗口，限额预算按波预留，不足提前停止）；不清空原有 pending 队列；完成后按 autoSelect/手动锁选择并维护池（保留仍有效旧池成员，最多 8），已连接可切换，随后恢复正常滚动调度。
- **手动点击节点**：平台先取消在途调度槽位（`cancelScheduler`），执行热切换并做 5s 健康校验，失败回滚旧节点；成功后 `recordManualSwitch` 更新绘制快照（`selectionVersion++`、关闭 inFlight、active/autoSelected 同步、写池），不改变用户手动锁定语义。
- **自动/手动字段拆分**：`manualNodeKey` 只表示用户手动锁定；`autoSelectedNodeKey` 表示自动选点结果；`lastGoodNodeKey` 独立保存。关闭自动选择在节点列表点击节点会切为手动锁定；恢复自动选择后由后续采样按策略重新选优。

## 5. 采样窗口、评分与切换决策

### 5.1 样本聚合

- 每个候选保留最近最多 3 条有效 ROUTINE 速度样本（不同 slot 去重）与最近 5 次尝试结果（`COMMITTED/FAILED/DEGRADED`）。
- `routineMedianSpeedMbps`/`routineMedianLatencyMs` 为有效 ROUTINE 的新近中位数（偶数取中间两项平均）；`confirmSpeedMbps/confirmScore` 取最近一条有效 CONFIRM。
- `successRateRecent` 排除 `DEGRADED`，不计取消/核心启动失败；`FAILED` 包含 HTTP 非 2xx、截断、超时、连接错误。
- 时间稳定性 `lastStable`：至少 2 个不同 slot 的有效 ROUTINE；复用阈值成功率 ≥0.60、中位延迟 ≤2000ms、延迟抖动比 ≤0.80、速度保持率 ≥0.40；CONFIRM 不充当第二个时间轮次。
- 低分/失败淘汰：连续 2 个不同 slot 非 DEGRADED 样本 <2Mbps 或失败累计 2 次 → quarantine（初始 30 分钟，之后 30→60→120 分钟，封顶 2 小时）；隔离节点退活跃池但保留 catalog/候选，到期后低优先级单次复测，成功恢复；单次低分/lowSuspect 优先复测。
- `provisional`：Bootstrap 中 ≥1.0 且 <2.0 Mbps 的完整样本节点，可进池作首连/兜底，但不参与普通自动选优竞争；后续正常采样/失败会更新或清除。

### 5.2 当前节点参考分（不常规测当前节点）

`IncrementalSwitchPolicy` 用当前节点最近可信分数按年龄衰减与来源因子计算参考值：

- `confidence(age)`：≤30min =1.0；30min–2h 线性 1.0→0.7；2h–6h 线性 0.7→0.5；≥6h =0.5。
- `sourceFactor`：ACTIVE_HISTORY=1.0、LEGACY=0.8、SEED=0.7、NONE=0.0。
- `effectiveScore = lastKnownScore × confidence × sourceFactor`；`referenceSpeed` 同理；无基线（NONE/分数或速度为 0）视为 UNKNOWN，不视作不健康/不稳定。

### 5.3 CONFIRM 触发与切换门槛

ROUTINE 后 `shouldRequestConfirm`：

- ROUTINE 必须 `eligible` 且速度 ≥2.0 Mbps；
- 自动选择开启且无手动锁；当前节点健康；预算可负担 CONFIRM 预留；
- 无当前基线 → 触发 CONFIRM（NO_CURRENT_BASELINE）；
- 否则 `routineScore >= effectiveScore + 5`，或 `routineSpeed >= referenceSpeed × 1.2` 且 `routineScore >= effectiveScore`；
- 否则 `REJECT_MARGIN`，不触发 CONFIRM。

切换决策 `decideSwitch`：

- 当前节点不健康 → 不自动直接切换，返回 `UNHEALTHY_FAILOVER_REQUIRED`，由平台走有序池应急 failover（无需 CONFIRM）；
- 手动锁/关闭自动选择 → `REJECT_MANUAL_LOCK`；
- 候选必须已有有效 CONFIRM 且 eligible；驻留期内 `REJECT_DWELL`（成功后最小驻留 10 分钟）；切换失败冷却 `REJECT_COOLDOWN`（2/5/10 分钟阶梯，封顶 10 分钟）；
- 无基线：CONFIRM 速度 ≥2.0 Mbps 即接受；
- 当前节点在 TTL 内且已知 ineligible：候选需要 `temporalStable` 或速度 ≥1.2× 参考速度；
- 正常：`confirmScore >= effectiveScore + 5`，且 `temporalStable` 或速度 ≥1.2× 参考速度；
- 被驻留/冷却拒绝的已确认候选记录 `retestAfterMs`，到期由 `tryDeferredConfirmedSwitch` 复评并切换（隔离节点不直接晋升，必须先复测解除隔离）。

切换执行（平台 runtime）：

- Android：`VapkVpnService.switchNode`（已加载节点走 gRPC `OverrideBalancerTarget`，新节点/池变化走保留 TUN 的 `reloadWithPool`），随后 `ActivePathChecker` 5s 校验，失败回滚旧节点/旧池；切换前先保存新池/评分，避免核心重载期间 UI 读到旧分。
- Windows：`DesktopController.switchNodeBlocking` 重启本地 Xray 并校验端口/健康，失败回滚。
- 切换成功：`recordSwitchResult` 更新 active/autoSelected/lastGood、重置驻留、清队列，旧 active `retestAfterMs = now + 15min`（因健康/回退切换则隔离 30min）；持久化 pool 以 active 为首。
- 切换失败：按失败次数进入 2/5/10 分钟冷却，池/scores 保持与未切换的 active 一致。

## 6. 网络、订阅与并发守卫

- **ProfileResolution**：Android/Windows 解析出 `Resolved(profileId)` / `NoNetwork` / `Failed`；无网络或未 validated 时不会读写默认 profile；解析失败会记 `network_resolve_failed` 并避免误写。
- **网络切换**：平台取消在途槽位（Android 网络丢失/未验证；profile 变化/断网也停止 DEEP），尝试加载新 profile 自有缓存/seed；有自有缓存直接复用并视情况刷新，无缓存/仅 seed 连接成功后按 5 分钟冷却安排一次刷新，不跨 profile 回退旧池。
- **代际守卫**：
  - `subscriptionEpoch`：订阅 URL/凭据变更/重建递增；拉取与槽位提交前校验，不一致丢弃旧结果；
  - `profileGeneration`：profile 确认变化或配置指纹变化时递增；样本 generation 不匹配即丢弃；
  - `selectionVersion`：用户手动锁/自动选择变更递增；自动切换前复检，变化则取消本次切换；
  - `slotToken`：槽位取消/失效只失效当前 token，不重复递增其他代际；
  - 订阅删除写 tombstone；平台存储 save 前也检查 tombstone，迟到写不会重建数据。
- **健康 failover**：平台连续 2 次健康失败后按持久化有序池切换，成功后保存/同步池、`recordHealthFailover` 隔离旧 active 并 `enqueueBestChallenger` 把明显更优已确认候选放到队列首；挑战者复测确认后才会按正常策略替换。
- **ProbeCoreMutex**：临时探针核心与活跃核心 start/reload/stop 全局互斥，探针核心必须创建在自身临时实例且不经过当前 VPN/TUN（Android 自身应用排除在 VPN 外）。

## 7. 预算、环境与默认参数

### 7.1 预算

- 仅 `SubscriptionConfig.quotaLimited=true` 时强制限制日测速预算（`dailyTestBudgetMb`）；预算按订阅全局累计，与 profile 无关。
- 每次请求按实际读取字节 + `REQUEST_OVERHEAD_BYTES=4096` 记账（含 204 延迟、重试、重定向、取消已读字节）；执行前按操作预留（latency/routine/confirm/screen/bootstrap/deep）避免超支。
- 预算持久化在调度快照 `budget`，日切换按单调 20h + 本地日键，防止时钟回拨/前跳误重置；`bootId` 变化只 re-anchor 不丢当日已用。

### 7.2 计量与漫游

- 计量网络：`METERED_MODE=REDUCE`，槽间隔降为 15 分钟；Bootstrap 默认允许（受预算约束）；DEEP 默认拒绝。
- 漫游：`ROAMING_MODE=PAUSE_PROBES`，常规探测暂停（`PAUSED(ROAMING_LIMIT)`）；Bootstrap 默认允许但并发降为 1；DEEP 默认拒绝。
- Android 通过 `ConnectivityManager` capabilities 判断（过滤 VPN，取 validated 非 VPN 网络）；API <28 漫游未知按 false。Windows 由平台提供 metered/roaming 输入（当前未实现完整 metered/roaming 探测时按 false）。

### 7.3 默认参数（`core/config/AppDefaults.kt`）

| 参数 | 值 | 含义 |
|---|---|---|
| `REFRESH_INTERVAL_MINUTES` | 60（30–1440） | 订阅拉取间隔下限（实际取 max 与 `MIN_FETCH_INTERVAL_MS=30min`） |
| `SLOT_INTERVAL_MS` / `SLOT_JITTER_MS` | 300000 / 15000 | 稳态槽间隔与 ±15s 抖动 |
| `WARMUP_SLOT_INTERVAL_MS` / `WARMUP_SLOT_COUNT` | 120000 / 4 | 切换或首连后的加速复测 |
| `BATCH_FETCH_MAX_NODES` | 16 | 每次筛选上限（catalog 保留全部） |
| `NEW_QUEUE_MAX` / `SCREENED_PENDING_MAX` | 10 / 24 | 待测队列 / 待筛队列容量 |
| `SCREEN_CONCURRENCY` / `SCREEN_TIMEOUT_MS` / `SCREEN_WALL_DEADLINE_MS` | 4 / 5000 / 8000 | 延迟筛选参数 |
| `ROUTINE_SAMPLE_BYTES` / `ROUTINE_TIMEOUT_MS` / `ROUTINE_RETRY_TIMEOUT_MS` | 256000 / 15000 / 8000 | ROUTINE 采样 |
| `CONFIRM_SAMPLE_BYTES` / `CONFIRM_TIMEOUT_MS` | 1048576 / 20000 | CONFIRM 采样（不重试） |
| `LATENCY_SLOT_TIMEOUT_MS` | 8000 | 槽内延迟/筛选请求超时 |
| `PROBE_WINDOW_MAX_MS` | 60000 | 单次筛选/波次/槽窗上限 |
| `BOOTSTRAP_WAVE_SIZE` / `BOOTSTRAP_WAVE_CONCURRENCY` / `BOOTSTRAP_MIN_SPEED_MBPS` | 4 / 2 / 1.0 | 冷启动波次与最低首连速度 |
| `MAX_RETEST_AGE_MS` / `NODE_SAMPLE_TTL_MS` | 180min / 120min | 复测过期与样本 TTL |
| `ACTIVE_SCORE_FULL_CONF_MS` / `ACTIVE_SCORE_TTL_MS` / `ACTIVE_SCORE_MAX_AGE_MS` | 30min / 120min / 360min | 当前节点分数置信度阶段 |
| `SWITCH_MARGIN` / `SPEED_RATIO_THRESHOLD` | 5.0 / 1.2 | 切换分数差与速度倍率 |
| `MIN_DWELL_MS` | 600000 | 成功后最小驻留 10 分钟 |
| `SWITCH_FAIL_COOLDOWN_MS` / `..._MAX_MS` | 120000 / 600000 | 切换失败冷却 2→5→10 分钟 |
| `LOW_SPEED_STREAK_DEMOTE` | 2 | 连续低分/失败次数触发隔离 |
| `QUARANTINE_INITIAL_MS` / `QUARANTINE_MAX_MS` | 1800000 / 7200000 | 隔离 30min 起指数退避封顶 2h |
| `POOL_MAX` | 8 | 每 profile 持久化优选池上限 |
| `MAX_VALID_SAMPLES` / `RECENT_OUTCOMES_WINDOW` | 3 / 5 | 样本与尝试窗口 |
| `DEEP_WINDOW_MINUTES` / `DEEP_SAMPLE_INTERVAL_MS` / `DEEP_SAMPLE_BYTES` | 15 / 120000 / 256000 | 显式深度诊断窗口 |
| `DIAGNOSTICS_MAX_BYTES` / `SEGMENT_BYTES` / `KEEP_DAYS` | 20MiB / 4MiB / 7 天 | 诊断滚动与保留 |

`ALLOW_ACTIVE_CALIBRATION=false`：旧版基线路径下的校准开关已不再暴露，且相对 Top 8 模式忽略该字段；当前节点的自动校准由相对调度内的 `activeAutoCalibrationEnabled=true` 实现（见相对 Top 8 文档）。

## 8. 诊断

### 8.1 开关与文件

- `diagnosticsEnabled` 默认 false：关闭时不创建目录、不写新事件；已有文件仍按保留策略清理，用户可一键清除。
- `diagnosticsDeepEnabled` 默认 false：允许“深度诊断”能力开关；实际开始还需用户在 UI 点击且当前已连接。
- 文件目录：Android `filesDir/diagnostics`，Windows `%APPDATA%\Vapk\diagnostics`（或自定义数据目录）。
- 按 schema 前缀分文件：`scheduler-events-YYYYMMDD-NN.jsonl`、`probe-samples-...`、`decisions-...`、`network-events-...`、`health-...`、`events-...`；单文件 4MiB 分片，总量上限 20MiB，保留 7 天；单 writer 线程 + 有界队列 1024，队列满丢弃并写 `diagnostics_dropped` 汇总（不阻塞调用方）。
- `meta.json` 仅写白名单字段（版本、平台、设备、参数摘要等），原子写；导出时重建白名单 meta。

### 8.2 主要事件

- `scheduler-events/1`：`scheduler_state_changed`、`fetch_started/finished`、`screening_skipped`、`queue_admitted/deferred/empty`、`slot_scheduled/started/finished/cancelled`、`slot_deferred`、`bootstrap_started/wave/connected/failed`、`probe_core_started/closed/failed`、`paused/resumed`、`quota_state`、`slot_recovered_abandoned`、`config_changed`、`manual_switch`、`failover_attempt/result`、`challenger_enqueued`、`switch_deferred/deferred_switch_due/deferred_switch_result`、`node_quarantined/node_restored`、`full_refresh_started/progress/finished`、`deep_window_started/stopped/rejected`、`deep_sample_failed`、`diagnostics_cleared/exported` 等。
- `probe-samples/1`：每次 ROUTINE/CONFIRM/校准/DEEP 采样（速度、延迟、字节、状态码、body/response/total 耗时、错误分类、环境、outcome、commitResult 等）。
- `decisions/1`：`switch_decision`（输入快照、decisionCode、effective/reference 分数、margin、mode）、`switch_result`（SUCCESS/FAILED/STALE_SELECTION）。
- `network-events/1` / `health/1`：网络变化、profile 解析结果、健康检查结果与动作。

### 8.3 深度诊断

- 需诊断开关 + 深度开关同时开启；用户手动开始 15 分钟窗口；计量/漫游/限额预算不足直接拒绝；窗口内只采样当前节点：每 2 分钟一次 256KB（10s 不重试），约需 `DEEP_WINDOW_RESERVE_BYTES`（8×256KB+开销）预留；计预算与 `deepBytes/deepSamples`，不参与任何评分/淘汰/切换。
- 当前节点变化、断网、网络解析失败、订阅切换/删除、VPN 断开、关闭开关或到期即自动停止并记 `deep_window_stopped(reason)`。

### 8.4 隐私与导出

- `DiagnosticsPrivacy`：禁止字段（url/token/uuid/password/secret/cipher/privatekey/shortid/headers/authorization/cookie/ssid/bssid/imei 等）直接丢弃；文本对 URL、`token/key/secret/password/auth/uuid/api_key=`、Bearer/Basic、Authorization/Cookie header、UUID、32+ 位 hex 脱敏并截断 256 字符；节点/订阅用本机安装盐 HMAC-SHA256 取前 6 字节作短 ID；单事件 ≤8KB，超限裁剪或回落最小合法事件。
- `DiagnosticsExporter.exportZip`：flush 后收集 jsonl 与白名单 meta，生成 manifest（schemaVersion/platform/appVersion/redactionApplied/files/deepWindowIncluded 等）；默认脱敏 nodeName/endpoint/subscriptionName/server 等字段；导出失败清理临时文件；`xrayIncluded=false`（当前不采集 Xray access/error 日志）。

## 9. 平台差异与已知约束

- Android 使用 `AppRepository` JSON 快照 + SharedPreferences scores/keys；Windows 使用 `DesktopStore` 二进制 pool/scores + JSON snapshot；二者 `SchedulerStateStore` 同接口。
- Android 已实现周期 tick（1 分钟）、Non-VPN validated 网络回调、自身应用排除 VPN、临时 Libv2ray 探针核心互斥；Windows 周期 tick 1 分钟，meted/roaming 暂未完整探测（按 false），网络变化通过轮询解析 profile。
- `RefreshEngine`、`StabilityPlanner`、`NodeSelector.decideWithStability`、`SubscriptionRefreshService.refreshFastFirst` 仍在仓库中用于兼容/单测，但运行时调度不依赖它们；后续清理前不要把它们当成当前行为依据。
- 历史设计中的未落地/已调整项：未实现跨设备同步、未实现播放检测/Doze 补跑、未实现 Xray 日志随诊断导出、Windows metered/roaming 未接入系统 API；诊断中 `network-events/health` 在两端均有写入但字段仍为当前实现子集。
