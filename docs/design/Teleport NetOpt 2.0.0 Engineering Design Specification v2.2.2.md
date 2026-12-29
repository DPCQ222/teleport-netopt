# Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.2

> **文档状态**：v2.2.2（响应独立代码审查 `CONDITIONAL PASS` 的全部 P0-01～03 与 P1-01～07 修复，Gate 1～3 参考模型测试全部实机运行通过；**未修改任何生产源码，未启动 Forge 生产集成**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **目标环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不修改协议）  
> **配套数学审查报告**：[Teleport NetOpt v2.2.2 DRR Mathematical Audit.md](Teleport%20NetOpt%20v2.2.2%20DRR%20Mathematical%20Audit.md)  
> **独立 Java 参考验证资产**：`tnp-bench/drr-model/`（纯 JDK 17，非生产源码，已使用 `javac --release 17 -Xlint:all` 零警告编译并通过全部 24 项实测）

---

## 1. v2.2.1 → v2.2.2 修订溯源表（响应 Commit `927a1e1` 独立审查）

| 审查编号 | 级别 | 问题与修复内容 | 影响范围 | 验证项 |
|---|---|---|---|---|
| **P0-01** | **P0** | **修复 Forget 标记生命周期错误**：彻底移除按坐标记录的 `Set<Long> forgottenKeys`；`onForgetChunk(p, cx, cz)` 仅取消当前排队的特定任务实例（`dispatchToken`），绝不永久毒化 `(cx, cz)`；同坐标重新入队分配全新 `dispatchToken` 并正常发送 | `ReferenceScheduler`, `AsyncDispatchTracker`, 第 4、5 节 | `FIX-01`, `FIX-08` |
| **P0-02** | **P0** | **修复 I7 唯一性定义**：由 `Set<String> committedChunkIds` 改为按唯一单调递增 **`long dispatchToken`** 校验（`Set<Long> committedTokens`）；同一任务实例最多提交一次，同一 `(cx, cz)` 卸载重载分配新 token 可正常提交 | `InvariantChecker`, `ReferenceScheduler`, 第 5.2 节 | `FIX-02`, `FIX-03` |
| **P0-03** | **P0** | **补齐异步 `ChannelFuture` 生命周期与竞争模型**：新增 `AsyncDispatchTracker`，显式建模 `QUEUED -> IN_FLIGHT -> (FUTURE_SUCCEEDED | FUTURE_FAILED | SETTLED_ON_DISCONNECT)`，覆盖异步成功、异步失败（不重入队不回滚账本）、重复/冲突回调幂等、断连与回调竞争、Forget 与 in-flight 竞争及回调归属校验 | `AsyncDispatchTracker`, `ReferenceScheduler`, 第 5.3 节 | `FIX-04`～`FIX-08` |
| **P1-01** | **P1** | **补齐 Tier-2 长期公平性与量化报表**：新增 `FairnessSuite`（`FAIR-01`～`FAIR-05`），100 tick 长周期输出每玩家发送字节/区块、最大等待 tick、最大 deficit/debt、Jain 公平指数、饥饿判定与权重比 | `FairnessSuite`, 审计第 6 节 | `FAIR-01`～`FAIR-05` |
| **P1-02** | **P1** | **稳定 RR 轮转结构**：将易受列表下标漂移影响的整数下标游标改为基于玩家 ID 的稳定轮转环（`oversizedRrOrder` / `normalRrOrder`），新玩家追加队尾、退出精准移除、暂停保持相对位置跳过、成功发送旋至队尾 | `ReferenceScheduler`, 第 5.4 节 | `FAIR-04`, `CaseA/B` |
| **P1-03** | **P1** | **明确 `commitDispatch()` 异常安全事务边界**：采用两阶段 **validate-before-mutate**（先校验队列尾 token、个人零欠债、tracker 状态、I7、ledger 容量，全部通过后再执行纯内存确定性提交，无外部 I/O） | `ReferenceScheduler`, `TickBudgetLedger`, 第 5.3 节 | `ADV-5`, `FIX-02` |
| **P1-04** | **P1** | **I8/I9 Tier-2 限制转为可执行断言**：`InvariantChecker` 显式断言 Tier-2 tick 中无 P0/P1/P2/WC 混发、`bytesLeft == 0`、`globalDebtAfter == sent - B_G` 及分阶段守恒 | `InvariantChecker`, 第 5.2 节 | 全部 24 项测试 |
| **P1-05** | **P1** | **明确 `qB == 0` 边界与活跃人数上限**：配置 `maxActivePlayersPerTick`（默认 4096）并对每位活跃玩家强制 `qB >= 1 B/tick` 下界，杜绝整数除零饥饿 | `ReferenceScheduler`, 第 7.1 节 | `ADV-6`, `ADV-8` |
| **P1-06** | **P1** | **拆分 I10 为三维度独立验证**：`I10a`（个人净信用 `delta == -s`）、`I10b`（token 单调生命周期）、`I10c`（`inFlightChunkBytes == sum(IN_FLIGHT tokens)` 且终态单次释放） | `InvariantChecker`, `AsyncDispatchTracker`, 第 5.2 节 | `FIX-04`～`08`, `ADV-1`～`9` |
| **P1-07** | **P1** | **建立 Core 与参考模型逐 tick 差分测试接口**：新增 `TickStateComparator`（`TickSnapshot` / `PlayerTickSnapshot` / `assertTickEquals`） | `TickStateComparator`, `ReferenceScheduler`, 第 13 节 | `ADV-9` |

