# Vapk 多网络画像与节点目录设计（评审修订版）

日期：2026-12-25  
状态：已实现、通过阶段审核与验收，并发布 `v1.0.21`（2026-12-25）

## 1. 背景与问题

当前每个订阅只持久化一份 `pool` / `scores`，没有网络环境维度。网络变化后：

- 健康检查失败会调用 `demoteNodes` 从池中删除节点并标记不可用，错误地把“某网络下不可达”当作“节点永久失效”；
- 刷新后新池覆盖旧池，旧网络下已验证的好节点不再进入历史复测；
- 48 节点全量刷新约需 33.5MB 规划流量、手机侧约 5 分钟，三网络反复切换会重复消耗大量流量和时间。

目标是把“节点长期目录”和“每个网络环境的优选池/评分”分离，并修复审核指出的跨 profile 写入、误降级、误热切、seed、限额、存储清理与网络指纹问题。

## 2. 设计目标与边界

### Goals

- 节点目录按订阅长期保留曾经发现过的节点元数据，单个网络失败不删除目录/其他网络池。
- 每个网络 profile 独立保存 pool、scores、lastUpdate；刷新/回退只作用于显式指定的 profile。
- 网络切换后优先复用该 profile 缓存；新 profile 可加载 seed 并安排一次刷新。
- 全局订阅配置、manual/lastGood、日测速预算按订阅全局生效；模式选择跨 profile 可预期。
- 全部共享逻辑位于 `core`，平台只负责网络指纹、存储、服务/UI 适配。
- 旧版本数据可无损迁移；不保证降级旧版本后保留新版本产生的 profile 数据（旧版本仍可读取 legacy 快照）。

### Non-Goals

- 不上传网络画像/节点目录，不做跨设备同步。
- 不新增 Android 定位/SSID 权限；接受同子网/同网关/同接口下的 Wi-Fi 可能碰撞。
- 不改变 Xray 协议/订阅解析语义及现有自动选点核心规则。

## 3. 核心模型

### 3.1 NodeCatalog（节点目录快照）

```kotlin
data class NodeCatalogSnapshot(
    val nodes: List<ProxyNode>,
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RoutingRule> = emptyList(),
)
```

- 按 `uniqueKey` 去重，fresh 订阅节点优先并更新元数据；重新看到的旧节点移到 fresh 部分。
- 保留 `groups` / `rules` 最近快照，避免 catalog-only seed 生成 Xray 配置时丢失订阅路由规则。
- 默认容量 400 节点；容量裁剪前保护当前 profile 的 manual/active/lastGood 节点。
- 订阅成功拉取后原子保存；`demoteNodes` 不修改 catalog。

### 3.2 NetworkProfile

- `profileId` 统一格式：固定 16 位小写十六进制 `^[0-9a-f]{16}$`；`DEFAULT_PROFILE_ID` 也是固定哈希常量（由 `NetworkProfile` 统一提供），禁止使用字面 `"default"` 作为存储文件名。
- 指纹生成：`SHA-256("vapk-network-v1|" + normalizedParts.joinToString("|"))` 取前 8 字节转 16 位 hex；parts 按 provider 固定顺序、长度前缀或明确分隔编码，组件做 trim/lowercase 并忽略空值。
- 子网规范化由 core `NetworkProfile.subnetKey(addressBytes, prefixLength)` 统一处理。

#### Android 指纹算法（无新增权限）

1. 通过 `ConnectivityManager` 获取网络：
   - 优先 `activeNetwork` 的 capabilities（非 VPN 且 Internet）；
   - 若 activeNetwork 是 VPN，则遍历 `allNetworks`，过滤 `TRANSPORT_VPN` 且要求 `NET_CAPABILITY_INTERNET`；优先 `NET_CAPABILITY_VALIDATED`，再按 WiFi > Ethernet > Cellular > Other 优先级，同优先级按接口名排序取第一个。
2. `LinkProperties` 提取：
   - `interfaceName`（显式过滤 `tun*`/`ppp*`/`wg*`）；
   - 子网：优先 IPv4 非回环/非链路本地 LinkAddress 掩码前缀；无 IPv4 时取 IPv6 非链路本地前缀；排序去重；
   - 默认网关：`routes` 中 `isDefaultRoute` 且 `gateway != null` 的地址（null 省略）。
