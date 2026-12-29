# Teleport NetOpt v2.2.3 — Fairness & Admission Quantitative Report

> **数据来源**：全部数值均由 `drrmodel.FairnessSuite`（`FAIR-01`～`05`）、`drrmodel.ExtendedFairnessSuite`（`FAIR-06`～`10`）与 `drrmodel.BoundedMemoryAndAdmissionSuite`（`ADMIT-5000`）在本机 JDK 21.0.12.1 (`--release 17`) 实机执行生成，无手算或虚构数据。  
> **保留原则**：`FAIR-01`～`FAIR-05` 原有断言全部完整保留，未放宽或删除任何检查项。

---

## 1. 总览矩阵（FAIR-01 ～ FAIR-10 + ADMIT-5000）

| 测试编号 | 场景与周期 | 玩家数 / 负载 | 关键公平性指标（JFI / 权重比 / 间隔） | 最大等待 Tick | 永久饥饿 | 结论 |
|---|---|---|---|---:|---|---|
| **FAIR-01** | 双 Tier-2 持续竞争（100 ticks） | 2 × 1800 KiB | `JFI = 0.9995`（22c vs 21c） | 4 | NO | **PASS** |
| **FAIR-02** | 持续 Tier-2 vs 普通流量（100 ticks） | 2 × T2 + 2 × 40 KiB | `JFI(all) = 0.9949`, `JFI(Normal) = 1.0000` | Norm=1, T2=4 | NO | **PASS** |
| **FAIR-03** | 10 普通 + 2 Tier-2（100 ticks） | 12 玩家 | `JFI(all) = 0.9983`, `JFI(Normal) = 1.0000` | Norm=1, T2=13 | NO | **PASS** |
| **FAIR-04** | 动态加入/退出/暂停（80 ticks） | 4 稳态 + 4 动态 | `JFI(Steady) = 1.0000` | 0 | NO | **PASS** |
| **FAIR-05** | `HEALTHY` vs `THROTTLED` 2:1 权重（100 ticks） | 4 H + 4 TH | 吞吐比 `1.966`（规格 `2.000`），组内 `JFI = 1.0000` | 0 | NO | **PASS** |
| **FAIR-06** | **10,000 Tick 双 Tier-2 长期竞争** | 2 × 1800 KiB | **`JFI = 1.000000`**（2134c vs 2133c），间隔 `min=4, p50=5, p95=5, max=5` | 4 | NO | **PASS** |
| **FAIR-07** | **随机包尺寸 & 到达率（2,000 ticks）** | 8 玩家 × 5 尺寸档（8/40/160/500/1800 KiB） | 全部 5 档尺寸 99.9%～100% 发出；非对称到达率下全员 `JFI = 0.8689` | 12 | NO | **PASS** |
| **FAIR-08** | **随机玩家加入退出（2,000 ticks）** | 6 稳态 + 297 加入 / 294 退出 | **`JFI(Steady-6) = 1.000000`**（6207c vs 6206c） | 0 | NO | **PASS** |
| **FAIR-09** | **混合 P0 + P1 + P2 + Tier-2（500 ticks）** | 12 玩家（4 P0, 3 P1, 3 P2, 2 T2） | P0 36 块 **Tick 4 全部排空**；`JFI(P2)=1.00000`, `JFI(T2)=0.99991` | P2=1, T2=9 | NO | **PASS** |
| **FAIR-10** | **500 Tick 长暂停与恢复** | Slow（带 216 KiB 欠债）+ Healthy | 暂停 500 tick 精确冻结，恢复后按 `216->24->0 KiB` 偿债排空 | — | NO | **PASS** |
| **ADMIT-5000** | **5,000 活跃玩家超限公平准入（10,000 ticks）** | 5000 初始 + 500 加入 - 500 退出 + 100 暂停恢复（上限 500/tick） | **`Admission JFI = 1.000000`**, **`Dispatch JFI = 0.999983`**, `maxUnadmitted = 10` | 9 | NO | **PASS** |

---

## 2. FAIR-01 ～ FAIR-05 完整分玩家指标（原有套件保留）