---

## 2. 总体架构与模块边界

```mermaid
flowchart TD
    subgraph Adapter["Forge 1.20.1 适配层 (待 Gate 4 前字节码核对后实施)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(严格固定协商阈值 + 动态压缩等级)"]
        EV["TnpEvents\n(Tick START/END / Login / Respawn / DimChange / Quit)"]
        FLOW["NettyFlowObserver\n(仅公开 API: isWritable / bytesBeforeUnwritable)"]
    end

    subgraph Guard["安全底线层 (保留 1.2.5-p4 已验证逻辑，永不因预设关闭)"]
        DG["DisconnectGuard\n(权威 isConnected volatile 链 + containsEntityLifecycle)"]
        ISO["FailureIsolation\n(区块 SEND_FAILED -> 清队 + 隔离 + 断连)"]
    end

    subgraph Core["纯 Java Core (零 MC/Forge/Netty/fastutil 依赖)"]
        CPU["CpuPressureModel\n(全服 MSPT EMA + cpuScale in 0.50..1.00)"]
        BP["ConnectionBackpressureModel\n(单连接 3 态背压机 + 冻结/恢复)"]
        AC["AdaptiveController\n(正交组合 + resolveTargetMode 恢复)"]
        LED["TickBudgetLedger\n(全服单 tick 唯一共享预算账本)"]
        TRK["AsyncDispatchTracker\n(dispatchToken 生命周期 + 幂等 L3 异步回调)"]
        DRR["FairChunkScheduler<K,T>\n(稳定 RR 环 + P0/P1/P2 双维 DRR + 4 阶段提交)"]
        PQ["PlayerChunkQueue<T>\n(数组尾部出队 + 索引同步 + Forget 实例取消)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning\n(volatile 等级策略 + 256KiB 缓存上限 + Flush合并)"]
        NS["NetStats\n(LongAdder: compressedBytes / protocolFrameBytes)"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk(分配新 dispatchToken 全入队) / Forget(仅取消在队实例)"| DRR
    EV -->|"tickMs"| CPU
    FLOW -->|"writable / headroom / inFlight"| BP
    CPU --> AC
    BP --> AC
    AC -->|"volatile AdaptivePolicy"| NT
    AC -->|"单连接背压态 + cpuScale"| DRR
    DRR <-->|"唯一共享实例"| LED
    DRR <-->|"Token 状态与在途字节"| TRK
    DRR --> PQ
    DRR -->|"SYNC_WRITE_EXCEPTION"| ISO
    CE <--> NT
    CE --> NS
```

---

## 3. 核心类职责

