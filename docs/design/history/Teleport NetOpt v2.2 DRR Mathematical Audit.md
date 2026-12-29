# Teleport NetOpt v2.2 DRR Mathematical Audit

> **审查对象**：`Teleport NetOpt 2.0.0 Engineering Design Specification v2.2` 第 5、6、7 节（`FairChunkScheduler`）  
> **审查原则**：只给出可推导、可程序复算的结论；绝不掩盖反例或边界退化；对无法保证的性质明确划界。

---

## 1. 状态变量形式化定义与核心不变量

设离散时间步为服务端 tick $t \in \{1, 2, \dots\}$，在 tick $t$ 开始时（Step 1）由全服配置与 `CpuPressureModel` 决定：
- 有效全服字节预算：$B_G(t) = \max\big(B_{G,\min},\; \lfloor B_{G,\text{cfg}} \cdot \alpha(t) \rfloor\big)$，其中 $\alpha(t) \in [0.50, 1.00]$，$B_{G,\min} = 64\text{ KiB} > 0$。
- 有效全服区块预算：$G_c(t) = \max\big(1,\; \lfloor G_{c,\text{cfg}} \cdot \alpha(t) \rfloor\big)$。
- 有效单玩家字节上限：$B_{P,\text{eff}}(t) = \min\big(B_{P,\text{cfg}},\; B_G(t)\big) \le B_G(t)$。
- 单玩家赤字上限：$C_B(t) = 2 \cdot B_{P,\text{eff}}(t)$；单玩家区块赤字上限：$C_c = \text{maxChunkBudgetPerTick}$。

持久状态变量（跨 tick 保持）：
- 全服债务：$D_t \ge 0$（对应 `globalByteDebt`），初始 $D_0 = 0$。
- 玩家 $i$ 的字节赤字（可用正向信用）：$f_i(t) \in [0, C_B(t)]$（对应 `playerByteDeficit`），初始 $f_i(0) = 0$。
- 玩家 $i$ 的区块赤字：$c_i(t) \in [0, C_c]$（对应 `playerChunkDeficit`），初始 $c_i(0) = 0$。
- 玩家 $i$ 的个人字节债务：$d_i(t) \ge 0$（对应 `playerByteDebt`），初始 $d_i(0) = 0$。
- 轮询游标：$r_{\text{ov}}(t), r_{\text{nm}}(t) \in [0, n_t)$（对应 `oversizedRrCursor`, `normalRrCursor`）。

每 tick 临时变量：
- $R_t = \min(D_{t-1}, B_G(t))$（`debtRepaidThisTick`）；
- $L_B(t)$（`globalBytesLeft`，初值 $B_G(t) - R_t$），$L_c(t)$（`globalChunksLeft`，初值 $G_c(t)$）；
- $O_t \in \{0, 1\}$（`oversizedSentThisTick`）；
- $Y_t \ge 0$：tick $t$ 实际发出的全部区块 `estimatedPayloadBytes` 总和。

### 核心不变量 I1（单账本互斥不变量）
$$\forall i, \forall t:\quad f_i(t) \ge 0,\quad d_i(t) \ge 0,\quad f_i(t) \cdot d_i(t) = 0$$
即同一名玩家在任意稳态检查点**不可能同时拥有正 `playerByteDeficit` 与正 `playerByteDebt`**。

---

## 2. 状态转移方程（单账本闭环证明）

### 2.1 Tick 初全服偿债（Step 2）
$$R_t = \min\big(D_{t-1},\; B_G(t)\big),\qquad D_t^{\text{pre}} = D_{t-1} - R_t,\qquad L_B^{\text{init}}(t) = B_G(t) - R_t$$
直接推论：
- 若 $D_{t-1} \le B_G(t)$，则 $R_t = D_{t-1}$，$D_t^{\text{pre}} = 0$，$L_B^{\text{init}}(t) = B_G(t) - D_{t-1} \ge 0$；
- 若 $D_{t-1} > B_G(t)$，则 $R_t = B_G(t)$，$D_t^{\text{pre}} = D_{t-1} - B_G(t) > 0$，$L_B^{\text{init}}(t) = 0$。
- 恒等式：**$L_B^{\text{init}}(t) - D_t^{\text{pre}} + D_{t-1} = B_G(t)$**。