3. 指纹 parts：`android-v1`, transport, interfaceName, subnet(s), gateway；**不包含 DNS**（Private DNS/DHCP 变化会导致抖动）。
4. 无网络信息时返回 `DEFAULT_PROFILE_ID`。
5. 已知限制：无定位权限不读取 SSID/BSSID，同接口+同子网+同网关的不同 Wi-Fi 可能共享 profile。

#### Windows/Desktop 指纹算法

1. 默认网关：
   - Windows 执行 `route print -4`，解析 `0.0.0.0 0.0.0.0 <gateway> <iface>`（超时 1.5s，失败回退无网关）；
   - Linux/macOS 测试路径执行 `ip route show default` 解析 `default via <gateway>`；
   - 子进程重定向输出，失败/超时不影响指纹生成。
2. 主接口：枚举 `NetworkInterface` 中 up、非 loopback、非 virtual、存在非链路本地地址的接口；按接口名排序，优先有默认网关的接口（Windows route 命令解析失败时仅用接口+MAC+子网）。
3. 指纹 parts：`desktop-v1`, interfaceName, MAC(hex), subnet(s), gateway；忽略虚拟网卡/回环；无接口时 `DEFAULT_PROFILE_ID`。
4. 结果短时缓存（约 2s）避免 `loadPool` 高频调用反复启动进程；`VAPK_NETWORK_PROFILE` 环境变量可强制指定 profileId（仅测试/排障用）。

### 3.3 Profile 数据与 SeedSnapshot

```kotlin
data class ProfileSnapshot(
    val pool: CandidatePool?,
    val scores: List<NodeScoreRecord>,
    val lastUpdatedAt: Long?,
)

data class SeedSnapshot(
    val pool: CandidatePool,
    val scores: List<NodeScoreRecord>,
    val sourceProfileId: String?,
    val sourceType: String, // other_profile | legacy | catalog
    val lastUpdatedAt: Long?,
)
```

每个 `(subscriptionId, profileId)` 保存：
- pool（Top8）
- scores
- lastUpdate（仅用于 profile 缓存新鲜度/排序/UI，**不用于 QuotaGuard 刷新组数节流**）

Seed 规则：

- `loadSeedSnapshot(subId, excludeProfileId)` 从其他 profile pool 与 legacy pool 中选择有效非空快照；
- 排序：`lastUpdatedAt` 降序（null 视为 0），相同则 profileId 升序，legacy 作为 sourceType=legacy 参与同规则排序；损坏/空 pool 跳过；
- 同时加载对应来源的 scores；
- 若所有来源都无有效 pool，engine 可从 NodeCatalog 取最近最多 8 个节点构造 catalog seed（使用 catalog 的 groups/rules）；
- seed 只作为当前 profile 刷新候选来源，不写入当前 profile，除非本轮成功产出结果。

### 3.4 手动锁定/活跃节点跨 profile

- `manualNodeKey`、`lastGoodNodeKey` 保持订阅全局。
- 刷新开始时收集 pinnedKeys（runtimeActive、manual、lastGood）；若 pinned 节点不在当前 profile pool/seed 中，则从 NodeCatalog 取元数据注入历史候选并参与复测。
- profile 切换/新 profile 启动选点规则：
  - 自动模式：新 profile 缓存 pool 的 #1；无缓存用 seed/目录第一个可用候选。
  - 手动模式：manualKey 在新 pool 中则锁定它；不在时临时使用新 pool 的 #1 连接，但**不覆盖全局 manualKey**，同时把 manualKey 作为 pinned 候选注入下一次刷新复测。
- 刷新完成逻辑需区分“用户手动锁定”与内部自动选点；自动模式才更新 manual/lastGood。

## 4. 存储布局（带 profileId 显式参数）

### 4.1 Android（`AppRepository`）

新增 profile 目录：

```text
filesDir/profiles/<subId>/pool_<profileId>.json
filesDir/profiles/<subId>/catalog.json
SharedPreferences:
  scores_<subId>_<profileId>
  last_update_<subId>_<profileId>
legacy（只读回退）:
  filesDir/pool_<subId>.json
  prefs scores_<subId>, last_update_<subId>, pool_<subId>
```

API：

