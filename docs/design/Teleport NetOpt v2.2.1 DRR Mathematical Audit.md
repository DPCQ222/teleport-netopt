# Teleport NetOpt v2.2.1 DRR Mathematical Audit

> **审计对象**：`Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.1` 及独立 Java 17 参考模型 `tnp-bench/drr-model/`  
> **同步保证**：本报告与 v2.2.1 规格书、参考模型使用完全相同的类名、变量名、公式、参数、不变量编号（I1～I10）与执行顺序。所有数值结果均直接来自 Java 参考模型实际运行输出，非手算复制。

---

## 1. 参考模型定义与运行方式

独立验证资产位于 `tnp-bench/drr-model/`（非生产源码，纯 JDK 17）：
- `TickBudgetLedger.java`：全服单 tick 共享预算账本（P0/P1/P2/WC/Tier-2 共用单一实例，强制非负与单次扣减）。
- `InvariantChecker.java`：每次 `commitDispatch` 及每个 tick 末强制断言 I1～I10。
- `ReferenceScheduler.java`：严格对应 v2.2.1 伪代码与 4 阶段原子提交管线（`peekBest -> prepareDispatch -> dispatch -> commitDispatch / handleDispatchFailure`）。
- `CaseA.java`、`CaseB.java`、`AdversarialCases.java`（ADV-1～ADV-8）。

**复现命令**（已于本机 JDK 21 `--release 17` 实测执行通过）：
```powershell
javac --release 17 -encoding UTF-8 -d out TickBudgetLedger.java InvariantChecker.java ReferenceScheduler.java CaseA.java CaseB.java AdversarialCases.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.AdversarialCases
```

---

## 2. 符号定义与十条数学不变量（I1～I10）

设 tick $t \in \{1, 2, \dots\}$，CPU 缩放系数 $\alpha(t) \in [0.50, 1.00]$：
- 全服有效字节预算：$B_G(t) = \max\big(B_{G,\min},\; \lfloor B_{G,\text{cfg}} \cdot \alpha(t) \rfloor\big)$，单位 $\text{B/tick}$，硬下界 $B_{G,\min} = 65{,}536\text{ B/tick}$（`64 KiB/tick`）。
- 全服有效区块预算：$G_c(t) = \max\big(1,\; \lfloor G_{c,\text{cfg}} \cdot \alpha(t) \rfloor\big)$，单位 $\text{chunks/tick}$。
- 单玩家有效字节上限：$B_{P,\text{eff}}(t) = \min\big(B_{P,\text{cfg}},\; B_G(t)\big)$，单位 $\text{B/tick}$，恒有 $B_{P,\text{eff}}(t) \le B_G(t)$。
- 玩家赤字上限：$C_B(t) = 2 \cdot B_{P,\text{eff}}(t)$（单位 $\text{B}$），$C_c = \text{maxChunkBudgetPerTick}$（单位 $\text{chunks}$）。
- 持久变量：$D_t$（`globalByteDebt`，$\text{B}$）、$f_i(t)$（`playerByteDeficit`，$\text{B}$）、$c_i(t)$（`playerChunkDeficit`，$\text{chunks}$）、$d_i(t)$（`playerByteDebt`，$\text{B}$）。
- Tick 账本 `TickBudgetLedger`：$R_t = \min(D_{t-1}, B_G(t))$（`debtRepaidThisTick`），$L_B^{\text{init}}(t) = B_G(t) - R_t$，实时余额 `ledger.bytesLeft()` / `ledger.chunksLeft()`，本 tick 实际提交总估算字节 $Y_t = \text{ledger.bytesConsumed()}$。

### 十条数学不变量
- **I1**：$\forall i, t:\; f_i(t) \ge 0 \land c_i(t) \ge 0$
- **I2**：$\forall i, t:\; d_i(t) \ge 0$
- **I3**：$\forall i, t:\; f_i(t) \cdot d_i(t) = 0$（单账本互斥：同一玩家绝不同时持有正 deficit 与正 debt）
- **I4**：$\forall t:\; D_t \ge 0$
- **I5**：$\forall t:\; \text{ledger.bytesLeft}() \ge 0$
- **I6**：$\forall t:\; \text{ledger.chunksLeft}() \ge 0$
- **I7**：任意区块 ID 在整个调度生命期内最多进入 `commitDispatch()` 一次
- **I8**：$Y_t - D_t + D_{t-1} \le B_G(t)$ 且 $\sum_{k=1}^{t} Y_k \le \sum_{k=1}^{t} B_G(k) + D_t$；若未发 Tier-2 则 $Y_t \le L_B^{\text{init}}(t)$ 且 `chunksConsumed <= G_c(t)`
- **I9**：若本 tick 提交 Tier-2，必满足 $D_{t-1} = 0 \land R_t = 0 \land \text{chunksConsumed} = 1 \land D_t = Y_t - B_G(t)$
- **I10**：每次 `commitDispatch` 对玩家净信用 $N_i = f_i - d_i$ 的改变量严格等于 $-s$（唯一单次扣费）

