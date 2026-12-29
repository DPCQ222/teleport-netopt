# Teleport NetOpt (Minecraft 1.20.1 / Forge 47.4.29)

Server-side chunk-burst pacing, fair multi-player DRR scheduling, and network optimization mod for Minecraft 1.20.1 (Forge 47.4.29, Java 17). Zero client installation required; vanilla protocol preserved.

## Current Repository Status (v2.2.5 Core Hardening & Netty Readiness — `CONDITIONAL PASS`)

| Area | Status | Notes |
|---|---|---|
| `src/` (Forge Production Mod) | **1.2.5-p4 Untouched** | Strictly unmodified (0 lines changed; no production Mixins) |
| `core/` (Pure Java 17 Core) | **PASS (Pure JDK `--release 17`, `major version 61`)** | Zero MC/Forge/Netty/fastutil/reflection deps; P1 exception-safe transitions (`TOKEN-INVALID-01..07`), P2 weak vs main-thread snapshot semantics (`METRICS-01..05`), P3 direct Core fairness stress (`CF-S1..S10` + `CF-SCALE` 100–5000 players) |
| `netty-adapter/` (Real Netty 4.1.82.Final Adapter) | **PASS (`NETTY-01..06`, 6/6)** | Strictly isolated from `core/`; uses public Netty APIs only (`EmbeddedChannel`, `ChannelFuture`, `WriteBufferWaterMark`); NOT full Forge server verification |
| `tnp-bench/drr-model/` (Reference + Diff) | **111/111 Total Checks PASS** | Includes `DIFF-01..10` + all 11 reference suites (0 regressions) |
| Formal JDK 17 Gradle Build (P5) | **BLOCKED (Local Host)** | Local host has JDK 21.0.12.1 only (no JDK 17 binary); requires JDK 17 / CI verification |
| Forge Read-Only Bytecode Audit (P6) | **CONDITIONAL (47.2.0 Verified)** | `javap -p -c` evidence from cached `1.20.1-47.2.0`; `47.4.29` delta verification pending |
| Gate 4 (Production Forge Integration) | **NOT RUN (Blocked)** | Production Mixins & pipeline takeover remain strictly prohibited |

## v2.2.5 Key Deliverables

- [FINAL-AUDIT-v2.2.5.md](docs/design/FINAL-AUDIT-v2.2.5.md)
- [CHANGELOG-v2.2.5.md](docs/design/CHANGELOG-v2.2.5.md)
- [BASELINE-REPORT.md](docs/design/BASELINE-REPORT.md) & [BASELINE-TEST-RESULTS.md](docs/design/BASELINE-TEST-RESULTS.md)
- [METRICS-SNAPSHOT-SEMANTICS.md](docs/design/METRICS-SNAPSHOT-SEMANTICS.md)
- [CORE-FAIRNESS-RESULTS-v2.2.5.md](docs/design/CORE-FAIRNESS-RESULTS-v2.2.5.md)
- [NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md](docs/design/NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md)
- [FORGE-47.4.29-READONLY-NETWORK-AUDIT.md](docs/audit/FORGE-47.4.29-READONLY-NETWORK-AUDIT.md)

## Quick Offline Verification Commands

```powershell
# 1. Pure Java Core standalone build + zero-dep check + self-tests + DIFF-01..10
powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1

# 2. Real Netty 4.1.82.Final EmbeddedChannel integration tests (NETTY-01..06)
powershell -ExecutionPolicy Bypass -File netty-adapter\scripts\run-netty-tests.ps1
```