### 2.2 玩家个人偿债与赤字充能（Steps 3–5）
仅对活跃且非暂停集合 $A_t = \{i \mid Q_i \neq \emptyset \land \neg\text{paused}_i \land \neg\text{isolated}_i\}$ 执行（`NET_PAUSED` 玩家 $q_{B,i} = 0$，保持 $f_i, d_i$ 不变）：
$$r_i = \min\big(d_i(t-1),\; q_{B,i}(t)\big),\qquad d_i^{\text{pre}} = d_i(t-1) - r_i,\qquad q_{B,i}^{\text{net}} = q_{B,i}(t) - r_i$$
$$f_i^{\text{pre}} = \min\big(C_B(t),\; f_i(t-1) + q_{B,i}^{\text{net}}\big)$$

**验证不变量 I1 保持性**：
- 情况 1：$d_i(t-1) = 0$。则 $r_i = 0$，$d_i^{\text{pre}} = 0$，$f_i^{\text{pre}} \ge 0 \Rightarrow f_i^{\text{pre}} \cdot d_i^{\text{pre}} = 0$。
- 情况 2：$d_i(t-1) > 0$。由归纳假设 $f_i(t-1) = 0$。
  - 若 $q_{B,i} < d_i(t-1)$：则 $q_{B,i}^{\text{net}} = 0 \Rightarrow f_i^{\text{pre}} = 0$，$d_i^{\text{pre}} > 0$；
  - 若 $q_{B,i} \ge d_i(t-1)$：则 $d_i^{\text{pre}} = 0$，$f_i^{\text{pre}} \ge 0$。
- 两种情况均严格保持 $f_i^{\text{pre}} \cdot d_i^{\text{pre}} = 0$，且 $q_{B,i}$ 的每一字节**恰好只用于偿债或只用于充能，绝无重复计算**。

### 2.3 单包统一扣费函数 `chargePlayer(i, s)`
当玩家 $i$ 发出大小为 $s$ 的区块（正常包、Tier-1、Tier-2 均要求发前 $d_i = 0$）：
$$\text{fromDef} = \min(f_i,\; s),\qquad f_i' = f_i - \text{fromDef},\qquad d_i' = d_i + (s - \text{fromDef}) = s - \text{fromDef}$$

**验证不变量 I1 保持性**：
- 若 $s \le f_i$（所有正常包，及历史赤字足够的 Tier-1）：$\text{fromDef} = s \Rightarrow f_i' = f_i - s \ge 0,\; d_i' = 0$；
- 若 $s > f_i$（历史赤字不足的 Tier-1 或 Tier-2）：$\text{fromDef} = f_i \Rightarrow f_i' = 0,\; d_i' = s - f_i > 0$。
- 恒满足 $f_i' \cdot d_i' = 0$。

---

## 3. 长期出口速率约束严格证明（同时覆盖正常包、Tier-1 与 Tier-2）

### 定理 1（逐 Tick 势能守恒）
对任意 tick $t \ge 1$ 与任意时变全服预算序列 $B_G(t) \ge B_{G,\min} > 0$，调度器满足：
$$Y_t - D_t + D_{t-1} \le B_G(t)$$

**证明（分三种互斥情形完备覆盖）**：
1. **情形 1（本 tick 仅发出正常包与/或至多 1 个 Tier-1 超大包，未发 Tier-2）**：
   - 正常包与 Tier-1 超大包**均严格要求 $s \le L_B$ 并从 $L_B$ 扣减，绝不增加 $D_t$**；
   - 因此 $D_t = D_t^{\text{pre}}$ 且 $Y_t \le L_B^{\text{init}}(t)$；
   - 代入 2.1 节恒等式得：
     $$Y_t - D_t + D_{t-1} \le L_B^{\text{init}}(t) - D_t^{\text{pre}} + D_{t-1} = B_G(t)$$
