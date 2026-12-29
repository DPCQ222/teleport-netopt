# Teleport NetOpt v2.2.2 DRR Mathematical Audit

> **审计对象**：`Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.2` 及独立 Java 17 参考模型 `tnp-bench/drr-model/`  
> **同步保证**：类名、变量名、公式、参数、不变量编号（I1～I10，含 I10a/b/c）与执行顺序在规格书、本审计报告与参考模型三处 1-to-1 对齐。以下全部数值均直接取自 `javac --release 17 -Xlint:all` 编译后的实测运行输出。

---

## 1. 参考模型与复现命令

独立验证资产位于 `tnp-bench/drr-model/`（零 MC / Forge / Netty 依赖）：
- `TickBudgetLedger.java`、`AsyncDispatchTracker.java`、`InvariantChecker.java`、`TickStateComparator.java`、`ReferenceScheduler.java`
- 可执行验证入口：`CaseA`、`CaseB`、`FixVerificationSuite`（`FIX-01..08`）、`FairnessSuite`（`FAIR-01..05`）、`AdversarialCases`（`ADV-1..9`）

```powershell
cd tnp-bench/drr-model
New-Item -ItemType Directory -Force -Path out | Out-Null
javac --release 17 -encoding UTF-8 -Xlint:all -d out *.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.FixVerificationSuite
java -cp out drrmodel.FairnessSuite
java -cp out drrmodel.AdversarialCases
```

---

## 2. 完整数学不变量（I1～I10，含 P0-02、P1-04、P1-06 修订）

设 tick $t \ge 1$，$\alpha(t) \in [0.50, 1.00]$，$B_G(t) = \max(64\text{ KiB}, \lfloor B_{G,\text{cfg}} \alpha(t) \rfloor)$，$G_c(t) = \max(1, \lfloor G_{c,\text{cfg}} \alpha(t) \rfloor)$，$B_{P,\text{eff}}(t) = \min(B_{P,\text{cfg}}, B_G(t))$，$C_B(t) = 2 B_{P,\text{eff}}(t)$。

- **I1**：$f_i(t) \ge 0 \land c_i(t) \ge 0$
- **I2**：$d_i(t) \ge 0$
- **I3**：$f_i(t) \cdot d_i(t) = 0$（单账本互斥）
- **I4**：$D_t \ge 0$
- **I5 / I6**：`ledger.bytesLeft() >= 0` 且 `ledger.chunksLeft() >= 0`
- **I7（按任务实例 `dispatchToken`）**：每个单调分配的 `dispatchToken` 最多进入 `commitDispatch()` 一次；同一坐标 `(cx, cz)` 在 Forget 或完成后重新入队分配新 `dispatchToken` 合法可再次提交
- **I8（可执行势能与分阶段守恒）**：$Y_t - D_t + D_{t-1} \le B_G(t)$，$\sum_{k=1}^{t} Y_k \le \sum_{k=1}^{t} B_G(k) + D_t$；非 Tier-2 tick 满足 `bytesP0 + bytesP1 + bytesP2 + bytesWC == Y_t` 且 `Y_t + bytesLeft == B_G(t) - R_t`
- **I9（Tier-2 可执行门控断言）**：提交 Tier-2 时必满足 $D_{t-1} = 0 \land R_t = 0 \land \text{chunksConsumed} = 1 \land \text{chunksP0..WC} = 0 \land \text{bytesLeft} = 0 \land D_t = Y_t - B_G(t)$
- **I10（三维解耦验证）**：
  - **I10a**：单次提交对玩家净信用 $N_i = f_i - d_i$ 的改变量精确为 $-s$；
  - **I10b**：每个 `dispatchToken` 仅沿单调状态图转移一次进入 `IN_FLIGHT` 并至多一次进入终态（`FUTURE_SUCCEEDED` / `FUTURE_FAILED` / `SETTLED_ON_DISCONNECT`）；
  - **I10c**：任意时刻 $\text{player}_i.\text{inFlightChunkBytes} \equiv \sum_{k \in \text{IN\_FLIGHT}(i)} s_k \ge 0$，重复或晚到回调严格零副作用。

---

## 3. 长期速率与 `qB >= 1` 边界说明（P1-05）