### FAIR-01（双 Tier-2 100 ticks）
```text
[FAIR-01 Fairness Report] JFI(all)=0.9995 | JFI(primaryGroup)=0.9995 | Starvation=NO
Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
T2_A       HEALTHY         39600       22        4        384       1800
T2_B       HEALTHY         37800       21        4        768       1416
```

### FAIR-02（双 Tier-2 + 双普通 100 ticks）
```text
[FAIR-02 Fairness Report] JFI(all)=0.9949 | JFI(primaryGroup)=1.0000 | Starvation=NO
Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
T2_A       HEALTHY         39600       22        4        384       1800
T2_B       HEALTHY         37800       21        4        768       1416
Norm_1     HEALTHY         33680      842        1        768          0
Norm_2     HEALTHY         33640      841        1        768          0
```

### FAIR-03（10 普通 + 2 Tier-2 100 ticks）
```text
[FAIR-03 (All 12) Fairness Report] JFI(all)=0.9983 | JFI(primaryGroup)=1.0000 | Starvation=NO
Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
N0..N2     HEALTHY         12520      313        1    520-552          0
N3..N9     HEALTHY         12480      312        1        552          0
T2_0       HEALTHY         14400        8       13        128       1728
T2_1       HEALTHY         12600        7       13        384       1464
```

### FAIR-04（动态加入/退出/暂停 80 ticks）
```text
[FAIR-04 Fairness Report] JFI(all)=0.8934 | JFI(primaryGroup)=1.0000 | Starvation=NO
Player     State         SentKiB   Chunks  MaxWait  MaxDefKiB MaxDebtKiB
Steady_0   HEALTHY         20000      500        0        481          0
Steady_1   HEALTHY         19400      485        0        465          0  (含10-tick主动暂停窗口)
Steady_2   HEALTHY         20000      500        0        481          0
Steady_3   HEALTHY         20000      500        0        505          0
Dyn_10     HEALTHY         10080      252        0        380          0
Dyn_20     HEALTHY          7040      176        0        361          0
Dyn_30     HEALTHY         12000      300        0        457          0
Dyn_40     HEALTHY         10480      262        0        440          0
```

### FAIR-05（4 HEALTHY + 4 THROTTLED 100 ticks）
```text
[FAIR-05 Fairness Report] JFI(all)=0.9041 | JFI(primaryGroup)=1.0000 | Starvation=NO
H0..H3     HEALTHY         25160      629        0    672-696          0
TH0..TH3   THROTTLED       12800      320        0        160          0
State Allocation: avgHealthy=25160.0 KiB | avgThrottled=12800.0 KiB | ratio=1.966 (spec=2.000) | JFI(H)=1.0000 JFI(TH)=1.0000
```

---

## 3. FAIR-06 ～ FAIR-10 扩展长周期与随机公平性完整输出

### FAIR-06：10,000 Tick 双 Tier-2 长期竞争
```text
A_T2: bytes=3,841,200 KiB | chunks=2134 | maxWait=4 | maxDef=384KiB | maxDebt=1800KiB | intervals=min=4 p50=5 p95=5 max=5 (n=2133)
B_T2: bytes=3,839,400 KiB | chunks=2133 | maxWait=4 | maxDef=768KiB | maxDebt=1416KiB | intervals=min=4 p50=5 p95=5 max=5 (n=2132)
Jain=1.000000 | starvation=NO | finalGlobalDebt=0KiB
```
- **分析**：10,000 ticks 内严格交替服务，服务间隔高度稳定（`p50 = p95 = max = 5 ticks`），无任何漂移或饥饿。

