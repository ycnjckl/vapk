# Vapk 产品需求与当前实现范围

日期：2026-12-29（对齐 1.0.47 代码）

目标平台：Android TV / 手机（Android 12 优先，minSdk 24，armeabi-v7a + arm64-v8a）与 Windows 桌面端（JRE 17 打包）

核心代理：Xray-core v26.12.22（Android 通过 AndroidLibXrayLite，Windows 使用独立 Xray 进程）

## 1. 产品目标

1. 在 Android TV、手机/卓易通与 Windows 上提供可日常使用的代理客户端，Android 与 Windows 共用 `core` 业务逻辑。
2. 支持 Clash YAML 订阅与多订阅管理，兼容 edgetunnel（VLESS+WS+TLS）、JMS（VLESS+Reality+Vision、Shadowsocks）等常见节点。
3. 以真实持续下载速度为主要依据、延迟为门槛/修正，自动巡检节点并在满足稳定性/迟滞条件时热切换。
4. 冷启动先用缓存快速连接；无缓存时尽快找到首个可用节点并连接，再后台继续测速选优。
5. Android 使用 VpnService + TUN 全局代理；Windows 提供本地 SOCKS5/HTTP 代理与可选系统代理开关。
6. 支持 edgetunnel 自带规则转换与 gfwlist + geosite/geoip 通用分流，规则可在连接后经代理更新。
7. 多网络环境互不污染：按本地网络指纹分 profile 保存优选池与调度状态，订阅级长期保留节点目录。
8. 可选的本地脱敏诊断（JSONL + 15 分钟深度诊断 + 脱敏导出），默认关闭且不泄露订阅/节点凭据。

## 2. 功能范围（当前实现）

### 2.1 订阅与协议

- 多订阅添加/编辑/删除/启用禁用/切换当前订阅；名称、URL、刷新次数（1–10，默认 1）、规则模式、限额标记、每日测速预算、User-Agent 模式、下载通道字段。
- 订阅拉取为直连、IPv4-only、不读取系统代理；单次调度拉取 1 组，合并去重后写入 `NodeCatalog`。
- 支持协议：VLESS（WS/TLS、TCP/TLS/Reality/Vision）与 Shadowsocks（`supportsXray` 当前仅这两类）。
- 节点唯一键包含协议、server/port、uuid/password/cipher、TLS/SNI、skipCertVerify、network/ws path/headers、flow、Reality public-key/short-id、fingerprint、udp 与额外字段；名称不参与去重。

### 2.2 分流规则

- 规则模式：
  - 智能分流（`GFWLIST_GEOSITE`，默认）：gfwlist 代理 + geosite:cn / geoip:cn / 私网直连 + MATCH 代理；
  - 使用订阅自带规则（`EDGETUNNEL_BUILTIN` + 保留服务商规则）；
  - 全部走代理（`CUSTOM` + 不保留服务商规则）。
- Clash 规则映射：`DOMAIN`、`DOMAIN-SUFFIX`、`DOMAIN-KEYWORD`、`IP-CIDR`、`IP-CIDR6`、`GEOIP`、`GEOSITE`、`MATCH`；连续域名规则批处理；`PROCESS-NAME` 在 TUN 场景下降级并告警。
- gfwlist/geosite/geoip 由 `RuleAssetUpdater` 下载校验后原子替换；Android 更新规则要求已连接并通过本地 SOCKS 代理下载，失败保留旧文件/内置回退。

### 2.3 节点测速与自动选择（当前调度行为）

- 共享探针 `SharedProbeSession`：延迟为 HTTP 响应耗时（204 延迟探测），下载按实际读取字节与 body 耗时计算速度（≥256KB 样本用 bodyDuration；不跨 URL 相减）。
- 稳态增量调度：每 5 分钟（±15s）单飞测 1 个非当前节点，ROUTINE 256KB，必要时同槽 CONFIRM 1MiB；连续多次样本聚合，当前节点仅在需要时按陈旧分数衰减参考。
- 候选必须 CONFIRM eligible 并通过分数差（默认 +5）/速度倍率（1.2×）/时间稳定性/驻留（10 分钟）/冷却等门槛才热切换；被驻留或冷却延迟的确认候选到期自动复评。
- 连续低分/失败进入隔离（30 分钟起指数退避封顶 2 小时），隔离节点退出活跃池但保留目录，到期复测恢复。
- 池维护：每 profile 最多 8 个节点，active 排首，其余按 eligible/score/stable/速度/时间排序。
- 冷启动/无缓存 Bootstrap：延迟筛选取前 4 个候选（最多 2 并发，已连接/计量/单节点降为 1），首个完整样本 ≥1.0 Mbps 即停止并连接；1.0–2.0 Mbps 标 provisional 不参与普通最佳竞争。
- 手动刷新（立即刷新）与全量刷新（拉取一次并逐节点测速新节点 + 现有池/锚点，不清空原池/队列）；手动点击节点立即切换并校验回滚。

### 2.4 启动、连接与稳定性

