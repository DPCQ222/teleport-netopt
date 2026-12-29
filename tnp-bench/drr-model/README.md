# Teleport NetOpt 2.0.0 — DRR Reference Model & Verification Harness (v2.2.3)

Standalone pure-Java 17 verification harness for the v2.2.3 DRR scheduler, single-thread async ownership model, 2-phase dispatch reservation state machine, bounded memory lifecycle, fair active-player admission, long-horizon fairness (`FAIR-01..10`), and tick-by-tick Core-vs-Reference differential testing.

> **Scope notice**: This directory contains independent reference & verification assets — NOT Forge production source (`src/` remains untouched 1.2.5-p4). Concurrency tests (`CONC-01..10`) use Java `ExecutorService` to simulate concurrent EventLoop callbacks and do NOT represent real Netty I/O or Forge 47.4.29 verification (Gate 4 remains `NOT RUN`).

## Files

- `PlayerSessionKey.java` — Immutable `(UUID playerUuid, long connectionEpoch)` session identity.
- `TickBudgetLedger.java` — Shared per-tick budget ledger with 2-phase `BudgetReservation` (`reserve` / `release` / `finalize`).
- `AsyncDispatchTracker.java` — Single-thread state ownership + lock-free `ConcurrentLinkedQueue<AsyncEvent>` inbox + `assertMainThread()` + bounded FIFO history ring (`16,384`) + `onServerStop()`.
- `ReferenceScheduler.java` — Full v2.2.3 DRR scheduler with O(1) `LinkedHashSet<PlayerSessionKey>` rings, fair active-player admission (`admissionRrOrder`), 2-phase dispatch reservation, and fail-stop post-accept isolation.
- `InvariantChecker.java` — Bounded sliding-window I7 (`65,536`) + executable assertions for I1–I10 (I10a/b/c).
- `TickStateComparator.java` — Tick-by-tick differential comparator with 6-field `DifferentialMismatchException`.
- `CaseA.java` / `CaseB.java` — Deterministic Tier-1 & Tier-2 numerical walkthroughs.
- `FixVerificationSuite.java` — `FIX-01`..`FIX-08` (token-scoped Forget, I7 uniqueness, async settlement).
- `FairnessSuite.java` — `FAIR-01`..`FAIR-05` (preserved intact).
- `AdversarialCases.java` — `ADV-1`..`ADV-9` (12-player login, CPU scale, NET_PAUSED, queue index, 6-field mismatch).
- `ConcurrencyAsyncSuite.java` — `CONC-01`..`CONC-10` (real multi-threaded `ExecutorService` races + same-UUID reconnect + shutdown + thread-ownership guard).
- `TxFaultInjectionSuite.java` — `TX-01`..`TX-11` (all 11 transaction fault-injection scenarios asserting all 8 state dimensions).
- `BoundedMemoryAndAdmissionSuite.java` — `SOAK-1M` (1,000,004 task lifecycles) & `ADMIT-5000` (5,000 active players / 10,000 ticks fair admission).
- `ExtendedFairnessSuite.java` — `FAIR-06`..`FAIR-10` (10,000-tick dual Tier-2, random sizes, join/leave churn, mixed P0/P1/P2/Tier-2, 500-tick pause/recovery).
- `CoreReferenceDifferentialTest.java` — `DIFF-01`..`DIFF-04` (real tick-by-tick differential check between `core/` `FairChunkScheduler` and `ReferenceScheduler`).

## Quick Run (Java 17+)

```powershell
# 1. Build standalone pure Java 17 core/ module + run CoreSelfTest + CoreReferenceDifferentialTest
powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1

# 2. Run all 9 DRR reference suites (requires compiled core JAR on classpath for CoreReferenceDifferentialTest)
Set-Location tnp-bench\drr-model
foreach ($s in @(
  "drrmodel.CaseA",
  "drrmodel.CaseB",
  "drrmodel.FixVerificationSuite",
  "drrmodel.FairnessSuite",
  "drrmodel.AdversarialCases",
  "drrmodel.ConcurrencyAsyncSuite",
  "drrmodel.TxFaultInjectionSuite",
  "drrmodel.BoundedMemoryAndAdmissionSuite",
  "drrmodel.ExtendedFairnessSuite"
)) {
  java -cp out $s
}
```
