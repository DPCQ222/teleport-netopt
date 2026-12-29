# Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.1

> **文档状态**：v2.2.1 定点修订版（设计审查闭环；**未修改任何生产源码，未启动 Forge Mixin 或 Netty 适配层编码**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **目标环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不修改协议）  
> **配套数学审查报告**：[Teleport NetOpt v2.2.1 DRR Mathematical Audit.md](Teleport%20NetOpt%20v2.2.1%20DRR%20Mathematical%20Audit.md)  
> **独立 Java 参考验证资产**：`tnp-bench/drr-model/`（非生产源码，已使用 JDK `--release 17` 编译并实际执行）

---

## 1. v2.2 → v2.2.1 修订溯源表

| 编号 | 级别 | 修改位置 | 修改原因 | 影响范围 |
|---|---|---|---|---|
| P0-1 | **P0** | 第 5、6 节 | v2.2 中 `runPriorityPass()` 传入原始类型余额副本，Java 按值传递无法把 P0 扣减结果自动回传给 P1/P2/Work-Conserving | 引入共享引用对象 `TickBudgetLedger`；重写 `drainTick()`、`runPriorityPass()`、`runWorkConservingPass()` 与 `commitDispatch()` |
| P0-2 | **P0** | 第 5.3 节 | v2.2 的 `dispatchAndCharge()` 未明确区分四层“发送成功”语义与同步/异步失败原子性 | 拆分为 `peekBest() -> prepareDispatch() -> dispatch() -> commitDispatch()` + 覆盖 7 类失败的 `handleDispatchFailure()` |
| P0-3 | **P0** | `tnp-bench/drr-model/` & 第 5.4、6.2 节 | v2.2 缺少可独立运行编译的 Java 参考模型 | 建立 7 文件 Java 17 参考模型（`ReferenceScheduler`、`TickBudgetLedger`、`CaseA`、`CaseB`、`AdversarialCases`、`InvariantChecker`、`README`），全部文档数据由实测输出生成 |
| P0-4 | **P0** | 第 5.1 节 & 审计报告 | v2.2 未以统一编号覆盖 I1～I10 全部十条不变量 | 完整定义并由 `InvariantChecker` 逐包/逐 tick 校验 I1～I10 |
| P1-1 | **P1** | 第 7.2 节 | v2.2 缺少 `NET_PAUSED` 进入/冻结/恢复/抖动 6 项核心问题显式规范 | 补齐完整状态转换、账本冻结与恢复规则，并由 `AdversarialCases` ADV-4 实测验证 |
| P1-2 | **P1** | 第 4.4 节 | 理论复杂度不能代替实测性能证明 | 保留 `ArrayList + HashMap` 简洁结构，补充 6 档规模（64～8192）`PlayerChunkQueue` 微基准方案（标明 `NOT RUN`） |
| P1-3 | **P1** | 第 12.2、13 节 | 进一步杜绝将 `estimatedPayloadBytes` 或 `interfaceTxBytes` 误称为“实际带宽” | 明确五类网络字节指标边界，给出 S8 误差公式 $\Delta_{\text{bytes}}(X, A)$ 与采样/重传有效性检查 |
| P1-4 | **P1** | 第 7.1 节 & 审计报告 | 清理量纲不严谨边界描述，补充整数取整、`q_B=0`、`B_G < s_min` 及 `n > G_c` 分析 | 全量纲一致推导，并由 `AdversarialCases` ADV-6、ADV-8 实测验证 |

---

## 2. 总体架构与模块边界

```mermaid
flowchart TD
    subgraph Adapter["Forge 1.20.1 适配层 (mixin / adapter / net)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(固定协商阈值 + 动态压缩等级)"]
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
        DRR["FairChunkScheduler<K,T>\n(P0/P1/P2 双维 DRR + 4 阶段提交管线)"]
        PQ["PlayerChunkQueue<T>\n(数组尾部出队 + 索引同步 + Forget 抵消)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning\n(volatile 等级策略 + 256KiB 缓存上限 + Flush合并)"]
        NS["NetStats\n(LongAdder: compressedBytes / protocolFrameBytes)"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk(全入队, 无直通) / ForgetChunk"| DRR
    EV -->|"tickMs"| CPU
    FLOW -->|"writable / headroom / inFlight"| BP
    CPU --> AC
    BP --> AC
    AC -->|"volatile AdaptivePolicy"| NT
    AC -->|"单连接背压态 + cpuScale"| DRR
    DRR <-->|"唯一共享实例"| LED
    DRR --> PQ
    DRR -->|"SYNC_WRITE_EXCEPTION"| ISO
    CE <--> NT
    CE --> NS
```

- **`com.teleportnetopt.core`**：纯 JDK 17，零 MC / Forge / Netty / fastutil 依赖，不引入 DI 框架或多余抽象层。
- **保留的 1.2.5-p4 成果**：纯服务端零客户端安装、移除 `entity_track` 与 `TeleportAck`、保留 `DisconnectGuard` 与 `FailureIsolation`、修复混合 `BundlePacket` 强转隐患与 `PacketKind` 漏分类。

---

## 3. 核心类职责

