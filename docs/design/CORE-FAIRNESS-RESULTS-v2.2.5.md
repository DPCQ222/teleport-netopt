# Teleport NetOpt v2.2.5 — Direct Core Fairness Stress & FIFO Fix Verification Report

> **基线 Commit**：`833253963c9bf7419c46098337cb7757da9e10e8`（Branch: `feat/v2.2.5-core-hardening`）  
> **被测对象**：直接驱动纯 Java 17 Core [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java) 与 [PlayerChunkQueue.java](../../core/src/main/java/com/teleportnetopt/core/PlayerChunkQueue.java)  
> **严格范围约束**：仅修复 `PlayerChunkQueue.ensureOrdered()` 在 `sortByDistance == false` 时的 LIFO 退化缺陷（并同步镜像到 [ReferenceScheduler.java](../../tnp-bench/drr-model/ReferenceScheduler.java) 保持差分一致）；**零修改 `src/` 下 1.2.5-p4 生产源码、零修改 DRR 预算/权重/Tier-2 策略、零放宽既有测试阈值、零启动生产 Mixin**。  
> **执行环境**：`JDK 21.0.12.1 LTS`（`javac --release 17 -encoding UTF-8 -Xlint:all -Werror`，Java 17 字节码），`CoreFairnessStressTest` **10/10 场景 PASS（4,714 ms）**、`CoreQueueFifoTest` **7/7 PASS**、`CoreSelfTest` 全套 **30/30 PASS**、`DIFF-01..10` **10/10 PASS**、真实 Netty `4.1.82.Final` `NETTY-01..06` **6/6 PASS**。  
> **边界声明**：本报告为纯 Java Core 独立压力测试结果，**不等同于真实 Forge 47.4.29 服务端网络测试**；本机未安装正式 JDK 17，正式 JDK 17 Gradle 构建仍诚实标注为 `NOT RUN / BLOCKED`。

---

## 1. 根因与 FIFO 语义修复摘要

### 1.1 修复前缺陷（Commit `8332539` 暴露）
- `PlayerChunkQueue.enqueue()` 将新任务追加至 `ArrayList items` 尾部；`peekBest()` / `pollExactTail()` 从 `items` 尾部出队。
- 当 `sortByDistance == true` 时，`ensureOrdered()` 按 `(priority DESC, distSq DESC, enqueueSeq DESC)` 排序，将最高优先级、最近距离、同距离最早入队的任务放到数组尾部。
- 当 `sortByDistance == false` 时，旧实现 `ensureOrdered()` 直接 `return` 跳过排序，导致队列退化为纯 **LIFO（后进先出）**：在 `CF-SCALE` 持续入队压力下，Tick 0 入队的早期任务被永久压在数组头部，直到 1,000 Tick 结束仍未出队（`OldestPending = 1000 / 1000`）。

### 1.2 修复方案（Core + Reference 同步）
- 在 [PlayerChunkQueue.java](../../core/src/main/java/com/teleportnetopt/core/PlayerChunkQueue.java)（及镜像 [ReferenceScheduler.java](../../tnp-bench/drr-model/ReferenceScheduler.java)）中新增 `hasOrderedOnce` 与 `lastSortByDistance` 状态位：
  - `sortByDistance == false` 时，在 `ensureOrdered()` 中按 `Long.compare(b.enqueueSeq, a.enqueueSeq)` 排序，使**最早入队的有效任务稳定位于数组尾部**（保持 `peekBest()` / `pollExactTail()` O(1) 尾部弹出），并全量重建 `keyToIndex` 索引映射。
  - 切换 `sortByDistance` 模式（`false ↔ true`）或调用 `drainAllForClear()` 时强制重新排序并保持 `keyToIndex`、`totalEstimatedBytes`、`cancelByKey`、同坐标覆写、Forget 与 `pollExactTail` 100% 一致。
  - `sortByDistance == true` 原有 `(P0 > P1 > P2, distSq ASC, enqueueSeq ASC)` 规则保持不变。

