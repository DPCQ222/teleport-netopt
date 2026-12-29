# Teleport NetOpt v2.2.3 — Test & Standalone Core Build Results

> **执行日期**：2026-12-29  
> **操作系统**：Windows 11 amd64  
> **JDK 版本**：
> ```text
> java version "21.0.12.1" 2026-08-18 LTS
> Java(TM) SE Runtime Environment (build 21.0.12.1+1-LTS-4)
> Java HotSpot(TM) 64-Bit Server VM (build 21.0.12.1+1-LTS-4, mixed mode, sharing)
> ```
> **编译目标字节码**：`javac --release 17 -encoding UTF-8 -Xlint:all -Werror`（0 warnings, Java 17 bytecode）  
> **生产源码状态**：`src/`（1.2.5-p4）**0 行修改**。

---

## 1. 测试执行汇总表

| 类别 / 套件 | 用例数量 | PASS | FAIL | NOT RUN / BLOCKED | 范围与诚实声明 |
|---|---:|---:|---:|---:|---|
| `drrmodel.CaseA` | 1 | 1 | 0 | 0 | 5 ticks, 129 tokens, I1–I10 全校验 |
| `drrmodel.CaseB` | 1 | 1 | 0 | 0 | 8 ticks, 80 tokens, I1–I10 全校验 |
| `drrmodel.FixVerificationSuite` (`FIX-01`..`08`) | 8 | 8 | 0 | 0 | Forget 实例、I7 token 唯一、异步回调/断连/Forget 竞争 |
| `drrmodel.FairnessSuite` (`FAIR-01`..`05`) | 5 | 5 | 0 | 0 | 原有 5 组公平性测试完整保留，未删减或降低断言 |
| `drrmodel.AdversarialCases` (`ADV-1`..`9`) | 9 | 9 | 0 | 0 | 12人登录、CPU 缩放、NET_PAUSED、同步失败、高并发、队列索引、6 字段差分诊断 |
| `drrmodel.ConcurrencyAsyncSuite` (`CONC-01`..`10`) | 10 | 10 | 0 | 0 | **真实 Java 多线程 `ExecutorService` 模拟并发**（非真实 Netty I/O） |
| `drrmodel.TxFaultInjectionSuite` (`TX-01`..`11`) | 11 | 11 | 0 | 0 | 两阶段预留、同步异常、Post-Accept fail-stop、全 8 维状态断言 |
| `drrmodel.BoundedMemoryAndAdmissionSuite` (`SOAK-1M`, `ADMIT-5000`) | 2 | 2 | 0 | 0 | 1,000,004 任务有界内存压测 + 5,000 玩家 10,000 tick 公平准入 |
| `drrmodel.ExtendedFairnessSuite` (`FAIR-06`..`10`) | 5 | 5 | 0 | 0 | 10,000 tick 双 Tier-2、随机尺寸、随机增删、混合优先级、500 tick 暂停恢复 |
| `core/` 零禁令依赖扫描 (`verifyZeroForbiddenDependencies`) | 1 | 1 | 0 | 0 | 扫描 `core/src/` 7 个源文件，0 引用 MC/Forge/Netty/fastutil/Mixin/Reflection |
| `com.teleportnetopt.core.CoreSelfTest` (`CORE-01`..`04`) | 4 | 4 | 0 | 0 | 纯 Java 17 独立 Core JAR 自测 |
| `drrmodel.CoreReferenceDifferentialTest` (`DIFF-01`..`04`) | 4 | 4 | 0 | 0 | Core vs Reference 逐 tick 全字段对拍 + 6 字段差异诊断 |
| **已执行纯 Java 合计** | **61** | **61** | **0** | **0** | **100% PASS（60 项运行时用例 + 1 项静态隔离检查）** |
| `gradle -p core clean build --offline`（本机 Gradle 8.1.1） | 1 | 0 | 0 | **1 (BLOCKED)** | 本机仅装 JDK 21（major version 65），缓存 Gradle 8.1.1 仅支持最高 JDK 20；需在 JDK 17 或 Gradle 8.5+ 复验 |
| 真实 Netty `EventLoop` / `ChannelFuture` 集成测试 | — | 0 | 0 | **NOT RUN** | 本阶段严禁接入真实 Netty / Forge 生产管线 |
| `PlayerChunkQueue` 微基准 (`MB-1`..`MB-6`) | 6 | 0 | 0 | **6 (NOT RUN)** | 待独立微基准阶段执行 |
| Forge 47.4.29 字节码核对 (`V1`..`V8`, `V10`) 与实机压测 (`S1`..`S10`) | — | 0 | 0 | **NOT RUN** | Gate 4 尚未执行 |

---

## 2. 实际执行命令

### 2.1 DRR 参考模型全量编译与 9 套验证运行命令
```powershell
Set-Location "tnp-bench\drr-model"
javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d out *.java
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

### 2.2 独立 `core/` 纯 Java 17 构建 + 零依赖扫描 + `CoreSelfTest` + `CoreReferenceDifferentialTest` 命令
```powershell
powershell -ExecutionPolicy Bypass -File "core\scripts\build-core.ps1"
```
> Linux/macOS 等价命令：`bash core/scripts/build-core.sh`  
> Gradle 独立构建命令（需 JDK 17 运行时或 Gradle 8.5+）：`./gradlew -p core clean build --offline --no-daemon`

---

## 3. 独立 `core/` 构建与差分对拍完整实机日志

```text
=== Teleport NetOpt Core Standalone Java 17 Build ===
Core Dir : C:\Users\Ricardo\.gemini\antigravity\scratch\teleport-netopt\core
java version "21.0.12.1" 2026-08-18 LTS
Java(TM) SE Runtime Environment (build 21.0.12.1+1-LTS-4)
Java HotSpot(TM) 64-Bit Server VM (build 21.0.12.1+1-LTS-4, mixed mode, sharing)