| 层级 | 类名 | 核心职责 |
|---|---|---|
| `core` | `TickBudgetLedger` | 全服单 tick **唯一共享预算账本**（持有 `bytesLeft`、`chunksLeft`、各阶段调试统计及 `oversizedCommitted`/`tier2Committed` 标志；禁止负值，禁止重复扣减） |
| `core` | `FairChunkScheduler<K, T>` | DRR 主调度器（与参考模型 `ReferenceScheduler` 1-to-1 对齐）：实现 12 步调度与 `peekBest -> prepareDispatch -> dispatch -> commitDispatch / handleDispatchFailure` 管线 |
| `core` | `PlayerChunkQueue<T>` | 纯 Java 队列（`ArrayList` + `HashMap<Long, Integer>`）：最佳元素在尾部、`peekBest()` 纯只读、`pollExactTail()` 同步删索引、`cancelByKey()` Swap-Remove 同步索引 |
| `core` | `Preset`, `ChunkPriority`, `ChunkKey`, `QueuedChunk<T>` | 四套预设参数、P0/P1/P2 切比雪夫分档、区块坐标编解码、不可变条目（强制 `estimatedPayloadBytes > 0`） |
| `core` | `CpuPressureModel`, `ConnectionBackpressureModel`, `AdaptiveController` | 正交分离的全服 CPU 压力与单连接背压状态机、`NET_PAUSED` 冻结与恢复、`resolveTargetMode` 热重载恢复 |
| `adapter` | `ChunkBridge`, `DisconnectGuard` | 绑定 `ServerPlayer`/`Connection`/公开 Netty API 与安全断连隔离底线 |
| `mixin` | `ServerGamePacketListenerImplMixin`, `CompressionEncoderMixin` | 唯一业务包出口（显式 `instanceof`）；严格使用协商阈值 + 动态 `Deflater.setLevel()` + 零分配 VarInt |
| `net` | `NetTuning`, `NetStats` | `256 KiB` 上限 `ThreadLocal` 缓冲（空闲缩容 + 惰性代际失效）、登录后 Flush 合并、`compressedBytes`/`protocolFrameBytes` 统计 |
| `config` / `diag` / `command` | `TnpConfig`, `Settings`, `ConfigMigrator`, `TeleportMonitor`, `TeleportSession`, `TeleportSnapshot`, `PacketKind`, `PacketMeter`, `MeterRegistry`, `SnapshotStore`, `TnpCommand` | `configVersion=2` 迁移与交叉校验、4 类突发会话合并/滚动、有界异步快照、`/tnp status \| net \| dump \| reload \| preset` |

---

## 4. `PlayerChunkQueue<T>` 算法、一致性与微基准方案（P1-2）

### 4.1 比较器与索引不变量
最佳元素排在数组末尾（`items.size() - 1`），`compareForTailBest(a, b)` 规则为：
1. 优先级：`P0(0) > P1(1) > P2(2)`（`Integer.compare(prioB, prioA)`）；
2. 同优先级：距离越近越优先（`Long.compare(distB, distA)`，单位：**Chunk 坐标平方距离**）；
3. 同距离：入队序号 `enqueueSeq` 越小越优先（`Long.compare(b.enqueueSeq, a.enqueueSeq)`）。

严格维护三条不变量：`items.size() == keyToIndex.size()`；$\forall i, \text{keyToIndex.get}(\text{items}[i].\text{key}) == i$；`totalEstimatedBytes == sum(items.estimatedPayloadBytes)`。

### 4.2 纯只读 `peekBest()` 与原子出队
- `peekBest()`：**严格纯只读**（返回 `items.isEmpty() ? null : items.get(items.size() - 1)`），**绝不修改队列、不扣减 deficit/debt/预算**。
- `pollExactTail(long expectedKey)`：仅由 `commitDispatch()` 或 `handleDispatchFailure(STALE_GENERATION | CHUNK_FORGOTTEN)` 调用，校验队尾 `key == expectedKey` 后弹出并同步删除 `keyToIndex`、扣减 `totalEstimatedBytes`。
- `cancelByKey(long key)`：Swap-Remove 后立即更新被搬移元素的 `keyToIndex`，并置 `orderDirty = true`（同 tick 多次 `Forget` 仅置脏一次，tick 末至多排序一次）。
- 同 tick `enqueue(k)` 与 `Forget(k)` 顺序完全确定：`enqueue -> Forget` 抵消不发；`Forget -> enqueue` 先放行 `Forget` 后于 tick 末发新块。

### 4.3 `PlayerChunkQueue` 微基准方案（P1-2，当前状态：`NOT RUN`）
保留当前 `ArrayList + HashMap` 简洁结构，**不提前引入堆/树/开放寻址复杂结构**。在 Phase 1 完成后运行独立 JMH（或 Java 17 预热微基准，预热 5 轮 × 1s，实测 10 轮 × 1s，通过 `com.sun.management.ThreadMXBean#getThreadAllocatedBytes` 采样 GC 分配字节）：

| 编号 | 队列大小 $n$ | 测试场景 | 采集指标 | 评估警戒线（超线再考虑优化数据结构） |
|---|---|---|---|---|
| MB-1 | `64` | 静止玩家（仅第 1 tick 排 1 次，后续 `ensureOrdered` O(1) 命中） | `sort` / `pollBest` / `Forget` / `indexUpdate` / 单 tick 总耗时（P50/P95/P99 µs）及单 tick GC 分配字节 | 单 tick < 20 µs，稳态分配 ≈ 0 B |
| MB-2 | `256` | 静止玩家（视距 8 典型单次传送） | 同上 | 首次排序 < 100 µs，稳态单 tick < 20 µs |
| MB-3 | `1024` | 静止玩家（默认队列上限满载） | 同上 | 首次排序 < 400 µs，稳态单 tick < 30 µs |
| MB-4 | `1024` | 持续移动（每 tick 玩家跨 1 区块，强制每 tick 全量重排 + 索引重建） | 同上 | 单 tick 总耗时 P95 < 500 µs（占 50 ms tick < 1%） |
| MB-5 | `1024` | 高频 `Forget`（每 tick 50 次随机 Swap-Remove + 50 次 `enqueue` + 重排） | 同上 | 单 tick 总耗时 P95 < 500 µs |
| MB-6 | `8192` | 极限压力测试（配置最大允许上限满载 + 移动重排） | 同上 | 记录 P95 耗时与分配量，评估是否需要限制极端配置下的排序频率 |

