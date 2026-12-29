# 相对 Top 8 调度实现说明

日期：2026-12-29  
状态：已实现的默认调度策略，对齐 1.0.47 代码；平台设置不再暴露 Top 8/自动校准开关，参数以 `core/config/AppDefaults.kt` 为准。

## 1. 默认策略与兼容

| 参数 | 默认 | 说明 |
|---|---|---|
| `AppDefaults.RELATIVE_TOP8_ENABLED` / `SchedulerPolicy.relativeTop8Enabled` | `true` | Android/Windows 始终以相对 Top 8 调度运行；旧版本保存的 `relativeTop8Enabled=false` 会在读取偏好时被忽略并直接演进。旧 v1.0.44 基线分支只保留在 core 供回归测试/兼容参考，不再作为用户选项。 |
| `AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED` / `SchedulerPolicy.activeAutoCalibrationEnabled` | `true` | 当前节点 active 自动校准随相对 Top 8 默认生效；旧 `allowActiveCalibration` 路径仅在 core 的 legacy 回归测试中保留。 |

- 旧快照字段（`provisional/lastEligible/routineEligible/confirmEligible/lastDecisionSpeedMbps/routineMedianSpeedMbps` 等）继续双写；`SchedulerSnapshotCodec.SCHEMA_VERSION=2` 读取 v1/v2。
- 旧版本读取 v2 快照忽略未知字段，旧字段可解码。
- 旧 pool/scores/Windows profile 不清空；新 profile 仅在无自有 pool 时继承 `loadSeedSnapshot` 作为 seed/effective pool。

## 2. 数据模型（schema v2 additive）

`SchedulerSnapshot` 新增：

- `latestFetchedKeys`、`pendingRelativeRecheck`
- `activeRefSpeedMbps`、`activeRefMeasuredAtMs`、`activeRefSource`（`CALIBRATION/ROUTINE/CONFIRM/LEGACY_STALE/UNKNOWN`）
- `preCalibrationRefSpeedMbps`、`activeSevereTriggerSuppressedUntilMs`、`activeCalibrationBackoffUntilMs`
- `lastDegradedMode`、`degradedModeKnown`

`NodeCandidateState` 新增：

- `rankingSpeedMbps`、`rankingSampleCount`、`qualityUsable`、`degradedUsable`
- `confirmAttempts`、`confirmAttemptsFirstAtMs`、`retestReason`
- `lastDecisionCode`、`lastConfirmDecisionAtMs`、`lastConfirmTriggerCode`、`lastConfirmTriggerAtMs`、`recheckPriority`
- 诊断暂存 `lastPoolReplaceDecision`

`lastConfirmTriggerCode/lastConfirmTriggerAtMs` 专门保存 `shouldRequestConfirm` 的触发判定结果（不被后续最终 `decideSwitch` 覆盖），用于严重恶化校准中 `REJECT_MARGIN` 证据判断。

v1 fallback：缺失新字段时从 `validSamples/routineMedianSpeedMbps/recentOutcomes` 推导排名/质量，`latestFetchedKeys` 缺失用 `source=FRESH/ACTIVE` + active/manual/lastGood 回填；`activeRef` 缺失从 active 旧速度推导 `LEGACY_STALE`。显式空的 `latestFetchedKeys` 保留为空。

## 3. 样本、质量与排名

- `NodeSample.validSample`：`downloadSuccess && testKind ∈ {ROUTINE, CONFIRM}`，其中 `downloadSuccess` 为 `COMMITTED + environment OK + status 2xx + bytesRead>0 + complete + !truncatedByServer`（`truncatedByLimit` 允许，延迟不参与）。
- `ACTIVE_CALIBRATION` 样本不属于候选排行样本：其有效性按 `downloadSuccess`/校准状态判定，`validSample=false`，不进入候选有效排行样本，也不作为 `validSamples` 排行输入参与排行。
- `rankingSpeedMbps`：最近最多 3 条 TTL 内有效 ROUTINE 样本速度中位数；不足 2 条取最近 1 条；CONFIRM 不混入；过期样本不参与。
- `qualityUsable`：fresh 有效 ROUTINE、延迟 1..2000ms、`successRateRecent>=0.60` 或单次成功恢复（最近非 DEGRADED=COMMITTED 且 failStreak=0）、未隔离（隔离标记 `quarantineUntilMs!=0` 必须复测成功清零）。
- `degradedUsable`：同上但延迟 1..8000ms。
- `degradedMode`：CandidateScope 内 fresh 有效未隔离候选无 `qualityUsable` 且存在 `degradedUsable`；出现任一 fresh quality 即退出。
- 相对模式低速成功不触发低分隔离；仅连接失败/超时/确定性失败累计 failStreak/quarantine。