---

## 3. 完整数学推导与证明

### 3.1 单账本转移与 I1/I2/I3/I10 证明
对活跃且非暂停玩家 $i \in A_t$（权重 $w_i = 2$ 若 `NET_HEALTHY`，权重 $w_i = 1$ 若 `NET_THROTTLED`；总权重 $W = \sum_{j \in A_t} w_j$）：
$$q_{B,i}(t) = \min\left(B_{P,\text{eff}}^{(w_i)}(t),\; \left\lfloor \frac{w_i \cdot B_G(t)}{W} \right\rfloor\right),\qquad B_{P,\text{eff}}^{(2)} = B_{P,\text{eff}},\; B_{P,\text{eff}}^{(1)} = \lfloor B_{P,\text{eff}} / 2 \rfloor$$
- **Steps 3–5**：
  $$r_i = \min(d_i(t-1), q_{B,i}),\quad d_i^{\text{pre}} = d_i(t-1) - r_i,\quad q_{B,i}^{\text{net}} = q_{B,i} - r_i,\quad f_i^{\text{pre}} = \min(C_B(t), f_i(t-1) + q_{B,i}^{\text{net}})$$
  因为仅当 $q_{B,i} > d_i(t-1)$ 时 $q_{B,i}^{\text{net}} > 0$（此时必有 $d_i^{\text{pre}} = 0$），故若 $f_i(t-1) \cdot d_i(t-1) = 0$，则必有 $f_i^{\text{pre}} \cdot d_i^{\text{pre}} = 0$，且无任何字节被同时记为偿债与赤字。
- **`commitDispatch` 扣费**：
  $$\text{fromDef} = \min(f_i, s),\quad f_i' = f_i - \text{fromDef},\quad d_i' = d_i + (s - \text{fromDef})$$
  因发前必有 $d_i = 0$，故 $N_i' - N_i = (f_i - \text{fromDef} - (s - \text{fromDef})) - (f_i - 0) = -s$（**I10 证毕**），且若 $s > f_i$ 则 $f_i' = 0$、若 $s \le f_i$ 则 $d_i' = 0$（**I1/I2/I3 证毕**）。

### 3.2 `TickBudgetLedger` 守恒与 Tier-1 / Tier-2 长期速率证明（I4～I9）
- **Tick 初恒等式**：$R_t = \min(D_{t-1}, B_G(t))$，$D_t^{\text{pre}} = D_{t-1} - R_t$，$L_B^{\text{init}}(t) = B_G(t) - R_t$，故 $L_B^{\text{init}}(t) - D_t^{\text{pre}} + D_{t-1} = B_G(t)$。
- **情形 A（未发 Tier-2：含正常包 + 至多 1 个 Tier-1）**：所有阶段共享同一 `TickBudgetLedger`，每次提交均通过 `ledger.consume(s, 1, stage)` 扣减 `bytesLeft` 与 `chunksLeft` 一次且断言非负（I5/I6），不改写 `globalByteDebt`（$D_t = D_t^{\text{pre}}$），故 $Y_t = \sum \text{stageBytes} \le L_B^{\text{init}}(t)$，代入得 $Y_t - D_t + D_{t-1} \le B_G(t)$。
- **情形 B（提交 1 个 Tier-2，$s > B_G(t)$）**：`consumeTier2(s)` 强制要求 $D_{t-1} = 0 \land R_t = 0 \land Y_{\text{prior}} = 0$（I9），提交后 $Y_t = s$、$D_t = s - B_G(t)$、`bytesLeft = 0`（Phase B 不再运行），代入得 $Y_t - D_t + D_{t-1} = B_G(t)$。
- **情形 C（无活跃玩家或 $L_B^{\text{init}}(t) = 0$）**：$Y_t = 0$，$D_t = D_{t-1} - R_t$，故 $Y_t - D_t + D_{t-1} = R_t \le B_G(t)$。
- **望远镜求和**：对 $t = 1 \dots T$ 求和（$D_0 = 0$）得：
  $$\sum_{t=1}^{T} Y_t \le \sum_{t=1}^{T} B_G(t) + D_T$$
  在单包上界 $s_{\max}$ 有界（MC 1.20.1 常量待验证 V8）下，$D_T \le \max(0, s_{\max} - B_{G,\min})$ 为常数，长期平均速率严格 $\le \bar{B}_G$。