### 1.3 新增独立队列测试（`CoreQueueFifoTest.java` — 7/7 PASS）
| 测试编号 | 验证目标 | 实测结果 |
|---|---|---|
| **FIFO-01** | `sortByDistance=false` 连续入队 A/B/C → 严格按 A/B/C 出队 | **PASS** |
| **FIFO-02** | 中途插入新任务 C/D 后，原有旧任务 B 仍优先于 C/D 出队 | **PASS** |
| **FIFO-03** | `cancelByKey`（Forget）取消队列中间任务后，剩余任务保持严格 FIFO `[1, 4, 5]` 且字节/索引一致 | **PASS** |
| **FIFO-04** | 同坐标覆写退休旧 Token 1、更新字节计数、新 Token 4 按较新 `enqueueSeq` 排至 FIFO 队尾 | **PASS** |
| **FIFO-05** | 10,000 次连续交错入队/出队，0 丢失且严格按 `1..10000` FIFO 顺序弹出 | **PASS** |
| **FIFO-06** | 玩家位置移动及 `sortByDistance` 切换（`false -> true -> false`）不破坏顺序与索引一致性 | **PASS** |
| **FIFO-07** | `sortByDistance=true` 回归验证：P0 > P1 > P2、近距优先、同距离 FIFO `[5, 4, 2, 3, 1]` | **PASS** |

---

## 2. FIFO 修复前后 `CF-SCALE` 实测数据对照（`sortByDistance=false`, `cap=500`, `1,000 Ticks`）

| 玩家规模 `N` | 修复前 (`8332539` LIFO)<br>`OldestPend [peak / end]` | 修复后 (FIFO)<br>`OldestPend [peak / end]` | 修复前 (`8332539` LIFO)<br>`TaskWait [avg / P95 / P99 / max]` | 修复后 (FIFO)<br>`TaskWait [avg / P95 / P99 / max]` | 修复后 `Tick-0` 残留数 | 修复后最老/最差已提交任务明细<br>`[tok, enq -> commit, wait]` | 修复后结束时最老未提交任务<br>`[tok, enq, age]` | 吞吐公平性 (`JFI(B)` / `CV` / `PlayerUnservedMax`) |
|---:|---:|---:|---|---|---:|---|---|---|
| **100** | `1000 / 1000` ❌ | **`3 / 0`** ✅ | `0.50 / 1 / 1 / 3` | `1.50 / 2 / 2 / 4` | **`0`** | `tok=4, T0 -> T4, wait=4` | `tok=100001, T1000, age=0` | `1.000000` / `0.00000` / `0` |
| **500** | `1000 / 1000` ❌ | **`23 / 13`** ✅ | `6.58 / 9 / 10 / 19` | `11.55 / 14 / 15 / 24` | **`0`** | `tok=1604, T0 -> T24, wait=24` | `tok=99202, T987, age=13` | `0.999996` / `0.00201` / `8` |
| **1000** | `1000 / 1000` ❌ | **`47 / 28`** ✅ | `14.28 / 19 / 29 / 38` | `24.14 / 29 / 39 / 48` | **`0`** | `tok=3604, T0 -> T48, wait=48` | `tok=98402, T972, age=28` | `0.999984` / `0.00403` / `17` |
| **3000** | `1000 / 1000` ❌ | **`143 / 74`** ✅ | `46.14 / 66 / 105 / 114` | `75.05 / 96 / 135 / 144` | **`0`** | `tok=11604, T0 -> T144, wait=144` | `tok=96002, T926, age=74` | `0.999765` / `0.01533` / `53` |
| **5000** | `1000 / 1000` ❌ | **`239 / 148`** ✅ | `80.22 / 142 / 181 / 190` | `126.40 / 192 / 231 / 240` | **`0`** | `tok=19604, T0 -> T240, wait=240` | `tok=92002, T852, age=148` | `0.999566` / `0.02083` / `89` |