| 层级 | 类名 | 核心职责 |
|---|---|---|
| `core` | `TickBudgetLedger` | 全服单 tick **唯一共享预算账本**（`bytesLeft`、`chunksLeft`、分阶段统计、`canConsumeTier2` 预检；禁止负值与重复扣减） |
| `core` | `AsyncDispatchTracker` | 基于唯一单调递增 `dispatchToken` 管理任务全生命周期（`QUEUED` → `IN_FLIGHT` → `FUTURE_SUCCEEDED` / `FUTURE_FAILED` / `SETTLED_ON_DISCONNECT`），实现重复回调幂等、断连竞争清算、Forget 与在途任务隔离及归属校验 |
| `core` | `FairChunkScheduler<K, T>` | 主调度器（与 `ReferenceScheduler` 1-to-1 对齐）：稳定玩家 ID 轮转环（`oversizedRrOrder` / `normalRrOrder`）、12 步调度、validate-before-mutate 原子提交、`qB >= 1` 下界与 `maxActivePlayersPerTick` |
| `core` | `PlayerChunkQueue<T>` | 纯 Java 队列（`ArrayList` + `HashMap<Long, Integer>`）：最佳元素在尾部、`peekBest()` 纯只读、`pollExactTail(expectedToken)` 校验 token 并同步删索引、`cancelByKey(key)` Swap-Remove 返回被取消实例交由 tracker 置 `CANCELLED_FORGET` |
| `core` | `Preset`, `ChunkPriority`, `ChunkKey`, `QueuedChunk<T>` | 四套预设参数、P0/P1/P2 切比雪夫分档、区块坐标编解码、不可变任务条目（含 `dispatchToken > 0` 与 `estimatedPayloadBytes > 0`） |
| `core` | `CpuPressureModel`, `ConnectionBackpressureModel`, `AdaptiveController` | 正交分离的全服 CPU 与单连接背压状态机、`NET_PAUSED` 冻结/恢复、`resolveTargetMode` 重载恢复 |
| `test-asset` | `TickStateComparator` | P1-07 逐 tick 差分测试契约（`TickSnapshot` / `assertTickEquals`），用于正式 Core 与参考模型逐 tick 对拍 |

---

## 4. `PlayerChunkQueue<T>` 生命周期与 Forget 实例语义（P0-01）

### 4.1 比较器、索引不变量与 Forget 规则
- 最佳元素位于数组尾部（`items.size() - 1`），`compareForTailBest(a, b)` 按 `P0(0) > P1(1) > P2(2)` → 区块平方距离近优先 → `enqueueSeq` 小优先排序。
- **彻底移除坐标级 `forgottenKeys` 集合**：
  - 收到 `Forget(cx, cz)` 时，调度器仅调用 `ChunkItem cancelled = p.queue.cancelByKey(pack(cx, cz))`；
  - 若当前队列中存在该坐标的待发任务，立即将其置为 `CANCELLED_FORGET` 并从队列/索引移除；
  - 若此时该坐标已有一个更早的 `oldToken` 处于 `IN_FLIGHT`，**不取消、不修改 `oldToken`**（原包已先于 Forget 进入 TCP 字节流，客户端将按 TCP 顺序先收旧块再收 Forget）；
  - 当玩家随后重新进入 `(cx, cz)` 视野时，`enqueueChunk()` 分配**全新 `newToken`** 入队，不受之前任何 Forget 影响，且 `oldToken` 晚到的异步回调按 `oldToken` 结算，**绝不误删 `newToken`**（已由 `FIX-01`、`FIX-03`、`FIX-08` 实测通过）。
- **微基准方案（MB-1～MB-6，64～8192）**：保留 v2.2.1 定义，当前状态仍为 **`NOT RUN`**（待 Phase 1 Core 原型完成后实测）。

---

## 5. 预算账本、四阶段提交、异步模型与 DRR 不变量（P0-02, P0-03, P1-02～P1-06）