[1/5] Checking zero forbidden dependencies in core/src/ ...
[PASS] verifyZeroForbiddenDependencies: 0 violations across 7 Java files.

[2/5] Compiling core/src/main/java with --release 17 -Xlint:all -Werror ...
[PASS] Compiled 6 main source files (0 warnings, Java 17 bytecode).

[3/5] Packaging C:\Users\Ricardo\.gemini\antigravity\scratch\teleport-netopt\core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.3.jar ...
[PASS] Built standalone JAR: teleport-netopt-core-2.0.0-core-prototype-v2.2.3.jar (42217 bytes).

[4/5] Compiling & running CoreSelfTest ...
=== Teleport NetOpt Core (Java 17 Standalone) Self-Test ===
[PASS] CORE-01: PlayerSessionKey (UUID, connectionEpoch) reconnect isolation
[PASS] CORE-02: Token-scoped Forget -> Re-enqueue -> Dispatch
[PASS] CORE-03: 2-phase reservation rollback on CHANNEL_UNWRITABLE
[PASS] CORE-04: Tier-2 global & personal debt accounting
CORE SELF-TEST: ALL 4 TESTS PASSED.

[5/5] Compiling & running CoreReferenceDifferentialTest (Core vs DRR Reference) ...
=== Teleport NetOpt v2.2.3 Core vs Reference Tick-by-Tick Differential Suite ===
[PASS] DIFF-01: Core vs Reference 100% identical across all 5 ticks of Case A
[PASS] DIFF-02: Core vs Reference 100% identical across all 10 ticks of Case B
[PASS] DIFF-03: Core vs Reference 100% identical across 10 ticks of CPU scale + Pause + Forget + DimSwitch + Join/Leave + Async Fail
[PASS] DIFF-04: Intentional divergence emitted all 6 required fields (tick=2, field=bytesConsumed)
ALL 4 CORE-VS-REFERENCE DIFFERENTIAL TESTS PASSED.

=== CORE STANDALONE BUILD + DIFFERENTIAL VERIFICATION: SUCCESS ===
```

### 3.1 本机 Gradle 8.1.1 运行诊断（如实记录）
```text
> Command: gradle.bat -p core clean build --offline --no-daemon (under JDK 21.0.12.1)
FAILURE: Build failed with an exception.
> Could not open settings generic class cache for settings file '...\core\settings.gradle'
> BUG! exception in phase 'semantic analysis' in source unit '_BuildScript_' Unsupported class file major version 65
```
原因：本地预装 JDK 21（major version 65）与缓存 Gradle 8.1.1（仅支持至 Java 20）版本不兼容，与 `core/build.gradle` 语法或依赖无关。

---

## 4. 全部 9 套 DRR 参考模型完整测试输出

```text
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

==================== RUN drrmodel.AdversarialCases ====================
PASS: ADV-1 (12-Player Pure Simultaneous Login: 3 ticks = 150 ms all P0 drained)
PASS: ADV-2 (Shared TickBudgetLedger Flow: 12 Login P0 + 2 Existing P2, 4 ticks = 200 ms)
PASS: ADV-3 (CPU Scale Drop 1.0 -> 0.5 -> 0.5 -> 1.0 after Tier-2 1800 KiB)
PASS: ADV-4 (NET_PAUSED Freeze, Recovery & Oscillation)
PASS: ADV-5 (Synchronous Dispatch Failure Atomicity)
PASS: ADV-6 (High Concurrency: 120 Players > G_c = 96)
PASS: ADV-7 (PlayerChunkQueue Comparator, Swap-Remove & Generation)
PASS: ADV-8 (Extreme Boundary: BG = 64 KiB < chunk 80 KiB)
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
--- SOAK-1M: 1,000,000+ Task Lifecycle Bounded Memory Test ---
  progress= 200398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=184016 heap~132MiB
  progress= 400398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=384016 heap~156MiB
  progress= 600398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=584016 heap~53MiB
  progress= 800398 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=784016 heap~148MiB
  progress=1000000 | queued=0 inFlight=4 history=16384/16384 i7Win=65536/65536 evicted=983618 heap~240MiB
[PASS] SOAK-1M: 1,000,004 lifecycles in 805 ms | history=16384/16384 | evicted=983,622 | inFlight=0 | post-eviction dupes ignored=3

--- ADMIT-5000: 5,000 Active Players Fair Admission Test (10,000 Ticks) ---
  runtime=14754 ms | overloadTicks=10000/10000 | joined=500 left=500
  steady(4400) admission: min=976 avg=976.7 max=977 | maxUnadmittedTicks=10 | Admission JFI=1.000000
  steady(4400) dispatch : min=7680KiB avg=7780.1KiB max=7880KiB | maxWaitStreak=9 | Dispatch JFI=0.999983
  joined(500) minAdm=637 minSent=127c | pauseSubset(100) minSent=150c | permanentStarvation=NO
[PASS] ADMIT-5000: Fair rotating admission achieved Adm-JFI=1.000000, Disp-JFI=0.999983, 0 starvation.
ALL BOUNDED MEMORY & FAIR ADMISSION TESTS PASSED.
```

> `FAIR-01`～`FAIR-10` 的逐玩家完整指标详见 [FAIRNESS-RESULTS.md](FAIRNESS-RESULTS.md)。
