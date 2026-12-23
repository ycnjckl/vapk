# Vapk 架构说明

版本：0.1

## 1. 模块划分

```text
core (纯 Kotlin/JVM，可独立单测)
  model/        ProxyNode, ProxyGroup, RoutingRule, SubscriptionConfig, 评分模型
  parser/       ClashYamlParser
  subscription/ 多次刷新、合并去重、限额保护
  scoring/      下载速度优先评分、等级、迟滞切换
  rules/        gfwlist 解析、Clash 规则到 Xray 路由转换
  config/       Xray JSON 配置生成（TUN / SOCKS / 出站 / 路由 / API / balancer）

app (Android TV)
  ui/           首页、订阅管理、节点与评分、设置（原生 View + 遥控器焦点）
  data/         订阅、偏好、节点池、评分缓存（SharedPreferences + JSON）
  net/          HTTP 订阅下载（可配置 User-Agent、缓存头）
  probe/        Xray 原生 outbound 探测（延迟 + 持续下载吞吐）
  update/       后台刷新/测速、规则更新（临时文件 + 原子替换）
  service/      VpnService + AndroidLibXrayLite CoreController + 运行时状态
  xray/         Xray 初始化、原生探针封装、gRPC balancer 热切换客户端
```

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
  - 连接服务只使用缓存，不阻塞等待全量测速。
- 后台：
  - 连接后触发 `BackgroundUpdateManager`；
  - 节点先测延迟，再测真实下载速度，靠前节点做多采样稳定性复测；
  - `StabilityEvaluator` 计算成功率、延迟波动、吞吐波动和稳定性等级；
  - `NodeSelector` 只允许稳定且明显更优的节点替换当前节点；
  - 成功切换后更新 `lastGoodNode` 缓存。

详细规范见 `docs/TV_STARTUP_AND_STABILITY.md`。

## 3. 后台更新与切换

1. 用户在连接期间触发刷新/定时刷新；
2. 后台线程按配置刷新多次（默认 3），合并去重；
3. 使用 `Libv2ray.measureOutboundDelay` 对每个节点建立临时 Xray probe 实例测试：
   - 先测延迟 URL 得到连接/首包耗时；
   - 再测下载 URL 得到持续下载耗时，换算 Mbps；
4. 使用 `ScoringEngine` 计算综合分和 `AA/AB/AC/BB/BC` 等级；
5. `NodeSelector` 使用迟滞阈值决定是否切换；
6. 若最优节点在当前核心出站标签中，通过 gRPC 热切换，VPN/TUN 不重启；
7. 若最优节点是本次新发现的节点、当前核心中不存在，则先保存候选结果，并在下次连接/重载时生效（后续阶段将实现动态 AddOutbound）。

## 4. 规则系统

- edgetunnel 模式：直接使用订阅返回的 Clash 规则转换；
- 通用模式：`gfwlist` 代理 + `geosite:cn` / `geoip:cn` / 私网直连 + `MATCH` 代理；
- 连续同目标的域名规则自动批处理，降低 Xray rule 数量；
- gfwlist / geosite 由 `RuleUpdater` 下载、校验后原子替换；
- 下载失败保留原有文件或回落到 APK 内置最小 gfwlist；
- `PROCESS-NAME` 在 Android TUN 场景下不保证按进程名匹配，转换时记录 warning 并跳过。

## 5. 已知限制（当前 MVP 阶段）

- 新发现节点（不在启动时核心出站列表内）的即时热添加尚未实现，当前策略是保存并在下次连接生效；
- edgetunnel 规则 1.2 万条在 TV 32 位内存上的实际性能需要实机压测；
- 后台测速通过原生 probe 启动临时 Xray 实例，需在 TV 实机验证与主核心并存的稳定性；
- 分应用代理、开机自启 UI、备份恢复、日志页面、局域网配置页尚未全部实现，按开发计划后续阶段补齐。