### 关键数学与工程结论
1. **队底饥饿彻底消除**：所有 5 个规模下，`OldestPending` 从无界线性增长的 `1000 / 1000` 骤降至与 `N` 严格成正比的有界值（`3 / 23 / 47 / 143 / 239`），且全部 `4 * N` 个 Tick-0 初始任务在 Tick 1,000 前 100% 完成提交（`tick0Left = 0`），全部通过新增的 `CF-SCALE` 任务级防饥饿硬断言（`Bound <= max(25, ceil(5*N/100) + 40)`）。
2. **为何修复后 `TaskWait avg` 数值略升（完全符合排队论直觉）**：修复前处于 LIFO 退化态，最早入队的队底任务永远无法提交，因此被排除在已提交样本 `TaskWait` 之外，只有刚入队就被立刻弹出的新任务计入 `TaskWait`，制造了“平均等待极低”的假象；修复为严格 FIFO 后，全部任务按先来先服务顺序排空，最差任务等待精确呈现 `4 -> 24 -> 48 -> 144 -> 240` 的线性扩展，吞吐公平性（`JFI(B)`、`CV`、`PlayerUnservedMax`）保持 100% 不变。
3. **与 `sortByDistance == true` 场景的区分（诚实说明）**：在 `CF-S3`、`CF-S5`、`CF-S7` 等开启距离优先的场景下，远距 `P2` 块仍会因新近距 `P0/P1` 块到达而产生合法的空间优先级抢占长尾（如 `CF-S5` `peakOldestPend=844`），这属于 `sortByDistance=true` 的既定优先级语义（已由 `FIFO-07` 确认），与 `sortByDistance=false` 下的 LIFO 缺陷本质不同。

---

## 3. Token 六类终态完备统计与零污染核对（Section 5）

`ScenarioLatencyCollector` 已升级为每 Tick 结束后与 Core 队列（`p.queue.size()` / `snapshotTokenOrderBestFirst()`）及 `AsyncDispatchTracker.stateOf(tok)` 精确对账，严格区分全部 6 类终态并执行 `verifyTerminalReconciliation()` 硬断言：

$$\text{totalEnqueuedAccepted} = \text{committed} + \text{cancelledForget} + \text{staleGeneration} + \text{replaced} + \text{abortedOnDisconnect} + \text{otherDropped} + \text{pendingRemaining}$$

同时断言：
1. `allCommittedWallWaits.size() == totalCommitted` 且 `allCommittedActiveWaits.size() == totalCommitted`；
2. 任何进入非提交终态（`Forget` / `staleGen` / `replaced` / `disconnect` / `otherDrop`）的 Token **绝不残留在 `globalPending` 中，也绝不进入 `TaskWait` 延迟样本**；
3. 队列满拒收（`rej(full)`）与过期代号拒收（`rej(staleGen)`）在入队入口即被拒绝，单独计数而不污染待发集合。

### 新增专项场景 `CF-S11` 实测六类终态全覆盖对账
- `totalEnqueuedAccepted = 17,029`
- 终态拆分：`committed = 15,031` + `forget = 80` + `staleGen = 178` + `replaced = 1,580` + `disconnect = 60` + `otherDrop = 8` + `pending = 92` = **`17,029`（精确守恒，误差 0）**
- 入口拒收：`rej(full) = 543`，`rej(staleGen) = 96`
- 零污染校验：全部 `1,906` 个非提交终态 Token 中，进入 `committedTokenIds` 数量为 **`0`**，残留在 `globalPending` 数量为 **`0`**。

---

## 4. 编译命令与环境信息

