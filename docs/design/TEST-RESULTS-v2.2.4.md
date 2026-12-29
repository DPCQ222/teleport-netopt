# Teleport NetOpt v2.2.4 — Complete Test & Build Execution Log

> **执行日期**：2026-12-29  
> **基线 Commit**：`34fe1143eb542d646059735921a85a00d2849225`  
> **JDK 版本**：`java version "21.0.12.1" 2026-08-18 LTS`（编译目标 `--release 17 -encoding UTF-8 -Xlint:all -Werror`，0 warnings）  
> **总计已执行检查**：**84 项（84 PASS / 0 FAIL）**

## 1. 测试执行与未执行汇总表

| 套件 / 类别 | 用例数 | PASS | FAIL | NOT RUN / BLOCKED | 说明 |
|---|---:|---:|---:|---:|---|
| `core/` 零禁令依赖扫描 | 1 | 1 | 0 | 0 | 8 个 Java 文件 0 违规 |
| `com.teleportnetopt.core.CoreSelfTest` (`CORE-01..04`) | 4 | 4 | 0 | 0 | 独立 Core JAR 自测 |
| `com.teleportnetopt.core.CoreShutdownAndBoundaryTest` | 7 | 7 | 0 | 0 | `SHUTDOWN-RACE-01..05` + `THREAD-READ-01..02`（模拟并发，非真实 Netty） |
| `drrmodel.CoreReferenceDifferentialTest` (`DIFF-01..10`) | 10 | 10 | 0 | 0 | 1,235 个完整对照 tick 零差异（含 5,000 人准入全快照） |
| `drrmodel.CaseA` & `drrmodel.CaseB` | 2 | 2 | 0 | 0 | 数值验证 I1–I10 |
| `drrmodel.FixVerificationSuite` (`FIX-01..08`) | 8 | 8 | 0 | 0 | 原有修复套件零回归 |
| `drrmodel.FairnessSuite` (`FAIR-01..05`) | 5 | 5 | 0 | 0 | 原有公平套件零回归 |
| `drrmodel.AdversarialCases` (`ADV-1..9`) | 9 | 9 | 0 | 0 | 边界与对抗套件零回归 |
| `drrmodel.ConcurrencyAsyncSuite` (`CONC-01..10`) | 10 | 10 | 0 | 0 | Java `ExecutorService` 模拟并发（非真实 Netty） |
| `drrmodel.TxFaultInjectionSuite` (`TX-01..11`) | 11 | 11 | 0 | 0 | 2-Phase 事务与 8 维断言 |
| `drrmodel.BoundedMemoryAndAdmissionSuite` (`SOAK-1M`, `ADMIT-5000`) | 2 | 2 | 0 | 0 | 1,000,004 生命周期 + 5,000 玩家 10,000 tick |
| `drrmodel.ExtendedFairnessSuite` (`FAIR-06..10`) | 5 | 5 | 0 | 0 | 长周期/随机/混合/长暂停公平性 |
| `drrmodel.ShutdownRaceAndBoundarySuite` | 6 | 6 | 0 | 0 | Reference 端停服竞态与 16 getter 线程边界 |
| `drrmodel.StressFairnessSuite` (`FAIR-11..14`) | 4 | 4 | 0 | 0 | 5 种子、异构尺寸、3,000t 积压、N=100..5000 准入扫描 |
| **已执行纯 Java 合计** | **84** | **84** | **0** | **0** | **100% PASS** |
| `gradle -p core clean build --offline`（本机 Gradle 8.1.1） | 1 | 0 | 0 | **1 (BLOCKED)** | 本机 JDK 21 (major 65) 与缓存 Gradle 8.1.1 (≤JDK 20) 不兼容；需 JDK 17 或 Gradle 8.5+ |
| 真实 Netty `EventLoop` / `ChannelFuture` / `EmbeddedChannel` | — | 0 | 0 | **NOT RUN** | 本阶段严禁接入真实 Netty 生产管线 |
| `PlayerChunkQueue` 微基准 (`MB-1..MB-6`) | 6 | 0 | 0 | **6 (NOT RUN)** | 待微基准阶段执行 |
| Forge 47.4.29 字节码核对 (`V1..V8, V10`) 与实机压测 (`S1..S10`) | — | 0 | 0 | **NOT RUN** | Gate 4 未执行；`src/` 0 修改 |

## 2. 完整实机执行日志（Verbatim Output）

``text
=== Teleport NetOpt Core Standalone Java 17 Build ===
Core Dir : C:\Users\Ricardo\.gemini\antigravity\scratch\teleport-netopt\core
java version "21.0.12.1" 2026-08-18 LTS
Java(TM) SE Runtime Environment (build 21.0.12.1+1-LTS-4)
Java HotSpot(TM) 64-Bit Server VM (build 21.0.12.1+1-LTS-4, mixed mode, sharing)

[1/5] Checking zero forbidden dependencies in core/src/ ...
[PASS] verifyZeroForbiddenDependencies: 0 violations across 8 Java files.

[2/5] Compiling core/src/main/java with --release 17 -Xlint:all -Werror ...
[PASS] Compiled 6 main source files (0 warnings, Java 17 bytecode).

[3/5] Packaging C:\Users\Ricardo\.gemini\antigravity\scratch\teleport-netopt\core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.4.jar ...
[PASS] Built standalone JAR: teleport-netopt-core-2.0.0-core-prototype-v2.2.4.jar (45453 bytes).

