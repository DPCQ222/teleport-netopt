# Teleport NetOpt v2.2.5 — Direct Core Fairness Stress Test Results (P3 — Fixed Waiting-Time Telemetry)

> **被测对象**：直接驱动纯 Java 17 Core [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java)（**零修改生产源码、零修改 Core DRR 调度算法**）  
> **测试源码**：[CoreFairnessStressTest.java](../../core/src/test/java/com/teleportnetopt/core/CoreFairnessStressTest.java)  
> **执行环境**：`JDK 21.0.12.1 LTS`（`--release 17 -Xlint:all -Werror`），总耗时 **`4,523 ms`**，**9/9 场景组合 PASS**，`CoreSelfTest`、`DIFF-01..10` 与真实 Netty `4.1.82.Final` `NETTY-01..06` 全量回归 PASS。  
> **边界声明**：本报告为纯 Java Core 独立压力测试结果，**不等同于真实 Forge 47.4.29 服务端网络测试**。

---

## 1. 修复说明：两类等待时间指标严格分离与生命周期统计规则

旧版 `WaitTracker.recordTick()` 只要玩家在某 Tick 获得 ≥1 个区块就将 `currentWait` 清零，导致在持续积压场景（如 `CF-S8` 峰值 5,082 块积压）中将真实排队延迟掩盖为 `maxWait = 0`。本次修复仅修改测试采集层（`ScenarioLatencyCollector` + `PlayerTelemetry`），**基于每个真实 `dispatchToken` 的入队与提交记录直接计算**，严格区分两类指标：

### 1.1 指标定义
1. **玩家级连续未获服务时间（`PlayerUnserved`）**：
   - `playerMaxUnservedTicks`：玩家处于活跃可调度状态且队列非空时，连续收到 `0` 个区块的最大 Tick 数；
   - `playerAvgUnservedRatio`：活跃积压 Tick 中未获服务的比例。
2. **任务级真实排队等待时间（`TaskWait`，按 `dispatchToken` 精确追踪）**：
   - **墙钟等待（`wall`）**：`commitTick - enqueueTick`；
   - **活跃可调度等待（`active`）**：`commitActiveClock - enqueueActiveClock`（剔除 `NET_PAUSED` / 不可写冻结期）；
   - 输出全体已提交任务的 **`avg` / `P95` / `P99` / `max`**；
   - 输出每名玩家**最老未提交任务年龄**（`oldestPending`: 全程峰值 `peak` 与结束时刻 `end`，经由 `LinkedHashMap` O(1) 实时追踪）；
   - 输出**跨玩家等待时间分布**（`perPlayerAvgTaskWait`: `min` / `P50` / `P95` / `max`）。

### 1.2 特殊生命周期统计规则（暂停 / 不可写 / 断连 / 退出 / 满队）
- **暂停（`NET_PAUSED`）与不可写（`CHANNEL_UNWRITABLE`）**：玩家 `activeClock` 冻结，但墙钟 `tick` 照常推进；因此 `wall` 如实反映客户端卡顿导致的总耗时，`active` 剥离客户端侧停滞以反映调度器自身排队延迟；同时暂停/不可写 Tick 不计入 `PlayerUnserved`。
- **断连与退出（`onPlayerDisconnect`）**：该会话所有未提交的 `dispatchToken` 从待发集合移除并计入 `abortedOnDisconnectTasks`，**绝不伪造为已完成延迟样本**，且立即从在线玩家 `oldestPending` 中清除。
- **同坐标覆写与满队拒收**：若同 `(cx, cz)` 被新任务覆写，旧 `dispatchToken` 移出并计入 `replacedTasks`；若队列满导致 `enqueueChunk` 返回 `-1`，计入 `enqueueRejected`，不进入等待集合。

---

## 2. 修复前后指标对照表（核心缺陷暴露对比）

