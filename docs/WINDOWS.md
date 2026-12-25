# Vapk Windows 桌面版

Windows 版本用于替代原先的 Xray/Python 脚本（`update_best_nodes.py` / `xray_service.py` 等），与 Android 版共用同一个仓库和 `core` 核心逻辑。

## 功能

- Clash YAML 订阅管理（智能分流 / 使用订阅自带规则 / 全部走代理）；
- 首次添加订阅自动刷新；找到第一个可用节点即先连接，后台继续完整测速并热切换到更优节点；
- 后台定时刷新测速、节点评分/稳定性复测、手动锁定节点；
- 当前节点健康检查失败时按优选池顺序快速回退，并移出失败节点；
- 出口 IP/地区检测与节点 IP 属地显示（与 Android 共用 core 服务）；
- 本地 SOCKS5（默认 `127.0.0.1:12808`）与 HTTP（默认 `127.0.0.1:12809`）代理；
- **Windows 系统代理开关默认关闭**：平时可继续用 Chrome 代理插件指向本地端口，偶尔需要时再勾选开关；关闭软件或断开连接会自动恢复原代理设置；
- 关闭窗口默认最小化到托盘；
- 安装包内置 Temurin 17 JRE、Xray Windows x64 内核、geosite/geoip 与 gfwlist。

## 安装与使用

1. 运行 `Vapk-Setup-<版本>-win64.exe`（默认安装到 `%LOCALAPPDATA%\Programs\Vapk`，无需管理员权限）；
2. 可选勾选“创建桌面快捷方式”“开机自动启动（最小化到托盘）”；
3. 启动后在“订阅管理”添加订阅链接，默认“智能分流（推荐）”即可；
4. Chrome 代理插件/软件指向：
   - SOCKS5：`127.0.0.1:12808`
   - HTTP：`127.0.0.1:12809`
5. 仅当本机程序需要跟随系统代理时，在首页打开“设为 Windows 系统代理”。

数据目录：`%APPDATA%\Vapk`（配置、订阅缓存、日志与规则文件）。

## 本地构建

```bash
# 1. 构建桌面端 fat jar
gradle :desktop:fatJar

# 2. 准备 Windows 运行文件（需要 Python 3；未设置代理时需能访问 GitHub / jsDelivr）
bash scripts/fetch-xray-windows.sh

# 3. 组装安装包暂存目录（下载 Temurin 17 Windows x64 JRE）
bash scripts/build-windows-stage.sh

# 4. 在 Windows 上安装 Inno Setup 后编译安装包
ISCC.exe /DAppVersion=1.0.4 desktop\installer\vapk.iss
```

也可以直接触发 GitHub Actions 工作流 `Release Windows Installer`（推送 `v*` tag 或手动 `workflow_dispatch`）。产物位于 `dist/Vapk-Setup-<版本>-win64.exe`。