- 显式 profile API（RefreshEngine/刷新/回退使用）：
  - `loadProfilePool(subId, profileId)`, `saveProfilePool(subId, profileId, pool)`
  - `loadProfileScores(subId, profileId)`, `saveProfileScores(subId, profileId, scores)`
  - `getProfileLastUpdate(subId, profileId)`, `setProfileLastUpdate(subId, profileId, ts)`
  - `loadSeedSnapshot(subId, excludeProfileId)`
  - `loadNodeCatalog(subId)`, `saveNodeCatalog(subId, snapshot)`
  - `demoteNodes(subId, profileId, failedKeys, reason)`
  - `pruneProfiles(subId, currentProfileId)`（上限 12，LRU 按 lastUpdate）
  - `currentProfileId()`（由 `NetworkProfileResolver` 提供）
- 兼容入口（仅 UI/启动/服务展示）：
  - `loadProfilePool` 明确当前 profile 自有缓存；**不返回 seed**
  - `loadSeedSnapshot` 显式 seed
  - `loadEffectivePool(subId)` = 当前 profile pool ?: seed.pool（仅启动/UI快速路径）
  - `loadPool(subId)` 保留现有调用语义委托 `loadEffectivePool`；`loadScores(subId)` 仅当前 profile scores（无则空）
  - `savePool/saveScores` 委托到显式 API（用于特殊调用/兼容）
- 删除订阅：
  - 递归删除 `profiles/<subId>/` 目录；
  - 删除 legacy pool 文件；
  - 清理 SharedPreferences 中精确匹配的 `scores_<subId>`, `scores_<subId>_<16hex>`, `last_update_<subId>`, `last_update_<subId>_<16hex>`, `manual/lastGood/test_date/test_bytes_<subId>`, legacy `pool_<subId>`；不用模糊前缀误删。
- 原子写临时文件后 rename；保存 profile 后调用 `pruneProfiles`。
- 所有 state/prefs 读写通过同步方法。

### 4.2 Desktop（`DesktopStore`）

```text
dataDir/profiles/<subId>/pool_<profileId>.bin
dataDir/profiles/<subId>/scores_<profileId>.bin
dataDir/profiles/<subId>/catalog.bin
legacy（只读回退）:
  dataDir/pool_<subId>.bin
  dataDir/scores_<subId>.bin
  state.properties lastUpdate_<subId>
state.properties:
  lastUpdate_<subId>_<profileId>
  manual_<subId> / lastGood_<subId> / testDate_<subId> / testBytes_<subId>
```

API 与 Android 对齐（显式 profileId + legacy 回退 + seed + catalog + prune + current profile helper）。

- `stateGet/stateSet`、`get/setManualNodeKey`、`get/setLastGoodNodeKey`、`get/setProfileLastUpdate`、`setActiveSubscriptionId` 等加统一 `@Synchronized` 锁，避免 periodic/refresh/UI 并发丢 key。
- `deleteSubscription`：
  - 只在 `activeSubscription == id` 时清 active；
  - 递归删除 `profiles/<id>/`、legacy pool/scores 文件；
  - 清理精确匹配的 state keys（包含 `lastUpdate_<id>_` 系列）。
- catalog/seed/profile 文件格式带版本并在损坏时返回 null/空，不崩溃。

## 5. RefreshEngine 流程与提交守卫

### 5.1 接口

`RefreshStore` 全部 profile 方法显式带 `profileId`，并新增：

```kotlin
fun currentProfileId(): String
fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool?
fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord>
fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool)
fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>)
fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long?
fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long)
fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot?
fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot
fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot)
```

`RefreshEngine.refresh(subscriptionId, preferences, profileId)`：

1. 捕获 `previous = ProfileSnapshot(loadProfilePool, loadProfileScores, getProfileLastUpdate)` 和 `previousManual/lastGood`（用于回滚 early publish）。
2. 读取当前 profile cached pool/scores；无当前 pool 时加载 seed snapshot；加载 catalog。
3. 订阅拉取成功 → 合并新节点进 catalog（保护 pinned keys；包含 fresh groups/rules）并原子保存。
4. 构造候选池：
   - 当前 profile 有 pool：`HistoricalNodes.select(profilePool, profileScores, pinnedKeys)`；
   - 无 pool 有 seed：用 seed pool + seed scores 做历史选择；若 seed scores 全空/无法选出，则取 seed pool 前 8 个节点；
   - pinned keys 不在候选来源时从 catalog 注入。