| 场景 | 修复前旧指标 (`maxWait`) | 修复后：`PlayerUnservedMax` | 修复后：真实 `TaskWait` (`avg / P95 / P99 / max`, wall) | 修复后：`OldestPending` (`peak / end`) | 暴露出的真实物理现象 |
|---|---:|---:|---|---|---|
| **CF-S1** (100人等到达率) | `0` | `0` | `0.00 / 0 / 0 / 0` | `0 / 0` | 无积压，两类指标一致 |
| **CF-S2** (6档异构尺寸) | 轻=`1`, 320K=`2`, T1=`2`, T2=`7` | 轻=`1`, 320K=`2`, T1=`2`, T2=`7` | 轻=`0.14 / max 1`; 320K=`53.64 / max 570`; T1=`133.78 / max 625`; T2=`372.35 / max 874`；全员 `37.05 / 203 / 610 / 874` | 320K=`569`; T1=`624`; T2=`874` | **旧指标严重低估饱和队列延迟**：玩家每 2～7t 发 1 块，但单个排队任务在满队列下真实等待高达 `570～874 ticks` |
| **CF-S3** (5种子动荡 3,000t) | `3～4` | `3～4` | `avg 3.52～8.76` / `P95 10～17` / `P99 14～30` / **`max 256～2,247`** | `peak 322～2,728` | **暴露距离排序长尾抢占**：均值/P95 很低（≤17t），但远距旧任务在持续近距新任务到达下被推迟至尾部长尾 |
| **CF-S4/S6** (PAUSED+UNW) | `0` | `0` | H:`avg 0.37/max 58`; TH:`avg 0.96/max 250`; ALT:`wall avg 1.40/max 259` vs **`active avg 0.70/max 169`** | — | 成功剥离暂停与不可写冻结时间，精确区分墙钟与活跃等待 |
| **CF-S5** (CPU 震荡) | `1` | `1` | `1.18 / 2 / 3 / 793` | `844 / 844` | P99 仅 3t，但单个远距旧块在持续补货下等待 793t |
| **CF-S7** (2 T2 + 10 Norm) | Norm=`1`, T2=`15` | Norm=`1`, T2=`15` | Norm:`avg 0.46/max 8`; T2:`avg 17.77/max 1,041`; 全员 `0.55 / 2 / 3 / 1,041` | Norm=`7`; T2=`2,490` | 普通流真实任务延迟极低（max 8t），Tier-2 在 2 块轮换下单个远块最长待 1,041t |
| **CF-S8** (5,000t 长积压恢复) | **`0`（严重误导！）** | `0` | **`45.34 / 370 / 886 / 1,112`**（分布 `45.30..45.38`） | **`1,111 / 0`** | **最典型掩盖案例**：旧指标报 `0`，真实单任务延迟高达 `P99 = 886 / max = 1,112 ticks`，且恢复期全部排空至 `end = 0` |
| **CF-S9/S10** (100 重连) | 未统计 | — | `0.68 / 1 / 2 / 149`（`abortedOnDisc = 238`） | — | 断连未发任务单独记入 `abortedOnDisc`，不污染完成延迟 |
| **CF-SCALE N=100** | `0` | `0` | `0.50 / 1 / 1 / 3` | **`1000 / 1000`** | **重大发现：暴露 `sortByDistance=false` 时的 LIFO 队底饥饿缺陷！（详见第 3 节）** |
| **CF-SCALE N=500** | `8` | `8` | `6.58 / 9 / 10 / 19` | **`1000 / 1000`** | 同上（`sortByDistance=false`） |
| **CF-SCALE N=1000** | `17` | `17` | `14.28 / 19 / 29 / 38` | **`1000 / 1000`** | 同上（`sortByDistance=false`） |
| **CF-SCALE N=3000** | `53` | `53` | `46.14 / 66 / 105 / 114` | **`1000 / 1000`** | 同上（`sortByDistance=false`） |
| **CF-SCALE N=5000** | `89` | `89` | `80.22 / 142 / 181 / 190`（分布 `75.3..84.4`） | **`1000 / 1000`** | 同上（`sortByDistance=false`） |

---

## 3. 本次指标修复暴露出的两项真实工程发现（未擅自修改 Core 算法，如实呈报审查）

1. **【发现 A — 实际缺陷】`sortByDistance == false` 时 `PlayerChunkQueue` 退化为 LIFO（栈序），导致队底最早任务永久滞留（`OldestPending = 1000 / 1000`）**：
   - **根因定位**：`PlayerChunkQueue.enqueue()` 将新元素追加到 `ArrayList items` 尾部，`peekBest()` / `pollExactTail()` 从 `items` 尾部出队。当 `sortByDistance == true` 时，`ensureOrdered()` 按 `(priority DESC, distSq DESC, enqueueSeq DESC)` 排序将最优/最早任务放到尾部（同距离下为 FIFO）；但当 `sortByDistance == false` 时（如 `CF-SCALE` 配置），`ensureOrdered()` 直接 `return` 不排序，导致队列变为纯 **LIFO**：只要队列未完全排空，Tick 0 入队的第 0 号任务会在 `items[0]` 处一直等到模拟结束（`oldestPendingAge = 1,000 ticks`），且完全无法被 `JFI = 1.000000` 或 `PlayerUnservedMax = 0` 发现！
   - **处置原则**：严格遵守本任务书禁止项（不擅自改动 Core 调度算法），完整记录该实测现象供人工审查；建议在后续独立修复单中为 `sortByDistance == false` 路径保持 FIFO 语义（例如在 `ensureOrdered()` 中按 `enqueueSeq DESC` 排序或单独维护 FIFO 弹出路径）。
2. **【发现 B — 设计权衡】`sortByDistance == true` 且队列持续非空时的空间距离抢占长尾**：
   - 在 `CF-S3`、`CF-S5`、`CF-S7` 中，尽管 95%～99% 的任务在 2～30 ticks 内送达（`P95 ≤ 17`, `P99 ≤ 30`），但少数远距区块在持续不断的新近距区块入队时会被反复抢占（`max = 256～2,247 ticks`）。这与 Minecraft 近处区块优先加载的既定策略一致，但也提示未来若希望限制极端远距块长尾，可在后续版本评估老化提升（Aging）机制。

