# Vapk 多网络画像与节点目录设计（当前实现）

日期：2026-12-29（对齐 1.0.47 代码）

## 1. 目标与原则

- 节点目录按订阅长期保留发现过的节点元数据；单个网络下失败不删除目录或其他网络池。
- 每个网络 profile 独立保存 `pool`、`scores`、`lastUpdate` 与调度快照 `scheduler_<profileId>.json`；刷新、回退、降级只作用于显式 profile。
- 网络变化后优先复用该 profile 缓存；新 profile 可用其他 profile / legacy / catalog 作为 seed 临时桥接连接，再安排刷新建立自有池。
- 订阅全局状态（manualNodeKey、autoSelectedNodeKey、lastGoodNodeKey、日测速预算、限额刷新组数）跨 profile 共享；`manualNodeKey` 只在用户手动锁定时存在。
- 不新增定位/SSID 权限；指纹只本地生成哈希，不上传、不跨设备同步。
- 不保证降级旧版本后保留新版本产生的 profile 数据；旧版 legacy 文件仅作为只读 seed 回退。

## 2. 核心模型

### 2.1 NetworkProfile / ProfileResolution

- `profileId` 为固定 16 位小写十六进制（`^[0-9a-f]{16}$`）；`NetworkProfile.DEFAULT_PROFILE_ID` 是固定哈希常量，禁止用字面 `"default"`。
- 指纹：`SHA-256("vapk-network-v1|" + normalizedParts.joinToString("|"))` 取前 8 字节转 16 hex；组件规范化（trim/lowercase/去空/排序）。
- `ProfileResolution`：
  - `Resolved(profileId)`：当前有可用的 validated 非 VPN 网络；
  - `NoNetwork(reason)`：无网络/未 validated/无可用接口；
  - `Failed(reason)`：解析异常。
- 调度器/刷新只对 `Resolved` 读写 profile 状态；无网络/失败进入 `PAUSED(NO_NETWORK)` 或取消当前操作，绝不折叠为默认 profile。
- `lastConfirmedProfileId` 只用于暂时失败时的 UI/旧接口显示，不用于写调度状态。

### 2.2 平台指纹算法

Android（`NetworkProfileResolver`，无新权限）：

1. 取 `activeNetwork`；若为 VPN 则遍历 `allNetworks`，过滤 VPN、要求 `NET_CAPABILITY_INTERNET`，优先 `VALIDATED`，再按 WiFi > Ethernet > Cellular > Other 且接口名排序。
2. 取 `LinkProperties`：`interfaceName`（过滤 `tun*/ppp*/wg*`）、IPv4 非回环/非链路本地子网（无 IPv4 时用 IPv6 非链路本地前缀）、默认路由网关；**不包含 DNS**。
3. parts：`android-v1`, transport, interfaceName, subnets, gateways。
4. 无有效网络返回 `NoNetwork`，解析异常返回 `Failed`；不返回默认 profile 作为真实网络。

Windows（`DesktopNetworkProfile`）：

1. Windows 调 `route print -4` 解析 `0.0.0.0 0.0.0.0 <gateway> <iface>`（1.5s 超时，失败回退无网关）；Linux/macOS 测试路径用 `ip route show default`。
2. 枚举 up、非 loopback、非 virtual、含非链路本地地址的接口；优先默认网关接口，按接口名排序。
3. parts：`desktop-v1`, interfaceName, MAC, subnets, gateway；无接口返回 `NoNetwork`/失败。
4. 结果缓存约 2 秒；`VAPK_NETWORK_PROFILE` 环境变量可强制指定 16hex profileId（仅测试/排障，格式不合法忽略）。

### 2.3 NodeCatalog（订阅级长期目录）

- `NodeCatalogSnapshot(nodes, groups, rules)` 按 `uniqueKey` 去重；fresh 节点优先并更新元数据，旧节点重新出现移到 fresh 部分。
- 保留最近 `groups` / `rules`，避免 catalog-only seed 生成 Xray 配置时丢订阅规则。
- 默认容量 400；裁剪前保护当前 active/manual/lastGood。
- 每次成功拉取后原子保存；节点降级/隔离不删除 catalog。