---

## 5. `TickBudgetLedger`、4 阶段原子提交与 DRR 调度器（P0-1, P0-2, P0-3, P0-4）

### 5.1 统一预算账本 `TickBudgetLedger`（P0-1）

所有阶段（Tier-2 Gate、Pass P0、Pass P1、Pass P2、Work-Conserving）**共享同一个 `TickBudgetLedger` 对象引用**，彻底消除 Java 原始类型按值传递导致的预算脱节：

```java
final class TickBudgetLedger {
    enum Stage { TIER2, P0, P1, P2, WORK_CONSERVING }

    private final long tickGlobalBudgetBytes;   // B_G(t)
    private final int  tickGlobalBudgetChunks;  // G_c(t)
    private final long debtRepaidThisTick;      // R_t = min(globalByteDebt, B_G(t))
    private final long initialAvailBytes;       // B_G(t) - R_t
    private final int  initialAvailChunks;      // G_c(t)

    private long bytesLeft;                     // 恒 >= 0 (I5)
    private int  chunksLeft;                    // 恒 >= 0 (I6)
    private long bytesConsumed;                 // 本 tick 实际提交总估算字节 Y_t
    private int  chunksConsumed;                // 本 tick 实际提交总区块数
    private long bytesP0, bytesP1, bytesP2, bytesWorkConserving, bytesTier2;
    private int  chunksP0, chunksP1, chunksP2, chunksWorkConserving, chunksTier2;
    private long tier2OverrunBytes;             // 仅 Tier-2 时 = s - B_G(t)
    private boolean tier2Committed;
    private boolean oversizedCommitted;         // 本 tick 已提交 1 个 Tier-1 或 Tier-2

    boolean canDispatch(long bytes, int chunks) {
        return bytes >= 0 && chunks >= 0 && bytesLeft >= bytes && chunksLeft >= chunks;
    }

    void consume(long bytes, int chunks, Stage stage) {
        if (stage == Stage.TIER2 || !canDispatch(bytes, chunks)) throw new IllegalStateException();
        bytesLeft -= bytes;
        chunksLeft -= chunks;
        bytesConsumed += bytes;
        chunksConsumed += chunks;
        // 同步累加对应 Stage 调试统计
    }

    long consumeTier2(long packetBytes) {
        if (tier2Committed || oversizedCommitted || debtRepaidThisTick != 0
                || bytesConsumed != 0 || chunksLeft < 1 || packetBytes <= tickGlobalBudgetBytes) {
            throw new IllegalStateException();
        }
        tier2OverrunBytes = packetBytes - tickGlobalBudgetBytes;
        bytesLeft = 0;
        chunksLeft -= 1;
        bytesConsumed += packetBytes;
        chunksConsumed += 1;
        bytesTier2 += packetBytes;
        chunksTier2 += 1;
        tier2Committed = true;
        oversizedCommitted = true;
        return tier2OverrunBytes;
    }
}
```

### 5.2 DRR 完整状态变量与 10 条不变量（I1～I10）

状态变量与 v2.2 保持完全一致（13 个变量：`playerByteDeficit`, `playerChunkDeficit`, `playerByteDebt`, `globalByteDebt`, `playerQuantum`, `playerChunkQuantum`, `playerDeficitCap = 2 * B_P_eff`, `ledger.bytesLeft()`, `ledger.chunksLeft()`, `oversizedRrCursor`, `normalRrCursor`, `debtRepaidThisTick`, `ledger.isOversizedCommitted()`）。

**十条强制不变量（由 `InvariantChecker` 在参考模型每包/每 tick 断言）**：
- **I1**：$\forall i,\; \text{playerByteDeficit}_i \ge 0 \land \text{playerChunkDeficit}_i \ge 0$
- **I2**：$\forall i,\; \text{playerByteDebt}_i \ge 0$
- **I3**：$\forall i,\; \text{playerByteDeficit}_i == 0 \lor \text{playerByteDebt}_i == 0$（单账本互斥，不允许同时承担同一笔未偿还额度）
- **I4**：$\text{globalByteDebt} \ge 0$
- **I5**：`ledger.bytesLeft() >= 0`
- **I6**：`ledger.chunksLeft() >= 0`
- **I7**：单个区块最多成功提交一次（无重复发送、无已发区块重新入队）
- **I8**：单 tick 实际调度估算负载满足势能守恒 $Y_t - D_t + D_{t-1} \le B_G(t)$；未发 Tier-2 时 $Y_t \le B_G(t) - R_t$ 且 `chunksConsumed <= G_c(t)`
- **I9**：Tier-2 绝不绕过全服债务约束（发出 Tier-2 必满足 $D_{t-1} == 0 \land R_t == 0 \land \text{chunksConsumed} == 1 \land D_t == Y_t - B_G(t)$）
- **I10**：每次提交对玩家扣费精确发生一次：设净信用 $N_i = \text{playerByteDeficit}_i - \text{playerByteDebt}_i$，提交大小为 $s$ 的区块前后必有 $N_i' - N_i = -s$

### 5.3 四阶段发送提交语义与失败处理（P0-2）

```text
peekBest() -> prepareDispatch() -> dispatch() -> commitDispatch()
                                        |
                                    (失败/跳过)
                                        v
                              handleDispatchFailure()
```

#### 四层“发送成功”语义严格区分
1. **L1 调用发送接口**：主线程进入 `Connection#send(packet, listener)`。
2. **L2 Netty Channel 接受写入（`DispatchOutcome.ACCEPTED`，`dispatch()` 同步提交边界）**：`Connection#send` 确认 `isConnected()` 为真并将包交由 `Channel#writeAndFlush(...)` 接收，未抛同步 `RuntimeException`。**只有到达 L2 才执行 `commitDispatch()`**。
3. **L3 `ChannelFuture` 完成（异步）**：Netty EventLoop 在操作系统 socket 缓冲写入完成或报错后触发回调，**晚于**主线程 `commitDispatch()`。
4. **L4 客户端实际接收**：TCP ACK 与客户端解码完成，服务端调度器**无法同步观测**。

