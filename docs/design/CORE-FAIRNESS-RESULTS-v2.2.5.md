# Teleport NetOpt v2.2.5 — Direct Core Fairness Stress Test Results (P3)

> **被测对象**：直接驱动纯 Java 17 Core [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java)（**独立于 `drrmodel.ReferenceScheduler`**）  
> **测试源码**：[CoreFairnessStressTest.java](../../core/src/test/java/com/teleportnetopt/core/CoreFairnessStressTest.java)  
> **执行环境**：`JDK 21.0.12.1 LTS`（`--release 17 -Xlint:all -Werror`），总耗时 **`3,720 ms`**，**9/9 场景组合（覆盖全部 10 类工况、5 玩家规模、3 运行周期、5 固定随机种子）全部 PASS**。  
> **零架构污染确认**：`verifyZeroForbiddenDependencies` 扫描 `core/src/` 11 个 Java 文件，0 违规。

---

## 1. 场景总览矩阵

| 场景编号 | 工况覆盖 | 规模与周期 | 固定种子 | JFI (Bytes) | 变异系数 CV | Max-Min 差距 | 最大连续等待 | 平均等待比 | 饥饿人数 | 结论 |
|---|---|---|---|---:|---:|---:|---:|---:|---:|---|
| **CF-S1** | 1. 相同任务到达率 | 100 玩家 / 1,000t | 确定性 | `0.999998` | `0.00141` | `40 KiB` (1c) | `0` | `0.0000` | 0 | **PASS** |
| **CF-S2** | 2. 异构区块包大小（8～1800 KiB） | 6 档 / 1,000t | 确定性 | 饱和3档 `0.999992` | `0.00291` | `1,720 KiB` | 轻=1 / T2=7 | 轻=0.143 / T2=0.857 | 0 | **PASS** |
| **CF-S3** | 3. 动态加入/退出（5 随机种子） | 20 稳态 + 动荡 / 3,000t×5 | `22501..22505` | `0.99987～1.00000` | `0.0022～0.0113` | `1,360～6,384 KiB` | `3～4` | `0.345～0.479` | 0 | **PASS** |
| **CF-S4/S6** | 4 & 6. 网络状态切换 + PAUSED/THROTTLED 交替 | 12 玩家 / 1,000t | 确定性 | 各组 `1.000000` | `0.00000～0.00011` | H:TH = `1.905` | `0` | `0.000` | 0 | **PASS** |
| **CF-S5** | 5. CPU Scale 连续变化（0.50..1.00） | 20 玩家 / 1,000t | `22505` | `1.000000` | `0.00032` | `40 KiB` (1c) | `1` | `0.002` | 0 | **PASS** |
| **CF-S7** | 7. Tier-2 与 Normal 竞争 | 2 T2 + 10 Norm / 3,000t | 确定性 | Norm `1.000000` / T2 `1.000000` / 全12 `0.996002` | 全12 `0.06336` | — | Norm=1 / T2=15 | Norm=0.143 / T2=0.929 | 0 | **PASS** |
| **CF-S8** | 8. 长时间积压与恢复（5,000 Ticks） | 10 玩家 / 5,000t | 确定性 | `1.000000` | `0.00004` | `40 KiB` (1c) | `0` | `0.0000` | 0 | **PASS** |
| **CF-S9/S10** | 9 & 10. 断连重连 + 多 Session 交错 | 20 UUID (100 重连) / 1,000t | 确定性 | `1.000000` | `0.00060` | `160 KiB` | — | — | 0 | **PASS** |
| **CF-SCALE** | 全规模准入与调度扫描（cap=500） | **100 / 500 / 1000 / 3000 / 5000** / 1,000t | 确定性 | `0.999566～1.000000` | `0.00000～0.02083` | `0～40 KiB` (≤1c) | `0 / 8 / 17 / 53 / 89` | `0.000～0.981` | 0 | **PASS** |

---

## 2. 关键分析（不单靠 Jain 指数）