### 2.4 NodeCandidateState / SchedulerSnapshot

- 每个 profile 的调度状态保存在 `SchedulerSnapshot`（详见 `docs/NODE_SCHEDULING_DESIGN.md`），不写 catalog 400 节点的完整样本；只保存当前 profile 的候选/池节点状态。
- 候选样本、队列、隔离、切换冷却/驻留、日预算均按 `(subscriptionId, profileId)` 隔离。
- 订阅级 `NodeCatalog` 供新 profile seed / 手动刷新候选发现。

### 2.5 Profile 保留与清理

- 每订阅最多 12 个 profile（`ProfileRetention`），按 `lastUpdate` 降序保留，永不被裁剪的包括当前 profile 与刚写入的 profile（`extraProtected`）。
- 删除订阅：清理 `profiles/<subId>/`（pool/scores/catalog/scheduler/tombstone/epoch）、legacy pool/scores 文件与精确匹配的 prefs/state 键（不按前缀误删其他订阅）；并写订阅 tombstone 阻止迟到写回。

## 3. 存储布局

### 3.1 Android（`AppRepository`）

```text
filesDir/profiles/<subId>/
  pool_<profileId>.json
  scheduler_<profileId>.json
  catalog.json
  tombstones/ 与 epoch 文件（由 FileSchedulerStateStore 维护）
SharedPreferences:
  scores_<subId>_<profileId>
  last_update_<subId>_<profileId>
  manual_node_<subId> / auto_node_<subId> / last_good_<subId>
  test_date_<subId> / test_bytes_<subId>
legacy（只读回退）:
  filesDir/pool_<subId>.json
  prefs scores_<subId>, last_update_<subId>, pool_<subId>
```

API（均显式带 profileId，带同步锁/原子写）：

- `loadProfilePool/saveProfilePool/loadProfileScores/saveProfileScores/getProfileLastUpdate/setProfileLastUpdate/clearProfile`
- `loadSeedSnapshot(subId, excludeProfileId)`、`loadNodeCatalog/saveNodeCatalog`
- `demoteNodes(subId, profileId, failedKeys, reason)`、`pruneProfiles(subId, currentProfileId, extraProtected)`
- `currentProfileId()`、`NetworkProfileResolver.resolveProfile(context)`
- 兼容读取：`loadEffectivePool(subId)` = 当前 profile pool ?: seed.pool（仅启动/UI 快速路径）；`loadProfilePool` 不返回 seed。

### 3.2 Windows（`DesktopStore`）

```text
<dataDir>/profiles/<subId>/
  pool_<profileId>.bin
  scores_<profileId>.bin
  catalog.bin
  scheduler_<profileId>.json
  tombstones/ 与 epoch 文件
<dataDir>/state.properties:
  lastUpdate_<subId>_<profileId>, manual_<subId>, auto_<subId>, lastGood_<subId>,
  testDate_<subId>, testBytes_<subId>, activeSubscription 等
legacy（只读回退）: pool_<subId>.bin, scores_<subId>.bin, lastUpdate_<subId>
```

- 文件格式带版本与损坏边界检查（rules 上限 250000、scores 200000、nodes 10000 等）；读取损坏返回 null/空不崩溃。
- 写文件 temp + ATOMIC_MOVE（失败回退普通 move）；state/prefs 读写统一 `@Synchronized`。
- 数据目录默认 `%APPDATA%\Vapk`，可用 `vapk.dataDir` / `VAPK_DESKTOP_DATA` 覆盖。

## 4. Seed / 新 profile / 空池

