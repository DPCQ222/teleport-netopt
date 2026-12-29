# Teleport NetOpt v2.2.4 — Fairness, Backlog & Admission Quantitative Report

> **数据来源**：全部指标均由本机 JDK 21.0.12.1 (`--release 17`) 实机执行 `FairnessSuite`（`FAIR-01`～`05`）、`ExtendedFairnessSuite`（`FAIR-06`～`10`）、`StressFairnessSuite`（`FAIR-11`～`14`）及 `BoundedMemoryAndAdmissionSuite`（`ADMIT-5000`）生成。所有原有断言完整保留，未放宽任何标准。

---

## 1. 全量公平性与压力测试矩阵（FAIR-01 ～ FAIR-14 + ADMIT-5000）

| 测试编号 | 场景与周期 | 负载特征 | 关键公平性指标 | 最大连续等待 | 饥饿 | 结论 |
|---|---|---|---|---:|---|---|
| **FAIR-01** | 双 Tier-2 持续竞争（100t） | 2 × 1800 KiB | `JFI = 0.9995`（22c vs 21c） | 4 | NO | **PASS** |
| **FAIR-02** | Tier-2 vs 普通流量（100t） | 2×T2 + 2×40 KiB | `JFI(all)=0.9949`, `JFI(Norm)=1.0000` | Norm=1, T2=4 | NO | **PASS** |
| **FAIR-03** | 10 普通 + 2 Tier-2（100t） | 12 玩家 | `JFI(all)=0.9983`, `JFI(Norm)=1.0000` | Norm=1, T2=13 | NO | **PASS** |
| **FAIR-04** | 动态加入/退出/暂停（80t） | 4 稳态 + 4 动态 | `JFI(Steady)=1.0000` | 0 | NO | **PASS** |
| **FAIR-05** | HEALTHY vs THROTTLED（100t） | 4 H + 4 TH | 吞吐比 `1.966`（规格 `2.000`） | 0 | NO | **PASS** |
| **FAIR-06** | 10,000t 双 Tier-2 长期竞争 | 2 × 1800 KiB | `JFI=1.000000`；间隔 `min=4, p50=5, p95=5, max=5` | 4 | NO | **PASS** |
| **FAIR-07** | 随机尺寸/到达率（2,000t） | 8 玩家 × 5 尺寸档 | 全 5 档尺寸覆发；非对称到达率 `JFI=0.8689` | 12 | NO | **PASS** |
| **FAIR-08** | 随机加入退出（2,000t） | 6 稳态 + 297入/294出 | `JFI(Steady-6)=1.000000` | 0 | NO | **PASS** |
| **FAIR-09** | 混合 P0/P1/P2/Tier-2（500t） | 12 玩家 | P0 Tick 4 排空；`JFI(P2)=1.00000`, `JFI(T2)=0.99991` | P2=1, T2=9 | NO | **PASS** |
| **FAIR-10** | 500t 长暂停与欠债恢复 | Slow(216KiB债)+Healthy | 500t 精确冻结；恢复 `216->24->0 KiB` 排空 | — | NO | **PASS** |
| **FAIR-11** | **5 随机种子稳定性（5×500t）** | 8 玩家 × 6 尺寸档 | `JFI = 0.9848～0.9925`；峰值积压 `17～28` | 7～10 | NO | **PASS** |
| **FAIR-12** | **等到达率异构尺寸（1,000t）** | 6 玩家（8/40/160/320/500/1800 KiB） | 轻量 3 档 100% 排空；饱和 3 档 **`JFI = 1.0000`** | 轻=1, T2=7 | NO | **PASS** |
| **FAIR-13** | **3,000t 队列积压趋势与恢复** | 10 玩家 4 阶段负载 | `T500=2522 -> T1000=0 -> T2500=1008 -> T3000=0`；`JFI=1.000000` | 0 | NO | **PASS** |
| **FAIR-14** | **多活跃人数准入扫描（5×1,000t）** | `N ∈ {100,500,1000,2500,5000}`（cap=500） | 全档 `Adm-JFI=1.000000`，`Disp-JFI=0.999566～1.000000` | 0～8 | NO | **PASS** |
| **ADMIT-5000** | 5,000 玩家超限动态压测（10,000t） | 5000+500入-500出+100暂停 | `Adm-JFI=1.000000`, `Disp-JFI=0.999983`, `maxUnadm=10` | 9 | NO | **PASS** |