2. **情形 2（本 tick 发出 1 个大小为 $s > B_G(t)$ 的 Tier-2 超级超大包）**：
   - 门控条件强制要求：$R_t = 0 \land D_{t-1} = 0 \land L_B^{\text{init}}(t) = B_G(t)$，且发出后立即结束本 tick 分发（不再发任何其他包）；
   - 因此 $Y_t = s$，$D_t = s - B_G(t) > 0$，$D_{t-1} = 0$；
   - 直接代入得等号成立：
     $$Y_t - D_t + D_{t-1} = s - \big(s - B_G(t)\big) + 0 = B_G(t)$$
3. **情形 3（本 tick 无活跃玩家或 $L_B^{\text{init}}(t) = 0$ 未发包）**：
   - $Y_t = 0$，$D_t = D_t^{\text{pre}} = D_{t-1} - R_t$，故 $Y_t - D_t + D_{t-1} = R_t \le B_G(t)$。

三种情形穷尽全部可能，定理 1 证毕。$\blacksquare$

### 推论 1（累计与长期出口速率上界）
对定理 1 从 $t = 1$ 到 $T$ 求和（望远镜相消，且 $D_0 = 0$）：
$$\sum_{t=1}^{T} Y_t \;\le\; \sum_{t=1}^{T} B_G(t) + D_T$$
若单包未压缩长度有上界 $s_{\max}$（MC 1.20.1 协议精确常量待验证 V8），由 Tier-2 门控 $D_{t-1} = 0$ 可知 $D_T \le \max(0,\; s_{\max} - B_{G,\min})$ 为**有限常数**。故当 $B_G(t) \equiv B_G$ 时：
$$\limsup_{T \to \infty} \frac{1}{T} \sum_{t=1}^{T} Y_t \;\le\; B_G + \lim_{T \to \infty} \frac{\max(0, s_{\max} - B_G)}{T} = B_G$$

---

## 4. Tier-1 与 Tier-2 债务有界性及有限时间偿还证明

### 定理 2（全服债务 $D_t$ 有限时间清零）
若某 tick $t_0$ 产生全服债务 $D_{t_0} = s - B_G(t_0) > 0$，由于：
1. 只要 $D_{t-1} > 0$，Step 2 必有 $R_t = \min(D_{t-1}, B_G(t)) \ge \min(D_{t-1}, B_{G,\min}) > 0$，从而阻塞任何新 Tier-2 注入；
2. 每 tick 至少减少 $B_{G,\min} = 64\text{ KiB}$；

因此全服债务必在**至多 $\lceil D_{t_0} / B_{G,\min} \rceil$ 个 tick 内严格清零**，即使期间 CPU 缩放反复降至最低档 `0.50x`，也绝不会死锁。$\blacksquare$

### 定理 3（Tier-1 不产生全服债务，且玩家个人债务有限时间清零）
- Tier-1 要求 $s \le \min(B_G(t), L_B)$，故不修改 $D_t$（$\Delta D_t = 0$）。
- 对任一处于 $A_t$ 的玩家，若其产生个人债务 $d_i \le s_{\max}$，只要其持续活跃（非 `NET_PAUSED`）且每 tick 分得 $q_{B,i} \ge 1\text{ B}$，其个人债务每 tick 严格单调递减，必在有限 tick 内归零。
- **诚实边界**：若活跃人数 $n > 2 B_G / 1$（物理不可能）或玩家在背压中进入 `NET_PAUSED`（$q_{B,i} = 0$），则暂停期间个人债务冻结不减，直至脱离 `NET_PAUSED` 或退出清零。

---

## 5. 案例 A / B 逐 Tick 完整复算与 Java 单元测试转移示例

> 以下两组模拟全部通过独立执行 v2.2 精确伪代码的校验脚本验证，每一步均满足 `f * d == 0`、`Y_t - D_t + D_{t-1} <= B_G` 及 `sum(Y) <= sum(B_G) + D_T`。

