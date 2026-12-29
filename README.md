# Teleport NetOpt (Minecraft 1.20.1 / Forge 47.4.29)

Server-side chunk-burst pacing, fair multi-player DRR scheduling, and network optimization mod for Minecraft 1.20.1 (Forge 47.4.29, Java 17). Zero client installation required; vanilla protocol preserved.

## Current Repository Status (v2.2.4 Shutdown-Race, Read-Boundary & Differential Audit)

| Area | Status | Notes |
|---|---|---|
| `src/` (Forge Production Mod) | **1.2.5-p4 Untouched** | Strictly unmodified (0 lines changed vs baseline) |
| `core/` (Pure Java 17 Core Prototype) | **PASS (Standalone Built & Verified)** | Zero MC/Forge/Netty/fastutil/reflection deps; linearizable shutdown (`SHUTDOWN-RACE-01..05`) + strict read boundaries (`THREAD-READ-01..02`) + `CORE-01..04` |
| `tnp-bench/drr-model/` (DRR Reference + Diff + Stress) | **84/84 Executed Checks PASS** | Includes `DIFF-01..10` (up to 5,000-player full-snapshot diff), `SHUTDOWN-RACE-01..05`, `FAIR-01..14`, `CONC-01..10`, `TX-01..11`, `SOAK-1M`, `ADMIT-5000` |
| Gate 4 (Real Netty & Forge 47.4.29 Integration) | **NOT RUN (Blocked for Production)** | Concurrency tests use simulated Java `ExecutorService`, NOT real Netty I/O; no Forge Mixins modified |

## v2.2.4 Key Engineering Deliverables

- [Teleport NetOpt v2.2.4 Engineering Design Specification.md](docs/design/Teleport%20NetOpt%20v2.2.4%20Engineering%20Design%20Specification.md)
- [Teleport NetOpt v2.2.4 Engineering Audit Report.md](docs/design/Teleport%20NetOpt%20v2.2.4%20Engineering%20Audit%20Report.md)
- [TEST-RESULTS-v2.2.4.md](docs/design/TEST-RESULTS-v2.2.4.md)
- [FAIRNESS-RESULTS.md](docs/design/FAIRNESS-RESULTS.md)
- [FILE-MANIFEST-v2.2.4.md](docs/design/FILE-MANIFEST-v2.2.4.md)
- [SHA256SUMS-v2.2.4.txt](docs/design/SHA256SUMS-v2.2.4.txt)

## Quick Independent Core Build & Differential Verification

```powershell
# Windows (Pure JDK 17+, offline, zero external dependencies)
powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1
```

```bash
# Linux / macOS (Pure JDK 17+, offline)
bash core/scripts/build-core.sh
```

> Standalone Gradle build (`core/build.gradle`) is also provided for JDK 17 runtime or Gradle 8.5+: `./gradlew -p core clean build --offline --no-daemon`.