---

## 2. v2.2.4 新增 P2 详细指标（FAIR-11 ～ FAIR-14）

### FAIR-11：5 随机种子随机到达与尺寸（每种子 500 ticks，8 玩家）
```text
seed=1001 | JFI=0.9885 | maxWait=10 | backlog(mid=0,  end=17, max=28) | starvation=NO
seed=2002 | JFI=0.9848 | maxWait= 7 | backlog(mid=1,  end=0,  max=17) | starvation=NO
seed=3003 | JFI=0.9925 | maxWait= 8 | backlog(mid=7,  end=12, max=20) | starvation=NO
seed=4004 | JFI=0.9906 | maxWait= 9 | backlog(mid=12, end=5,  max=22) | starvation=NO
seed=5005 | JFI=0.9875 | maxWait= 9 | backlog(mid=0,  end=6,  max=24) | starvation=NO
```

### FAIR-12：相同到达率（1 chunk/tick）、不同包尺寸（1,000 ticks）
```text
P_8K       (   8KiB): sent=  8,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
P_40K      (  40KiB): sent= 40,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
P_160K     ( 160KiB): sent=160,000KiB (1000c) | maxWait= 1 | endQ=  0 (maxQ=  1) | maxDebt=   0KiB
P_320K     ( 320KiB): sent=255,680KiB ( 799c) | maxWait= 2 | endQ=127 (maxQ=128) | maxDebt=   0KiB
P_500K_T1  ( 500KiB): sent=256,000KiB ( 512c) | maxWait= 2 | endQ=127 (maxQ=128) | maxDebt= 500KiB
P_1800K_T2 (1800KiB): sent=257,400KiB ( 143c) | maxWait= 7 | endQ=128 (maxQ=128) | maxDebt=1800KiB
Saturated-byte-share JFI (320K/500K/1800K)=1.0000 | All-6 JFI=0.7090 | starvation=NO
```
> **解读**：小包玩家（8K/40K/160K）受自身需求上限限制，在持续 Tier-1 与 Tier-2 压力下依然 100% 即时发完（`maxWait = 1`）；而高带宽需求的三类玩家（320K Normal、500K Tier-1、1800K Tier-2）均分约 `256 KiB/tick` 带宽（`255,680 / 256,000 / 257,400 KiB`），饱和字节公平指数高达 `1.0000`。

### FAIR-13：3,000 Tick 多阶段队列积压趋势与恢复（10 玩家）
```text
Backlog trend: T500=2522 -> T1000=0 -> T1500=0 -> T2000=0 -> T2500=1008 -> T3000=0 (peak=2522)
JFI=1.000000 | maxWait=0 | endQ=0 | starvation=NO
```

### FAIR-14：多活跃人数准入公平性扫描（`cap = 500`, 1,000 ticks）
```text
N= 100 | overload=   0/1000 | Adm-JFI=1.000000 (maxUnadm= 0) | Disp-JFI=1.000000 (maxWait= 0) | starved=0
N= 500 | overload=   0/1000 | Adm-JFI=1.000000 (maxUnadm= 0) | Disp-JFI=0.999996 (maxWait= 8) | starved=0
N=1000 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 1) | Disp-JFI=0.999984 (maxWait= 8) | starved=0
N=2500 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 4) | Disp-JFI=0.999896 (maxWait= 8) | starved=0
N=5000 | overload=1000/1000 | Adm-JFI=1.000000 (maxUnadm= 9) | Disp-JFI=0.999566 (maxWait= 8) | starved=0
```
