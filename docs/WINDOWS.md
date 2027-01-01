# Vapk Windows 桌面版

Windows 版本与 Android 共用 `core` 业务逻辑与调度器。当前版本 `2.0.9`（`DesktopStore.APP_VERSION`，与 Android 同步）。

## 功能

- Clash YAML 多订阅管理（智能分流 / 使用订阅自带规则 / 全部走代理），支持启用/禁用、刷新次数、限额与日测速预算、User-Agent、下载通道等字段；
- 共享增量调度器：周期拉取筛选、稳态单飞 256KB ROUTINE + 条件 1MiB CONFIRM、迟滞/驻留/冷却切换、隔离恢复；手动刷新与全量刷新；
- 首次无缓存走 Bootstrap：筛选后最多 4 个候选（最多 2 并发），找到可用节点即连接，再后台复测选优；
- 多网络画像：按接口/MAC/子网/默认网关生成 profile，每 profile 独立保存优选池/评分/调度快照，订阅级 catalog 长期保留；切换网络复用对应缓存，不跨 profile 回退旧池；
- 当前节点健康检查（本地代理 5s 超时，首次失败 15s 快速复检，连续 2 次失败才触发有序池 failover）；切换/回退后做校验并回滚；
- 出口 IP/地区检测（临时 Xray 多 SOCKS 探测）与节点 IP 属地显示（直连 API）；
- 本地 SOCKS5（默认 `127.0.0.1:12808`）与 HTTP（默认 `127.0.0.1:12809`）代理；
- 节点测速与 Android 共用 `core` 的 `SharedProbeSession`（相同请求/超时/body 计时/诊断），Windows 只管理临时 Xray 进程与 `probe-results.log`；
- 界面采用 FlatLaf 3.5.4 深色主题（`FlatDarkLaf`）统一按钮/开关/复选框/下拉框/输入框/滚动条/弹窗/菜单外观，并启用 FlatLaf 深色窗口装饰；窗口、任务栏与托盘图标统一使用从 `desktop/installer/Vapk.ico` 提取的正式 `Vapk` PNG 图标资源（`vapk-icon.png`），不再使用运行时生成的字母图标；
- 布局自适应与窗口状态（按 `docs/WINDOWS_UI_DESIGN_SPEC_2026-12-30.md`）：默认窗口 960–1120×640–720 按屏幕计算，最小 920×600；侧栏展开 200px / 折叠 64px（窗口 <1000 默认收起，可手动切换），导航使用真实 PNG 图标；页面内容宽度跟随视口（仅纵向滚动），等宽栅格（GridLayout）与可折行工具条；窗口位置、大小与最大化状态持久化到 `state.properties` 的 `windowX` / `windowY` / `windowWidth` / `windowHeight` / `windowMaximized`；
- 首页：页头状态胶囊 + 使用说明入口；连接概览卡（状态、订阅、当前节点与端点、连接/立即刷新）；2×2 等宽 KPI 卡（调度排名主指标、当前基准 activeRef、最近决策、出口与本地代理）；系统代理卡；紧凑后台任务条；不重复展示当前节点/综合等级；
- 节点与评分页：固定头部（标题+健康徽标、自动选择开关与状态、重新测速、更多菜单；订阅/当前节点摘要；搜索框、状态筛选 chip、口径说明入口；固定 40px 选中操作条：设为当前/查看详情）+ 占满剩余高度的虚拟化 `JList` 列表（72px 行：排名标记、节点名+最多 3 个徽标、端点、右侧调度排名指标；分组头 36px 可折叠，默认仅展开进池，搜索/筛选时自动展开匹配分组）；单击只选中，双击/Enter 打开详情；详情弹窗分核心指标与连接信息、可复制；共享 `NodeDisplayText.detailExtra` 过滤重复指标片段；
- 订阅管理页：页头添加订阅主按钮；单列订阅卡片（信息区：状态圆点/名称/徽标、脱敏地址+复制、最近刷新；操作区：刷新节点、设为当前，全量刷新/编辑/启停/删除收进更多菜单并二次确认）；编辑弹窗分区、滚动、底部固定、URL 校验就地显示；
- 设置页：页内页签（常规/测速与刷新/本地代理/分流规则/诊断/关于），宽屏两列表单、窄屏单列，底部固定保存栏（关于页隐藏）；常规/诊断使用 40×22 开关行；分流规则包含直连域名与直连 DNS；关于与许可协议独立深色弹窗；
- 节点页/首页与 Android 共享 `core` 的 `NodeDisplayClassifier` 与同一套 UI 指标口径：节点页按分组展示调度排名速度（含样本数与更新时间）、最近决策样本（类型/字节/时间，过期标“历史样本”）、当前基准 `activeRef`（来源/测量时间）与绝对评分参考；绝对评分仅作参考，健康延迟与下载测速延迟分开标注；旧记录无样本类型时显示“历史记录”；Windows 节点页已补分组与口径说明；
- 当前基准 `activeRef` 在首页与节点页均有展示（首页显示当前节点对应的来源/时间，节点页对 active 节点显示）；active 指标与切换结果通过 `DesktopController` 的 `updateActiveMetrics` 同源原子更新；
- Windows 与 Android 各自按本机时机拉取订阅，订阅端点可能轮换，两端候选集合/端点可能不同；跨端对比前请核对节点的 `server:port` 与测速时间（页面口径说明中亦有提示），不要仅凭节点名称判断；
- DNS 行为与 Android 对齐：Windows 无 TUN/FakeDNS，分流采用 `AsIs` 按域名匹配，代理流量交给出口节点远程解析；本地直连/Nodes 解析使用共享 `223.5.5.5`（`SharedDns`，UseIPv4）并显式直连，不依赖系统 DNS；设置页“分流规则”支持自定义直连域名/后缀（`directDomains`，默认后缀匹配子域名，`full:` 精确匹配）与直连 DNS（`directDnsServer`，默认 `223.5.5.5`，可填局域网路由器 DNS），保存后自动重启本地核心生效；
- 系统代理开关默认关闭（关闭软件/断开连接恢复原设置）；默认启动显示主窗口，仅传 `--minimized`（安装时可选的开机自动启动项）时最小化到托盘；关闭窗口默认最小化到托盘；若系统托盘不可用，`--minimized` 仍会显示主窗口；
- 可选本地诊断：默认关闭；开启后 JSONL（4MiB 分片/20MiB/7 天）、脱敏导出、清除、15 分钟深度诊断窗口（每 2 分钟当前节点 256KB，受预算/计量/漫游约束）；
- 设置页提供“关于”信息：开发者、版本号、MIT + NO CLAUDE License (MITNC-1.0)、项目主页、隐私说明与第三方组件声明；
- 安装包内置 Temurin 17 JRE、Xray Windows x64 内核、geosite/geoip 与 gfwlist。