### 5.1 十条数学不变量（I1～I10，含 I10a/b/c 拆分）
- **I1**：$\forall i, t:\; \text{playerByteDeficit}_i \ge 0 \land \text{playerChunkDeficit}_i \ge 0$
- **I2**：$\forall i, t:\; \text{playerByteDebt}_i \ge 0$
- **I3**：$\forall i, t:\; \text{playerByteDeficit}_i == 0 \lor \text{playerByteDebt}_i == 0$（单账本互斥）
- **I4**：$\text{globalByteDebt} \ge 0$
- **I5**：`ledger.bytesLeft() >= 0`
- **I6**：`ledger.chunksLeft() >= 0`
- **I7（P0-02 修正）**：每个唯一 **`dispatchToken`** 最多成功提交一次（`Set<Long> committedTokens`）；同一 `(cx, cz)` 卸载重载后分配新 `dispatchToken` 可合法再次提交；重复提交旧 `dispatchToken` 必须被拒绝
- **I8（P1-04 可执行断言）**：$Y_t - D_t + D_{t-1} \le B_G(t)$、$\sum_{k=1}^{t} Y_k \le \sum_{k=1}^{t} B_G(k) + D_t$；非 Tier-2 tick 满足分阶段求和守恒、`bytesConsumed + bytesLeft == initialAvailBytes`、`chunksConsumed + chunksLeft == initialAvailChunks`
- **I9（P1-04 可执行断言）**：提交 Tier-2 时必满足 $D_{t-1} == 0 \land R_t == 0 \land \text{chunksConsumed} == 1 \land \text{chunksP0..WC} == 0 \land \text{bytesLeft} == 0 \land D_t == Y_t - B_G(t)$
- **I10（P1-06 三维拆分）**：
  - **I10a（个人信用单次扣费）**：提交大小为 $s$ 的 token 前后，净信用 $N_i = f_i - d_i$ 严格满足 $N_i' - N_i = -s$；
  - **I10b（队列任务单调生命周期）**：每个 `dispatchToken` 严格遵循单调状态图，终态不可逆、不可重复转入 `IN_FLIGHT`；
  - **I10c（在途异步状态一致）**：$\forall i,\; \text{player}_i.\text{inFlightChunkBytes} \equiv \sum_{k \in \text{IN\_FLIGHT}(i)} s_k \ge 0$，且首次终态回调或断连清算精确扣减一次，重复/晚到回调幂等忽略。

### 5.2 四阶段同步提交 + 异步 `ChannelFuture` 模型（P0-03 & P1-03）

```text
[主线程同步路径]
peekBest() -> prepareDispatch() -> dispatch() [L2 Channel 接受写入] -> commitDispatch() [两阶段事务]
                                        |                                     |
                                  (L2前失败/跳过)                       (注册 IN_FLIGHT)
                                        v                                     v
                              handleDispatchFailure()           [Netty EventLoop 异步路径 L3]
                                                                onFutureSuccess(token)   [幂等]
                                                                onFutureFailure(token)   [幂等, 不重入队, 不回滚]
                                                                onPlayerDisconnect(p)    [清算所有 IN_FLIGHT]
```

- **扣费时点严格界定**：
  - L1（调用接口前）：零扣费；
  - **L2（`dispatch()` 返回 `ACCEPTED` → `commitDispatch()`）**：**唯一账本扣费点**（先校验队列尾 token、零欠债、tracker 状态、I7、ledger 容量，全部通过后一次性纯内存提交：出队 + 扣个人信用 + 扣 `ledger` + 记 `IN_FLIGHT` 累加 `inFlightChunkBytes`）；
  - L3（Netty `ChannelFuture` 异步成功/失败）：**仅结算 `IN_FLIGHT` 状态与扣减 `inFlightChunkBytes`**，绝不回滚已提交的 `TickBudgetLedger`、`byteDeficit` 或 `byteDebt`，异步失败绝不重新入队；
  - L4（客户端实际接收）：服务端不可同步观测，不参与账本扣费。

### 5.3 稳定玩家 ID 轮转环（P1-02）与 `qB >= 1` 边界（P1-05）
- 维护 `List<String> oversizedRrOrder` 与 `List<String> normalRrOrder`（存玩家唯一标识而非数组下标）：
  - 新玩家加入时追加队尾；
  - 玩家退出/断连时精准移除，**不破坏其余玩家相对轮转顺序**；
  - `NET_PAUSED` 玩家在原位跳过（冻结 deficit/debt，不失序、不囤积）；
  - 成功发出 1 包后 `rotateToBack(order, playerName)`。
- 活跃人数受 `maxActivePlayersPerTick`（默认 `4096`）保护，且对每位活跃玩家强制 `qB = Math.max(1L, rawQB)`，消除整数除法导致 `qB == 0` 的理论退化。

### 5.4 Case A / Case B 最新参考程序实测结果（v2.2.2 稳定 RR 环）