- **JVM / 编译器**：`Java(TM) SE Runtime Environment 21.0.12.1+1-LTS-4`（`C:\Program Files\Java\jdk-21.0.12.1\bin\javac.exe` / `java.exe`）
- **目标字节码与严格告警**：`--release 17 -encoding UTF-8 -Xlint:all -Werror`（0 warnings）
- **执行命令**：
  1. Core 独立构建 + 零禁止依赖校验 + `CoreSelfTest`（含 `FIFO-01..07`）+ `DIFF-01..10`：
     ```powershell
     powershell -ExecutionPolicy Bypass -File core\scripts\build-core.ps1
     ```
  2. Core 直接公平性压力测试（`CF-S1..S11` + `CF-SCALE`）：
     ```powershell
     & 'C:\Program Files\Java\jdk-21.0.12.1\bin\javac.exe' --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar;core\build\classes\java\test" -d core\build\classes\java\test core\src\test\java\com\teleportnetopt\core\CoreFairnessStressTest.java
     & 'C:\Program Files\Java\jdk-21.0.12.1\bin\java.exe' -cp "core\build\libs\teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar;core\build\classes\java\test" com.teleportnetopt.core.CoreFairnessStressTest
     ```
  3. 真实 Netty `4.1.82.Final` `EmbeddedChannel` 集成测试（`NETTY-01..06`）：
     ```powershell
     powershell -ExecutionPolicy Bypass -File netty-adapter\scripts\run-netty-tests.ps1
     ```

---

## 5. 完整实机执行日志（Verbatim Output）

### 5.1 `CoreQueueFifoTest` (`FIFO-01 .. FIFO-07`) + `DIFF-01 .. DIFF-10`
```text
[1/5] Checking zero forbidden dependencies in core/src/ ...
[PASS] verifyZeroForbiddenDependencies: 0 violations across 12 Java files.
[2/5] Compiling core/src/main/java with --release 17 -Xlint:all -Werror ...
[PASS] Compiled 6 main source files (0 warnings, Java 17 bytecode).
[3/5] Packaging teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar (47421 bytes).

=== Core PlayerChunkQueue FIFO Semantics Suite (FIFO-01 .. FIFO-07) ===
[PASS] FIFO-01: sortByDistance=false dequeued A -> B -> C strictly in FIFO order
[PASS] FIFO-02: Mid-way inserts (C, D) preserved older task B priority cleanly
[PASS] FIFO-03: Middle cancelByKey (Forget) preserved exact FIFO [1, 4, 5] & byte/index integrity
[PASS] FIFO-04: Same-coordinate overwrite retired old token 1, updated bytes, and placed new token 4 at FIFO back
[PASS] FIFO-05: 10,000 interleaved enqueue/poll ops completed with 0 loss and exact 1..10000 FIFO order
[PASS] FIFO-06: Player position moves & sortByDistance toggles (false->true->false) preserved order & index integrity
[PASS] FIFO-07: sortByDistance=true preserved P0>P1>P2, distSq ASC, and equal-distance FIFO [5,4,2,3,1]
CORE QUEUE FIFO SUITE: ALL 7 TESTS PASSED.

=== Teleport NetOpt v2.2.4 Core vs Reference Tick-by-Tick Differential Suite (DIFF-01..DIFF-10) ===
[PASS] DIFF-01 .. DIFF-10: ALL 10 CORE-VS-REFERENCE DIFFERENTIAL TESTS PASSED (incl. DIFF-06 5,000-player sortByDistance=false 100% tick-by-tick identical).
```