- **势能守恒证明**：与 v2.2.1 完全一致（情形 A 非 Tier-2、情形 B Tier-2、情形 C 静默偿债穷尽全部情况，证得 $Y_t - D_t + D_{t-1} \le B_G(t)$ 及 $\sum_{k=1}^{T} Y_k \le \sum_{k=1}^{T} B_G(k) + D_T$）。
- **`qB == 0` 边界闭环（P1-05）**：活跃玩家列表受 `maxActivePlayersPerTick`（默认 4096）封顶，且对每位活跃玩家强制：
  $$q_{B,i} = \max\left(1\text{ B/tick},\; \min\left(B_{P,\text{eff}}^{(w_i)},\; \left\lfloor \frac{w_i B_G(t)}{W} \right\rfloor\right)\right)$$
  从而从算法上彻底消除 `qB == 0` 停滞；同时全局出口仍由共享 `TickBudgetLedger` 严格封顶于 $B_G(t)$，不破坏 I8。
- **异步失败不回滚定理**：由于 `commitDispatch` 发生在 L2（包已交予 Netty），L3 异步回调仅释放 `inFlightChunkBytes` 与更新 `TaskState`，**绝不回滚 $Y_t$、$D_t$、$f_i$ 或 $d_i$**，保证跨 tick 势能守恒永远不被跨线程异步回调破坏。

---

## 4. Gate 1 & Gate 3 实测结果（`FixVerificationSuite`）

```text
PASS: FIX-01 (Forget -> Re-enqueue -> Dispatch succeeds with fresh token=2)
PASS: FIX-02 (Duplicate commit of dispatchToken=1 rejected by I7/I10b)
PASS: FIX-03 (Reload at same coordinate (2,3) committed with new token=2)
PASS: FIX-04 (ChannelFuture async success completed once; inFlight=0)
PASS: FIX-05 (ChannelFuture async failure: no re-enqueue, no rollback, no double charge)
PASS: FIX-06 (Duplicate/conflicting ChannelFuture callbacks idempotently ignored)
PASS: FIX-07 (Player disconnect racing with late ChannelFuture callbacks stayed consistent)
PASS: FIX-08 (Forget vs in-flight + re-enqueue + late callback never harmed new task)
=== ALL 8 MANDATORY FIX TESTS (FIX-01 .. FIX-08) PASSED ===
```

---

## 5. 案例 A / B 实测汇总（含稳定 RR 环更新）

- **Case A（5 ticks，129 区块，`inFlightAfterSettle = 0`）**：
  - `T1`: `960 KiB` (10c, `A:T1(600), D×9`), `left=576 KiB (86c)`, `ovOrder=[B,C,D,A]`
  - `T2`: `1320 KiB` (19c, `B:T1(600), A×4, B×4, D×10`), `left=216 KiB (77c)`, `ovOrder=[C,D,A,B]`
  - `T3`: `1520 KiB` (24c, `C:T1(600), C×4, A×7, B×6, D×6`), `left=16 KiB (72c)`, `ovOrder=[D,A,B,C]`
  - `T4`: `1520 KiB` (38c, `C×9, B×10, D×10, A×9`), `left=16 KiB (58c)`
  - `T5`: `1520 KiB` (38c, `C×10, A×10, B×9, D×9`), `left=16 KiB (58c)`
  - 汇总：`cumSent = 6840 KiB <= cumBG(7680 KiB) + D_5(0 KiB)`，I1～I10 全过。
- **Case B（8 ticks，80 区块，`inFlightAfterSettle = 0`）**：
  - `T1/T3/T5/T7`：`A/B` 交替发 `1800 KiB` Tier-2（`gDebt: 0→264 KiB`）；
  - `T2/T4/T6/T8`：正常流保护门生效，`C×19 = 760 KiB`（`gDebt: 264→0 KiB`）；
  - 汇总：`cumSent = 10240 KiB <= cumBG(12288 KiB) + D_8(0 KiB)`，I1～I10 全过。

---

## 6. Gate 2 公平性完整实测报告（`FairnessSuite`: `FAIR-01`～`FAIR-05`）

> 全部指标直接来自 `java -cp out drrmodel.FairnessSuite` 实际输出；Jain 公平指数定义为 $J = \frac{(\sum x_i)^2}{n \sum x_i^2} \in (0, 1]$（越接近 `1.0000` 越公平）。

### FAIR-01：双玩家持续 Tier-2 竞争（100 ticks，每包 1800 KiB）
- **JFI(all) = `0.9995`** | **Starvation = `NO`**

| Player | State | Sent (KiB) | Chunks | MaxWait (ticks) | MaxDef (KiB) | MaxDebt (KiB) |
|---|---|---:|---:|---:|---:|---:|
| `T2_A` | `HEALTHY` | `39,600` | `22` | `4` | `384` | `1,800` |
| `T2_B` | `HEALTHY` | `37,800` | `21` | `4` | `768` | `1,416` |