#### 各阶段精确职责
- **`peekBest()`**：纯只读返回队尾最优元素；不删队列、不扣 deficit/debt/全服预算。
- **`prepareDispatch()`**：顺序检查 ① `!isolated && isConnectionOpen`；② `chunk.generation == currentGeneration`；③ `!forgotten`；④ `!paused && isChannelWritable`；⑤ 预算条件（`ledger.canDispatch` 与当前 Pass 上限）。**绝不做任何不可逆账本变更**。
- **`dispatch()`**：同步调用底层发送接口，返回 `ACCEPTED` / `CHANNEL_UNWRITABLE` / `CHANNEL_CLOSED` / `SYNC_WRITE_EXCEPTION`。
- **`commitDispatch()`**（仅在 `ACCEPTED` 时运行，原子顺序）：
  1. `p.queue.pollExactTail(chunk.key)`（移出队列与索引）；
  2. 玩家单账本扣费：`fromDef = min(def, s); def -= fromDef; debt += (s - fromDef); cDef = max(0, cDef - 1)`；
  3. 共享 `ledger` 唯一扣费：Tier-2 调 `globalByteDebt += ledger.consumeTier2(s)`；正常/Tier-1 调 `ledger.consume(s, 1, stage)`（Tier-1 另调 `ledger.markTier1Committed()`）；
  4. 累加 `inFlightChunkBytes += s`、玩家/会话发送计数，并在外层推进对应游标。

#### `handleDispatchFailure()` 全部 7 类失败处理矩阵

| # | 失败 / 异常类型 | 发生阶段 | 队列处理 | 预算与个人账本处理 | 后续状态动作 |
|---|---|---|---|---|---|
| 1 | **Channel 不可写** (`CHANNEL_UNWRITABLE`) | `prepareDispatch` 或 `dispatch`（L2 前） | **保留区块在队**（不删、不丢） | **零扣减**（不扣 `ledger`、`def`、`debt`） | 立即将玩家切换至 `NET_PAUSED`，本 tick 不再对其调度 |
| 2 | **Channel 已关闭** (`CHANNEL_CLOSED`) | `prepareDispatch` 或 `dispatch`（L2 前） | `queue.clear()`（计入 `closedDrops`） | **零扣减全服预算**；清零该玩家 `def`/`debt`/`inFlight` | 停止该玩家本 tick 调度 |
| 3 | **同步写异常** (`SYNC_WRITE_EXCEPTION`) | `dispatch`（L2 前抛 `RuntimeException`） | `queue.clear()`（计入 `failedDrops`） | **零扣减全服预算**；清零该玩家 `def`/`debt`/`inFlight` | 触发 `FailureIsolation`（置 `isolated=true` + `conn.disconnect`） |
| 4 | **`ChannelFuture` 异步失败** (`ASYNC_FUTURE_FAILED`) | EventLoop 异步回调（**L2 之后**） | **绝不重新入队**（已出队进入 Netty 管线） | **绝不跨线程/回溯回滚已提交账本** | `AtomicLong` 计 `asyncWriteFailures++`、扣减 `inFlightChunkBytes`；若通道已关，下 tick 走正常断连清理 |
| 5 | **玩家已切换维度 / `generation` 失效** (`STALE_GENERATION`) | `prepareDispatch` | `pollExactTail` 移除该失效条目（切维事件已 `clear()`） | **零扣减** | 返回 `SKIPPED_ENTRY`，`idleStreak=0` 继续扫描队列下一有效区块 |
| 6 | **区块已被 `Forget`** (`CHUNK_FORGOTTEN`) | `prepareDispatch` | `pollExactTail` 移除该已抵消条目 | **零扣减** | 返回 `SKIPPED_ENTRY`，`idleStreak=0` 继续扫描下一有效区块 |
| 7 | **估算负载与实际发送字节不一致** (`PAYLOAD_ESTIMATE_MISMATCH`) | 压缩/写出后（非同步失败） | 不影响队列 | **不回滚、不重算**：DRR 全程严格以 `estimatedPayloadBytes` 计账；`compressedBytes` / `protocolFrameBytes` 仅归 `NetStats` 独立观测 | `QueuedChunk` 构造期强制 `estimatedPayloadBytes > 0`，杜绝非法 0/负估算 |

### 5.4 更新后的核心调度伪代码（与 `ReferenceScheduler.java` 1-to-1 对齐）