---

## 4. 完整实机执行日志（Verbatim Output）

```text
=== Teleport NetOpt v2.2.5 P3 CoreFairnessStressTest (Fixed Per-Task & Unserved Telemetry) ===

--- CF-S1: Equal Arrival Rate (100 Players, 1,000 Ticks, 40 KiB) ---
  Throughput : JFI(B)=0.999998 JFI(C)=0.999998 CV=0.00141 | bytes[13320..13360 gap=40KiB] chunks[333..334] starved=0
  PlayerGap  : maxUnservedStreak=0 ticks | avgUnservedRatio=0.0000
  TaskWait   : n=33333 | wall[avg=0.00 p95=0 p99=0 max=0] | active[avg=0.00 p95=0 p99=0 max=0] | oldestPending[peak=0 end=0]
  WaitDist   : perPlayerAvgTaskWait[min=0.00 p50=0.00 p95=0.00 max=0.00]
  Backlog    : T250=0 -> T500=0 -> T750=0 -> T1000=0
[PASS] CF-S1

--- CF-S2: Heterogeneous Packet Sizes (6 Classes, 1,000 Ticks) ---
  C_8K       (   8KiB): bytes=  8,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0] | endQ=  0
  C_40K      (  40KiB): bytes= 40,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0] | endQ=  0
  C_160K     ( 160KiB): bytes=160,000KiB c=1000 | unservedMax= 1 | taskWait[avg=  0.14 max=  1] | oldestPending[peak=  0 end=  0] | endQ=  0
  C_320K     ( 320KiB): bytes=255,680KiB c= 799 | unservedMax= 2 | taskWait[avg= 53.64 max=570] | oldestPending[peak=569 end=569] | endQ=127
  C_500K_T1  ( 500KiB): bytes=256,000KiB c= 512 | unservedMax= 2 | taskWait[avg=133.78 max=625] | oldestPending[peak=624 end=624] | endQ=127
  C_1800K_T2 (1800KiB): bytes=257,400KiB c= 143 | unservedMax= 7 | taskWait[avg=372.35 max=874] | oldestPending[peak=874 end=874] | endQ=128
  GlobalTaskWait: n=4454 | wall[avg=37.05 p95=203 p99=610 max=874] | enqueueRejected=1164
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
  WaitDist   : perPlayerAvgTaskWait[min=45.30 p50=45.33 p95=45.38 max=45.38]
[PASS] CF-S8

--- CF-S9/S10: Disconnect/Reconnect & Multi-Session Interleaving (20 Players, 1,000 Ticks) ---
  reconnects=100 abortedOnDisc=238 stalePosted=100 activeFails=0 | UUID-20: JFI(B)=1.000000 CV=0.00060 bytes[75880..76040KiB] starved=0
  TaskWait   : n=37982 wall[avg=0.68 p95=1 p99=2 max=149]
[PASS] CF-S9/S10

--- CF-SCALE: Direct Core Scale Sweep (N = 100, 500, 1000, 3000, 5000 | cap=500, 1,000 Ticks) ---
  N= 100 ( 106 ms) | JFI(B)=1.000000 CV=0.00000 gap=0KiB | PlayerUnservedMax= 0 | TaskWait[avg=  0.50 p95=  1 p99=  1 max=  3] | OldestPend[peak=1000 end=1000] | Dist[0.5..0.5] starved=0
  N= 500 ( 280 ms) | JFI(B)=0.999996 CV=0.00201 gap=40KiB | PlayerUnservedMax= 8 | TaskWait[avg=  6.58 p95=  9 p99= 10 max= 19] | OldestPend[peak=1000 end=1000] | Dist[6.5..6.6] starved=0
  N=1000 ( 380 ms) | JFI(B)=0.999984 CV=0.00403 gap=40KiB | PlayerUnservedMax=17 | TaskWait[avg= 14.28 p95= 19 p99= 29 max= 38] | OldestPend[peak=1000 end=1000] | Dist[14.1..14.4] starved=0
  N=3000 ( 825 ms) | JFI(B)=0.999765 CV=0.01533 gap=40KiB | PlayerUnservedMax=53 | TaskWait[avg= 46.14 p95= 66 p99=105 max=114] | OldestPend[peak=1000 end=1000] | Dist[45.0..47.3] starved=0
  N=5000 (1477 ms) | JFI(B)=0.999566 CV=0.02083 gap=40KiB | PlayerUnservedMax=89 | TaskWait[avg= 80.22 p95=142 p99=181 max=190] | OldestPend[peak=1000 end=1000] | Dist[75.3..84.4] starved=0
[PASS] CF-SCALE

CORE FAIRNESS STRESS SUITE: ALL 9 SCENARIOS PASSED in 4523 ms.
```