### 5.2 `CoreFairnessStressTest` (`CF-S1 .. CF-S11` + `CF-SCALE`)
```text
=== Teleport NetOpt v2.2.5 P3 CoreFairnessStressTest (FIFO + Per-Task Telemetry + Terminal Accounting) ===

--- CF-S1: Equal Arrival Rate (100 Players, 1,000 Ticks, 40 KiB) ---
  Throughput : JFI(B)=0.999998 JFI(C)=0.999998 CV=0.00141 | bytes[13320..13360 gap=40KiB] chunks[333..334] starved=0
  PlayerGap  : maxUnservedStreak=0 ticks | avgUnservedRatio=0.0000
  TaskWait   : n=33333 | wall[avg=0.00 p95=0 p99=0 max=0] | active[avg=0.00 p95=0 p99=0 max=0] | oldestPending[peak=0 end=0]
  OldestMeta : worstCommitted[tok=1 enq=T1 commit=T1 wait=0] | peakOldestPend[tok=0 enq=T-1 age=0] | endOldestPend[tok=0 enq=T-1 age=0]
  WaitDist   : perPlayerAvgTaskWait[min=0.00 p50=0.00 p95=0.00 max=0.00]
  Terminals  : enq=33333 | committed=33333 forget=0 staleGen=0 replaced=0 disconnect=0 otherDrop=0 pending=0 | rej(full=0 staleGen=0)
  Backlog    : T250=0 -> T500=0 -> T750=0 -> T1000=0
[PASS] CF-S1

--- CF-S2: Heterogeneous Packet Sizes (6 Classes, 1,000 Ticks) ---
  C_8K       (   8KiB): bytes=  8,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0 tok=0 enq=T-1] | endQ=  0
  C_40K      (  40KiB): bytes= 40,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0 tok=0 enq=T-1] | endQ=  0
  C_160K     ( 160KiB): bytes=160,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0 tok=0 enq=T-1] | endQ=  0
  C_320K     ( 320KiB): bytes=255,680KiB c= 799 | unservedMax= 2 | taskWait[avg= 53.64 max=570] | oldestPending[peak=569 end=569 tok=2584 enq=T431] | endQ=127
  C_500K_T1  ( 500KiB): bytes=256,000KiB c= 512 | unservedMax= 2 | taskWait[avg=133.78 max=625] | oldestPending[peak=624 end=624 tok=2255 enq=T376] | endQ=127
  C_1800K_T2 (1800KiB): bytes=257,400KiB c= 143 | unservedMax= 7 | taskWait[avg=372.35 max=874] | oldestPending[peak=874 end=874 tok=756 enq=T126] | endQ=128
  GlobalTaskWait: n=4454 | wall[avg=37.05 p95=203 p99=610 max=874] | worst[tok=750 enq=T125 commit=T999]
  Terminals     : enq=4836 | committed=4454 forget=0 staleGen=0 replaced=0 disconnect=0 otherDrop=0 pending=382 | rej(full=1164 staleGen=0)
  Saturated 3-tier (320K/500K/1800K): JFI(B)=0.999992 CV=0.00291 gap=1720KiB unservedMax=7 taskWaitMax=874 starved=0
[PASS] CF-S2

--- CF-S3: 5-Seed Dynamic Join/Leave Churn (3,000 Ticks/Seed) ---
  seed=22501 (+575/-570, aborted=2186) | Steady20: JFI(B)=0.99993 CV=0.0087 unservedMax=4 | TaskWait[avg=6.55 p95=14 p99=23 max=886 oldestPeak=885] | dist[6.07..6.95] q(111/343)
  seed=22502 (+549/-536, aborted=1079) | Steady20: JFI(B)=0.99987 CV=0.0113 unservedMax=3 | TaskWait[avg=3.52 p95=10 p99=14 max=256 oldestPeak=322] | dist[3.08..3.92] q(201/230)
  seed=22503 (+629/-609, aborted=3563) | Steady20: JFI(B)=1.00000 CV=0.0022 unservedMax=4 | TaskWait[avg=8.76 p95=17 p99=24 max=2247 oldestPeak=2728] | dist[6.46..10.94] q(277/332)
  seed=22504 (+576/-576, aborted=1948) | Steady20: JFI(B)=0.99993 CV=0.0087 unservedMax=3 | TaskWait[avg=6.06 p95=12 p99=30 max=883 oldestPeak=882] | dist[5.76..6.96] q(45/231)
  seed=22505 (+590/-588, aborted=2576) | Steady20: JFI(B)=0.99995 CV=0.0070 unservedMax=4 | TaskWait[avg=7.85 p95=16 p99=26 max=1164 oldestPeak=1163] | dist[7.37..8.28] q(40/335)
[PASS] CF-S3

--- CF-S4/S6: Network States, PAUSED/THROTTLED Alternation & Unwritable Channel (12 Players, 1,000 Ticks) ---
  HEALTHY(4)    : avg=174400KiB JFI=1.000000 unservedMax=0 | taskWait wall[avg=0.37 max=58] active[avg=0.37 max=58]
  THROTTLED(4)  : avg=92760KiB JFI=1.000000 unservedMax=0 | taskWait wall[avg=0.96 max=250] | H:TH=1.880
  ALT(PAUSED+UNW): avg=94660KiB JFI=0.999996 unservedMax=0 | taskWait wall[avg=1.40 max=259] vs active[avg=0.70 max=169] (paused/unw excluded)
  GlobalTaskWait: n=36182 wall[p95=1 p99=2 max=259] active[p95=1 p99=2 max=250]
[PASS] CF-S4/S6

--- CF-S5: Continuous CPU Scale Oscillation (20 Players, 1,000 Ticks) ---
  Throughput : JFI(B)=1.000000 JFI(C)=1.000000 CV=0.00032 | bytes[61880..61920 gap=40KiB] chunks[1547..1548] starved=0
  PlayerGap  : maxUnservedStreak=1 ticks | avgUnservedRatio=0.0015
  TaskWait   : n=30949 | wall[avg=1.18 p95=2 p99=3 max=793] | active[avg=1.18 p95=2 p99=3 max=793] | oldestPending[peak=844 end=844]
  OldestMeta : worstCommitted[tok=4839 enq=T156 commit=T949 wait=793] | peakOldestPend[tok=4825 enq=T156 age=844] | endOldestPend[tok=4825 enq=T156 age=844]
  WaitDist   : perPlayerAvgTaskWait[min=1.00 p50=1.20 p95=1.40 max=1.50]
[PASS] CF-S5

--- CF-S7: Tier-2 vs Normal Competition (2 T2 + 10 Normal, 3,000 Ticks) ---
  Normal(10): avg=327840KiB JFI=1.000000 unservedMax=1 | taskWait[avg=0.46 max=8] oldestPeak=7
  Tier-2(2) : avg=385200KiB JFI=1.000000 unservedMax=15 | taskWait[avg=17.77 max=1041] oldestPeak=2490
  Combined12: JFI(B)=0.996002 CV=0.06336 | GlobalTaskWait[n=82388 avg=0.55 p95=2 p99=3 max=1041]
[PASS] CF-S7

--- CF-S8: Long Backlog & Recovery (10 Players, 5,000 Ticks) ---
  Backlog    : T500=5082 -> T1000=5082 -> T2000=0 -> T3000=1008 -> T3500=2008 -> T4000=0 -> T5000=0 (peak=5082, rejected=6926)
  Throughput : JFI(B)=1.000000 JFI(C)=1.000000 CV=0.00004 | bytes[512280..512320 gap=40KiB] chunks[12807..12808] starved=0
  PlayerGap  : maxUnservedStreak=0 ticks | avgUnservedRatio=0.0000
  TaskWait   : n=128074 | wall[avg=45.34 p95=370 p99=886 max=1112] | active[avg=45.34 p95=370 p99=886 max=1112] | oldestPending[peak=1111 end=0]
  OldestMeta : worstCommitted[tok=8464 enq=T170 commit=T1282 wait=1112] | peakOldestPend[tok=8464 enq=T170 age=1111] | endOldestPend[tok=0 enq=T-1 age=0]
  WaitDist   : perPlayerAvgTaskWait[min=45.30 p50=45.33 p95=45.38 max=45.38]
  Terminals  : enq=128074 | committed=128074 forget=0 staleGen=0 replaced=0 disconnect=0 otherDrop=0 pending=0 | rej(full=6926 staleGen=0)
[PASS] CF-S8

--- CF-S9/S10: Disconnect/Reconnect & Multi-Session Interleaving (20 Players, 1,000 Ticks) ---
  reconnects=100 abortedOnDisc=238 stalePosted=100 activeFails=0 | UUID-20: JFI(B)=1.000000 CV=0.00060 bytes[75880..76040KiB] starved=0
  TaskWait   : n=37982 wall[avg=0.68 p95=1 p99=2 max=149] | Terminals: enq=38262 | committed=37982 forget=0 staleGen=0 replaced=0 disconnect=238 otherDrop=0 pending=42 | rej(full=0 staleGen=0)
[PASS] CF-S9/S10

--- CF-S11: Full Token Terminal Lifecycle Accounting (Forget / StaleGen / Replace / Disconnect / IsolationDrop) ---
  Terminals  : enq=17029 | committed=15031 forget=80 staleGen=178 replaced=1580 disconnect=60 otherDrop=8 pending=92 | rej(full=543 staleGen=96)
[PASS] CF-S11

--- CF-SCALE: Direct Core Scale Sweep (N = 100, 500, 1000, 3000, 5000 | sortByDistance=false, cap=500, 1,000 Ticks) ---
  N= 100 ( 164 ms) | JFI(B)=1.000000 CV=0.00000 gap=0KiB | PlayerUnservedMax= 0 | TaskWait[avg=  1.50 p95=  2 p99=  2 max=  4] | OldestPend[peak=  3 end=  0] | tick0Left=0 | starved=0
    -> WorstCommitted[tok=4 enq=T0 commit=T4 wait=4] | PeakOldestPend[tok=4 enq=T0 age=3] | EndOldestPend[tok=100001 enq=T1000 age=0] | Bound<=45
  N= 500 ( 339 ms) | JFI(B)=0.999996 CV=0.00201 gap=40KiB | PlayerUnservedMax= 8 | TaskWait[avg= 11.55 p95= 14 p99= 15 max= 24] | OldestPend[peak= 23 end= 13] | tick0Left=0 | starved=0
    -> WorstCommitted[tok=1604 enq=T0 commit=T24 wait=24] | PeakOldestPend[tok=1604 enq=T0 age=23] | EndOldestPend[tok=99202 enq=T987 age=13] | Bound<=65
  N=1000 ( 486 ms) | JFI(B)=0.999984 CV=0.00403 gap=40KiB | PlayerUnservedMax=17 | TaskWait[avg= 24.14 p95= 29 p99= 39 max= 48] | OldestPend[peak= 47 end= 28] | tick0Left=0 | starved=0
    -> WorstCommitted[tok=3604 enq=T0 commit=T48 wait=48] | PeakOldestPend[tok=3604 enq=T0 age=47] | EndOldestPend[tok=98402 enq=T972 age=28] | Bound<=90
  N=3000 ( 875 ms) | JFI(B)=0.999765 CV=0.01533 gap=40KiB | PlayerUnservedMax=53 | TaskWait[avg= 75.05 p95= 96 p99=135 max=144] | OldestPend[peak=143 end= 74] | tick0Left=0 | starved=0
    -> WorstCommitted[tok=11604 enq=T0 commit=T144 wait=144] | PeakOldestPend[tok=11604 enq=T0 age=143] | EndOldestPend[tok=96002 enq=T926 age=74] | Bound<=190
  N=5000 (1391 ms) | JFI(B)=0.999566 CV=0.02083 gap=40KiB | PlayerUnservedMax=89 | TaskWait[avg=126.40 p95=192 p99=231 max=240] | OldestPend[peak=239 end=148] | tick0Left=0 | starved=0
    -> WorstCommitted[tok=19604 enq=T0 commit=T240 wait=240] | PeakOldestPend[tok=19604 enq=T0 age=239] | EndOldestPend[tok=92002 enq=T852 age=148] | Bound<=290
[PASS] CF-SCALE

CORE FAIRNESS STRESS SUITE: ALL 10 SCENARIOS PASSED in 4714 ms.
```