[4/5] Compiling & running CoreSelfTest ...
=== Teleport NetOpt Core (Java 17 Standalone) Self-Test ===
[PASS] CORE-01: PlayerSessionKey (UUID, connectionEpoch) reconnect isolation
[PASS] CORE-02: Token-scoped Forget -> Re-enqueue -> Dispatch
[PASS] CORE-03: 2-phase reservation rollback on CHANNEL_UNWRITABLE
[PASS] CORE-04: Tier-2 global & personal debt accounting
CORE SELF-TEST: ALL 4 TESTS PASSED.
=== Core P1-01 Shutdown Race & P1-03 Thread-Boundary Suite ===
[PASS] SHUTDOWN-RACE-01: Paused producer waited out by quiescence barrier; tok1 settled SUCCEEDED, tok2 SHUTDOWN, inbox=0
[PASS] SHUTDOWN-RACE-02: 4 concurrent threads vs stop: accepted=0 settledOnStop=64 rejected=64 inbox=0
[PASS] SHUTDOWN-RACE-03: 20,000 concurrent post-stop events rejected (accepted=0, inbox=0)
[PASS] SHUTDOWN-RACE-04: All 30 pre-stop accepted events (20 ok, 10 fail) settled cleanly with 0 loss
[PASS] SHUTDOWN-RACE-05: 200 rounds x 8 threads stress passed: accepted=44, rejected=12756, settledOnStop=6359, inbox=0 always
[PASS] THREAD-READ-01: All 14/14 non-atomic getters rejected off main thread
[PASS] THREAD-READ-02: Cross-thread monitoring safely observed immutable TrackerMetricsSnapshot transitions
CORE SHUTDOWN & BOUNDARY SUITE: ALL 7 TESTS PASSED.

[5/5] Compiling & running CoreReferenceDifferentialTest (Core vs DRR Reference) ...
=== Teleport NetOpt v2.2.4 Core vs Reference Tick-by-Tick Differential Suite (DIFF-01..DIFF-10) ===
[PASS] DIFF-01: Core vs Reference 100% identical across 5 ticks of Case A
[PASS] DIFF-02: Core vs Reference 100% identical across 10 ticks of Case B
[PASS] DIFF-03: Core vs Reference 100% identical across 10 ticks of mixed lifecycle events
[PASS] DIFF-04: Intentional divergence emitted all 6 diagnostic fields (tick=2, field=bytesConsumed)
[PASS] DIFF-05: 500 ticks random arrivals/sizes (seed=22405, commits=3746) 100% tick-by-tick identical
[PASS] DIFF-06: 5,000-player fair admission + join(200)/leave(200) 100% identical across all 40 full-snapshot ticks (seed=22406)
[PASS] DIFF-07: 200 ticks Tier-2 + Normal competition (tier2Ticks=53, seed=22407) 100% identical
[PASS] DIFF-08: 150 ticks Forget(97)/Re-enqueue/DimSwitch(75) 100% identical (seed=22408)
[PASS] DIFF-09: 150 ticks NET_PAUSED/THROTTLED + continuous CPU scale changes 100% identical (seed=22409)
[PASS] DIFF-10: 150 ticks async ok(682)/fail(212)/dups(443)/reconnects(12) 100% identical (seed=22410)
ALL 10 CORE-VS-REFERENCE DIFFERENTIAL TESTS PASSED.

=== CORE STANDALONE BUILD + DIFFERENTIAL VERIFICATION: SUCCESS ===

==================== RUN drrmodel.CaseA ====================
=== CASE A: 4 Players (A,B,C 600KiB Tier-1 + D 40KiB Normal) ===
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=960KiB(10c) [T2=0 P0=0 P1=0 P2=10 WC=0] | left=576KiB(86c) | adm=4/4 async=0
    events : A:P2:TIER1(600KiB), D:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=216KiB cDef=23 q=40 inFl=600KiB] | B[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=24 q=41 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=24 q=41 inFl=0KiB] | D[state=HEALTHY qB=384KiB def=24KiB debt=0KiB cDef=15 q=51 inFl=360KiB]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1320KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=216KiB(77c) | adm=4/4 async=0
    events : B:P2:TIER1(600KiB), A:P2:NORMAL(40KiB)x4, B:P2:NORMAL(40KiB)x4, D:P2:NORMAL(40KiB)x10
    players: A[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36 inFl=160KiB] | B[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36 inFl=760KiB] | C[state=HEALTHY qB=384KiB def=768KiB debt=0KiB cDef=48 q=41 inFl=0KiB] | D[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=41 inFl=400KiB]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(24c) [T2=0 P0=0 P1=0 P2=24 WC=0] | left=16KiB(72c) | adm=4/4 async=0
    events : C:P2:TIER1(600KiB), C:P2:NORMAL(40KiB)x4, A:P2:NORMAL(40KiB)x7, B:P2:NORMAL(40KiB)x6, D:P2:NORMAL(40KiB)x6
    players: A[state=HEALTHY qB=384KiB def=112KiB debt=0KiB cDef=41 q=29 inFl=280KiB] | B[state=HEALTHY qB=384KiB def=152KiB debt=0KiB cDef=42 q=30 inFl=240KiB] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36 inFl=760KiB] | D[state=HEALTHY qB=384KiB def=152KiB debt=0KiB cDef=42 q=35 inFl=240KiB]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=0 P1=0 P2=38 WC=0] | left=16KiB(58c) | adm=4/4 async=0
    events : C:P2:NORMAL(40KiB)x9, B:P2:NORMAL(40KiB)x10, D:P2:NORMAL(40KiB)x10, A:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=39 q=20 inFl=360KiB] | B[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=38 q=20 inFl=400KiB] | C[state=HEALTHY qB=384KiB def=32KiB debt=0KiB cDef=39 q=27 inFl=360KiB] | D[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=38 q=25 inFl=400KiB]