```java
void drainTick(List<PlayerState> allPlayers, Config cfg, double cpuScaleRaw) {
    double cpuScale = Math.max(0.50, Math.min(1.00, cpuScaleRaw));
    // Step 1: 重置全服有效预算
    long bg = Math.max(64L * 1024L, (long) Math.floor(cfg.globalMaxBytesPerTick * cpuScale));
    int  gc = Math.max(1, (int) Math.floor(cfg.globalMaxChunksPerTick * cpuScale));
    long bpEff = Math.min(cfg.maxChunkBytesPerTick, bg);
    long playerDeficitCap = 2L * bpEff;

    // Step 2: 全服偿债 + 创建唯一共享 TickBudgetLedger
    long debtRepaid = Math.min(globalByteDebt, bg);
    globalByteDebt -= debtRepaid;
    TickBudgetLedger ledger = new TickBudgetLedger(bg, gc, debtRepaid);

    // 筛出活跃非暂停玩家（NET_PAUSED 冻结 deficit 与 debt，不参与 quantum 分配）
    List<PlayerState> active = filterActiveAndEnsureOrdered(allPlayers, cfg);
    int n = active.size();
    if (n > 0) {
        oversizedRrCursor %= n;
        normalRrCursor %= n;

        // Steps 3, 4, 5: Quantum -> 偿还个人债务 -> 更新 Deficit
        int totalWeight = sumWeights(active); // HEALTHY=2, THROTTLED=1
        int baseQC = (n <= gc)
                ? Math.min(cfg.maxChunkBudgetPerTick, Math.max(cfg.minChunkBudgetPerTick, gc / n))
                : 1;
        for (PlayerState p : active) {
            long qB = p.isThrottled()
                    ? Math.min(bpEff / 2L, bg / totalWeight)
                    : Math.min(bpEff, (2L * bg) / totalWeight);
            long personalRepaid = Math.min(p.byteDebt, qB);
            p.byteDebt -= personalRepaid;
            p.byteDeficit = Math.min(playerDeficitCap, p.byteDeficit + (qB - personalRepaid));
            p.chunkDeficit = Math.min(cfg.maxChunkBudgetPerTick, p.chunkDeficit + baseQC);
        }

        // Phase A (Step 9 Gate): Tier-2 超级超大包 (s > bg)
        boolean tier2Committed = false;
        if (debtRepaid == 0 && globalByteDebt == 0
                && ledger.bytesLeft() == bg && ledger.chunksLeft() >= 1) {
            tier2Committed = tryDispatchTier2(active, bg, ledger, cfg);
        }

        // Phase B (Steps 6, 7, 8): P0 -> P1 -> P2 -> Work-Conserving，全部共享 ledger
        if (!tier2Committed && ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
            long phaseBAvailB = ledger.bytesLeft();
            int  phaseBAvailC = ledger.chunksLeft();

            boolean hasHeadP1OrP2 = hasHeadInPriority(active, 1) || hasHeadInPriority(active, 2);
            int  p0C = hasHeadP1OrP2 ? (phaseBAvailC * cfg.p0MaxSharePercent / 100) : phaseBAvailC;
            long p0B = hasHeadP1OrP2 ? (phaseBAvailB * cfg.p0MaxSharePercent / 100) : phaseBAvailB;
            runPriorityPass(0, Stage.P0, p0C, p0B, active, bg, bpEff, ledger);

            // P1 实时读取 P0 消费后的 ledger.chunksLeft() / ledger.bytesLeft()
            boolean hasHeadP2 = hasHeadInPriority(active, 2);
            int  p2FloorC = hasHeadP2 ? (phaseBAvailC * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
            long p2FloorB = hasHeadP2 ? (phaseBAvailB * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
            runPriorityPass(1, Stage.P1,
                    Math.max(0, ledger.chunksLeft() - p2FloorC),
                    Math.max(0, ledger.bytesLeft() - p2FloorB), active, bg, bpEff, ledger);

            // P2 实时读取 P1 消费后的 ledger 最新余额
            runPriorityPass(2, Stage.P2, ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger);

            // Work-Conserving 实时读取 P2 消费后的 ledger 最新余额
            runWorkConservingPass(active, bg, bpEff, ledger);
        }
    }
    clearEmptyQueueDeficits(allPlayers);
}

void runPriorityPass(int prio, Stage stage, int passChunkCap, long passByteCap,
                     List<PlayerState> active, long bg, long bpEff, TickBudgetLedger ledger) {
    int passChunksSpent = 0;
    long passBytesSpent = 0;
    // Step 8: Tier-1 检查（读取 live ledger.bytesLeft() 与 passByteCap - passBytesSpent 较小值）
    if (!ledger.isOversizedCommitted()) {
        long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
        int  remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
        if (remPassC >= 1 && remPassB > bpEff) { /* 扫描 oversizedRrCursor，最多提交 1 个 Tier-1 */ }
    }
    // Step 7: Normal DRR 轮询（每轮实时读取 ledger 余额与 pass 剩余上限）
    int idleStreak = 0;
    while (idleStreak < active.size()) {
        long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
        int  remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
        if (remPassC < 1 || remPassB <= 0) break;
        int idx = normalRrCursor;
        normalRrCursor = (normalRrCursor + 1) % active.size();
        // 校验后调用 attemptDispatch(peek -> prepare -> dispatch -> commit / handleFailure)
        // 若 COMMITTED：passBytesSpent += s; passChunksSpent += 1; idleStreak = 0
        // 若 SKIPPED_ENTRY（stale/forgotten）：idleStreak = 0（同 Pass 继续评估队列新队首）
        // 否则：idleStreak++
    }
}

void runWorkConservingPass(List<PlayerState> active, long bg, long bpEff, TickBudgetLedger ledger) {
    if (ledger.bytesLeft() <= 0 || ledger.chunksLeft() <= 0) return;
    runPriorityPass(0, Stage.WORK_CONSERVING, ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger);
    if (ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
        runPriorityPass(1, Stage.WORK_CONSERVING, ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger);
    }
}
```

### 5.5 案例 A / B 参考程序实测结果（来源：`java -cp out drrmodel.CaseA` / `CaseB`）

#### 案例 A（4 玩家：A/B/C 各 1×`600 KiB` Tier-1 + `40 KiB` 普通包；D 纯 `40 KiB`；`B_G=1536 KiB`, `G_c=96`, `B_P=384 KiB`）

