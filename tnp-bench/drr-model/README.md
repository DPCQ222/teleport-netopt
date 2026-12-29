# Teleport NetOpt 2.0.0 — DRR Reference Model & Verification Harness (v2.2.4)

Standalone pure-Java 17 verification harness for the v2.2.4 DRR scheduler, linearizable lock-free shutdown protocol, strict read-thread boundaries, 2-phase dispatch reservation, bounded memory lifecycle, fair active-player admission, extended fairness (`FAIR-01..14`), and full tick-by-tick Core-vs-Reference differential testing (`DIFF-01..10`).

> **Scope notice**: Independent reference & verification assets — NOT Forge production source (`src/` remains untouched 1.2.5-p4). Concurrency & shutdown-race tests use Java `ExecutorService` to simulate EventLoop threads and do NOT represent real Netty I/O or Forge 47.4.29 verification (Gate 4 remains `NOT RUN`).

## Verification Suites (84 Executed Checks Total across `core/` + `tnp-bench/drr-model/`)

- `CoreSelfTest` + `CoreShutdownAndBoundaryTest` (in `core/src/test/`) — `CORE-01..04`, `SHUTDOWN-RACE-01..05`, `THREAD-READ-01..02`.
- `CoreReferenceDifferentialTest` — `DIFF-01..10` (Case A/B, mixed lifecycle, 6-field mismatch, 500t random, 5,000-player fair admission, Tier-2/normal, Forget/re-enqueue/DimSwitch, NET_PAUSED/CPU scale, async/reconnect).
- `ShutdownRaceAndBoundarySuite` — `REF-SHUTDOWN-RACE-01..05`, `REF-THREAD-READ`.
- `StressFairnessSuite` — `FAIR-11..14` (5-seed random, equal arrival heterogeneous sizes, 3,000t backlog trend, N=100..5000 admission sweep).
- `CaseA`, `CaseB`, `FixVerificationSuite` (`FIX-01..08`), `FairnessSuite` (`FAIR-01..05`), `AdversarialCases` (`ADV-1..9`), `ConcurrencyAsyncSuite` (`CONC-01..10`), `TxFaultInjectionSuite` (`TX-01..11`), `BoundedMemoryAndAdmissionSuite` (`SOAK-1M`, `ADMIT-5000`), `ExtendedFairnessSuite` (`FAIR-06..10`).

## Quick Run (Java 17+)

```powershell
# 1. Build standalone Core JAR + verify zero forbidden imports + CoreSelfTest + DIFF-01..10
powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1

# 2. Run all 11 DRR reference suites
$coreJar = "core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.4.jar"
foreach ($s in @(
  "drrmodel.CaseA",
  "drrmodel.CaseB",
  "drrmodel.FixVerificationSuite",
  "drrmodel.FairnessSuite",
  "drrmodel.AdversarialCases",
  "drrmodel.ConcurrencyAsyncSuite",
  "drrmodel.TxFaultInjectionSuite",
  "drrmodel.BoundedMemoryAndAdmissionSuite",
  "drrmodel.ExtendedFairnessSuite",
  "drrmodel.ShutdownRaceAndBoundarySuite",
  "drrmodel.StressFairnessSuite"
)) {
  java -cp "tnp-bench\drr-model\out;$coreJar" $s
}
```
