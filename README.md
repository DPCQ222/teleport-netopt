# Teleport NetOpt (Minecraft 1.20.1 / Forge 47.4.29)

Server-side chunk-burst pacing, fair multi-player DRR scheduling, and network optimization mod for Minecraft 1.20.1 (Forge 47.4.29, Java 17). Zero client installation required; vanilla protocol preserved.

## Current Repository Status (v2.2.3 Engineering Audit)

| Area | Status | Notes |
|---|---|---|
| `src/` (Forge Production Mod) | **1.2.5-p4 Untouched** | Strictly unmodified during v2.2.3 design & Core prototype audit |
| `core/` (Pure Java 17 Core Prototype) | **Standalone Built & Verified** | Zero MC/Forge/Netty/fastutil/reflection deps; `CoreSelfTest` 4/4 PASS + `CoreReferenceDifferentialTest` 4/4 PASS |
| `tnp-bench/drr-model/` (DRR Reference Model) | **61/61 Executed Checks PASS** | Includes `CaseA/B`, `FIX-01..08`, `FAIR-01..10`, `ADV-1..9`, `CONC-01..10`, `TX-01..11`, `SOAK-1M`, `ADMIT-5000`, `DIFF-01..04` |
| Gate 4 (Real Netty & Forge 47.4.29 Integration) | **NOT RUN** | No Forge Mixins modified; `CONC-01..10` use simulated Java `ExecutorService`, NOT real Netty I/O |

## v2.2.3 Key Engineering Documents

- [Teleport NetOpt v2.2.3 Engineering Design Specification.md](docs/design/Teleport%20NetOpt%20v2.2.3%20Engineering%20Design%20Specification.md)
- [Teleport NetOpt v2.2.3 Engineering Audit Report.md](docs/design/Teleport%20NetOpt%20v2.2.3%20Engineering%20Audit%20Report.md)
- [TEST-RESULTS.md](docs/design/TEST-RESULTS.md)
- [FAIRNESS-RESULTS.md](docs/design/FAIRNESS-RESULTS.md)
- [CHANGELOG-v2.2.3.md](docs/design/CHANGELOG-v2.2.3.md)

## Quick Independent Core Build & Verification

```powershell
# Windows (Pure JDK 17+, offline, zero external dependencies)
powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1
```

```bash
# Linux / macOS (Pure JDK 17+, offline)
bash core/scripts/build-core.sh
```

> Standalone Gradle build (`core/build.gradle`) is also provided for JDK 17 runtime or Gradle 8.5+: `./gradlew -p core clean build --offline --no-daemon`.
