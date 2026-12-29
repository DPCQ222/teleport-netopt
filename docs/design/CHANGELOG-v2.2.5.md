# Changelog — Teleport NetOpt v2.2.5 (Core Hardening & Netty Integration Readiness)

**Baseline Commit**: `8cb890bf4b79190b11febc3c17ba7872068355ae` (v2.2.4)  
**Branch**: `feat/v2.2.5-core-hardening`  
**Production Code (`src/` 1.2.5-p4, root `build.gradle`, `settings.gradle`)**: **UNMODIFIED (0 lines changed)**.

---

## Added
- **Baseline & Audit Documentation**:
  - `docs/design/BASELINE-REPORT.md` & `docs/design/BASELINE-TEST-RESULTS.md` (Stage 1 clean baseline verification on `8cb890b`).
  - `docs/design/METRICS-SNAPSHOT-SEMANTICS.md` (P2 explicit field-by-field consistency contract separating `WEAKLY_CONSISTENT` vs `MAIN_THREAD_CONSISTENT` snapshots).
  - `docs/design/CORE-FAIRNESS-RESULTS-v2.2.5.md` (P3 direct Core fairness stress report across 100–5,000 players, 1,000–5,000 ticks, 5 fixed seeds, 10 operational scenarios).
  - `docs/design/NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md` (P4 real Netty `4.1.82.Final` `EmbeddedChannel` integration results).
  - `docs/audit/FORGE-47.4.29-READONLY-NETWORK-AUDIT.md` (P6 read-only `javap -p -c` bytecode audit of MC 1.20.1 / Forge network paths, explicitly documenting cached `47.2.0` vs target `47.4.29` delta).
  - `docs/design/FINAL-AUDIT-v2.2.5.md` (Stage 7 final engineering audit & `CONDITIONAL PASS` assessment).
- **New Core Verification Suites (`core/src/test/java/com/teleportnetopt/core/`)**:
  - `CoreTransactionSafetyTest.java` (`TOKEN-INVALID-01`..`07`: non-existent token, wrong session/epoch, wrong state, duplicate finalize, state preservation, post-error legitimate finalize, and mid-transition rollback fault injection).
  - `CoreMetricsSnapshotTest.java` (`METRICS-01`..`05`: cross-thread weak/lastPublished reads, concurrent publish/monitoring, shutdown snapshot semantics, record immutability, explicit weak-snapshot non-atomic skew).
  - `CoreFairnessStressTest.java` (direct `FairChunkScheduler` long-horizon stress suite: `CF-S1`..`S10` + `CF-SCALE` across N = 100 / 500 / 1000 / 3000 / 5000).
- **Separate Real Netty Adapter & Integration Test Module (`netty-adapter/`)**:
  - `netty-adapter/build.gradle` (declares `io.netty:*:4.1.82.Final`, strictly isolated from `core/`).
  - `netty-adapter/src/main/java/com/teleportnetopt/netty/NettyChunkTransportAdapter.java` (bridges `FairChunkScheduler.DispatchTransport` using public Netty APIs only; zero `unsafe().outboundBuffer()`).
  - `netty-adapter/src/test/java/com/teleportnetopt/netty/NettyEmbeddedChannelIntegrationTest.java` (`NETTY-01`..`06`: normal sync/deferred write, write failure, channel close, real `WriteBufferWaterMark` backpressure & recovery, duplicate/conflicting/stale/cancelled callbacks, and 50-round concurrent shutdown interleaving).
  - `netty-adapter/scripts/run-netty-tests.ps1`.

## Fixed & Changed
- **P1 Exception-Safe Token State Transitions (`AsyncDispatchTracker.java` in both `core/` and `tnp-bench/drr-model/`)**:
  - Fixed `finalizeReservedToInFlight`, `markCancelledForget`, `markDroppedQueue`, `markSkippedStale`, and `settleReservedOnPostAcceptFault` to perform `queuedRecords.get()` and validate ALL preconditions (non-null player/session, existence, expected state, `sessionKey` match, non-duplicate `IN_FLIGHT`) BEFORE mutating any state or removing from `queuedRecords`.
  - Added strong commit-or-rollback `try/catch` safety in `finalizeReservedToInFlight` restoring all 6 state fields on mid-transition runtime faults.
- **P2 Explicit Snapshot Consistency API (`AsyncDispatchTracker.java` in both `core/` and `tnp-bench/drr-model/`)**:
  - Added `SnapshotConsistency` (`WEAKLY_CONSISTENT`, `MAIN_THREAD_CONSISTENT`) and monotonic `publishEpoch` to `TrackerMetricsSnapshot`.
  - Added explicit `snapshotWeaklyConsistent()` (`snapshotMetrics()` retained as alias), `lastPublishedMainThreadSnapshot()`, and main-thread-enforced `snapshotMainThreadConsistent()`.
- **Core High-Throughput Entry Point (`core/.../FairChunkScheduler.java`)**:
  - Added `drainTickNoSnapshot(allPlayers, cpuScale)` sharing the exact scheduling core (`drainTickCore`) without allocating diagnostic `CoreTickSnapshot` objects per tick.
- **Version Label**:
  - Updated standalone Core prototype JAR label to `2.0.0-core-prototype-v2.2.5`.

## Explicitly Uncompleted / Blocked Items (Honest Disclosure)
- **P5 Formal JDK 17 Environment Build**: `BLOCKED` on local host (only JDK 21.0.12.1 LTS is installed; cached Gradle 8.1.1 fails on JDK 21 with `Unsupported class file major version 65`). Pure JDK `--release 17` compilation (`major version: 61`), JAR inspection, and all 111 checks passed, but formal JDK 17 Gradle execution remains required in a JDK 17 environment.
- **P6 Forge `47.4.29` Incremental Bytecode Verification**: Local offline cache only provides `forge-1.20.1-47.2.0_mapped_official_1.20.1.jar`; Forge patch delta between `47.2.0` and `47.4.29` remains to be diff-verified on the `47.4.29` artifact.
- **Gate 4 Production Integration / Mixin / Real Dedicated Server**: `NOT RUN` (strictly forbidden in this phase).