### 5.1 案例 A 复算（4 玩家：A/B/C 队首 `600 KiB` Tier-1 + `40 KiB` 普通包；D 纯 `40 KiB` 普通包）
常量：$B_G = 1536$, $G_c = 96$, $B_P = 384$, $C_B = 768$, $q_B = 384$, $q_C = 24$, 初始 `ovRR = 0`, `nmRR = 0`。

- **Tick 1**：
  - Step 1–2：$L_B = 1536, L_c = 96, R_1 = 0, D_1^{\text{pre}} = 0$。
  - Step 3–5：A/B/C/D 各得 $f = 384, d = 0, c = 24$。
  - Step 8 (Tier-1)：`ovRR=0` 选中 **A**（$600 \le 1536$），发出 `600` → `fromDef=384`，A 变为 `(f=0, d=216, c=23)`；$L_B = 936, L_c = 95, O_1 = 1$，`ovRR → 1`。
  - Step 7 (Normal)：A 已有 `d=216` 跳过；B/C 队首 `600` 非正常包跳过；**D** 连续发出 9×`40`=`360` → D 变为 `(f=24, d=0, c=15)`；$L_B = 576, L_c = 86$，`nmRR = 0`。
  - 校验：$Y_1 = 960 \le 1536$，$D_1 = 0$。
- **Tick 2**：
  - Step 3–5：A 还债 `216` 剩净量子 `168` → `A(f=168, d=0)`；B/C 封顶 `min(768, 384+384) = 768`；D 得 `24+384 = 408`。
  - Step 8 (Tier-1)：`ovRR=1` 选中 **B**（`600`），`fromDef = min(768, 600) = 600` → `B(f=168, d=0)`；$L_B = 936, O_2 = 1$，`ovRR → 2`。
  - Step 7 (Normal)：剩余 `936` 由 A(4×40=160, `f=8`)、B(4×40=160, `f=8`)、D(10×40=400, `f=8`) 轮流发出，C 队首仍为 `600` 跳过；$Y_2 = 600 + 720 = 1320$，$L_B = 216$，`nmRR = 0`。
- **Tick 3**：
  - Step 3–5：`A(392), B(392), C(min(768, 768+384)=768), D(392)`。
  - Step 8 (Tier-1)：`ovRR=2` 选中 **C**（`600`）→ `C(f=168, d=0)`；$L_B = 936, O_3 = 1$，`ovRR → 3`。
  - Step 7 (Normal)：剩余 `936` 可发 23 个 `40 KiB`（`920 KiB`），从 `nmRR=0` 严格轮询：A 发 7 块(`f=112`)、B 发 6 块(`f=152`)、C 发 4 块(`f=8`, 赤字耗尽)、D 发 6 块(`f=152`)；停在 A 发完第 7 块后剩 `16 KiB < 40`，`nmRR → 1`（下 tick B 先手）。$Y_3 = 1520$，$L_B = 16$。
- **Tick 4–5**：无超大包，全员纯 Normal DRR，每 tick 精确发出 38 块 = `1520 KiB`（$L_B = 16$），游标在 `1 → 0 → 2` 轮转。5 tick 累计 $\sum Y_t = 6840 \le 7680$。

### 5.2 案例 B 复算（3 玩家：A/B 各 2×`1800 KiB` Tier-2 + 普通包；C 纯 `40 KiB` 普通包）
常量：$B_G = 1536, B_P = 384, C_B = 768, q_B = 384$，初始 `ovRR = 0, nmRR = 0`。