- Android：开机自启/打开自动连接/自动选择开关；冷启动优先缓存 profile pool（或 seed），`StartupPlanner` 按手动锁 → lastGood → 缓存评分选择主节点与回退顺序；启动健康检查失败按池顺序快速回退并降级失败节点。
- Windows：自动连接/自动选择/最小化托盘/系统代理开关（默认关闭）；启动/连接走同样的缓存/seed 与有序池回退。
- 连接后周期健康检查（Android/Windows 均为 5s 超时，60s 周期；首次失败 15s 快速复检，连续 2 次失败才触发有序池应急 failover）；测速/刷新期间不执行健康回退。
- 热切换：Android 已加载节点走 gRPC balancer override，新节点/池变化保留 TUN fd 重载核心；Windows 重启本地 Xray 进程；切换后 5s 健康校验，失败回滚。

### 2.5 多网络画像

- Android/Windows 本地计算 16 hex 网络画像，不包含 DNS，不使用定位/SSID；每 profile 独立 pool/scores/lastUpdate/scheduler 快照；订阅级 catalog 长期保留。
- 每订阅最多保留 12 个 profile（LRU 保护当前/刚写入）；删除订阅精确清理 profile、legacy 与状态键并写 tombstone。
- 无网络/解析失败不写默认 profile；新 profile 可 seed 临时连接但在冷却后必须建立自有缓存。
- 详细设计见 `docs/NETWORK_PROFILE_DESIGN.md`，调度细节见 `docs/NODE_SCHEDULING_DESIGN.md`。

### 2.6 预算、计量与网络环境

- 仅对标记 `quotaLimited` 的订阅强制日测速预算；按请求实际字节 + 4096B 开销记账；跨日按单调 20 小时 + 本地日键防时钟跳变。
- 计量网络 REDUCE（槽间隔 15 分钟）；漫游暂停常规探测；Bootstrap 默认允许，DEEP 默认拒绝。
- Android 通过 ConnectivityManager 判断 validated/非 VPN 网络；Windows 当前 metered/roaming 输入未接入系统 API（按 false）。

### 2.7 诊断

- 默认关闭；开启后写本地 JSONL（scheduler/probe/decisions/network/health/events），4MiB 分片、20MiB 总量、7 天保留，单 writer 有界队列。
- 文本与字段脱敏（URL/token/UUID/password/header/SSID 等禁止或替换）；节点/订阅用安装盐 HMAC 短 ID。
- 深度诊断：需诊断+深度开关，用户手动开始 15 分钟窗口，每 2 分钟采样当前节点 256KB，不参与评分，受预算/计量/漫游约束并自动停止。
- 支持脱敏诊断 ZIP 导出与一键清除。

### 2.8 界面与平台能力

- Android：首页（连接状态/当前节点/评分/出口地区/三行后台状态/连接、立即刷新、全量刷新）、订阅管理、节点与评分（全部订阅节点/手动锁定/出口检测/属地显示）、设置（常用开关 + 折叠高级选项：刷新间隔、并发、下载量、URL、直连域名/DNS、VPN 应用范围（全量代理+绕过列表 / 仅勾选应用走代理）与应用选择、诊断/深度、导出/清除/日志；关于：开发者、版本号、许可证、第三方声明/隐私说明）。
- Windows：Swing 主界面/节点列表/订阅编辑/设置（含 SOCKS/HTTP 端口、托盘、系统代理、诊断与规则更新、关于：开发者/版本号/许可证/第三方声明）；安装包内置 Temurin 17 JRE、Xray Windows x64、geosite/geoip/gfwlist。
- 数据目录与构建见 `docs/DEVELOPMENT.md`、`docs/WINDOWS.md`。

## 3. 非功能要求

- 性能/内存：TV 2GB 内存可运行；1.2 万条规则不导致启动卡顿；后台单飞探针，测速并发受控。
- 可靠性：更新失败不影响当前连接；规则文件损坏回退；失败保留旧池；进程死亡/异常槽位恢复；网络切换/profile 变化取消在途工作并守卫写入。
- 安全：诊断/日志不输出订阅 URL、token、UUID、密码、私钥、header、SSID 等敏感字段；规则/订阅下载校验状态、大小、格式；不静默执行损坏配置。
- 发布安全：Release 资产仅上传 APK / Windows 安装包，不打包源码压缩包；签名密钥仅通过 GitHub Secrets 注入。
- 合规：源码采用 MITNC-1.0（source-available，排除 Anthropic）；保留第三方许可证/NOTICE；参考实现未直接拷贝源码。

## 4. 当前未实现/后续项

- 按应用自定义分流规则、DNS 高级配置 UI、备份导入导出、日志页面、局域网扫码配置页；
- 播放期间测速节流、Doze/休眠补跑、Windows metered/roaming 系统探测、Xray 访问日志随诊断导出；
- 移除旧 `RefreshEngine`/`StabilityPlanner`/`decideWithStability` 兼容代码；
- 性能与内存实机压测、更多集成测试覆盖。