### FAIR-02：双持续 Tier-2 玩家 + 双普通玩家竞争（100 ticks）
- **JFI(all) = `0.9949`** | **JFI(normal) = `1.0000`** | **Starvation = `NO`**

| Player | State | Sent (KiB) | Chunks | MaxWait (ticks) | MaxDef (KiB) | MaxDebt (KiB) |
|---|---|---:|---:|---:|---:|---:|
| `T2_A` | `HEALTHY` | `39,600` | `22` | `4` | `384` | `1,800` |
| `T2_B` | `HEALTHY` | `37,800` | `21` | `4` | `768` | `1,416` |
| `Norm_1` | `HEALTHY` | `33,680` | `842` | `1` | `768` | `0` |
| `Norm_2` | `HEALTHY` | `33,640` | `841` | `1` | `768` | `0` |

### FAIR-03：10 名普通玩家 + 2 名持续 Tier-2 玩家（100 ticks）
- **JFI(all 12) = `0.9983`** | **JFI(10 normals) = `1.0000`** | **Starvation = `NO`**

| Player | State | Sent (KiB) | Chunks | MaxWait (ticks) | MaxDef (KiB) | MaxDebt (KiB) |
|---|---|---:|---:|---:|---:|---:|
| `N0` ～ `N2`（各） | `HEALTHY` | `12,520` | `313` | `1` | `520 ~ 552` | `0` |
| `N3` ～ `N9`（各） | `HEALTHY` | `12,480` | `312` | `1` | `552` | `0` |
| `T2_0` | `HEALTHY` | `14,400` | `8` | `13` | `128` | `1,728` |
| `T2_1` | `HEALTHY` | `12,600` | `7` | `13` | `384` | `1,464` |

> **观察**：12 人并发下每人字节量子为 `128 KiB/tick`，Tier-2 玩家发完 1 个 `1800 KiB` 包需偿还约 `13` tick 个人债，因此 `MaxWait = 13` 精确符合字节公平配额；同时 10 名普通玩家总计每秒平均带宽与 Tier-2 玩家几乎完全一致（`JFI(all 12) = 0.9983`），普通玩家最大等待仅 **1 tick**。

### FAIR-04：玩家动态加入、退出与中途暂停（80 ticks）
- **JFI(3 名全程在线健康玩家 `Steady_0/2/3`) = `1.0000`** | **Starvation = `NO`**

| Player | 生命周期 | Sent (KiB) | Chunks | MaxWait | MaxDef (KiB) | MaxDebt (KiB) |
|---|---|---:|---:|---:|---:|---:|
| `Steady_0` / `2` / `3`（各） | T1～T80 全程健康 | `20,000` | `500` | `0` | `481 ~ 505` | `0` |
| `Steady_1` | T25～T34 暂停 10 tick | `19,400` | `485` | `0` | `465` | `0` |
| `Dyn_10` / `Dyn_20` | T10/T20 加入，T50 断连 | `10,080` / `7,040` | `252` / `176` | `0` | `380` / `361` | `0` |
| `Dyn_30` / `Dyn_40` | T30/T40 加入至 T80 | `12,000` / `10,480` | `300` / `262` | `0` | `457` / `440` | `0` |

### FAIR-05：4 `HEALTHY` vs 4 `THROTTLED` 混合竞争（100 ticks，规格 2:1 权重）
- **资源分配**：`avgHealthy = 25,160.0 KiB (629c)`，`avgThrottled = 12,800.0 KiB (320c)`，实测比值 **`1.966 : 1.000`**（规格 `2.000`，微小差异来自 40 KiB 离散区块取整余量）
- **类内公平性**：`JFI(HEALTHY) = 1.0000`，`JFI(THROTTLED) = 1.0000` | **Starvation = `NO`**

---

## 7. 总结与剩余限制

- **Gate 1～3 实测状态**：`CaseA`、`CaseB`、`FIX-01..08`、`FAIR-01..05`、`ADV-1..9` **共 24 项全部实测通过（0 警告、0 失败）**。
- **未执行项（`NOT RUN`）**：`PlayerChunkQueue` 微基准 MB-1～MB-6、Phase 1 正式 Core 差分测试、Gate 4 Forge 47.4.29 字节码/实机/基准测试（V1～V8、V10）。
- **明确边界**：单 tick Tier-2 瞬时发送超 $B_G$（长期均速 $\le B_G$）；高并发下排空时间受 $\sum s / B_G$ 物理下界限制；临界尺寸 Tier-1 集群与持续 P0 风暴仍存在局部延时边界。