---

## 4. 量纲一致的边界条件分析（P1-4）

严格检查每个不等式的物理量纲：

1. **活跃玩家数 $n$ 很大时的整数向下取整**：
   - $B_G(t)$ 单位为 $\text{B/tick}$，$W \in [n, 2n]$ 无量纲，$w_i \in \{1, 2\}$ 无量纲；
   - $q_{B,i} = \min\big(B_{P,\text{eff}}^{(w_i)},\; \lfloor w_i B_G / W \rfloor\big)$ 单位为 $\text{B/tick}$，量纲严格一致；
   - 向下取整导致全服每 tick 分配量子总和至多比 $B_G$ 少 $(W - 1)\text{ B/tick}$（相对 $B_G \ge 65{,}536\text{ B/tick}$ 在 $n \le 200$ 时误差 $< 0.6\%$）。
2. **单玩家 `q_B == 0` 的精确触发条件**：
   - 健康玩家（$w_i = 2$）：$\lfloor 2 B_G / W \rfloor = 0 \iff W > 2 B_G / (1\text{ B/tick})$。因 $W \le 2n$，至少需要 $n > B_G / (1\text{ B/tick}) \ge 65{,}536$ 名并发活跃传送玩家（单服物理不可达）；
   - 受限玩家（$w_i = 1$）：$\lfloor B_G / W \rfloor = 0 \iff W > B_G / (1\text{ B/tick})$，在最坏全健康+1受限下仍需 $n > 32{,}768$ 名并发活跃玩家。
3. **更现实的边界：$0 < q_{B,i} < s_{\text{chunk}}$（如 $n = 200$ 共享窄带 `512 KiB/tick`）**：
   - 此时 $q_{B,i} = 2{,}621\text{ B/tick} < 40{,}960\text{ B}$；
   - 因正常包满足 $s \le B_{P,\text{eff}}$ 且 `playerDeficitCap = 2 * B_P_eff >= 2 * s`，玩家在 $\lceil s / q_{B,i} \rceil = 16$ tick 后 `playerByteDeficit` 必然达到 $\ge s$ 并正常出队，**不会因 $q_{B,i} < s$ 发生死锁**。
4. **全服单 tick 预算小于最小区块（$B_G(t) < s_{\min}$）与极低 `cpuScale`**：
   - `cpuScale` 硬钳位在 `[0.50, 1.00]`，且 $B_G(t)$ 硬下界为 `64 KiB/tick`（`65,536 B/tick`）；
   - 若所有区块均大于 `64 KiB`（例如 `80 KiB`），按当 tick 有效预算它们**全部动态归类为 Tier-2**（$80 > 64$），每 2 tick 稳定发出 1 个 `80 KiB` 区块（已由 `ADV-8` 实测证明零死锁）；
   - 既有全服债务 $D$ 每 tick 至少偿还 `64 KiB`，至多 $\lceil D / 64\text{ KiB} \rceil$ tick 必然清零（`ADV-3` 实测 `scale=0.5x` 下 1 tick 即还清 `264 KiB`）。
5. **暂停玩家与量子分配**：
   - `NET_PAUSED` 玩家在计算 $W$ 与 `baseQC` 之前即被移出活跃集 $A_t$，既不稀释健康玩家的 $q_B$/$q_C$，也不改变自身的 `byteDeficit`/`byteDebt`。
6. **大包长期存在与饥饿边界**：
   - 若多名不同玩家同时持有接近 $B_G$ 的临界 Tier-1 区块，因每优先级 Pass 内 Tier-1 优先于正常 DRR 且不触发 `debtRepaid` 保护门，同优先级正常玩家会等待至多 $K_{\text{Tier1}}$ tick；
   - 若持续 P0 登录风暴将 P0+P1 占满 `90%`，则老玩家队首尺寸 $> 10\% \cdot B_G$ 的 P2 区块在风暴平息前会被阻塞。

---

## 5. `NET_PAUSED` 状态对账本的数学影响（实测 `ADV-4`）

在 `ADV-4` 中构造 A（队首 `600 KiB` Tier-1 + `40 KiB` 普通包）与 B（纯 `40 KiB` 普通包），并令 A 经历 `HEALTHY → PAUSED → PAUSED → THROTTLED → PAUSED → HEALTHY` 抖动：