5. `QuotaGuard.effectiveRefreshCount` 使用订阅全局 `config.lastUpdatedAt`（不是 profile lastUpdate）进行刷新组数节流；`hasCachedNodes` 可用 profile pool 或 seed 决定；日测速预算按订阅全局累计。
6. 早发布路径（bootstrapFastPath）：先 `ensureProfileCurrent(profileId)`，保存自己的 profile pool/scores/manual/lastGood，记 `earlyPublished=true`；如果后续异常/取消/最终无 eligible：恢复 `previous` pool/scores/lastUpdate/manual/lastGood；若 previous 无 pool 则写入当前 profile 空池+空 scores+lastUpdate（标记已尝试，避免无限复用 seed）。
7. 每个提交点前执行 `ensureProfileCurrent(profileId)`：
   - 早发布前；
   - 最终写 scores/pool/lastUpdate/catalog 前；
   - 写 manual/lastGood 前；
   - `runtime.syncActivePool` / `runtime.switchToNode` / `updateActiveScore` 前。
   若当前 profile 已变化，恢复 previous（若已早发布）并抛出/返回 `RefreshOutcome(cancelled=true, message="网络已切换，本轮刷新已取消", profileId=profileId)`。
8. 样本进度更新可继续，但不再写任何 profile/运行时状态；取消/异常由 wrapper 设为空闲状态，并通过 profile-change 流程/下一次刷新为新 profile 调度。
9. `RefreshOutcome` 增加 `profileId` 和 `cancelled` 字段。

并发保护：core 用 `synchronized(profileCommitLock)`（对象内部锁）包裹“profile 当前校验 + 写 store + sync/switch”提交段；平台 periodic/profile-change/refresh 通过 profileId 捕获与守卫串行化，`updateRunning` 仅作 UI 节流不再当作提交锁。

## 6. 平台接入

### 6.1 Android

- 新增 `NetworkProfileResolver.currentProfileId(context)`（按 3.2 算法，无新增权限）。
- `VapkVpnService`：
  - 启动时捕获 `profileId` 写 `activeProfileId`，加载当前 profile pool（无则 seed）并记录 `activePool`。
  - 定时任务每次先解析当前 profileId：
    - 变化：更新 `activeProfileId`；放弃旧 activePool（置空旧 tags/pool 或按新池处理）；尝试加载新 profile pool；有自有缓存则 reload/切换到其目标节点；无自有缓存则即使 seed reload 成功也必须调用 `BackgroundUpdateManager.refresh`（同一 profile 刷新冷却，避免失败后每 2 分钟重复烧流量）；更新元数据/设置 manual 规则见 3.4。
    - 未变化：当前健康检查/有序回退逻辑；回退循环中每次 demote/switch 前重新解析 profileId 必须等于启动捕获值，否则中止本轮交由 profile-change 处理。
  - 启动健康回退 `startStartupHealthTask` 同样捕获 profileId 并在 demote/switch 前校验。
- `BackgroundUpdateManager.refresh` 开始捕获当前 profileId 传给 `RefreshEngine`；缺少当前 profile 时用 `DEFAULT_PROFILE_ID`。`maybeRefreshIfStale` 使用当前 profile lastUpdate；限额组数仍按 config.lastUpdatedAt。
- `demoteNodes` 调用显式传 profileId。
- 删除订阅清理目录/prefs（4.1）。

### 6.2 Windows/Desktop

- 新增 `DesktopNetworkProfile.currentProfileId()`（3.2 算法；2s 缓存；`VAPK_NETWORK_PROFILE` 可覆盖）。
- `DesktopStore` 显式 profile API + 兼容入口（4.2）。
- `DesktopController`：
  - `connect/connectNow` 捕获 `profileId` 写 `activeProfileId`；`connectNow` 重试循环每次 demote 前校验 profile 未变化（否则中止）。
  - `startPeriodic` 每次先解析 profileId：
    - 变化：更新 activeProfileId；加载新 profile pool；有自有缓存则尝试切换并 `maybeRefreshIfStale`；无自有缓存/失败则即使 seed 切换成功也必须在冷却后安排一次刷新（冷却可按 profile 记录，避免 2 分钟重复刷新）；不按旧 profile 做回退。
    - 未变化：健康检查/回退/demote 前校验 profile 一致。
  - `refreshSubscription` 捕获当前 profileId 调用 engine；更新 activeProfileId（仅当前订阅）。
  - `tryOrderedPoolFailover` 使用当前 activePool 并在每次 switch/demote 前校验 profile。
  - 统一 `DesktopStore` state 锁。