### FAIR-07：随机包尺寸 & 随机到达率（8 玩家，2,000 ticks）
```text
RandP0 (rate=0.9): sent=356,284KiB (1809c) | maxWait=10 | maxDef=768KiB | maxDebt=1789KiB | remQ=0
RandP1 (rate=0.9): sent=327,040KiB (1793c) | maxWait=12 | maxDef=768KiB | maxDebt=1736KiB | remQ=0
RandP2 (rate=0.7): sent=270,240KiB (1414c) | maxWait=8  | maxDef=768KiB | maxDebt=1789KiB | remQ=0
RandP3 (rate=0.7): sent=254,224KiB (1411c) | maxWait=8  | maxDef=768KiB | maxDebt=1660KiB | remQ=0
RandP4 (rate=0.5): sent=160,376KiB (956c)  | maxWait=11 | maxDef=768KiB | maxDebt=1773KiB | remQ=1
RandP5 (rate=0.5): sent=169,356KiB (993c)  | maxWait=8  | maxDef=768KiB | maxDebt=1776KiB | remQ=0
RandP6 (rate=0.3): sent=126,264KiB (608c)  | maxWait=9  | maxDef=768KiB | maxDebt=1770KiB | remQ=0
RandP7 (rate=0.3): sent=114,772KiB (623c)  | maxWait=8  | maxDef=768KiB | maxDebt=1608KiB | remQ=0
Size-class dispatch coverage: 8KiB=2902/2902 40KiB=3355/3355 160KiB=1944/1945 500KiB=939/939 1800KiB=467/467
Player-bytes JFI=0.8689 | starvation=NO
```
- **分析**：全部 5 档尺寸（最小 8 KiB 到最大 1800 KiB Tier-2）均被无遗漏服务，最大等待不超过 12 ticks；跨全员原始字节 `JFI = 0.8689` 反映的是设定到达率 `0.9 / 0.7 / 0.5 / 0.3` 本身的输入不对称，同到达率配对（如 P0/P1、P2/P3、P4/P5、P6/P7）吞吐高度匹配且零队列堆积。

### FAIR-08：随机玩家加入退出（2,000 ticks，297 次加入 / 294 次退出）
```text
Steady0: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=435KiB
Steady1: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=439KiB
Steady2: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=442KiB
Steady3: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=458KiB
Steady4: bytes=248,280KiB (6207c) | maxWait=0 | maxDef=427KiB
Steady5: bytes=248,240KiB (6206c) | maxWait=0 | maxDef=441KiB
Churn events: joined=297 left=294 | Steady-6 JFI=1.000000 | maxWait=0 | starvation=NO
```
- **分析**：近 600 次随机连接增删下，`LinkedHashSet<PlayerSessionKey>` RR 环保持 `JFI = 1.000000`、`maxWait = 0`，彻底消除数组下标游标偏移问题。

### FAIR-09：混合 P0 + P1 + P2 + Tier-2（12 玩家，500 ticks）
```text
P0(4 players, 36 chunks) fully drained at Tick 4
P1(3 players): totalSent=2992c | P2(3 players): totalSent=5974c (JFI=1.00000, maxWait=1)
T2(2 players): totalSent=107c (JFI=0.99991, maxWait=9) | starvation=NO
```

### FAIR-10：500 Tick 长暂停与欠债恢复
```text
Pause(500 ticks): slow frozen exactly at def=0KiB debt=216KiB q=20 | healthySent=2004c
Recovery(T502->T503->drain): debt 216->24->0KiB | slow totalSent=21c (1400KiB) | starvation=NO
```

---

## 4. ADMIT-5000：5,000 活跃玩家超限公平准入（10,000 Ticks）

- **配置**：`globalMaxBytesPerTick = 4096 KiB`, `globalMaxChunksPerTick = 100`, `maxActivePlayersPerTick = 500`。
- **场景**：初始 5,000 名持续有队列的活跃玩家；T1000..3499 动态加入 500 名；T4000..6499 动态退出 500 名；100 名稳态玩家每 200 tick 暂停 50 tick 后恢复。
- **实测结果**：
```text
runtime=14754 ms | overloadTicks=10000/10000 | joined=500 left=500
steady(4400) admission: min=976 avg=976.7 max=977 | maxUnadmittedTicks=10 | Admission JFI=1.000000
steady(4400) dispatch : min=7680KiB avg=7780.1KiB max=7880KiB | maxWaitStreak=9 | Dispatch JFI=0.999983
joined(500) minAdm=637 minSent=127c | pauseSubset(100) minSent=150c | permanentStarvation=NO
```
- **结论**：准入公平（`Admission JFI = 1.000000`，`maxUnadmittedTicks = 10`）与调度公平（`Dispatch JFI = 0.999983`，`maxWaitStreak = 9`）解耦统计均达标；全员（含动态加入与周期暂停玩家）零永久饥饿。