| Tick | `qB` | `gDebt` (初→还→末) | 实发字节(包) & Stage 分布 | `ledger` 剩余 `(B, C)` | A `(def, debt)` | B `(def, debt)` | C `(def, debt)` | D `(def, debt)` | 游标 `(ov, nm)` | I1~I10 |
|---|---|---|---|---|---|---|---|---|---|---|
| **T1** | `384` | `0→0→0` | `960 KiB` (10c: P2=10) `[A:T1(600), D×9]` | `576 KiB, 86c` | `(0, 216)` | `(384, 0)` | `(384, 0)` | `(24, 0)` | `(1, 0)` | PASS |
| **T2** | `384` | `0→0→0` | `1320 KiB` (19c: P2=19) `[B:T1(600), A×4, B×4, D×10]` | `216 KiB, 77c` | `(8, 0)` | `(8, 0)` | `(768, 0)` | `(8, 0)` | `(2, 0)` | PASS |
| **T3** | `384` | `0→0→0` | `1520 KiB` (24c: P2=24) `[C:T1(600), A×7, B×6, C×4, D×6]` | `16 KiB, 72c` | `(112, 0)` | `(152, 0)` | `(8, 0)` | `(152, 0)` | `(3, 1)` | PASS |
| **T4** | `384` | `0→0→0` | `1520 KiB` (38c: P2=38) `[B×10, C×9, D×10, A×9]` | `16 KiB, 58c` | `(136, 0)` | `(136, 0)` | `(32, 0)` | `(136, 0)` | `(3, 0)` | PASS |
| **T5** | `384` | `0→0→0` | `1520 KiB` (38c: P2=38) `[A×10, B×10, C×9, D×9]` | `16 KiB, 58c` | `(120, 0)` | `(120, 0)` | `(56, 0)` | `(160, 0)` | `(3, 2)` | PASS |

累计实发 `6840 KiB <= 7680 KiB`（129 区块），与 v2.2 保持 100% 一致。

#### 案例 B（3 玩家：A/B 各 2×`1800 KiB` Tier-2 + 普通包；C 纯 `40 KiB`；`B_G=1536 KiB`, `G_c=96`, `B_P=384 KiB`）

| Tick | `qB` | `gDebt` (初→还→末) | 实发字节(包) & Stage 分布 | `ledger` 剩余 `(B, C)` | A `(def, debt)` | B `(def, debt)` | C `(def, debt)` | 游标 `(ov, nm)` | I1~I10 |
|---|---|---|---|---|---|---|---|---|---|
| **T1** | `384` | `0→0→264` | `1800 KiB` (1c: T2=1) `[A:T2(1800)]` | `0 KiB, 95c` | `(0, 1416)` | `(384, 0)` | `(384, 0)` | `(1, 0)` | PASS |
| **T2** | `384` | `264→264→0` | `760 KiB` (19c: P2=19) `[C×19]` | `512 KiB, 77c` | `(0, 1032)` | `(768, 0)` | `(8, 0)` | `(1, 0)` | PASS |
| **T3** | `384` | `0→0→264` | `1800 KiB` (1c: T2=1) `[B:T2(1800)]` | `0 KiB, 95c` | `(0, 648)` | `(0, 1032)` | `(392, 0)` | `(2, 0)` | PASS |
| **T4** | `384` | `264→264→0` | `760 KiB` (19c: P2=19) `[C×19]` | `512 KiB, 77c` | `(0, 264)` | `(0, 648)` | `(8, 0)` | `(2, 0)` | PASS |
| **T5** | `384` | `0→0→264` | `1800 KiB` (1c: T2=1) `[A:T2(1800)]` | `0 KiB, 95c` | `(0, 1680)` | `(0, 264)` | `(392, 0)` | `(1, 0)` | PASS |
| **T6** | `384` | `264→264→0` | `760 KiB` (19c: P2=19) `[C×19]` | `512 KiB, 77c` | `(0, 1296)` | `(120, 0)` | `(8, 0)` | `(1, 0)` | PASS |
| **T7** | `384` | `0→0→264` | `1800 KiB` (1c: T2=1) `[B:T2(1800)]` | `0 KiB, 95c` | `(0, 912)` | `(0, 1296)` | `(392, 0)` | `(2, 0)` | PASS |
| **T8** | `384` | `264→264→0` | `760 KiB` (19c: P2=19) `[C×19]` | `512 KiB, 77c` | `(0, 528)` | `(0, 912)` | `(8, 0)` | `(2, 0)` | PASS |

累计实发 `10240 KiB <= 12288 KiB`（80 区块），与 v2.2 保持 100% 一致。

---

## 6. 共享 `TickBudgetLedger` 跨阶段传递示例（P0-1 验证：来源 `ADV-2` 实测）

场景：12 名新登录玩家（`L0~L11`，队首 P0 3×3 共 9 块 + P1 40 块）+ 2 名老传送玩家（`E0~E1`，队首 P2 50 块），每区块 `40 KiB`，`B_G = 1536 KiB`, `G_c = 96`, `q_B = floor(1536 / 14) = 109 KiB`。

以 **Tick 2** 与 **Tick 4** 证明单一 `TickBudgetLedger` 在 `P0 → P1 → P2 → Work-Conserving` 间精确传递且零重复扣减：
- **Tick 2**（初值 `ledger = (1536 KiB, 96c)`）：
  1. **Pass P0**（上限 `80% = 1228 KiB, 76c`）：发出 **30 块 P0 = `1200 KiB`** → 账本实时变为 `(336 KiB, 66c)`；
  2. **Pass P1**：读取最新账本 `(336 KiB, 66c)`，留 P2 底线 `153 KiB / 9c`，本 tick 无队首 P1 玩家 → 发出 **0 块**，账本保持 `(336 KiB, 66c)`；
  3. **Pass P2**：读取最新账本 `(336 KiB, 66c)`，`E0` 发 3 块 + `E1` 发 3 块 = **6 块 P2 (`240 KiB`)** → 账本实时变为 `(96 KiB, 60c)`；
  4. **Work-Conserving**：读取最新账本 `(96 KiB, 60c)`，回扫 P0 为 `L6`/`L7` 各补发 1 块 = **2 块 WC (`80 KiB`)** → 账本最终 `(16 KiB, 58c)`；
  - 守恒检验：`bytesP0(1200) + bytesP1(0) + bytesP2(240) + bytesWC(80) = 1520 KiB = bytesConsumed`，`1520 + bytesLeft(16) = 1536 KiB`；`30 + 0 + 6 + 2 = 38c`，`38 + 58 = 96c`，**零重复扣减、零漏扣**。