## 4. CandidateScope 与 Top 8

`CandidateScope = latestFetchedKeys ∪ 当前 profile pool ∪ 无自有 pool 时的 seed/legacy pool ∪ active/manual/lastGood`。

- `buildRelativeTop8Pool`：active 占 1 席置顶；其他席位优先 quality，不足补 degraded 展示，再保留旧 pool/seed 作为 fallback 展示；隔离/隔离标记非零成员排除。
- 满池 fresh 时：stale 成员不参与滞回、可被 fresh 合格候选直接替换；stale 替换后剩余 challenger 继续与最弱 fresh 成员比较：多样本 `1.10×`、单样本 `1.15×`；平局 `stable desc -> latency asc -> lastDecisionAtMs desc -> nodeKey asc`。
- 全量刷新与普通筛选/调度覆盖 CandidateScope（含 seed 池）；历史 catalog 不在 CandidateScope 不参与筛选/复测/切换。
- 队列不变量（相对模式）：`screenedPending ⊆ CandidateScope`、`admittedKeys ⊆ screenedPending ∩ CandidateScope`；scope 收缩（`latestFetchedKeys` 覆盖、pool 重建、seed → 自有 pool 切换）时裁剪 scope 外的 pending/admitted；`promoteNewQueue`、`applyScreening`、`planNextSlot` 全链路受 CandidateScope 约束。
- 相对模式 `planNextSlot` 按 CandidateScope 过滤并消费 `retestAfterMs/retestReason/recheckPriority`。
- pool 文件顺序是构建时快照（只在离散构建事件写入，不随 ranking 刷新重建）；UI 展示按当前有效 `rankingSpeedMbps` 重排且 active 置顶（同速时按原 pool 顺序稳定排序），`poolRank` 按最终展示顺序从 1 递增分配；`StartupPlanner` 仍以 curated pool 顺序作为冷启动回退顺序（该契约保持不变）。

## 5. 切换与 CONFIRM

- 三态 activeRef：fresh（年龄<60min）要求 `confirm >= ref×1.20` 且（`temporalStable` 或 `>=1.35×`）；stale（60–120min）返回 `REJECT_ACTIVE_REF_STALE` 并入队 `pendingRelativeRecheck`；unknown（null/0/source UNKNOWN/>=120min）忽略比例，要求 CONFIRM 有效 + 质量 + `temporalStable`。
- 自动切换质量：CONFIRM 有效完整 + 延迟限制 +（`successRateRecent>=0.80` 或最近 2 次非 DEGRADED 均 COMMITTED + temporalStable + failStreak=0 + confirmValid）。
- 缓存 CONFIRM 复用校验 TTL + `generation` + `configVersion`；过期/不匹配清除缓存并重新 CONFIRM。
- 三类拒绝：
  - CONFIRM 失败/无效/质量不合格：清 confirm 字段、`confirmAttempts+1`（TTL 内最多 2 次）、`retestAfterMs=now+30min`、`retestReason=confirm_failed`；
  - dwell：保留缓存 confirm、不计 attempts、`retestAfterMs`=dwell 结束、`retestReason=dwell`；
  - switch failure cooldown：保留缓存 confirm、不计 attempts、`retestAfterMs=switchCooldownUntilMs`、`retestReason=switch_cooldown`。
- `pendingRelativeRecheck` 由 tick 消费：过期移除并记事件；满足条件且有缓存 confirm 时排入 deferred switch；需要 CONFIRM 时标记 `recheckPriority` 由下一槽优先执行（不伪造同槽 CONFIRM）；CONFIRM 预算不足时保留条目等待。

## 6. 全量刷新与 Bootstrap

