# 自定义直连域名与直连 DNS 设计

日期：2026-12-30

## 1. 背景

`INCIDENT_2026-12-30_mail_exchange_vpn_routing.md` 记录了自建域名 `mail.xiang1tech.com`（不在 `geosite:cn`、也不在 gfwlist）在 Android FakeDNS + `domainStrategy=AsIs` 下落入兜底代理规则的问题：

1. Android 默认 `fakeDnsEnabled=true`，`mail.xiang1tech.com` 不属于 `geosite:cn`，DNS 查询由 `fakedns` 返回 `198.18.x.x`；
2. 嗅探还原域名后，`geosite:cn` 不命中，`geoip:cn` 因 `AsIs` 不解析真实 IP，最终走 `MATCH -> 代理`；
3. 只增加直连路由规则仍不够：`freedom` 出站配置 `domainStrategy=UseIP`，解析该域名时仍会命中 `fakedns`，得到假 IP，可能形成回环/连接失败。

成熟方案（Mihomo `fake-ip-filter` + `direct-nameserver`、sing-box DNS 规则与 `domain_resolver`、Surge `always-real-ip`、Xray FakeDNS 黑名单）的共同点是：**显式直连域名必须同时绕过路由代理和 FakeDNS，并使用独立的直连 DNS 解析器**。

## 2. 目标

- 用户可在 Android / Windows 配置一组“直连域名/后缀”，命中后强制 `DIRECT`，不再受 gfwlist / `geosite:cn` / 兜底代理影响。
- 这些域名在 Android FakeDNS 下不返回 `198.18.0.0/15` 假 IP，而是通过直连 DNS 得到真实 IP。
- 支持自建/局域网 DNS：可配置直连域名使用的 DNS 服务器（默认 `223.5.5.5`，可填路由器 DNS 如 `192.168.1.1`）。
- 配置解析、规则编译、DNS 配置生成全部放在 `core`，Android 与 Windows 共用。
- 未配置直连域名时，生成的 Xray 配置与当前行为保持一致。

## 3. 非目标

- 不实现“未知域名按真实解析 IP 自动判定国内直连”。Xray 没有 sing-box 1.14 的 DNS `evaluate/match_response` 动作；Mihomo 同类需求也仍停留在 issue #3394 阶段，且需要额外本地 DNS 解析，存在 DNS 泄露与性能代价。
- 不改变 `domainStrategy=AsIs`，不启用 `IPIfNonMatch/IPOnDemand`（与 FakeDNS 冲突）。
- 不新增分应用代理/系统级局域网路由排除；本次只解决域名级直连与解析。

## 4. 核心配置模型

### 4.1 直连域名格式

新增 `core/rules/DirectDomainRules.kt`：

- 输入：字符串，按换行、逗号、分号、空白分隔，支持 `#` 行内注释。
- 规则：
  - `xiang1tech.com`、`.xiang1tech.com`、`*.xiang1tech.com`、`domain:xiang1tech.com` → Xray `domain:xiang1tech.com`（匹配自身及子域名）；
  - `full:mail.xiang1tech.com` 或 `=mail.xiang1tech.com` → Xray `full:mail.xiang1tech.com`（仅精确匹配）；
  - 统一转小写、去尾点、去重，最多保留 256 条；非法 token（含路径、协议、非域名通配等）忽略。
- 输出：
  - `parse(raw)` / `xrayEntries(raw)`：规范化后的 Xray 域名条目；
  - `sanitize(raw)`：规范化文本（每行一条，suffix 省略 `domain:` 前缀），用于持久化；
  - `formatInline(raw)`：逗号分隔展示文本，用于单行输入框；
  - `normalizeDnsServer(raw)`：校验 IPv4/IPv6 字面量；空白或非法值回退 `SharedDns.DOMESTIC_SERVER`（`223.5.5.5`）。

### 4.2 持久化字段

- Android `AppPreferences`：`directDomains: String = ""`、`directDnsServer: String = SharedDns.DOMESTIC_SERVER`，存入现有 `app_preferences` JSON。
- Windows `DesktopPrefs`：同名字段，存入 `settings.properties`。

### 4.3 UI

- Android `SettingsActivity` 高级选项：
  - “直连域名/后缀（多个用逗号分隔）”单行输入框；
  - “直连域名解析 DNS”输入框，默认 `223.5.5.5`，可填局域网 DNS。
  - 提示：支持后缀/`*.`/`full:`；保存后重新连接生效。
- Windows `Main` 设置页“分流规则”卡片：同上两个字段；连接到核心时如直连规则变化会自动重启本地核心应用新配置。

## 5. Xray 配置生成

### 5.1 路由规则

`RuleCompiler` 增加 `directDomains` 参数：

- `GFWLIST_GEOSITE`：`compileGenericRules()` 顺序变为：
  1. `geoip:private -> direct`
  2. 自定义直连域名（`domain:`/`full:` 列表）`-> direct`
  3. gfwlist 例外 `-> direct`
  4. gfwlist 普通规则 `-> proxy`
  5. `geosite:cn -> direct`
  6. `geoip:cn -> direct`
  7. 兜底 `MATCH -> proxy`