- **Tick 4**（初值 `(1536 KiB, 96c)`）：
  - Pass P0 发出最后 **20 块 P0 (`800 KiB`)** → 账本实时变 `(736 KiB, 76c)` → Pass P1 读取最新余额并立刻发出 **12 块 P1 (`480 KiB`)** → 账本实时变 `(256 KiB, 64c)` → Pass P2 读取最新余额发出 **4 块 P2 (`160 KiB`)** → 最终余 `(96 KiB, 60c)`。

---

## 7. CPU 缩放边界与 `NET_PAUSED` 恢复状态机（P1-1 & P1-4）

### 7.1 CPU 缩放与量纲一致边界（保留 v2.2 并补全 P1-4）
- `cpuScale ∈ [0.50, 1.00]`，`B_G = max(64 KiB, floor(globalMaxBytesPerTick * cpuScale))`，`G_c = max(1, floor(globalMaxChunksPerTick * cpuScale))`，`B_P_eff = min(maxChunkBytesPerTick, B_G)`。
- **单玩家 `q_B` 量纲与整数取整边界**：
  - 活跃玩家权重和 $W = \sum_{i \in A_t} w_i$（无量纲，$w_i \in \{1, 2\}$，**`NET_PAUSED` 玩家不计入 $A_t$ 与 $W$**）。
  - $q_{B,i} = \min\big(B_{P,\text{eff}}^{(w_i)},\; \lfloor w_i \cdot B_G / W \rfloor\big)$（单位精确为 $\text{B/tick}$）。
  - 整数向下取整损失至多 $(W - 1)\text{ B/tick}$；当 $0 < q_{B,i} < s_{\text{chunk}}$（如百人共享窄带），玩家通过多 tick 累加 `playerByteDeficit`（上限 `2 * B_P_eff >= 2 * s_normal`）正常累积发包，不会卡死。
  - 当 $B_G < s_{\min}$（如 `ADV-8`：`B_G = 64 KiB < 80 KiB` 区块），所有 `80 KiB` 区块自动动态重分类为 Tier-2，经由 `globalByteDebt` 隔 tick 放行，**无死锁**。

### 7.2 `NET_PAUSED` 完整状态转换与 6 项冻结/恢复规范（P1-1）

```mermaid
stateDiagram-v2
    [*] --> NET_HEALTHY
    NET_HEALTHY --> NET_THROTTLED : headroom < highWater/2 或 inFlight >= 192KiB
    NET_THROTTLED --> NET_HEALTHY : writable 且 headroom >= 3/4 highWater 且 inFlight <= 128KiB
    NET_THROTTLED --> NET_PAUSED : !writable 或 inFlight >= 512KiB 或 dispatch返回UNWRITABLE
    NET_HEALTHY --> NET_PAUSED : !writable 或 inFlight >= 512KiB 或 dispatch返回UNWRITABLE
    NET_PAUSED --> NET_THROTTLED : writable 且 inFlight <= 256KiB (常规滞回恢复)
    NET_PAUSED --> NET_HEALTHY : writable 且 headroom >= 3/4 highWater 且 inFlight <= 128KiB (一步恢复)
```

1. **进入 `NET_PAUSED` 后个人 `deficit` 是否冻结？** **是**。跳过 Steps 3–5，不增不减，杜绝暂停期囤积信用造成解冻洪峰。
2. **个人 `debt` 是否冻结？** **是**。暂停期 `playerQuantum = 0`，不偿还个人债，杜绝卡网白嫖消债。
3. **恢复后的第 1 个 tick 是否允许发送？** **允许**。进入活跃集获得对应权重 `q_B`（`THROTTLED` 权重 1，`HEALTHY` 权重 2）；若无欠债（或本 tick 清债后 `byteDeficit >= head.size`）立即在第 1 个 tick 发送（已由 `ADV-4` Tick 6 实测验证）。
4. **暂停期间 `generation` 是否变化？** **可以独立变化**。跨维度/重生立即触发 `queue.clear() + currentGeneration++`（不受 `NET_PAUSED` 阻塞），保留个人 `byteDebt` 防切维刷债。
5. **恢复后是否立即偿还旧债？** **是**。恢复后第 1 个 tick 的 Step 3 立即用分得的 `q_B` 扣减 `playerByteDebt`（已由 `ADV-4` Tick 4 实测验证：`216 - 192 = 24 KiB`）。
6. **连续进入与退出 `NET_PAUSED`（抖动）是否产生账本偏差？** **不会**。暂停期零变动、恢复期单次按权分配，全部不变量 I1～I10 严格保持（已由 `ADV-4` 6-tick 连续 `HEALTHY→PAUSED→THROTTLED→PAUSED→HEALTHY` 抖动测试验证）。

---

## 8～11. 保留并同步确认的 v2.2 既有章节（无破坏性变动）