## 安装与使用

1. 运行 `Vapk-Setup-<版本>-win64.exe`（默认安装到 `%LOCALAPPDATA%\Programs\Vapk`，无需管理员权限）；
2. 可选勾选“创建桌面快捷方式”“开机自动启动（最小化到托盘）”；
3. 启动后在“订阅管理”添加订阅链接，默认“智能分流（推荐）”即可；
4. Chrome 代理插件/软件指向：
   - SOCKS5：`127.0.0.1:12808`
   - HTTP：`127.0.0.1:12809`
5. 仅当本机程序需要跟随系统代理时，在首页打开“设为 Windows 系统代理”。

## 数据目录与存储

默认 `%APPDATA%\Vapk`（可用 `vapk.dataDir` 或环境变量 `VAPK_DESKTOP_DATA` 覆盖）：

```text
settings.properties / subscriptions.properties / state.properties
profiles\<订阅ID>\
  pool_<profileId>.bin
  scores_<profileId>.bin
  catalog.bin
  scheduler_<profileId>.json
  tombstones\ / epoch 文件
diagnostics\...              # 诊断 JSONL（开启后）
probe-results.log            # 每节点探测结果（延迟/状态/字节/耗时/失败原因）
probe-xray.log / xray-run.log / xray-error.log
```

- 旧版 `pool_<订阅ID>.bin` / `scores_<订阅ID>.bin` 与 `state.properties` 旧 key 仅作为只读 legacy seed 回退；新 profile 数据写入 profiles 目录。
- `state.properties` 额外保存窗口 UI 状态（`windowX` / `windowY` / `windowWidth` / `windowHeight` / `windowMaximized`），相关旧 key 仍按既有逻辑处理，不影响 profile 调度数据。
- `settings.properties` 配置迁移：相对 Top 8/自动校准为强制默认（`allowActiveCalibration=false`、`relativeTop8Enabled=true`、`activeAutoCalibrationEnabled=true`）。首次加载（未迁移或旧值/缺失与强制默认不一致时）会把三项强制默认值与迁移标记 `relativeTop8V2Migrated=true` 写回文件；之后加载与运行时一致。
- 默认网关通过 `route print -4`（Windows）或 `ip route show default`（测试环境）短超时获取；失败降级为接口+MAC+子网。
- 排障可用 `VAPK_NETWORK_PROFILE` 指定 16 位 hex profileId（仅测试/排障），`vapk.runtimeDir` / `VAPK_DESKTOP_RUNTIME` 指定运行文件目录，`VAPK_XRAY_BIN` 覆盖 Xray 路径。
- `--selftest --sub=<url>` 可在无界面模式验证订阅刷新/探测/连接/本地代理；`--restore-proxy` 供卸载时还原系统代理。

## 本地构建

```bash
# 1. 桌面端单测与 fat jar
./gradlew :desktop:test :desktop:fatJar

# 2. 准备 Windows 运行文件（需要 Python 3；未设置代理时需能访问 GitHub / jsDelivr）
bash scripts/fetch-xray-windows.sh

# 3. 组装安装包暂存目录（下载 Temurin 17 Windows x64 JRE）
bash scripts/build-windows-stage.sh

# 4. 在 Windows 上安装 Inno Setup 后编译安装包
ISCC.exe /DAppVersion=2.0.9 desktop\installer\vapk.iss
```

也可以直接触发 GitHub Actions 工作流 `Release Windows Installer`（推送 `v*` tag 或手动 `workflow_dispatch`）。产物位于 `dist/Vapk-Setup-<版本>-win64.exe`。

注意：仓库内 `desktop/installer/vapk.iss` 的默认 `AppVersion` 为当前 `2.0.9`；CI 发布工作流仍通过 `-DAppVersion` 注入实际版本，本地构建建议显式传入 `/DAppVersion=<版本>`。

## 当前限制

- metered/roaming 网络检测尚未接入 Windows 系统 API，默认按 false 处理（不会触发 REDUCE/PAUSE_PROBES）；
- Windows 热切换通过重启本地 Xray 进程完成，切换瞬间新连接会短暂等待；
- 诊断不包含 Xray access/error 日志（`xrayIncluded=false`）；Xray 日志可在设置中通过“查看 Xray 日志”单独查看。