T5 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=0 P1=0 P2=38 WC=0] | left=16KiB(58c) | adm=4/4 async=0
    events : C:P2:NORMAL(40KiB)x10, A:P2:NORMAL(40KiB)x10, B:P2:NORMAL(40KiB)x9, D:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=120KiB debt=0KiB cDef=38 q=10 inFl=400KiB] | B[state=HEALTHY qB=384KiB def=160KiB debt=0KiB cDef=39 q=11 inFl=360KiB] | C[state=HEALTHY qB=384KiB def=16KiB debt=0KiB cDef=38 q=17 inFl=400KiB] | D[state=HEALTHY qB=384KiB def=160KiB debt=0KiB cDef=39 q=16 inFl=360KiB]
CASE A SUMMARY: cumSent=6840 KiB <= cumBG(7680 KiB) + D_T(0 KiB) = 7680 KiB | committedTokens=129 | inFlightAfterSettle=0 | ALL INVARIANTS I1-I10 PASS

==================== RUN drrmodel.CaseB ====================
=== CASE B: 3 Players (A,B 2x 1800KiB Tier-2 + C 40KiB Normal) ===
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | adm=3/3 async=0
    events : A:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1416KiB cDef=31 q=40 inFl=1800KiB] | B[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=32 q=41 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=32 q=120 inFl=0KiB]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | adm=3/3 async=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1032KiB cDef=48 q=40 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=768KiB debt=0KiB cDef=48 q=41 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=101 inFl=760KiB]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | adm=3/3 async=0
    events : B:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=648KiB cDef=48 q=40 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=0KiB debt=1032KiB cDef=47 q=40 inFl=1800KiB] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=101 inFl=0KiB]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | adm=3/3 async=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=264KiB cDef=48 q=40 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=0KiB debt=648KiB cDef=48 q=40 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=82 inFl=760KiB]
T5 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | adm=3/3 async=0
    events : A:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1680KiB cDef=47 q=39 inFl=1800KiB] | B[state=HEALTHY qB=384KiB def=0KiB debt=264KiB cDef=48 q=40 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=82 inFl=0KiB]
T6 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | adm=3/3 async=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1296KiB cDef=48 q=39 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=120KiB debt=0KiB cDef=48 q=40 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=63 inFl=760KiB]
T7 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | adm=3/3 async=0
    events : B:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=912KiB cDef=48 q=39 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=0KiB debt=1296KiB cDef=47 q=39 inFl=1800KiB] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=63 inFl=0KiB]
T8 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | adm=3/3 async=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=528KiB cDef=48 q=39 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=0KiB debt=912KiB cDef=48 q=39 inFl=0KiB] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=44 inFl=760KiB]
CASE B SUMMARY: cumSent=10240 KiB <= cumBG(12288 KiB) + D_T(0 KiB) = 12288 KiB | committedTokens=80 | inFlightAfterSettle=0 | ALL INVARIANTS I1-I10 PASS

==================== RUN drrmodel.FixVerificationSuite ====================
PASS: FIX-01 (Forget -> Re-enqueue -> Dispatch succeeds with fresh token=2)
PASS: FIX-02 (Duplicate commit of dispatchToken=1 rejected by I7/I10b)
PASS: FIX-03 (Reload at same coordinate (2,3) committed with new token=2)
PASS: FIX-04 (Simulated async success event drained on main thread once; inFlight=0)
PASS: FIX-05 (Simulated async failure: no re-enqueue, no rollback, no double charge)
PASS: FIX-06 (Duplicate/conflicting callbacks idempotently ignored)
PASS: FIX-07 (Player disconnect racing with late callbacks stayed consistent)
PASS: FIX-08 (Forget vs in-flight + re-enqueue + late callback never harmed new task)

=== ALL 8 MANDATORY FIX TESTS (FIX-01 .. FIX-08) PASSED ===

==================== RUN drrmodel.FairnessSuite ====================

=== FAIR-01: Dual Players Sustained Tier-2 Competition (100 ticks, 1800 KiB each) ===
  [FAIR-01 Fairness Report] JFI(all)=0.9995 | JFI(primaryGroup)=0.9995 | Starvation=NO
  Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
  T2_A       HEALTHY         39600       22        4        384       1800
  T2_B       HEALTHY         37800       21        4        768       1416
PASS: FAIR-01 (Alternating Tier-2 service, JFI=0.9995, bounded wait)

=== FAIR-02: Sustained Tier-2 Arrivals vs Normal Players (100 ticks) ===
  [FAIR-02 Fairness Report] JFI(all)=0.9949 | JFI(primaryGroup)=1.0000 | Starvation=NO
  Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
  T2_A       HEALTHY         39600       22        4        384       1800
  T2_B       HEALTHY         37800       21        4        768       1416
  Norm_1     HEALTHY         33680      842        1        768          0
  Norm_2     HEALTHY         33640      841        1        768          0
PASS: FAIR-02 (Normal traffic never starved; maxWait<=2 ticks, normal JFI=1.0000)

=== FAIR-03: 10 Normal Players + 2 Tier-2 Players (100 ticks) ===
  [FAIR-03 (All 12) Fairness Report] JFI(all)=0.9983 | JFI(primaryGroup)=1.0000 | Starvation=NO
  Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
  N0         HEALTHY         12520      313        1        520          0
  N1         HEALTHY         12520      313        1        544          0
  N2         HEALTHY         12520      313        1        552          0
  N3         HEALTHY         12480      312        1        552          0
  N4         HEALTHY         12480      312        1        552          0
  N5         HEALTHY         12480      312        1        552          0
  N6         HEALTHY         12480      312        1        552          0
  N7         HEALTHY         12480      312        1        552          0
  N8         HEALTHY         12480      312        1        552          0
  N9         HEALTHY         12480      312        1        552          0
  T2_0       HEALTHY         14400        8       13        128       1728
  T2_1       HEALTHY         12600        7       13        384       1464
PASS: FAIR-03 (Normal JFI=1.0000, All-12 JFI=0.9983, zero starvation)