- **第 8 节 压缩协议安全设计（保留 V22-1）**：彻底移除自定义 `compressionThreshold`，全连接期严格沿用登录协商阈值 `tnp$negotiatedThreshold`；仅对压缩等级（`normalCompressionLevel` / `burstCompressionLevel`）做 EventLoop 独占 `Deflater.setLevel()` 在线动态调节；关闭压缩接管时自动恢复 `Deflater.DEFAULT_COMPRESSION` 再交还原版。
- **第 9 节 `ThreadLocal` 缓冲生命周期（保留 V22-6）**：`MAX_CACHED_INPUT = 256 KiB` 为单线程缓存上限（在所有合法 G1 Region Size `1~32 MiB` 下均严格低于 `regionSize / 2` Humongous 阈值）；超限一次性堆分配不入缓存；`60s` 空闲缩容回 `64 KiB`；`BUFFER_EPOCH` 明确为**惰性失效**而非关服主动清理所有线程。
- **第 10 节 连续传送生命周期（保留 V22-7）**：明确 `sessionStartedAt` / `lastTeleportAt` / `sessionDeadline`（`maxSessionMergeMs = 4000 ms` 防无限延长）/ `lastPosition`（Block 坐标）/ `lastChunkPos`（Chunk 坐标）；跨维度与重生强制绕过 `minTeleportIntervalMs`；`pruneFarChunks` 统一采用 Chunk 坐标切比雪夫半径。
- **第 11 节 四套预设与 `AdaptiveController`（保留 V22-8 & P1-6）**：`AUTO` / `BALANCED` / `LOW_CPU` / `NARROWBAND` 完整参数表、`STATIC_LOCKED` 仅锁定动态压缩与 CPU 缩放、5 项安全底线永不关闭、`/tnp reload` 与自动恢复统一走 `resolveTargetMode(cfg, compatYielded)`。

---

## 12. 统一网络指标定义与 S8 验收公式（P1-3）

### 12.1 五类网络字节指标严格边界

| 指标名称 | 精确定义与采集点 | 严禁混淆说明 |
|---|---|---|
| **`estimatedPayloadBytes`** | 主线程入队前对区块未压缩负载的调度估算值 | **不是实际网络出口字节**，仅用于 DRR 预算与队列内存估算 |
| **`compressedBytes`** | `CompressionEncoderMixin`（EventLoop）纯 zlib 压缩体字节 | 仅用于计算压缩比，不含帧头与透传包 |
| **`protocolFrameBytes`** | `CompressionEncoderMixin` 出口协议帧字节 `varIntSize(bodyLen) + bodyLen` | 不含加密后扩展、TCP/IP 头；仅压缩接管开启时统计 |
| **`clientReceivedProtocolBytes`** | `tnp-bench` 客户端 `socket.on('data')` 累计所有测试机器人接收的 TCP 应用层字节总和 | **A/B/C 三组跨组流量对比唯一主口径**（基准 `online-mode=false`） |
| **`interfaceTxBytes`** | OS `/proc/net/dev` 对应网卡（`lo`）TX 字节差分 | **网卡接口层统计（含 TCP/IP 头、重传及同机其他进程流量），不等于单个 Minecraft 连接发送量** |

> **禁止口径**：文档、日志、`/tnp` 命令及基准报告中，**严禁**将 `estimatedPayloadBytes` 或 `interfaceTxBytes` 统称为“实际带宽”。

### 12.2 S8 窄带误差验收公式与有效性检验
在 `tc qdisc add dev lo root netem delay 25ms rate 20mbit`、`online-mode=false`、4 机器人跑 S1/S2/S3（剔除第 1 次预热轮，取第 2~4 次稳态重复）条件下：
- 定义组 $G \in \{A_{\text{vanilla}},\; B_{\text{auto}},\; C_{\text{narrowband}}\}$ 的稳态总接收协议字节中位数：
  $$M_G = \operatorname{median}_{r \in \{2, 3, 4\}}\left(\sum_{b=0}^{3} \text{clientReceivedProtocolBytes}_{G,r,b}\right)$$
- 相对误差公式：
  $$\Delta_{\text{bytes}}(X, A) = \frac{M_X - M_A}{M_A} \times 100\%$$
- **验收标准**：$\Delta_{\text{bytes}}(B_{\text{auto}}, A) \le +2.0\%$ 且 $\Delta_{\text{bytes}}(C_{\text{narrowband}}, A) \le +2.0\%$；地形到位 P50 劣化 $\le +10\%$；拥塞窗口内 $\ge 95\%$ 压缩包处于 6 级。
- **实验有效性辅助校验**：若任意一组出现 `interfaceTxBytes / clientReceivedProtocolBytes > 1.15`（异常 TCP 重传或同机噪声干扰），标记该轮实验无效并重跑。

---

## 13. 验证状态总表与 Forge 47.4.29 待实机验证清单

| 类别 | 项目 | 当前状态 |
|---|---|---|
| **独立 DRR 参考模型** (`tnp-bench/drr-model`) | `CaseA`, `CaseB`, `AdversarialCases` (ADV-1～ADV-8), `InvariantChecker` (I1～I10) | **PASS（已使用 JDK `--release 17` 实际编译并运行通过）** |
| **队列微基准** | `PlayerChunkQueue` MB-1～MB-6（64～8192） | **NOT RUN**（待 Phase 1 实现后执行） |
| **生产构建与字节码** | L2 `./gradlew clean test build reobfJar` + `verifyRefmap` | **NOT RUN**（尚未开始编码） |
| **实机协议与回归 / L4 基准** | L3 实机测试、S1～S10 与 30 分钟长跑 | **NOT RUN**（尚未开始 Forge 适配层） |
| **Forge 47.4.29 / MC 1.20.1 待实机验证项** | V1（`getReadBuffer` 只读性）、V2（`PlayerLoggedInEvent` 相对首波区块时序）、V3（重生/切维时序）、V4（`PacketSendListener#onSuccess` 是否 Netty 写完成回调）、V5（默认 `WriteBufferWaterMark`）、V6（`CompressionEncoder#handlerRemoved`）、V7（`CipherEncoder` 保长性）、V8（单包最大未压缩常量）、V10（JDK 17 动态 `setLevel` 实机压测） | **待实机验证**（Phase 2 编码前必须先做 `javap -c` 与最小探针核对） |
