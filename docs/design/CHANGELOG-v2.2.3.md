# Changelog — Teleport NetOpt 2.0.0 Design & Reference Model v2.2.3

**Baseline Commit**: `ccb269c57e3ee48f9c6b248880cf528f77e07dd6` (v2.2.2 / PR #1)  
**Prior Baseline**: `927a1e1fb72d881033fb6caf34a201acb4c0ce0c` (v2.2.1)  
**Scope**: Surgical P0/P1 fixes in DRR reference model, standalone pure Java 17 `core/` module prototype, concurrency/fault-injection/soak/fairness/differential test suites, and v2.2.3 engineering documentation.  
**Production Code (`src/`)**: **UNMODIFIED** (still 1.2.5-p4; zero Forge Mixins or Netty production edits).

---

## Added
- **Session Identity (`PlayerSessionKey`)**:
  - Added immutable `(UUID playerUuid, long connectionEpoch)` identity in `tnp-bench/drr-model/PlayerSessionKey.java` and `core/src/main/java/com/teleportnetopt/core/PlayerSessionKey.java`.
- **Standalone Pure Java 17 Core Module (`core/`)**:
  - Added independent `core/settings.gradle` and `core/build.gradle` (zero external dependencies, `--release 17 -Xlint:all -Werror`, `verifyZeroForbiddenDependencies` task).
  - Added pure JDK 17 offline build & verification scripts: `core/scripts/build-core.ps1` and `core/scripts/build-core.sh`.
  - Added 6 pure Java 17 Core classes under `core/src/main/java/com/teleportnetopt/core/`: `PlayerSessionKey`, `TickBudgetLedger`, `AsyncDispatchTracker`, `PlayerChunkQueue`, `CoreTickSnapshot`, `FairChunkScheduler`.
  - Added zero-dependency `core/src/test/java/com/teleportnetopt/core/CoreSelfTest.java` (`CORE-01`..`CORE-04`).
- **New Verification Suites (`tnp-bench/drr-model/`)**:
  - `ConcurrencyAsyncSuite.java`: 10 real multi-threaded `ExecutorService` concurrency & reconnect tests (`CONC-01`..`CONC-10`).
  - `TxFaultInjectionSuite.java`: 11 two-phase reservation & fault-injection tests (`TX-01`..`TX-11`) asserting all 8 mandatory state dimensions.
  - `BoundedMemoryAndAdmissionSuite.java`: `SOAK-1M` (1,000,004 task lifecycles) and `ADMIT-5000` (5,000 active players + 500 joins / -500 leaves / pause-resume across 10,000 ticks).
  - `ExtendedFairnessSuite.java`: `FAIR-06`..`FAIR-10` long-term, stochastic, mixed-priority, and 500-tick pause/recovery suites.
  - `CoreReferenceDifferentialTest.java`: real tick-by-tick differential testing (`DIFF-01`..`DIFF-04`) comparing `com.teleportnetopt.core.FairChunkScheduler` against `drrmodel.ReferenceScheduler`.
- **v2.2.3 Documentation (`docs/design/`)**:
  - `Teleport NetOpt v2.2.3 Engineering Design Specification.md`
  - `Teleport NetOpt v2.2.3 Engineering Audit Report.md`
  - `TEST-RESULTS.md`
  - `FAIRNESS-RESULTS.md`
  - `CHANGELOG-v2.2.3.md`

## Changed
- **P0-01 (`AsyncDispatchTracker`)**:
  - Replaced direct cross-thread mutation with single-thread state ownership + lock-free `ConcurrentLinkedQueue<AsyncEvent>` inbox (`postFutureSuccess`/`postFutureFailure` -> main-thread `drainAsyncEvents`).
  - Added `assertMainThread()` enforcement on all mutable tracker methods.
  - Added `onServerStop()` graceful shutdown settlement & late event rejection counter (`droppedEventsAfterStop`).
  - Replaced unbounded `records` map with active-only `queuedRecords` / `inFlightRecords` + O(1) `inFlightBytesBySession` + bounded FIFO diagnostic `historyRing` (default `16,384`).
- **P0-02 (`TickBudgetLedger`, `ReferenceScheduler`)**:
  - Upgraded `TickBudgetLedger` to explicit 2-phase `BudgetReservation` (`reserveNormalOrTier1`, `reserveTier2`, `releaseReservation`, `finalizeReservation`, `hasActiveReservation`).
  - Upgraded `ReferenceScheduler.attemptDispatch()` to full `QUEUED -> PREPARED -> VALIDATED -> RESERVED -> DISPATCHING -> CHANNEL_ACCEPTED -> COMMITTED` (or `RELEASE_RESERVATION`) plus fail-stop post-accept isolation (`enterFailStopIsolation`).
- **P1 Fair Active-Player Admission (`ReferenceScheduler`)**:
  - Switched RR rings to O(1) `LinkedHashSet<PlayerSessionKey>` and added independent `admissionRrOrder` rotation so excluded players rotate to head next tick when `eligibleCount > maxActivePlayersPerTick`.
  - Separated admission metrics (`eligibleTicks`, `admittedTicks`, `maxUnadmittedTicks`, `admissionOverloadTicks`) from dispatch metrics.
- **P1 Bounded Invariant Checker (`InvariantChecker`)**:
  - Switched I7 token tracking to a bounded sliding window (default `65,536`) to support million-task soak runs while checking `!ledger.hasActiveReservation()` at every tick end.
- **P1 Differential Comparator (`TickStateComparator`)**:
  - Expanded `PlayerTickSnapshot` to include `PlayerSessionKey`, `queueTokenOrder`, `committedTokensThisTick`, and `inFlightTokenStates`.
  - Upgraded `DifferentialMismatchException` to emit all 6 required diagnostic fields (`firstMismatchTick`, `mismatchField`, `referenceExpected`, `coreActual`, `tickInputEvents`, `previousTickSnapshot`).
- **Docs Archive**:
  - Archived v2.2.2 spec & math audit under `docs/design/history/`.

## Preserved / Untouched
- Retained `FAIR-01`..`FAIR-05` and `FIX-01`..`FIX-08` assertions completely intact without weakening any threshold.
- Preserved `src/` (1.2.5-p4 Forge production code), `build.gradle`, and `settings.gradle` 100% untouched.
- Explicitly retained `NOT RUN` status for real Netty I/O, Forge 47.4.29 Mixin/bytecode checks (`V1`..`V8`, `V10`), `PlayerChunkQueue` microbenchmarks (`MB-1`..`MB-6`), and Gate 4 server soak (`S1`..`S10`).