## 7. Seed / 无可用节点 / Catalog 规则

- seed 失败（seed 节点在快速/持续探针全部不可用）：
  - 若当前 profile 已有旧 pool：保留旧 profile pool/scores，不写 seed；
  - 若当前 profile 无旧 pool：写当前 profile 空 pool + 空 scores + lastUpdate（标记已尝试）；不覆盖 catalog；后续启动触发刷新而非无限复用同一个死 seed。
- Catalog-only seed：使用 catalog 的 groups/rules；若 groups/rules 为空则按现有规则模式生成配置（gfwlist fallback），并在测试中验证配置可生成。
- Profile 清理：每订阅最多 12 个 profile（含当前 profile），按 lastUpdate 降序保留，永不删除当前 profile；删除文件/prefs/state 键。
- 旧版本数据迁移：legacy pool/scores/lastUpdate 只读回退用于 seed；首次刷新后写入当前 profile 新路径。**不保证降级旧版本保留新版本数据**；文档移除“旧版本继续读 legacy 无损回退”的承诺。

## 8. 限额与隐私

- `dailyTestBudgetMb` / `testBytesUsedToday` 订阅全局累计。
- 刷新组数节流 `QuotaGuard.effectiveRefreshCount` 使用订阅全局 `config.lastUpdatedAt`，不会因新 profile 重置为完整组数。
- 网络指纹只本地保存哈希，不记录原始 SSID/网关/接口到日志；UI 仅显示短 ID。

## 9. 测试与验收

### core 测试

- `NetworkProfileTest`：稳定、不同输入不同 ID、default 固定 hex、subnet 掩码 IPv4/IPv6。
- `NodeCatalogTest`：fresh-first、元数据更新、容量裁剪、保护 pinned、groups/rules 合并。
- `ProfileRetentionTest`：最多 12 个，按 lastUpdate 淘汰，保护当前 profile。
- `RefreshEngineTest` 扩展/新增：
  - profile A/B 独立 pool/scores/lastUpdate；
  - 切换 profile 不覆盖另一 profile；
  - 新 profile seed from other profile（含 scores）/legacy/catalog；
  - seed 节点实际进入候选并 probe；
  - pinned manual/active/lastGood 从 catalog 注入；
  - `currentProfileId` 中途变化：early publish 回滚、无跨 profile 写/manual/lastGood/切换、返回 cancelled；
  - early publish 后后续失败回滚；
  - 无 eligible 且当前 profile 无旧 pool → 写空池标记，不写 seed；
  - quota 组数节流按全局 config.lastUpdatedAt，日预算全局累计；
  - 手动锁定跨 profile：manual 不在新 profile pool 时不被覆盖且下轮注入复测；
  - 失败保留旧 profile pool。
- `Demote` 作用域：只修改传入 profile，catalog 与其他 profile 不变。

### Android

- 编译/单测通过；`NetworkProfileResolver` 至少提供纯函数测试（可直接或抽取 helper 测试 VPN 过滤/子网/DNS 策略）。
- 手动/集成验证：模拟多 profile 文件读写与 legacy 回退、删订阅清理。

### Desktop

- `DesktopStore` 多 profile/seed/legacy/删除/state 锁测试。
- `DesktopNetworkProfile` 解析/过滤测试（含 mock/自定义输入）。
- `--selftest`：支持 `VAPK_NETWORK_PROFILE` 指定 profile，跑 profile A 后切 profile B 验证 A 文件保留、B seed/刷新成功；再切回 A 复用缓存（可脚本/手动验证）。
- 编译/fatJar 通过。

### 整体验证

- Docker `gradle :core:test :desktop:compileKotlin :desktop:fatJar :app:testDebugUnitTest :app:assembleDebug` 通过。
- 验收子 agent 逐项检查本文件验收标准；处理问题后再进入发布。
- GitHub Actions tag 流水线构建并发布 `v1.0.21` / `versionCode 22`：APK + Windows 安装包；验证 Release 资产。