- `EDGETUNNEL_BUILTIN` / `CUSTOM`：在 provider 编译结果最前面插入自定义直连规则，保证用户显式直连优先于订阅规则与兜底。

### 5.2 DNS 服务器（FakeDNS 黑名单）

`XrayBuildRequest` / `DesktopXrayBuildRequest` 增加 `directDomains` 与 `directDnsServer`。

Android（`fakeDnsEnabled=true` 且存在自定义直连域名）在 DNS servers 中加入独立直连解析组：

```json
{
  "address": "<directDnsServer>",
  "port": 53,
  "domains": ["domain:xiang1tech.com", "full:mail.example.com"],
  "tag": "vapk-direct-dns"
}
```

- 放在 `fakedns` 之后、国内 DNS `223.5.5.5` 之前；
- 不设置 `expectIPs: ["geoip:cn"]`，否则解析到 `10.188.188.211` 等私网地址时会校验失败并回退到 `fakedns`；
- 路由增加 `inboundTag: ["vapk-direct-dns"] -> direct`，让 DNS 查询本身也直连；
- 未配置直连域名时不添加该 DNS 组和规则，保持原配置不变。
- `fakeDnsEnabled=false` 但配置了直连域名时，同样加入该 DNS 组与直连 DNS 路由，其余 DNS 服务器沿用 `dnsServers`。

Windows（无 FakeDNS）配置了直连域名时：

- DNS servers 第一项为 `<directDnsServer>`，带 `domains` 与 `tag=vapk-direct-dns`；其后保留原国内 DNS；
- 路由增加 `vapk-direct-dns -> direct`；
- 未配置直连域名时保持单 DNS 服务器配置不变。

### 5.3 为什么这样能解决事件

配置 `xiang1tech.com` 后：

1. 应用 DNS 查询命中 `vapk-direct-dns`（Xray DNS 会优先匹配带 `domains` 的服务器，`fakedns` 作为 fallback），返回真实 IP（公网 `183.207.7.62` 或局域网 DNS 返回的 `10.188.188.211`）；
2. 连接命中自定义直连路由规则（位于 gfwlist 代理之前），走 `direct`；
3. `freedom` 的 `UseIP` 解析仍优先命中 `vapk-direct-dns`，不会再次得到 `198.18.x.x`；
4. 即使域名解析到私网地址，`geoip:private` / 直连规则也能走直连。

## 6. 测试与验收

### 6.1 单测

- `DirectDomainRulesTest`：
  - 后缀、`*.`、`.`、`domain:`、`full:`、注释、逗号/空白混排、非法项、去重、大小写、DNS 字面量规范化。
- `RulesTest`：
  - generic 模式自定义直连规则位于 gfwlist 代理之前；
  - provider 模式自定义直连规则位于最前；
  - 空配置不改变既有规则数量。
- `XrayConfigBuilderTest`：
  - Android 配置含 `vapk-direct-dns` 组（address/domains/tag）及直连 DNS 路由；
  - 自定义规则位于 gfwlist 代理规则之前；
  - Windows 配置含直连 DNS 组与路由，未配置时保持单 DNS 服务器；
  - `XrayValidationTest`（设置 `VAPK_XRAY_BIN` 时）真实 Xray `run -test` 接受新配置。
- `AppRepositoryTest` / `DesktopStoreTest`：偏好字段往返与规范化。

### 6.2 真机/联调验收

1. 设置直连域名 `xiang1tech.com`，直连 DNS 保持 `223.5.5.5`（或填路由器 DNS）；
2. 重新连接 VPN，确认 `mail.xiang1tech.com` 解析结果不是 `198.18.x.x`；
3. 华为邮件 Exchange 校验通过，NAS 443 抓包源地址为手机局域网地址 `10.188.188.71`（不再出现 Cloudflare 出口地址）；
4. 未配置直连域名时行为与修改前一致；Windows 端本地代理规则同样生效。

## 7. 兼容性与回滚

- 两个新字段均有默认值：旧偏好文件解码后 `directDomains=""`、`directDnsServer="223.5.5.5"`，配置生成与旧版一致。
- 回滚只需移除自定义直连配置（清空输入），无需数据迁移。
- 诊断 `settings_changed` 仅记录字段名（`directDomains`/`directDnsServer`），不记录域名值，避免泄露内网域名。

## 8. 影响文件

- `core/src/main/kotlin/com/vapk/core/rules/DirectDomainRules.kt`（新增）
- `core/src/main/kotlin/com/vapk/core/rules/GfwList.kt`
- `core/src/main/kotlin/com/vapk/core/config/XrayConfigBuilder.kt`
- `app/src/main/java/com/vapk/tv/data/AppRepository.kt`
- `app/src/main/java/com/vapk/tv/service/VapkVpnService.kt`
- `app/src/main/java/com/vapk/tv/ui/SettingsActivity.kt`
- `desktop/src/main/kotlin/com/vapk/desktop/DesktopStore.kt`
- `desktop/src/main/kotlin/com/vapk/desktop/DesktopController.kt`
- `desktop/src/main/kotlin/com/vapk/desktop/Main.kt`
- 对应单测与 `docs/ARCHITECTURE.md`
