# Python 逻辑验证原型

本目录用于在写 APK 之前独立验证节点探测和评分逻辑，不依赖 Android 或系统代理。

## 文件

- `vless_ws_probe.py`：纯标准库实现 VLESS + WebSocket + TLS 握手和 HTTP 请求，测单个节点延迟/TTFB。
- `https_via_vless.py`：纯标准库实现 WebSocket 隧道上的 TLS 客户端（MemoryBIO），验证 HTTPS 下载吞吐。

## 已验证结论（2026-12-23）

1. VLESS + WebSocket + TLS 握手可以通过原始 socket 正常建立。
2. edgetunnel Worker 对 `speed.cloudflare.com` 和 `cp.cloudflare.com` 有本地 204 快捷响应：
   - 适合做延迟/连通性测试；
   - **不能**作为下载测速目标，因为返回体为空，会得到虚假速度。
3. 下载测速必须使用会返回真实字节的目标（例如 `https://www.gstatic.com/webp/gallery/4.jpg` 或 `firebase-firestore.js`）。
4. 当前本机到 Cloudflare Worker 的外部代理路径非常慢/波动大，因此延迟和下载速度的绝对值应在实际 TV 网络上验证，不能拿本机数值直接当 TV 结果。
5. APK 的默认测试参数已据此调整：
   - 延迟 URL：`http://cp.cloudflare.com/generate_204`
   - 下载 URL：`https://www.gstatic.com/webp/gallery/4.jpg`
   - 默认测速字节数：`257056`
   - 默认并发：`1`（首次运行逐个测，符合需求）