- 当前 profile `previousPool == null`（从未刷新/尝试）时允许 seed；`previousPool` 存在但空（空池标记）不复用 seed，避免死循环。
- Seed 选择顺序：其他 profile pool / legacy pool 按 `lastUpdatedAt` 降序（null 视为 0，相同按 profileId/来源排序）；含对应 scores；都无有效 pool 时可用 catalog 前最多 8 个节点 + catalog groups/rules。
- Seed 只作为临时连接/刷新候选来源，不写入当前 profile；刷新成功后写当前 profile 自有 pool/scores/lastUpdate。
- 无可用节点且 profile 无旧池时写空池 + 空 scores + lastUpdate 作为“已尝试”标记；有旧池则保留旧池不覆盖。
- 新 profile 连接优先自有缓存；仅 seed 可用时允许临时连接，但连接后必须安排一次刷新（平台 per-profile 5 分钟冷却）建立自有池。

## 5. 刷新/调度与 profile 守卫

当前主路径是 `SchedulerCoordinator`（不再使用旧 `RefreshEngine` 作为运行时）：

- 启动/tick 时由平台传入当前 `profileId`；调度器在每次提交（拉取结果合并、筛选准入、槽位样本提交、切换前/后、池保存、预算写回）前校验：
  - `ProfileResolution` 仍为 `Resolved` 且 profileId 等于本轮 profile；
  - 订阅存在且未 tombstone；
  - `subscriptionEpoch` 自本轮开始未变化（拉取/槽位结果）。
- 任一守卫失败：不写当前 profile 其他状态，清理在途槽位，返回 `profile_mismatch`/`subscription_changed`/`subscription_deleted`；平台停止本轮并交由 profile-change 流程为新 profile 调度。
- `demoteNodes`/失败隔离只影响指定 profile，不修改 catalog 与其他 profile。
- 手动锁定/自动选中拆分为 `manualNodeKey` / `autoSelectedNodeKey`；手动锁不在当前 profile pool 时临时使用池首连接但不覆盖手动锁，下一轮从 catalog 注入手动锁节点复测。
- 限额刷新组数节流使用订阅全局 `config.lastUpdatedAt`；日测速预算全局累计（见调度设计文档）。

## 6. 平台接入

### Android

- `VapkVpnService` 启动/连接捕获 profileId 写 `activeProfileId`，加载当前 profile 自有 pool 或 seed，记录 `activePool/activePoolProfileId`；启动健康检查/回退每次 demote/switch 前校验 profile 一致。
- 周期任务（1 分钟）每次重新解析 `ProfileResolution`：
  - profile 变化：丢弃旧 activePool/标签，尝试加载新 profile 缓存；有缓存则重载切换并视情况刷新，无缓存/仅 seed 则安排一次带冷却刷新；
  - 未变化：执行健康检查/有序池 failover（连续 2 次失败）。
- `BackgroundUpdateManager` 的 RefreshStore/RefreshRuntime/SchedulerTickInput 显式传递 profileId；`NetworkProfileResolver` 在无 validated 非 VPN 网络时不调度探测。
- `AppRepository.save*` 带 tombstone 守卫与 pruneProfiles。

### Windows

- `DesktopController.connect/connectNow` 捕获 profileId 写 `activeProfileId`；重试/回退每次 demote/switch 前校验 profile 未变化。
- 周期任务（1 分钟）轮询 `DesktopNetworkProfile.resolveProfile()`：profile 变化丢弃旧池/标签，按新 profile 缓存/seed 处理，安排带冷却刷新并在冷却期内重试；不跨 profile 回退。
- `DesktopStore` 显式 profile API + legacy 回退；`DesktopStore` state 全局 `@Synchronized`；线程/定时器与调度器共用同一 profile 守卫。

## 7. 实测与验收（历史已完成项）

- core：`NetworkProfileTest`、`NodeCatalogTest`、`ProfileRetentionTest`、`ProfileRefreshCooldownTest`、`SchedulerSnapshotCodecTest`、`SchedulerCoordinatorTest`（profile/epoch/abandoned/tombstone/guard 等场景）。
- Android/Desktop：`NetworkProfileResolverTest`、`DesktopNetworkProfileTest`、`DesktopStoreTest`、`AppRepositoryTest`；桌面 `--selftest` 支持 `VAPK_NETWORK_PROFILE` 验证 profile A→B→A 独立文件与缓存复用。
- 整体验证命令见 `docs/DEVELOPMENT.md`。