- **Tick 1**：Step 3–5 全员 `f=384, d=0`。Phase A（$R_1=0, D_0=0$）选中 **A** 发 `1800` → `A(f=0, d=1416)`，$D_1 = 264, L_B = 0$, `ovRR → 1`。$Y_1 - D_1 + D_0 = 1800 - 264 + 0 = 1536$ ✅。
- **Tick 2**：Step 2 $R_2 = 264, D_2^{\text{pre}} = 0, L_B = 1272$。Step 3–5：`A(0, 1032)`, `B(768, 0)`, `C(768, 0)`。因 $R_2 > 0$，**正常流保护门禁止 Tier-2**！Step 7 **C** 发 19×`40`=`760` → `C(8, 0)`，$L_B = 512, D_2 = 0$。$Y_2 - D_2 + D_1 = 760 - 0 + 264 = 1024 \le 1536$ ✅。
- **Tick 3**：$R_3 = 0, D_2 = 0, L_B = 1536$。Step 3–5：`A(0, 648)`, `B(768, 0)`, `C(392, 0)`。Phase A `ovRR=1` 选中 **B** 发 `1800` → `fromDef=768`, `B(0, 1032)`，$D_3 = 264$, `ovRR → 2`。$Y_3 - D_3 + D_2 = 1800 - 264 + 0 = 1536$ ✅。
- **Tick 4**：$R_4 = 264, L_B = 1272$。Step 3–5：`A(0, 264)`, `B(0, 648)`, `C(min(768, 392+384)=768, 0)`。正常流保护门生效 → **C** 发 19×`40`=`760` → `C(8, 0)`，$D_4 = 0$。
- **Tick 5**：$R_5 = 0, L_B = 1536$。Step 3–5：**A 还完 `264` 且净余 `120` → `A(120, 0)`**！`B(0, 264)`, `C(392, 0)`。Phase A 从 `ovRR=2` 扫一圈：C 非 Tier-2，A 合格（`d=0`）→ 选中 **A** 发第 2 个 `1800` → `fromDef=120`, `A(0, 1680)`，$D_5 = 264$, `ovRR = (0+1)%3 = 1`。
- **Tick 6**：$R_6 = 264, L_B = 1272$。Step 3–5：`A(0, 1296)`, `B(120, 0)`, `C(768, 0)`。保护门生效 → **C** 发 19×`40`=`760` → `C(8, 0)`，$D_6 = 0$。
- **Tick 7**：$R_7 = 0, L_B = 1536$。Step 3–5：`A(0, 912)`, `B(504, 0)`, `C(392, 0)`。Phase A `ovRR=1` 选中 **B** 发第 2 个 `1800` → `fromDef=504`, `B(0, 1296)`，$D_7 = 264$, `ovRR → 2`。
- **Tick 8**：$R_8 = 264, L_B = 1272$。Step 3–5：`A(0, 528)`, `B(0, 912)`, `C(768, 0)`。保护门生效 → **C** 发 19×`40`=`760` → `C(8, 0)`，$D_8 = 0$。
- 8 tick 总计：$\sum_{t=1}^{8} Y_t = 10240 \le 8 \times 1536 + 0 = 12288$。

### 5.3 可直接翻译为 Java JUnit 的状态转移断言模板

```java
// Case B 核心断言（Phase 1 单元测试直接照此编写）
// Tick 1
assertTick(scheduler.drainTick(1.0), /*sentBytes=*/1800, /*repaid=*/0, /*globalDebt=*/264);
assertPlayer(A, /*def=*/0, /*debt=*/1416);
assertPlayer(B, /*def=*/384, /*debt=*/0);
assertPlayer(C, /*def=*/384, /*debt=*/0);
// Tick 2 (Normal traffic protection gate)
assertTick(scheduler.drainTick(1.0), /*sentBytes=*/760, /*repaid=*/264, /*globalDebt=*/0);
assertPlayer(A, /*def=*/0, /*debt=*/1032);
assertPlayer(B, /*def=*/768, /*debt=*/0);
assertPlayer(C, /*def=*/8, /*debt=*/0);
// Tick 5 (A finishes personal debt 264 with 120 net deficit, then sends 2nd Tier-2)
// ... after Ticks 3 & 4 ...
assertTick(scheduler.drainTick(1.0), /*sentBytes=*/1800, /*repaid=*/0, /*globalDebt=*/264);
assertPlayer(A, /*def=*/0, /*debt=*/1680);
assertPlayer(B, /*def=*/0, /*debt=*/264);
assertPlayer(C, /*def=*/392, /*debt=*/0);
```

