# Vapk

A proxy client for Android TV / Android phones (including the Zhuoyitong compatibility layer) and Windows desktop.

- Built on the **Xray** core; supports **Clash YAML** subscriptions (VLESS / Shadowsocks and common node types)
- Smart routing: `gfwlist + geosite/geoip`, provider rules from the subscription, or proxy-all modes
- Speed-first automatic node selection: low-disturbance background probing, two-stage speed tests, stability and hysteresis protection before hot switching
- Android and Windows share a pure Kotlin/JVM `core` module; platform layers are thin adapters

Current version: **1.0.46** (Android `versionCode 47`, Windows `1.0.46`)

[中文 README](README.md)

> **License note**: This project uses the [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE). It is a **source-available** MIT-based license (not an OSI-approved open source license) that excludes Anthropic, PBC and its affiliates/agents/systems from using the Work. See [License](#license).

## Table of Contents

- [Features](#features)
- [Download and Install](#download-and-install)
- [Quick Start](#quick-start)
- [Scheduling and Node Selection](#scheduling-and-node-selection)
- [Privacy and Security](#privacy-and-security)
- [Project Structure](#project-structure)
- [Build from Source](#build-from-source)
- [Documentation](#documentation)
- [Contributing](#contributing)
- [License](#license)
- [Disclaimer](#disclaimer)

## Features

### Proxy and Protocols

- Multiple subscriptions: add/edit/delete, enable/disable, switch active subscription; configure refresh count, routing mode, quota flag, daily test budget, User-Agent, download channel and more.
- Protocols: **VLESS** (WS/TLS, TCP/TLS, Reality, Vision) and **Shadowsocks**.
- Subscriptions are fetched directly over IPv4-only without using the system proxy. Rule assets (gfwlist / geosite / geoip) are validated and atomically replaced; failures keep the previous files and built-in fallback.

### Routing

- **Smart routing (default)**: `gfwlist` proxy + `geosite:cn` / `geoip:cn` / private networks direct + `MATCH` proxy.
- **Provider rules**: converts Clash rules (`DOMAIN` / `DOMAIN-SUFFIX` / `DOMAIN-KEYWORD` / `IP-CIDR` / `IP-CIDR6` / `GEOIP` / `GEOSITE` / `MATCH`).
- **Proxy all**: only essential local direct rules are kept.
- Android: native `VpnService` + TUN, FakeDNS + domestic direct DNS, UDP/443 blocked to force QUIC fallback to TCP.
- Windows: local SOCKS5 (`127.0.0.1:12808` by default) and HTTP (`127.0.0.1:12809` by default) proxy, optional system proxy switch (off by default).

### Automatic Node Selection and Stability

- **Speed-first scoring**: real download speed drives selection, with latency as gate and modifier; candidates keep multi-slot history aggregated into median, success rate and temporal stability.
- **Incremental scheduler**: in steady state only one non-active node is probed every 5 minutes (256KB ROUTINE, plus same-slot 1MiB CONFIRM when needed), without disturbing the active connection; an 8-node preferred pool is maintained with active first.
- **Hysteresis and protection**: candidates need confirmation and must pass score margin, speed ratio, temporal stability, dwell and cooldown gates before hot switching; deferred confirmed candidates are re-evaluated when eligible.
- **Fast cold start**: use cached nodes for the current network first; without cache, latency screening and small-sample probing connect the first usable node, then continue optimizing in the background.
- **Multi-network profiles**: local network fingerprints (interfaces/subnets/gateways, no DNS, no location/SSID) keep per-network pools, scores and scheduler state; a subscription-level node catalog is retained long-term.
- **Health checks and ordered fallback**: ordered fallback only after two consecutive health failures; post-switch validation rolls back on failure.
- **Optional Relative Top 8 scheduling** (off by default, can be enabled in preferences) and active auto-calibration. See [Relative Top 8 design](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md).

### Traffic and Environment Awareness

- Quota-limited subscriptions support a daily test budget, accounting actual bytes plus per-request overhead.
- Metered networks automatically reduce probe frequency; roaming networks pause routine probes.
- Network changes / offline / unvalidated states cancel in-flight probes and pause scheduling without writing to a default profile.

### Diagnostics

- Off by default: no directory, no events, no network upload.
- When enabled, writes redacted JSONL locally (4MiB segments, 20MiB total cap, 7-day retention). Subscription URLs, tokens, UUIDs, passwords, private keys, headers and SSIDs are never recorded.
- Supports an explicit 15-minute deep diagnostic window, redacted ZIP export, and one-click clearing.

## Download and Install

Installers are published on this repository's GitHub Releases: <https://github.com/ycnjckl/vapk/releases>

| Platform | Artifact | Notes |
| --- | --- | --- |
| Android TV / Phone | `Vapk-<version>-*.apk` | `minSdk 24` (Android 7.0+), includes `armeabi-v7a` and `arm64-v8a`; v1+v2+v3 signatures for compatibility with installers such as Zhuoyitong |
| Windows x64 | `Vapk-Setup-<version>-win64.exe` | Bundles Temurin 17 JRE, Xray core and rule assets; installs to `%LOCALAPPDATA%\Programs\Vapk` by default |

Release assets contain installers only, not source archives. Source code is this repository.

## Quick Start

### Android TV / Phone

1. Install the APK and open Vapk.
2. Add a Clash subscription URL in "Subscriptions" (the default smart routing mode works for most users).
3. Return to the home screen and tap "Connect". On first run without cache, Vapk fetches the subscription, screens nodes, connects a usable node, and keeps optimizing in the background.
4. Settings include auto-start, auto-connect, auto-select, node scores, exit region and scheduler status.

### Windows Desktop

1. Run `Vapk-Setup-<version>-win64.exe` (no administrator privileges required).
2. Add a subscription URL in "Subscriptions" and choose a routing mode.
3. Point applications/plugins that need a proxy to:
   - SOCKS5: `127.0.0.1:12808`
   - HTTP: `127.0.0.1:12809`
4. Enable "Set as Windows system proxy" on the home screen only if you want the system proxy to follow Vapk. Closing the window minimizes to tray by default.

## Scheduling and Node Selection

After connecting, the shared `SchedulerCoordinator` runs in the background:

1. **Fetch**: fetch one subscription batch at the refresh interval (default 60 minutes, minimum 30 minutes) and merge into the subscription-level `NodeCatalog`; failures back off at 1/5/15 minutes.
2. **Screen**: HTTP 204 latency screening filters obviously unreachable nodes; passing nodes enter the probe queue.
3. **Single-slot probing**: one non-active node per slot in steady state; ROUTINE 256KB, plus same-slot CONFIRM 1MiB when triggered.
4. **Decide and switch**: hot switch after aggregated samples pass stability checks; post-switch health validation rolls back on failure; the 8-node pool and quarantine recovery are enabled in the default path.
5. **Cold start**: Bootstrap when no usable cache exists, connecting quickly then entering WARMUP accelerated re-probing.

Detailed designs and defaults live in `core/src/main/kotlin/com/vapk/core/config/AppDefaults.kt` and these documents (Chinese):

- [Adaptive node scheduling design](docs/NODE_SCHEDULING_DESIGN.md)
- [Relative Top 8 scheduling design](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md)
- [Network profiles and node catalog](docs/NETWORK_PROFILE_DESIGN.md)
- [TV cold start and background scheduling](docs/TV_STARTUP_AND_STABILITY.md)

## Privacy and Security

- **No account, no telemetry, no ads**; no usage data is sent to the project authors or third parties.
- Subscriptions, nodes, scores, scheduler snapshots and diagnostics stay in local application data directories.
- Node geo lookup queries public IP lookup services directly; exit region detection queries through a temporary proxy; speed tests access the configured latency/download URLs.
- Diagnostics are off by default; when enabled they write redacted local JSONL and support export and clearing.
- See [Privacy notes](docs/PRIVACY.md) for data flows.

## Project Structure

```text
core/       Pure Kotlin/JVM shared core: subscription parsing/merging, node catalog and pool maintenance,
            scoring, shared probe, incremental scheduler, network profiles, rule compile/update,
            Xray config generation, diagnostics and redaction
app/        Android TV / phone client: VpnService + AndroidLibXrayLite + native View UI
desktop/    Windows desktop client: Swing UI + standalone Xray process + optional system proxy
docs/       Requirements, architecture, scheduling designs, platform docs, privacy and third-party notices
scripts/    Fetch/packaging scripts (Android AAR, Windows Xray/JRE, installer staging)
prototype/  Early Python validation prototypes
.github/    GitHub Actions build and release workflows
```

## Build from Source

Requirements: JDK 17, Gradle (the repository includes `./gradlew`, Gradle 8.14.1), Android SDK 35 (Android builds only), Python 3 (Windows resource download/extract scripts only).

```bash
# 1. Fetch the Android prebuilt dependency (app/libs/libv2ray.aar, not tracked by git)
bash scripts/fetch-libv2ray.sh

# 2. Core unit tests only (no Android SDK required)
./gradlew :core:test

# 3. Desktop tests, compile and fat jar
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar

# 4. Android unit tests and debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Windows installer build, data directories and troubleshooting flags are documented in [Windows](docs/WINDOWS.md) and [Development guide](docs/DEVELOPMENT.md) (Chinese).

## Documentation

- [Development guide](docs/DEVELOPMENT.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Requirements and current scope](docs/REQUIREMENTS.md)
- [Adaptive node scheduling design](docs/NODE_SCHEDULING_DESIGN.md)
- [Relative Top 8 scheduling design](docs/RELATIVE_TOP8_SCHEDULING_DESIGN.md)
- [Network profiles and node catalog](docs/NETWORK_PROFILE_DESIGN.md)
- [TV cold start and background scheduling](docs/TV_STARTUP_AND_STABILITY.md)
- [Windows desktop notes](docs/WINDOWS.md)
- [Privacy notes](docs/PRIVACY.md)
- [Third-party components](docs/THIRD_PARTY.md)
- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md)

## Contributing

Issues and pull requests are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first; before submitting, run at least:

```bash
./gradlew :core:test
./gradlew :desktop:test :desktop:compileKotlin :desktop:fatJar
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

## License

- Project source code is licensed under the **[MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)** (`LicenseRef-MITNC-1.0`).
- It is a **source-available** MIT-based license, not an OSI-approved open source license: everyone except Excluded Parties (Anthropic, PBC and its affiliates, agents and systems) may use, modify, distribute, sell and sublicense the Work, provided derivative distributions retain the same Anthropic exclusion.
- Third-party components keep their own licenses: AndroidLibXrayLite (LGPL-3.0), Xray-core (MPL-2.0), SnakeYAML (Apache-2.0), OkHttp/gRPC (Apache-2.0), Temurin (GPLv2 with Classpath Exception), etc. See [NOTICE.md](NOTICE.md) and [docs/THIRD_PARTY.md](docs/THIRD_PARTY.md).

## Disclaimer

This project is for learning, research and personal lawful use only. Comply with the laws and regulations of your jurisdiction and with service terms; do not use it for any unlawful purpose. The software is provided "AS IS" without warranty of any kind, and you use it at your own risk.