### 2.1 异构包大小分析（CF-S2）
```text
C_8K       (   8KiB): bytes=  8,000KiB chunks=1000 | maxWait= 1 avgWait=0.143 | endQ=  0 maxQ=  1
C_40K      (  40KiB): bytes= 40,000KiB chunks=1000 | maxWait= 1 avgWait=0.143 | endQ=  0 maxQ=  1
C_160K     ( 160KiB): bytes=160,000KiB chunks=1000 | maxWait= 1 avgWait=0.143 | endQ=  0 maxQ=  1
C_320K     ( 320KiB): bytes=255,680KiB chunks= 799 | maxWait= 2 avgWait=0.259 | endQ=127 maxQ=128
C_500K_T1  ( 500KiB): bytes=256,000KiB chunks= 512 | maxWait= 2 avgWait=0.488 | endQ=127 maxQ=128
C_1800K_T2 (1800KiB): bytes=257,400KiB chunks= 143 | maxWait= 7 avgWait=0.857 | endQ=128 maxQ=128
Saturated 3-tier (320K/500K/1800K): JFI(bytes)=0.999992 CV=0.00291 gap=1720KiB maxWait=7 starved=0
```
- 仅看 Dispatch 次数会出现误判（`1000` vs `143`），但结合**字节服务量 + 最大连续等待**可清晰证明：Core 调度器对轻量玩家保证即时排空（`maxWait = 1`），对达到带宽饱和的三类大包玩家（Normal 320K / Tier-1 500K / Tier-2 1800K）精确实现字节级公平（`255.7 / 256.0 / 257.4 MiB`，`CV = 0.00291`，`maxWait ≤ 7`）。

### 2.2 5,000 Tick 长期积压趋势（CF-S8）
```text
Backlog trend: T500=5082 -> T1000=5082 -> T2000=0 -> T3000=1008 -> T3500=2008 -> T4000=0 -> T5000=0 (peak=5082)
JFI(B)=1.000000 CV=0.00004 gap=40KiB maxWait=0 avgWait=0.0000 endQ=0 starved=0
```
- 两次持续高于全服预算的突发期（T1..1000 与 T2501..3500）结束后，队列均在恢复期完全排空至 `0`，未出现任何长期积压滚雪球或状态漂移。

### 2.3 100～5,000 玩家规模扫描与 `maxWait` 物理边界（CF-SCALE）
```text
N= 100 (  95 ms) | overload=   0/1000 | JFI(B)=1.000000 CV=0.00000 | bytes[40000..40000 gap=0KiB]  | maxWait= 0 avgWait=0.000 | starved=0
N= 500 ( 277 ms) | overload=   0/1000 | JFI(B)=0.999996 CV=0.00201 | bytes[7960..8000 gap=40KiB]   | maxWait= 8 avgWait=0.801 | starved=0
N=1000 ( 341 ms) | overload=1000/1000 | JFI(B)=0.999984 CV=0.00403 | bytes[3960..4000 gap=40KiB]   | maxWait=17 avgWait=0.901 | starved=0
N=3000 ( 747 ms) | overload=1000/1000 | JFI(B)=0.999765 CV=0.01533 | bytes[1280..1320 gap=40KiB]   | maxWait=53 avgWait=0.967 | starved=0
N=5000 (1130 ms) | overload=1000/1000 | JFI(B)=0.999566 CV=0.02083 | bytes[760..800 gap=40KiB]     | maxWait=89 avgWait=0.981 | starved=0
```
- **物理边界解读**：全服出口为 `G_c = 100 chunks/tick`，当 `N = 5000` 名玩家同时满载竞争时，理论平均每玩家每 `N / G_c = 50 ticks` 获得 1 个区块。实测所有 5,000 名玩家在 1,000 ticks 内均收到 `19` 或 `20` 块（`max-min gap = 40 KiB = 1 块`，`CV = 0.02083`，0 饥饿），`maxWait = 89 ticks`（受限于 `admissionRrOrder` 与 `normalRrOrder` 双环相位差，有界于 `< 2 × N / G_c`）。
- **结论**：当前 Core 调度算法已直接通过全部 9 组公平性压力场景，**未发现需要修改 DRR 调度算法的公平性缺陷**；仅在 `FairChunkScheduler` 中新增了共享同一核心路径的零快照高频入口 `drainTickNoSnapshot()` 以支撑 5,000 人级别压测与未来生产性能。

---

## 3. 5 种子动态动荡完整输出（CF-S3）

```text
seed=22501 | +join=575 -leave=570 | Steady-20: JFI(B)=0.99993 CV=0.0087 gap=5064KiB maxWait= 4 avgWait=0.400 | q(end=111,peak=343) starved=0
seed=22502 | +join=549 -leave=536 | Steady-20: JFI(B)=0.99987 CV=0.0113 gap=6384KiB maxWait= 3 avgWait=0.345 | q(end=201,peak=230) starved=0
seed=22503 | +join=629 -leave=609 | Steady-20: JFI(B)=1.00000 CV=0.0022 gap=1360KiB maxWait= 4 avgWait=0.479 | q(end=277,peak=332) starved=0
seed=22504 | +join=576 -leave=576 | Steady-20: JFI(B)=0.99993 CV=0.0087 gap=5736KiB maxWait= 3 avgWait=0.378 | q(end=45,peak=231) starved=0
seed=22505 | +join=590 -leave=588 | Steady-20: JFI(B)=0.99995 CV=0.0070 gap=4056KiB maxWait= 4 avgWait=0.424 | q(end=40,peak=335) starved=0
```