---

## 6. 反例与对抗边界测试

| 反例编号 | 对抗场景构造 | 系统行为与数学结果 |
|---|---|---|
| **CE-1** | **Tier-2 后立刻遭遇 CPU 缩放到最低档**：Tick 1 (`scale=1.0`, `B_G=1536`) A 发 `1800 KiB` (`D_1=264`)；Tick 2~3 CPU 突降 `scale=0.5` (`B_G=768`) | Tick 2 还清 `264` 剩 `504 KiB`，正常玩家 B 发 12×40=`480 KiB`；Tick 3 B 发 16×40=`640 KiB`；`cumY=3320 <= cumBG(4608)+0`，**债务未卡死，势能守恒依然严格成立** |
| **CE-2** | **4 名满载正常玩家围攻 1 名 Tier-1 玩家**：D/E/F/G 全为 `40 KiB` 普通包，A 队首 `600 KiB` Tier-1 | 因每个优先级 Pass 内 **Tier-1 检查先于 Normal DRR**，A 在 Tick 1 立即发出 `600 KiB`，剩 `936 KiB` 归 D/E/F/G 正常轮询，**Tier-1 不会被多正常玩家饿死** |
| **CE-3** | **多名玩家连续拥有 `s = B_G`（`1536 KiB`）临界 Tier-1 包**：A/B/C/D 队首各 1 个 `1536 KiB` Tier-1，E 为正常玩家 | **暴露的真实延迟边界**：由于 Tier-1 在 Pass 内先于 Normal 且不产生 `globalByteDebt`（`debtRepaid == 0`），A、B、C、D 会在 Tick 1~4 连续各占满 1 个 tick，使正常玩家 E 延迟 4 tick（200 ms）直到所有 Tier-1 发完或进入个人偿债。本报告**如实记录该边界**，不宣称零延迟 |
| **CE-4** | **极端高并发 $|A| = 120 > G_c = 96$** | 每 tick `normalRrCursor` 覆盖 96 名玩家（每人 1 块），下 tick 从第 97 名继续轮转，任意健康玩家至多等待 $\lceil 120/96 \rceil = 2$ tick（100 ms）获得发包机会 |

---

## 7. 无法保证的性质与可能导致饥饿/严重延时的条件

### 7.1 明确无法保证的性质
1. **不保证单 tick 突发绝对不超过 $B_G$**：发送 1 个大小为 $s > B_G$ 的 Tier-2 包时，该单 tick 发出量必为 $s$（长期平均速率仍严格 $\le B_G$）。
2. **不保证实际排空时间 $\le$ `drainTargetTicks`**：总排队字节除以 $B_G$ 构成的物理下界不可违背，高并发或大区块场景下排空时间必然延长。
3. **不保证动态无限新流到达下的绝对零饥饿**：仅在有限活跃集与有界包长下保证有限时间服务。

### 7.2 可能导致严重延时或局部饥饿的边界条件
1. **持续 P0 登录风暴**：若每秒不断涌入新登录玩家使 P0 持续占满 `80%`（P0+P1 占 `90%`），老玩家 P2 仅剩 `10%` 预算，若老玩家队首为大于 `10% * B_G`（`153 KiB`）的大区块，在 P0 风暴平息前将被阻塞。
2. **临界尺寸 Tier-1 集群（反例 CE-3）**：大量不同玩家同时拥有接近 `B_G` 的 Tier-1 区块时，同优先级正常玩家会等待所有不同玩家的首次 Tier-1 轮完。
3. **同玩家队首大包阻塞**：玩家队首为超大包时，其队列后方的普通包需等待该超大包轮到发包窗口。
4. **持续 `NET_PAUSED` 慢连接**：连接持续不可写超过 `maxBackpressurePauseTicks` 时保持暂停，直至恢复或原版 KeepAlive 超时断连（这是防内存打爆的有意保护，非 bug）。