| Tick | A 状态 | A `qB` | A 末 `(def, debt)` | B 实发 & 末 `(def, debt)` | 说明 |
|---|---|---|---|---|---|
| **T1** | `HEALTHY` | `384 KiB` | `(0, 216)` | `360 KiB` (9c), `(24, 0)` | A 发 `600 KiB` Tier-1 产生 `debt=216 KiB` |
| **T2** | `PAUSED` | **`0 KiB`** | **`(0, 216)`（严格冻结）** | `400 KiB` (10c), `(8, 0)` | A 移出 $A_t$，不消债、不囤赤字；B 正常满速 |
| **T3** | `PAUSED` | **`0 KiB`** | **`(0, 216)`（严格冻结）** | `360 KiB` (9c), `(32, 0)` | 连续暂停，账本零漂移 |
| **T4** | `THROTTLED` | `192 KiB` | **`(0, 24)`（立即还 192）** | `400 KiB` (10c), `(16, 0)` | 恢复为受限态，立刻用 `192 KiB` 偿还旧债 |
| **T5** | `PAUSED` | **`0 KiB`** | **`(0, 24)`（再次冻结）** | `80 KiB` (2c), `(0, 0)` | 抖动回暂停，残余债 `24 KiB` 精确冻结 |
| **T6** | `HEALTHY` | `384 KiB` | **`(0, 0)`（清债并立发 9 块）** | B 队列已空 | 恢复健康后第 1 tick 还清 `24 KiB` 并用余 `360 KiB` 立刻发 `9×40 KiB` |

结论：进入/退出/抖动 `NET_PAUSED` 全程满足 I1～I10，**零账本偏差**。

---

## 6. 案例 A / B 完整程序输出（来自 `drrmodel.CaseA` / `CaseB`）

### 6.1 Case A 完整逐 tick 输出
```text
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=960KiB(10c) [T2=0 P0=0 P1=0 P2=10 WC=0] | left=576KiB(86c) | ovRR=1 nmRR=0
    events : A:P2:TIER1(600KiB), D:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=216KiB cDef=23 q=40] | B[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=24 q=41] | C[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=24 q=41] | D[state=HEALTHY qB=384KiB def=24KiB debt=0KiB cDef=15 q=51]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1320KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=216KiB(77c) | ovRR=2 nmRR=0
    events : B:P2:TIER1(600KiB), A:P2:NORMAL(40KiB)x4, B:P2:NORMAL(40KiB)x4, D:P2:NORMAL(40KiB)x10
    players: A[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36] | B[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36] | C[state=HEALTHY qB=384KiB def=768KiB debt=0KiB cDef=48 q=41] | D[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=41]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(24c) [T2=0 P0=0 P1=0 P2=24 WC=0] | left=16KiB(72c) | ovRR=3 nmRR=1
    events : C:P2:TIER1(600KiB), A:P2:NORMAL(40KiB)x7, B:P2:NORMAL(40KiB)x6, C:P2:NORMAL(40KiB)x4, D:P2:NORMAL(40KiB)x6
    players: A[state=HEALTHY qB=384KiB def=112KiB debt=0KiB cDef=41 q=29] | B[state=HEALTHY qB=384KiB def=152KiB debt=0KiB cDef=42 q=30] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=43 q=36] | D[state=HEALTHY qB=384KiB def=152KiB debt=0KiB cDef=42 q=35]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=0 P1=0 P2=38 WC=0] | left=16KiB(58c) | ovRR=3 nmRR=0
    events : B:P2:NORMAL(40KiB)x10, C:P2:NORMAL(40KiB)x9, D:P2:NORMAL(40KiB)x10, A:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=39 q=20] | B[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=38 q=20] | C[state=HEALTHY qB=384KiB def=32KiB debt=0KiB cDef=39 q=27] | D[state=HEALTHY qB=384KiB def=136KiB debt=0KiB cDef=38 q=25]
T5 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->0KiB | sent=1520KiB(38c) [T2=0 P0=0 P1=0 P2=38 WC=0] | left=16KiB(58c) | ovRR=3 nmRR=2
    events : A:P2:NORMAL(40KiB)x10, B:P2:NORMAL(40KiB)x10, C:P2:NORMAL(40KiB)x9, D:P2:NORMAL(40KiB)x9
    players: A[state=HEALTHY qB=384KiB def=120KiB debt=0KiB cDef=38 q=10] | B[state=HEALTHY qB=384KiB def=120KiB debt=0KiB cDef=38 q=10] | C[state=HEALTHY qB=384KiB def=56KiB debt=0KiB cDef=39 q=18] | D[state=HEALTHY qB=384KiB def=160KiB debt=0KiB cDef=39 q=16]
CASE A SUMMARY: cumSent=6840 KiB <= cumBG(7680 KiB) + D_T(0 KiB) = 7680 KiB | committed=129 | ALL INVARIANTS I1-I10 PASS
```