- 全量刷新扫描 CandidateScope；`usable`/`qualityUsableCount`/`degradedUsableCount` 基于有效非隔离质量；best 优先 quality 最快，无则 degraded 最快，全无失败不兜底失败节点；当前 active 仍质量可用且未达到 `1.20×`（或 unknown 分支 C）不切换；active 测速刷新 activeRef；切换失败回滚 activeRef/pool；相对 activeRef 使用本次 ROUTINE 实测，不取旧 CONFIRM 缓存。
- Bootstrap：已安排波次最多 `BOOTSTRAP_ALL_SLOW_MAX_NODES=10`（3 波）；`BOOTSTRAP_EARLY_STOP_SPEED_MBPS=1.0` 仅 early-stop；全慢时评估全部已安排波次，总预算 `SYSTEM.nanoTime()` 60 秒，每波启动前检查剩余；预算耗尽选已完成有效最快并记录 `bootstrapPartial/scannedCount/totalPlanned/completedWaves/plannedWaves/budgetExhausted`；early-stop/未完成波不记入 `completedWaves`；优先 quality，无则 degraded，全无失败；手动锁定完整可用节点（含高延迟 degraded）优先保留。

## 7. active 自动校准（阶段 3）

- 默认随相对 Top 8 启用（`relativeTop8Enabled=true && activeAutoCalibrationEnabled=true`）；手动刷新/不健康/漫游/计量/手动锁/在途槽位/退避期内跳过；使用 `probeRoutine` 256KB 样本并计预算。
- 触发：定期年龄≥60min（或 measuredAt<=0）；`LEGACY_STALE` 且存在 fresh 候选；严重恶化（activeRef 年龄≥5min、未被抑制、近 15min ≥2 个 fresh 有效候选且样本时间晚于 activeRefMeasuredAtMs、候选速度中位数≤0.70×activeRef 或 ≥2 个 `REJECT_MARGIN` 候选速度内聚≤1.25）。
- 校准前独立保存 `preCalibrationRefSpeedMbps`；成功后只更新 `activeRefSpeedMbps/activeRefMeasuredAtMs/activeRefSource=CALIBRATION`，不修改候选评分/等级/provisional/validSamples/recentOutcomes/streak/隔离。
- 严重恶化触发且实测 ≥ 校准前快照×0.80：设置 `activeSevereTriggerSuppressedUntilMs=now+60min` 并输出 `active_calibration_suppressed`；失败/无效样本/预算拒绝进入 15 分钟退避且不标节点失败；profile 切换/epoch 变更/订阅删除/取消上下文失效直接丢弃结果并终止本 tick（不写退避、不把 `lastCalibrationAction` 留在 `calibrating`）。
- 校准完成后同一 tick 继续先重评 deferred confirmed，再处理 `pendingRelativeRecheck`，最后正常 slot；不提前返回。
- 诊断：`active_calibration_started/completed/suppressed/rejected/failed`、`activeCalibrationAction` 字段。

## 8. UI / 启动 / 评分

- `ScoringEngine` 绝对评分/等级公式不变，仅作为 UI 绝对参考与历史兼容。
- `NodeDisplayClassifier` 展示原始速度、`rankingSpeedMbps/rankingSampleCount`、Top8 排名、质量/高延迟兜底/隔离/复测状态与绝对评分参考；按 TTL 重算新鲜度，不回显过期质量标志。
- `StartupPlanner.cachedEntries` 从 persisted score + scheduler candidate 回填 ranking/quality（校验 TTL 与 quarantine），冷启动排序 manual → lastGood → quality(rankingSpeed) → degraded/eligible。

## 9. 诊断兼容

`probe_sample`、`switch_decision`（slot/deferred）、`slot_finished` 双写：

`validSample/qualityUsable/degradedUsable/rankingSpeedMbps/rankingSampleCount/poolRank/poolReplaceDecision/activeRefSpeedMbps/activeRefMeasuredAtMs/activeRefStale/activeCalibrationAction`，并保留旧 `eligibleAfter/provisionalAfter/usable/currentEffectiveScore/...`。

事件：`pool_replace_decision`、`pool_built`（含 poolRanks/degradedMode）、`degraded_mode_changed`、`active_ref_stale`、`relative_recheck_queued/ready/expired`、`confirm_deferred/rejected`、`bootstrap_partial`、`active_calibration_*`。

`queue_admitted` 诊断（相对模式队列作用域）补充字段：`candidateScopeSize`、`inScopePending`、`inScopeAdmitted`、`admittedInScope`、`droppedOutOfScopePending`、`droppedOutOfScopeAdmitted`。