- **Case A（`drrmodel.CaseA`，5 ticks，129 区块，`cumSent = 6840 KiB <= 7680 KiB`，`inFlightAfterSettle = 0`）**：
  - T1：`A:T1(600), D×9` → `sent=960 KiB (10c)`, `left=576 KiB (86c)`, `ovOrder=[B,C,D,A]`
  - T2：`B:T1(600), A×4, B×4, D×10` → `sent=1320 KiB (19c)`, `left=216 KiB (77c)`, `ovOrder=[C,D,A,B]`
  - T3：`C:T1(600), C×4, A×7, B×6, D×6` → `sent=1520 KiB (24c)`, `left=16 KiB (72c)`, `ovOrder=[D,A,B,C]`
  - T4：`C×9, B×10, D×10, A×9` → `sent=1520 KiB (38c)`, `left=16 KiB (58c)`
  - T5：`C×10, A×10, B×9, D×9` → `sent=1520 KiB (38c)`, `left=16 KiB (58c)`（注：相对 v2.2.1 仅 T5 轮转起点因稳定玩家环由 `A/B` 先手变为 `C/A` 先手，总字节与公平性完全一致）
- **Case B（`drrmodel.CaseB`，8 ticks，80 区块，`cumSent = 10240 KiB <= 12288 KiB`，`inFlightAfterSettle = 0`）**：
  - T1/T3/T5/T7 严格交替 `A:T2(1800) → B:T2(1800) → A:T2(1800) → B:T2(1800)`（每 tick `gDebt: 0→264`）；
  - T2/T4/T6/T8 正常流保护门生效，`C×19 = 760 KiB`（每 tick `gDebt: 264→0`），**与 v2.2.1 逐 tick 数值完全一致**。

---

## 6～12. 保留的 v2.2.1 既有规范（无破坏性变更）

- **P0/P1/P2 双维预算与 12 人同时登录**（`ADV-1`, `ADV-2` 实测通过：纯登录 150 ms 全员集齐 3×3；12+2 混合登录 200 ms 全员集齐 3×3 且老玩家零停顿）；
- **CPU 缩放边界与 `NET_PAUSED` 冻结/恢复状态机**（`ADV-3`, `ADV-4`, `ADV-8` 实测通过）；
- **压缩协议安全**：完全移除自定义 `compressionThreshold`，全连接期固定沿用登录协商阈值，仅在线动态调节压缩等级，关闭接管自动恢复 `DEFAULT_COMPRESSION`；
- **`ThreadLocal` 缓冲（256 KiB 上限、60s 空闲缩容、`BUFFER_EPOCH` 惰性失效）**；
- **连续传送生命周期（`sessionDeadline`、跨维/重生绕过防抖、`pruneFarChunks` Chunk 单位）**；
- **四套预设（`AUTO / BALANCED / LOW_CPU / NARROWBAND`）与永不关闭的 5 项安全底线**；
- **五类网络字节指标严格区分与 S8 误差公式 $\Delta_{\text{bytes}}(X, A) \le +2.0\%$**。

---

## 13. Gate 1～Gate 4 验收矩阵与当前状态

| Gate | 验收内容 | 测试套件 | 当前状态 |
|---|---|---|---|
| **Gate 1** | Forget 实例绑定、`dispatchToken` I7 唯一性、参考模型逐 tick 守恒与队列索引 | `CaseA`, `CaseB`, `FIX-01..03`, `ADV-1..9` | **PASS（本机 JDK `--release 17` 实测通过）** |
| **Gate 2** | 跨账本守恒、Tier-2 长期公平性、动态增删与 `HEALTHY/THROTTLED` 2:1 权重 | `FAIR-01..05`（见审计第 6 节完整报表） | **PASS（本机 JDK `--release 17` 实测通过）** |
| **Gate 3** | `ChannelFuture` 异步成功/失败、重复回调幂等、断连竞争、Forget 与 in-flight 竞争 | `FIX-04..08` | **PASS（本机 JDK `--release 17` 实测通过）** |
| **Phase 1 Core** | 正式 `com.teleportnetopt.core` 实现 + 与参考模型的 `TickStateComparator` 差分测试 + `PlayerChunkQueue` MB-1～MB-6 微基准 | JUnit + `TickStateComparator` + JMH | **NOT RUN（待人工批准启动 Phase 1）** |
| **Gate 4（Forge 生产准入）** | Forge 47.4.29 字节码核对（V1～V8、V10）、L2 `reobfJar` + `verifyRefmap`、L3 实机协议回归、L4 `tnp-bench` v2（S1～S10 + 30 min Soak） | Forge 47.4.29 实机 | **NOT RUN（禁止提前进入生产集成）** |