### 6.2 Case B 完整逐 tick 输出
```text
T1 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | ovRR=1 nmRR=0
    events : A:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1416KiB cDef=31 q=40] | B[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=32 q=41] | C[state=HEALTHY qB=384KiB def=384KiB debt=0KiB cDef=32 q=120]
T2 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | ovRR=1 nmRR=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1032KiB cDef=48 q=40] | B[state=HEALTHY qB=384KiB def=768KiB debt=0KiB cDef=48 q=41] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=101]
T3 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | ovRR=2 nmRR=0
    events : B:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=648KiB cDef=48 q=40] | B[state=HEALTHY qB=384KiB def=0KiB debt=1032KiB cDef=47 q=40] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=101]
T4 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | ovRR=2 nmRR=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=264KiB cDef=48 q=40] | B[state=HEALTHY qB=384KiB def=0KiB debt=648KiB cDef=48 q=40] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=82]
T5 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | ovRR=1 nmRR=0
    events : A:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1680KiB cDef=47 q=39] | B[state=HEALTHY qB=384KiB def=0KiB debt=264KiB cDef=48 q=40] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=82]
T6 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | ovRR=1 nmRR=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=1296KiB cDef=48 q=39] | B[state=HEALTHY qB=384KiB def=120KiB debt=0KiB cDef=48 q=40] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=63]
T7 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 0->repaid 0->264KiB | sent=1800KiB(1c) [T2=1 P0=0 P1=0 P2=0 WC=0] | left=0KiB(95c) | ovRR=2 nmRR=0
    events : B:TIER2:TIER2(1800KiB)
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=912KiB cDef=48 q=39] | B[state=HEALTHY qB=384KiB def=0KiB debt=1296KiB cDef=47 q=39] | C[state=HEALTHY qB=384KiB def=392KiB debt=0KiB cDef=48 q=63]
T8 | BG=1536KiB GC=96 BP_eff=384KiB | gDebt: 264->repaid 264->0KiB | sent=760KiB(19c) [T2=0 P0=0 P1=0 P2=19 WC=0] | left=512KiB(77c) | ovRR=2 nmRR=0
    events : C:P2:NORMAL(40KiB)x19
    players: A[state=HEALTHY qB=384KiB def=0KiB debt=528KiB cDef=48 q=39] | B[state=HEALTHY qB=384KiB def=0KiB debt=912KiB cDef=48 q=39] | C[state=HEALTHY qB=384KiB def=8KiB debt=0KiB cDef=29 q=44]
CASE B SUMMARY: cumSent=10240 KiB <= cumBG(12288 KiB) + D_T(0 KiB) = 12288 KiB | committed=80 | ALL INVARIANTS I1-I10 PASS
```

---

## 7. 测试结果汇总与剩余限制

- **已执行且通过（10 / 10 套件，JDK `--release 17` 实测）**：`CaseA`、`CaseB`、`ADV-1`（12 人纯登录）、`ADV-2`（12+2 共享 `TickBudgetLedger` 跨 P0/P1/P2/WC）、`ADV-3`（CPU 0.5x 缩容偿债）、`ADV-4`（`NET_PAUSED` 冻结/恢复/抖动）、`ADV-5`（5 类发包失败原子性）、`ADV-6`（120 人 > 96 轮转）、`ADV-7`（`PlayerChunkQueue` 排序与 Swap-Remove）、`ADV-8`（`B_G=64 KiB < 80 KiB` 极端边界）。
- **未执行（NOT RUN）**：`PlayerChunkQueue` 微基准 MB-1～MB-6、Forge L2 构建校验、L3 实机协议测试、L4 性能对照基准 S1～S10。
- **剩余限制**：
  1. 单 tick 发 Tier-2 时瞬时发送量 $s > B_G$（长期均速仍严格 $\le B_G$）；
  2. 排空时间受 $\sum s / B_G$ 物理下界限制，高并发下必然大于 `drainTargetTicks`；
  3. 临界 Tier-1 集群与持续 P0 风暴存在局部延时边界（第 4 节已如实列明）；
  4. 单包协议上限 $s_{\max}$ 精确常量与 Forge 47.4.29 运行时行为（V1～V8、V10）尚待实机/字节码验证。