=== FAIR-04: Dynamic Player Join, Leave & Pause (80 ticks) ===
  [FAIR-04 Fairness Report] JFI(all)=0.8934 | JFI(primaryGroup)=1.0000 | Starvation=NO
  Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
  Steady_0   HEALTHY         20000      500        0        481          0
  Steady_1   HEALTHY         19400      485        0        465          0
  Steady_2   HEALTHY         20000      500        0        481          0
  Steady_3   HEALTHY         20000      500        0        505          0
  Dyn_10     HEALTHY         10080      252        0        380          0
  Dyn_20     HEALTHY          7040      176        0        361          0
  Dyn_30     HEALTHY         12000      300        0        457          0
  Dyn_40     HEALTHY         10480      262        0        440          0
PASS: FAIR-04 (Stable RR rings preserved JFI=1.0000 across dynamic joins/leaves/pauses)

=== FAIR-05: HEALTHY vs THROTTLED Mixed Competition (100 ticks, 2:1 Weight Spec) ===
  [FAIR-05 Fairness Report] JFI(all)=0.9041 | JFI(primaryGroup)=1.0000 | Starvation=NO
  Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
  H0         HEALTHY         25160      629        0        672          0
  TH0        THROTTLED       12800      320        0        160          0
  H1         HEALTHY         25160      629        0        672          0
  TH1        THROTTLED       12800      320        0        160          0
  H2         HEALTHY         25160      629        0        696          0
  TH2        THROTTLED       12800      320        0        160          0
  H3         HEALTHY         25160      629        0        696          0
  TH3        THROTTLED       12800      320        0        160          0
    State Allocation: avgHealthy=25160.0 KiB | avgThrottled=12800.0 KiB | ratio=1.966 (spec=2.000) | JFI(H)=1.0000 JFI(TH)=1.0000
PASS: FAIR-05 (HEALTHY:THROTTLED throughput ratio=1.966 matches 2:1 spec)

=== ALL 5 CORE FAIRNESS SUITES (FAIR-01 .. FAIR-05) PASSED ===

==================== RUN drrmodel.AdversarialCases ====================

