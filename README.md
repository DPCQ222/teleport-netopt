# Teleport NetOpt

Server-side teleport and network optimization mod for **Minecraft 1.20.1 / Forge 47.4.29 / Java 17**.  
Client installation is **not required** (zero custom packets, protocol untouched).

## Repository Layout

| Path | Description |
| :--- | :--- |
| `src/`, `build.gradle`, `gradle.properties` | **1.2.5-p4** baseline production source (tag: `v1.2.5-p4`) |
| `docs/1.2.5-p4/` | 1.2.5-p4 changelog, Bundle/cross-thread audit, and stability/performance benchmark report |
| `docs/design/` | **2.0.0 v2.2.1** Engineering Design Specification & DRR Mathematical Audit |
| `docs/design/history/` | Earlier design revisions (v1, v2, v2.1, v2.2) kept for review traceability |
| `tnp-bench/drr-model/` | Standalone pure Java 17 DRR reference model & invariant checker (`I1`–`I10`) |

## Key Documents (Start Here for Review)

1. [Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.1](docs/design/Teleport%20NetOpt%202.0.0%20Engineering%20Design%20Specification%20v2.2.1.md)
2. [Teleport NetOpt v2.2.1 DRR Mathematical Audit](docs/design/Teleport%20NetOpt%20v2.2.1%20DRR%20Mathematical%20Audit.md)
3. [DRR Reference Model README](tnp-bench/drr-model/README.md)
4. [1.2.5-p4 稳定性与性能基准报告](docs/1.2.5-p4/TNP-1.2.5-p4-稳定性与性能基准报告.md)

## Run the Standalone DRR Reference Model (JDK 17+)

```powershell
cd tnp-bench/drr-model
New-Item -ItemType Directory -Force -Path out | Out-Null
javac --release 17 -encoding UTF-8 -d out *.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.AdversarialCases
```

## Development Status & Branching Workflow

- **`main`**: Clean `1.2.5-p4` baseline + `v2.2.1` design docs + standalone DRR reference model.
- **Upcoming 2.0.0 Phase 1** (feature branch / PR): Pure Java `com.teleportnetopt.core` + L1 JUnit tests + `PlayerChunkQueue` microbenchmarks (`MB-1`–`MB-6`).
- **Upcoming 2.0.0 Phase 2** (feature branch / PR, gated by Forge 47.4.29 bytecode checks `V1`–`V8`, `V10`): Forge adapter, Mixin integration, dynamic `Deflater` compression levels, and L2–L4 verification.
