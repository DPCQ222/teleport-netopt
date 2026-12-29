# Teleport NetOpt

Server-side teleport and network optimization mod for **Minecraft 1.20.1 / Forge 47.4.29 / Java 17**.  
Client installation is **not required** (zero custom packets, protocol untouched).

## Repository Layout

| Path | Description |
| :--- | :--- |
| `src/`, `build.gradle`, `gradle.properties` | **1.2.5-p4** baseline production source (tag: `v1.2.5-p4`, untouched) |
| `docs/1.2.5-p4/` | 1.2.5-p4 changelog, Bundle/cross-thread audit, and stability/performance benchmark report |
| `docs/design/` | **2.0.0 v2.2.2** Engineering Design Specification & DRR Mathematical Audit |
| `docs/design/history/` | Earlier design revisions (v1, v2, v2.1, v2.2, v2.2.1) kept for review traceability |
| `tnp-bench/drr-model/` | Standalone pure Java 17 DRR reference model, async lifecycle tracker, fairness suite & differential comparator |

## Key Documents (Start Here for Review)

1. [Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.2](docs/design/Teleport%20NetOpt%202.0.0%20Engineering%20Design%20Specification%20v2.2.2.md)
2. [Teleport NetOpt v2.2.2 DRR Mathematical Audit](docs/design/Teleport%20NetOpt%20v2.2.2%20DRR%20Mathematical%20Audit.md)
3. [DRR Reference Model README](tnp-bench/drr-model/README.md)
4. [1.2.5-p4 稳定性与性能基准报告](docs/1.2.5-p4/TNP-1.2.5-p4-稳定性与性能基准报告.md)

## Run the Standalone DRR Reference Model (JDK 17+)

```powershell
cd tnp-bench/drr-model
New-Item -ItemType Directory -Force -Path out | Out-Null
javac --release 17 -encoding UTF-8 -Xlint:all -d out *.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.FixVerificationSuite
java -cp out drrmodel.FairnessSuite
java -cp out drrmodel.AdversarialCases
```

## Gate Verification Status

- **Gate 1** (`CaseA`, `CaseB`, `FIX-01..03`, `ADV-1..9`): **PASS** (verified on JDK `--release 17`)
- **Gate 2** (`FAIR-01..05` fairness & Jain index): **PASS** (verified on JDK `--release 17`)
- **Gate 3** (`FIX-04..08` async ChannelFuture / disconnect / Forget races): **PASS** (verified on JDK `--release 17`)
- **Gate 4** (Forge 47.4.29 bytecode `V1`–`V8`, `V10`, L2–L4 real-server benchmarks): **NOT RUN** (production source untouched until Gate 4 preconditions are verified)