--- ADV-1: 12-Player Pure Simultaneous Login (40 KiB/chunk) ---
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1440KiB(36c) [T2=0 P0=36 P1=0 P2=0 WC=0] | left=96KiB(60c) | adm=12/12 async=0
    events : L0:P0:NORMAL(40KiB)x3, L1:P0:NORMAL(40KiB)x3, L2:P0:NORMAL(40KiB)x3, L3:P0:NORMAL(40KiB)x3, L4:P0:NORMAL(40KiB)x3, L5:P0:NORMAL(40KiB)x3, L6:P0:NORMAL(40KiB)x3, L7:P0:NORMAL(40KiB)x3, L8:P0:NORMAL(40KiB)x3, L9:P0:NORMAL(40KiB)x3, L10:P0:NORMAL(40KiB)x3, L11:P0:NORMAL(40KiB)x3
    players: L0[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L1[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L2[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L3[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L4[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L5[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L6[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L7[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L8[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L9[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L10[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB] | L11[state=HEALTHY qB=128KiB def=8KiB debt=0KiB cDef=5 q=96 inFl=120KiB]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1440KiB(36c) [T2=0 P0=36 P1=0 P2=0 WC=0] | left=96KiB(60c) | adm=12/12 async=0
    events : L0:P0:NORMAL(40KiB)x3, L1:P0:NORMAL(40KiB)x3, L2:P0:NORMAL(40KiB)x3, L3:P0:NORMAL(40KiB)x3, L4:P0:NORMAL(40KiB)x3, L5:P0:NORMAL(40KiB)x3, L6:P0:NORMAL(40KiB)x3, L7:P0:NORMAL(40KiB)x3, L8:P0:NORMAL(40KiB)x3, L9:P0:NORMAL(40KiB)x3, L10:P0:NORMAL(40KiB)x3, L11:P0:NORMAL(40KiB)x3
    players: L0[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L1[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L2[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L3[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L4[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L5[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L6[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L7[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L8[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L9[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L10[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB] | L11[state=HEALTHY qB=128KiB def=16KiB debt=0KiB cDef=10 q=93 inFl=120KiB]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1440KiB(36c) [T2=0 P0=36 P1=0 P2=0 WC=0] | left=96KiB(60c) | adm=12/12 async=0
    events : L0:P0:NORMAL(40KiB)x3, L1:P0:NORMAL(40KiB)x3, L2:P0:NORMAL(40KiB)x3, L3:P0:NORMAL(40KiB)x3, L4:P0:NORMAL(40KiB)x3, L5:P0:NORMAL(40KiB)x3, L6:P0:NORMAL(40KiB)x3, L7:P0:NORMAL(40KiB)x3, L8:P0:NORMAL(40KiB)x3, L9:P0:NORMAL(40KiB)x3, L10:P0:NORMAL(40KiB)x3, L11:P0:NORMAL(40KiB)x3
    players: L0[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L1[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L2[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L3[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L4[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L5[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L6[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L7[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L8[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L9[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L10[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB] | L11[state=HEALTHY qB=128KiB def=24KiB debt=0KiB cDef=15 q=90 inFl=120KiB]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1440KiB(36c) [T2=0 P0=0 P1=36 P2=0 WC=0] | left=96KiB(60c) | adm=12/12 async=0
    events : L0:P1:NORMAL(40KiB)x3, L1:P1:NORMAL(40KiB)x3, L2:P1:NORMAL(40KiB)x3, L3:P1:NORMAL(40KiB)x3, L4:P1:NORMAL(40KiB)x3, L5:P1:NORMAL(40KiB)x3, L6:P1:NORMAL(40KiB)x3, L7:P1:NORMAL(40KiB)x3, L8:P1:NORMAL(40KiB)x3, L9:P1:NORMAL(40KiB)x3, L10:P1:NORMAL(40KiB)x3, L11:P1:NORMAL(40KiB)x3
    players: L0[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L1[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L2[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L3[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L4[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L5[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L6[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L7[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L8[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L9[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L10[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB] | L11[state=HEALTHY qB=128KiB def=32KiB debt=0KiB cDef=20 q=87 inFl=120KiB]
T5 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=0 P1=38 P2=0 WC=0] | left=16KiB(58c) | adm=12/12 async=0
    events : L0:P1:NORMAL(40KiB)x4, L1:P1:NORMAL(40KiB)x4, L2:P1:NORMAL(40KiB)x3, L3:P1:NORMAL(40KiB)x3, L4:P1:NORMAL(40KiB)x3, L5:P1:NORMAL(40KiB)x3, L6:P1:NORMAL(40KiB)x3, L7:P1:NORMAL(40KiB)x3, L8:P1:NORMAL(40KiB)x3, L9:P1:NORMAL(40KiB)x3, L10:P1:NORMAL(40KiB)x3, L11:P1:NORMAL(40KiB)x3
    players: L0[state=HEALTHY qB=128KiB def=0KiB debt=0KiB cDef=24 q=83 inFl=160KiB] | L1[state=HEALTHY qB=128KiB def=0KiB debt=0KiB cDef=24 q=83 inFl=160KiB] | L2[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L3[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L4[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L5[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L6[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L7[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L8[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L9[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L10[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB] | L11[state=HEALTHY qB=128KiB def=40KiB debt=0KiB cDef=25 q=84 inFl=120KiB]
PASS: ADV-1

--- ADV-2: Shared TickBudgetLedger Flow (12 Login P0 + 2 Existing P2) ---
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1120KiB(28c) [T2=0 P0=24 P1=0 P2=4 WC=0] | left=416KiB(68c) | adm=14/14 async=0
    events : L0:P0:NORMAL(40KiB)x2, L1:P0:NORMAL(40KiB)x2, L2:P0:NORMAL(40KiB)x2, L3:P0:NORMAL(40KiB)x2, L4:P0:NORMAL(40KiB)x2, L5:P0:NORMAL(40KiB)x2, L6:P0:NORMAL(40KiB)x2, L7:P0:NORMAL(40KiB)x2, L8:P0:NORMAL(40KiB)x2, L9:P0:NORMAL(40KiB)x2, L10:P0:NORMAL(40KiB)x2, L11:P0:NORMAL(40KiB)x2, E0:P2:NORMAL(40KiB)x2, E1:P2:NORMAL(40KiB)x2
    players: L0[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L1[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L2[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L3[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L4[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L5[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L6[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L7[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L8[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L9[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L10[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | L11[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=47 inFl=80KiB] | E0[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=48 inFl=80KiB] | E1[state=HEALTHY qB=109KiB def=29KiB debt=0KiB cDef=4 q=48 inFl=80KiB]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=30 P1=0 P2=6 WC=2] | left=16KiB(58c) | adm=14/14 async=0
    events : L0:P0:NORMAL(40KiB)x3, L1:P0:NORMAL(40KiB)x3, L2:P0:NORMAL(40KiB)x3, L3:P0:NORMAL(40KiB)x3, L4:P0:NORMAL(40KiB)x3, L5:P0:NORMAL(40KiB)x3, L6:P0:NORMAL(40KiB)x2, L7:P0:NORMAL(40KiB)x2, L8:P0:NORMAL(40KiB)x2, L9:P0:NORMAL(40KiB)x2, L10:P0:NORMAL(40KiB)x2, L11:P0:NORMAL(40KiB)x2, E0:P2:NORMAL(40KiB)x3, E1:P2:NORMAL(40KiB)x3, L6:WORK_CONSERVING:NORMAL(40KiB), L7:WORK_CONSERVING:NORMAL(40KiB)
    players: L0[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L1[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L2[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L3[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L4[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L5[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L6[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L7[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=44 inFl=120KiB] | L8[state=HEALTHY qB=109KiB def=59KiB debt=0KiB cDef=8 q=45 inFl=80KiB] | L9[state=HEALTHY qB=109KiB def=59KiB debt=0KiB cDef=8 q=45 inFl=80KiB] | L10[state=HEALTHY qB=109KiB def=59KiB debt=0KiB cDef=8 q=45 inFl=80KiB] | L11[state=HEALTHY qB=109KiB def=59KiB debt=0KiB cDef=8 q=45 inFl=80KiB] | E0[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=45 inFl=120KiB] | E1[state=HEALTHY qB=109KiB def=19KiB debt=0KiB cDef=7 q=45 inFl=120KiB]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=30 P1=0 P2=6 WC=2] | left=16KiB(58c) | adm=14/14 async=0
    events : L8:P0:NORMAL(40KiB)x3, L9:P0:NORMAL(40KiB)x3, L10:P0:NORMAL(40KiB)x3, L11:P0:NORMAL(40KiB)x3, L0:P0:NORMAL(40KiB)x3, L1:P0:NORMAL(40KiB)x3, L2:P0:NORMAL(40KiB)x2, L3:P0:NORMAL(40KiB)x2, L4:P0:NORMAL(40KiB)x2, L5:P0:NORMAL(40KiB)x2, L6:P0:NORMAL(40KiB)x2, L7:P0:NORMAL(40KiB)x2, E0:P2:NORMAL(40KiB)x3, E1:P2:NORMAL(40KiB)x3, L2:WORK_CONSERVING:NORMAL(40KiB), L3:WORK_CONSERVING:NORMAL(40KiB)
    players: L0[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=41 inFl=120KiB] | L1[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=41 inFl=120KiB] | L2[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=41 inFl=120KiB] | L3[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=41 inFl=120KiB] | L4[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=80KiB] | L5[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=80KiB] | L6[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=80KiB] | L7[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=80KiB] | L8[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=120KiB] | L9[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=120KiB] | L10[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=120KiB] | L11[state=HEALTHY qB=109KiB def=49KiB debt=0KiB cDef=11 q=42 inFl=120KiB] | E0[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=42 inFl=120KiB] | E1[state=HEALTHY qB=109KiB def=9KiB debt=0KiB cDef=10 q=42 inFl=120KiB]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1440KiB(36c) [T2=0 P0=20 P1=12 P2=4 WC=0] | left=96KiB(60c) | adm=14/14 async=0
    events : L4:P0:NORMAL(40KiB)x2, L5:P0:NORMAL(40KiB)x2, L6:P0:NORMAL(40KiB)x2, L7:P0:NORMAL(40KiB)x2, L8:P0:NORMAL(40KiB)x2, L9:P0:NORMAL(40KiB)x2, L10:P0:NORMAL(40KiB)x2, L11:P0:NORMAL(40KiB)x2, L0:P0:NORMAL(40KiB), L1:P0:NORMAL(40KiB), L2:P0:NORMAL(40KiB), L3:P0:NORMAL(40KiB), L0:P1:NORMAL(40KiB), L1:P1:NORMAL(40KiB), L2:P1:NORMAL(40KiB), L3:P1:NORMAL(40KiB), L4:P1:NORMAL(40KiB), L5:P1:NORMAL(40KiB), L6:P1:NORMAL(40KiB), L7:P1:NORMAL(40KiB), L8:P1:NORMAL(40KiB), L9:P1:NORMAL(40KiB), L10:P1:NORMAL(40KiB), L11:P1:NORMAL(40KiB), E0:P2:NORMAL(40KiB)x2, E1:P2:NORMAL(40KiB)x2
    players: L0[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=80KiB] | L1[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=80KiB] | L2[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=80KiB] | L3[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=80KiB] | L4[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L5[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L6[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L7[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L8[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L9[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L10[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | L11[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=39 inFl=120KiB] | E0[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=40 inFl=80KiB] | E1[state=HEALTHY qB=109KiB def=38KiB debt=0KiB cDef=14 q=40 inFl=80KiB]
PASS: ADV-2

--- ADV-3: CPU Scale Drop (1.0 -> 0.5 -> 0.5 -> 1.0) after Tier-2 1800 KiB ---
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | adm=2/2 async=0
    events : A:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1416KiB cDef=47 q=1 inFl=1800KiB] | B[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=48 q=40 inFl=0KiB]
T2 | BG=768KiB GC=48 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=480KiB(12c) [T2=0 P0=0 P1=0 P2=12 WC=0] | left=24KiB(36c) | adm=2/2 async=0
    events : B:P2:NORMAL(40KiB)x12
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1032KiB cDef=48 q=1 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=288KiB debt=0KiB cDef=36 q=28 inFl=480KiB]
T3 | BG=768KiB GC=48 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=640KiB(16c) [T2=0 P0=0 P1=0 P2=16 WC=0] | left=128KiB(32c) | adm=2/2 async=0
    events : B:P2:NORMAL(40KiB)x16
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=648KiB cDef=48 q=1 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=32KiB debt=0KiB cDef=32 q=12 inFl=640KiB]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=400KiB(10c) [T2=0 P0=0 P1=0 P2=10 WC=0] | left=1136KiB(86c) | adm=2/2 async=0
    events : B:P2:NORMAL(40KiB)x10
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=264KiB cDef=48 q=1 inFl=0KiB] | B[state=HEALTHY qB=384KiB def=16KiB debt=0KiB cDef=38 q=2 inFl=400KiB]
PASS: ADV-3

--- ADV-4: NET_PAUSED Freeze, Recovery & Oscillation ---
PASS: ADV-4

--- ADV-5: Synchronous Dispatch Failure Atomicity ---
PASS: ADV-5

--- ADV-6: High Concurrency (120 Players > G_c = 96) ---
PASS: ADV-6

--- ADV-7: PlayerChunkQueue Comparator, Swap-Remove & Generation ---
PASS: ADV-7

--- ADV-8: Extreme Boundary (BG = 64 KiB < chunk 80 KiB) ---
PASS: ADV-8

--- ADV-9: TickStateComparator Exact Match & 6-Field Mismatch Diagnostics ---
PASS: ADV-9 (Exact differential match + 6-field mismatch report verified)

=== ALL 9 ADVERSARIAL & BOUNDARY SUITES PASSED (I1-I10 VERIFIED) ===

==================== RUN drrmodel.ConcurrencyAsyncSuite ====================
=== Teleport NetOpt v2.2.3 Concurrency & Session Ownership Suite ===
NOTE: Simulated multi-threaded ExecutorService concurrency test (NOT real Netty I/O).
[PASS] CONC-01: 64 concurrent EventLoop successes drained cleanly on main thread (inFlight=0, 0 races)
[PASS] CONC-02: 48 concurrent EventLoop failures settled with 0 re-enqueue & exact failure accounting
[PASS] CONC-03: Success followed by 16 concurrent duplicate failure/success callbacks stayed idempotent
[PASS] CONC-04: Failure followed by 12 concurrent duplicate success callbacks stayed idempotent
[PASS] CONC-05: 30 interleaved Future vs Disconnect race rounds completed with 0 leaks/underflows
[PASS] CONC-06: Concurrent Future(tok1) interleaved with Forget + re-enqueue(tok2) kept both tokens isolated
[PASS] CONC-07: Concurrent gen1 Future completions interleaved with Dimension Switch preserved gen2 integrity
[PASS] CONC-08: Same-UUID reconnect (epoch 1 -> 2) completely isolated from late/mismatched old callbacks
[PASS] CONC-09: Server stop settled 10 IN_FLIGHT tokens cleanly and rejected 10 late EventLoop posts
[PASS] CONC-10: Direct cross-thread access to main-thread tracker state blocked by assertMainThread()
ALL 10 CONCURRENCY & SESSION TESTS PASSED.

==================== RUN drrmodel.TxFaultInjectionSuite ====================
=== Teleport NetOpt v2.2.3 Transaction Fault-Injection Suite (P0-02) ===
[PASS] TX-01: PREPARED failure (STALE_GENERATION) skipped item with 0 budget charge & 0 commit
[PASS] TX-02: VALIDATED precondition blocked dispatch before sink call (debt 500->116 KiB, 0 charge)
[PASS] TX-03: RESERVATION failure left ledger/queue/tracker clean and recovered cleanly on next tick
[PASS] TX-04: Sync write RuntimeException released reservation, preserved full ledger, and isolated player
[PASS] TX-05: CHANNEL_UNWRITABLE rolled back reservation, kept token QUEUED, paused player with 0 charge
[PASS] TX-06: CHANNEL_CLOSED released reservation, dropped 2 queued chunks, preserved 100% ledger
[PASS] TX-07: Post-ACCEPT internal commit fault triggered fail-stop isolation (0 resend, ledger consistent)
[PASS] TX-08: Async Future failure kept DRR charge intact, did not re-enqueue t1, allowed t2 cleanly
[PASS] TX-09: Async Future duplicate callbacks ignored idempotently across all 8 dimensions
[PASS] TX-10: Duplicate commit of same dispatchToken strictly rejected (I7/I10b)
[PASS] TX-11: 5 concurrent IN_FLIGHT tokens tracked & partially settled cleanly (I10c exact)
ALL 11 TRANSACTION FAULT-INJECTION TESTS PASSED.

==================== RUN drrmodel.BoundedMemoryAndAdmissionSuite ====================
=== Teleport NetOpt v2.2.3 Bounded Memory (1M Soak) & Fair Admission (5000 Players) Suite ===

--- SOAK-1M: 1,000,000+ Task Lifecycle Bounded Memory Test ---
  progress= 200398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=184016 heap~140MiB
  progress= 400398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=384016 heap~164MiB
  progress= 600398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=584016 heap~40MiB
  progress= 800398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=784016 heap~126MiB
  progress=1000000 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=983618 heap~193MiB
[PASS] SOAK-1M: 1,000,004 lifecycles in 935 ms | history=16384/16384 | evicted=983,622 | inFlight=0 | post-eviction dupes ignored=3

--- ADMIT-5000: 5,000 Active Players Fair Admission Test (10,000 Ticks) ---
  runtime=15459 ms | overloadTicks=10000/10000 | joined=500 left=500
  steady(4400) admission: min=976 avg=976.7 max=977 | maxUnadmittedTicks=10 | Admission JFI=1.000000
  steady(4400) dispatch : min=7680KiB avg=7780.1KiB max=7880KiB | maxWaitStreak=9 | Dispatch JFI=0.999983
  joined(500) minAdm=637 minSent=127c | pauseSubset(100) minSent=150c | permanentStarvation=NO
[PASS] ADMIT-5000: Fair rotating admission achieved Adm-JFI=1.000000, Disp-JFI=0.999983, 0 starvation.
ALL BOUNDED MEMORY & FAIR ADMISSION TESTS PASSED.

==================== RUN drrmodel.ExtendedFairnessSuite ====================
=== Teleport NetOpt v2.2.3 Extended Fairness Suite (FAIR-06 .. FAIR-10) ===

--- FAIR-06: 10,000-Tick Dual Tier-2 Long-Term Competition ---
  A_T2: bytes=3,841,200 KiB | chunks=2134 | maxWait=4 | maxDef=384KiB | maxDebt=1800KiB | intervals=min=4 p50=5 p95=5 max=5 (n=2133)
  B_T2: bytes=3,839,400 KiB | chunks=2133 | maxWait=4 | maxDef=768KiB | maxDebt=1416KiB | intervals=min=4 p50=5 p95=5 max=5 (n=2132)
  Jain=1.000000 | starvation=NO | finalGlobalDebt=0KiB
[PASS] FAIR-06

--- FAIR-07: Random Packet Sizes & Arrival Rates (8 Players, 2,000 Ticks) ---
  RandP0 (rate=0.9): sent=356,284KiB (1809c) | maxWait=10 | maxDef=768KiB | maxDebt=1789KiB | remQ=0
  RandP1 (rate=0.9): sent=327,040KiB (1793c) | maxWait=12 | maxDef=768KiB | maxDebt=1736KiB | remQ=0
  RandP2 (rate=0.7): sent=270,240KiB (1414c) | maxWait=8 | maxDef=768KiB | maxDebt=1789KiB | remQ=0
  RandP3 (rate=0.7): sent=254,224KiB (1411c) | maxWait=8 | maxDef=768KiB | maxDebt=1660KiB | remQ=0
  RandP4 (rate=0.5): sent=160,376KiB (956c) | maxWait=11 | maxDef=768KiB | maxDebt=1773KiB | remQ=1
  RandP5 (rate=0.5): sent=169,356KiB (993c) | maxWait=8 | maxDef=768KiB | maxDebt=1776KiB | remQ=0
  RandP6 (rate=0.3): sent=126,264KiB (608c) | maxWait=9 | maxDef=768KiB | maxDebt=1770KiB | remQ=0
  RandP7 (rate=0.3): sent=114,772KiB (623c) | maxWait=8 | maxDef=768KiB | maxDebt=1608KiB | remQ=0
  Size-class dispatch coverage: 8KiB=2902/2902 40KiB=3355/3355 160KiB=1944/1945 500KiB=939/939 1800KiB=467/467 
  Player-bytes JFI=0.8689 | starvation=NO
[PASS] FAIR-07

--- FAIR-08: Random Player Join/Leave Churn (2,000 Ticks) ---
  Steady0: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=435KiB
  Steady1: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=439KiB
  Steady2: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=442KiB
  Steady3: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=458KiB
  Steady4: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=427KiB
  Steady5: bytes=248,240KiB (6206c) | maxWait=0 | maxDef=441KiB
  Churn events: joined=297 left=294 | Steady-6 JFI=1.000000 | maxWait=0 | starvation=NO
[PASS] FAIR-08

--- FAIR-09: Mixed P0 + P1 + P2 + Tier-2 (12 Players, 500 Ticks) ---
  P0(4 players, 36 chunks) fully drained at Tick 4
  P1(3 players): totalSent=2992c | P2(3 players): totalSent=5974c (JFI=1.00000, maxWait=1)
  T2(2 players): totalSent=107c (JFI=0.99991, maxWait=9) | starvation=NO
[PASS] FAIR-09

--- FAIR-10: Long-Duration NET_PAUSED (500 Ticks) & Recovery ---
  Pause(500 ticks): slow frozen exactly at def=0KiB debt=216KiB q=20 | healthySent=2004c
  Recovery(T502->T503->drain): debt 216->24->0KiB | slow totalSent=21c (1400KiB) | starvation=NO
[PASS] FAIR-10
ALL EXTENDED FAIRNESS TESTS (FAIR-06..FAIR-10) PASSED.

==================== RUN drrmodel.ShutdownRaceAndBoundarySuite ====================
=== Teleport NetOpt v2.2.4 Reference Shutdown Race & Read-Boundary Suite ===
NOTE: Simulated multi-threaded ExecutorService test (NOT real Netty EventLoop I/O).
[PASS] REF-SHUTDOWN-RACE-01: Deterministic paused producer waited out; inbox=0, t1 SUCCEEDED, t2 SHUTDOWN
[PASS] REF-SHUTDOWN-RACE-02: Concurrent 4-thread post vs stop: acc=1 stop=47 rej=47
[PASS] REF-SHUTDOWN-RACE-03: 4,000 post-stop events rejected with inbox=0
[PASS] REF-SHUTDOWN-RACE-04: All 20 pre-stop accepted events drained & settled during stop
[PASS] REF-SHUTDOWN-RACE-05: 100 rounds x 8 threads passed (acc=38, rej=4762, inbox=0)
[PASS] REF-THREAD-READ: All 16 non-atomic getters blocked off main thread; immutable snapshotMetrics() succeeded
ALL 6 REFERENCE SHUTDOWN-RACE & BOUNDARY TESTS PASSED.

==================== RUN drrmodel.StressFairnessSuite ====================
=== Teleport NetOpt v2.2.4 P2 Stress & Extended Fairness Suite (FAIR-11 .. FAIR-14) ===

--- FAIR-11: Multi-Seed Random Fairness (5 Seeds x 500 Ticks, 8 Players) ---
  seed=1001 | JFI=0.9885 | maxWait=10 | backlog(mid=0, end=17, max=28) | starvation=NO
  seed=2002 | JFI=0.9848 | maxWait= 7 | backlog(mid=1, end=0, max=17) | starvation=NO
  seed=3003 | JFI=0.9925 | maxWait= 8 | backlog(mid=7, end=12, max=20) | starvation=NO
  seed=4004 | JFI=0.9906 | maxWait= 9 | backlog(mid=12, end=5, max=22) | starvation=NO
  seed=5005 | JFI=0.9875 | maxWait= 9 | backlog(mid=0, end=6, max=24) | starvation=NO
[PASS] FAIR-11

--- FAIR-12: Equal Arrival Rate (1 chunk/tick), Heterogeneous Sizes (1,000 Ticks) ---
  P_8K       (   8KiB): sent=  8,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
  P_40K      (  40KiB): sent= 40,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
  P_160K     ( 160KiB): sent=160,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
  P_320K     ( 320KiB): sent=255,680KiB ( 799c) | maxWait= 2 | endQ=127 (maxQ=128) | maxDebt=   0KiB
  P_500K_T1  ( 500KiB): sent=256,000KiB ( 512c) | maxWait= 2 | endQ=127 (maxQ=128) | maxDebt= 500KiB
  P_1800K_T2 (1800KiB): sent=257,400KiB ( 143c) | maxWait= 7 | endQ=128 (maxQ=128) | maxDebt=1800KiB
  Saturated-byte-share JFI (320K/500K/1800K)=1.0000 | All-6 JFI=0.7090 | starvation=NO
[PASS] FAIR-12

--- FAIR-13: 3,000-Tick Queue Backlog Trend & Recovery (10 Players) ---
  Backlog trend: T500=2522 -> T1000=0 -> T1500=0 -> T2000=0 -> T2500=1008 -> T3000=0 (peak=2522) | JFI=1.000000 | maxWait=0 | endQ=0 | starvation=NO
[PASS] FAIR-13

--- FAIR-14: Admission Fairness Sweep (N = 100, 500, 1000, 2500, 5000 | cap=500, 1,000 Ticks) ---
  N= 100 | overload=   0/1000 | Adm-JFI=1.000000 (maxUnadm= 0) | Disp-JFI=1.000000 (maxWait= 0) | starved=0
  N= 500 | overload=   0/1000 | Adm-JFI=1.000000 (maxUnadm= 0) | Disp-JFI=0.999996 (maxWait= 8) | starved=0
  N=1000 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 1) | Disp-JFI=0.999984 (maxWait= 8) | starved=0
  N=2500 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 4) | Disp-JFI=0.999896 (maxWait= 8) | starved=0
  N=5000 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 9) | Disp-JFI=0.999566 (maxWait= 8) | starved=0
[PASS] FAIR-14
ALL P2 STRESS & EXTENDED FAIRNESS TESTS (FAIR-11..FAIR-14) PASSED.

=== ALL v2.2.4 CORE BUILD + DIFFERENTIAL + 11 REFERENCE SUITES COMPLETED WITH EXIT 0 ===

``