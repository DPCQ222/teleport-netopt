# Teleport NetOpt v2.2.3 Engineering Design Specification

> **文档状态**：v2.2.3（响应审查基线 `ccb269c57e3ee48f9c6b248880cf528f77e07dd6` 的定点修复与工程准入修订；**未修改 `src/` 中任何 1.2.5-p4 生产源码，未创建任何 Forge Mixin，未开始 Forge/Netty 生产集成**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **目标环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不修改原版协议）  
> **配套交付文档**：
> - 工程准入与数学审计报告：[Teleport NetOpt v2.2.3 Engineering Audit Report.md](Teleport%20NetOpt%20v2.2.3%20Engineering%20Audit%20Report.md)
> - 实机测试报告与真实日志：[TEST-RESULTS.md](TEST-RESULTS.md)
> - 公平性长周期与准入指标报告：[FAIRNESS-RESULTS.md](FAIRNESS-RESULTS.md)
> - v2.2.3 变更日志：[CHANGELOG-v2.2.3.md](CHANGELOG-v2.2.3.md)

---

## 1. v2.2.2 → v2.2.3 定点修订溯源表

| 任务项 | 级别 | 修复内容 | 涉及文件 | 验证套件 |
|---|---|---|---|---|
| **P0-01** | **P0** | **单线程状态所有权并发模型**：Netty EventLoop / 异步工作线程仅调用无锁 `postFutureSuccess` / `postFutureFailure` 向 `ConcurrentLinkedQueue<AsyncEvent>` 投递不可变事件；所有可变 Map 与在途字节修改仅在服务端主线程 `drainAsyncEvents()` 执行；增加 `assertMainThread()` 强防护；覆盖 `onServerStop()` 停服清算与晚到事件安全拒收 | `AsyncDispatchTracker.java` (`drr-model` & `core`) | `CONC-01`～`CONC-10`（注：Java `ExecutorService` 模拟并发，非真实 Netty I/O） |
| **P0-02** | **P0** | **两阶段预留事务状态机（`RESERVED` / `RELEASE_RESERVATION` / `COMMITTED` / fail-stop）**：全部可预见业务与账本校验前置至 `dispatch()` 之前；建立 `DispatchReservation` + `TickBudgetLedger.BudgetReservation` + `TaskState.RESERVED`；同步拒绝或异常释放全部预留；`CHANNEL_ACCEPTED` 后仅执行无业务校验异常的纯内存终结，极端内部故障转入 fail-stop 隔离（确保已接受区块永不重发） | `TickBudgetLedger.java`, `AsyncDispatchTracker.java`, `ReferenceScheduler.java`, `FairChunkScheduler.java` | `TX-01`～`TX-11`（每项覆盖全部 8 维状态断言） |
| **P1-Session** | **P1** | **连接级会话身份 `PlayerSessionKey = (UUID, connectionEpoch)`**：全面替代 `playerName` 作为 Tracker、RR 环、异步回调与断连清理主键；同一 UUID 断线重连分配更大 `connectionEpoch`，旧连接晚到回调绝不污染新连接 | `PlayerSessionKey.java`, `AsyncDispatchTracker.java`, `ReferenceScheduler.java`, `FairChunkScheduler.java` | `CONC-08`, `CORE-01` |
| **P1-Memory** | **P1** | **有界内存生命周期**：`queuedRecords` / `inFlightRecords` 仅保留活跃任务（`IN_FLIGHT` 永不淘汰）；终态记录迁入有界环形诊断窗口（默认 `16,384`）；`InvariantChecker` I7 改为有界滑动窗口（默认 `65,536`）；配合单调不复用 `dispatchToken`，淘汰后晚到重复回调仍 100% 幂等 | `AsyncDispatchTracker.java`, `InvariantChecker.java` | `SOAK-1M`（1,000,004 次完整生命周期） |
| **P1-Admission** | **P1** | **公平活跃玩家准入轮转**：新增独立 O(1) `LinkedHashSet<PlayerSessionKey> admissionRrOrder`，当活跃人数超过 `maxActivePlayersPerTick` 时，已准入切片旋至队尾，被排除玩家次 tick 优先准入；分离统计 `Admission JFI` 与 `Dispatch JFI` 并暴露 `admissionOverloadTicks` 告警指标 | `ReferenceScheduler.java`, `FairChunkScheduler.java` | `ADMIT-5000`（5,000 活跃玩家 + 500 加入/退出 + 暂停恢复，10,000 ticks） |
| **P1-Fairness** | **P1** | **长周期与随机公平性扩展**：保留 `FAIR-01`～`FAIR-05` 全部断言不变，新增 `FAIR-06`（10,000 tick 双 Tier-2 与间隔分布）、`FAIR-07`（随机包尺寸/到达率）、`FAIR-08`（随机加入退出）、`FAIR-09`（混合 P0/P1/P2/Tier-2）、`FAIR-10`（500 tick 长暂停恢复） | `ExtendedFairnessSuite.java` | `FAIR-01`～`FAIR-10` |
| **P1-CoreBuild** | **P1** | **独立纯 Java 17 `core/` 构建隔离**：新增 `core/` 模块（`core/settings.gradle`, `core/build.gradle`, `core/scripts/build-core.ps1|.sh`, `core/src/`），零 MC/Forge/Netty/fastutil/反射依赖，附 `verifyZeroForbiddenDependencies` 门禁 | `core/` | `build-core.ps1` + `CORE-01`～`CORE-04` |
| **P1-DiffTest** | **P1** | **Core 与参考模型逐 tick 差分对拍**：升级 `TickStateComparator` 比较全部 11 类 tick/玩家字段（含 `queueTokenOrder`, `committedTokensThisTick`, `inFlightTokenStates`），并在差异时强制输出 6 项完整诊断上下文；新增真实 Core vs Reference 对拍套件 | `TickStateComparator.java`, `CoreTickSnapshot.java`, `CoreReferenceDifferentialTest.java` | `DIFF-01`～`DIFF-04`, `ADV-9` |

---

## 2. 总体架构与线程所有权边界

```mermaid
flowchart TD
    subgraph EventLoop["Netty EventLoop / 异步回调线程 (禁止直接访问可变账本)"]
        CF["ChannelFuture 回调\n(成功 / 失败 / 重复 / 晚到)"]
    end

    subgraph Inbox["跨线程无锁边界"]
        Q["ConcurrentLinkedQueue&lt;AsyncEvent&gt;\n(不可变记录: kind, PlayerSessionKey, dispatchToken, cause)"]
    end

    subgraph MainThread["Minecraft 服务端主线程 (唯一可变状态所有者, assertMainThread 强校验)"]
        DRAIN["Step 0: drainAsyncEvents()\n统一结算 IN_FLIGHT -> FUTURE_SUCCEEDED / FUTURE_FAILED"]
        ADMIT["公平准入层\nO(1) LinkedHashSet admissionRrOrder"]
        DRR["FairChunkScheduler (Core)\nP0/P1/P2 + Tier-1/Tier-2 DRR + 稳定 RR 环"]
        LED["TickBudgetLedger\n单 tick 唯一共享账本 + 2-Phase BudgetReservation"]
        TRK["AsyncDispatchTracker\nactiveSessions / queuedRecords / inFlightRecords / bounded historyRing(16384)"]
        PQ["PlayerChunkQueue\n尾部最优出队 + O(1) Swap-Remove + Token 级 Forget"]
        ISO["Fail-Stop / FailureIsolation\n同步异常或 Post-Accept 内部故障隔离"]
    end

    subgraph Forge["Forge 47.4.29 适配层 (当前阶段禁止编码, Gate 4 待实机验证)"]
        MIXIN["ServerGamePacketListenerImplMixin / CompressionEncoderMixin\n(当前仓库 src/ 仍保持 1.2.5-p4 原样未修改)"]
    end

    CF -->|"postFutureSuccess / postFutureFailure\n(serverStopped 时丢弃并计数)"| Q
    Q --> DRAIN
    DRAIN --> TRK
    ADMIT --> DRR
    DRR <--> LED
    DRR <--> TRK
    DRR --> PQ
    DRR -->|"SYNC_WRITE_EXCEPTION / POST_ACCEPT_FAULT"| ISO
```

---

## 3. P0-01：异步状态所有权与并发安全设计

### 3.1 单线程状态所有权铁律
不使用全局 `synchronized` 粗锁保护 `AsyncDispatchTracker`，避免 Netty EventLoop 与主线程发生锁竞争、主线程停顿及死锁风险。采用 **MPSC 无锁收件箱（Multi-Producer Single-Consumer）** 模型：

1. **EventLoop 线程职责**：仅在 `ChannelFuture` 完成时调用线程安全的 `postFutureSuccess(PlayerSessionKey, long dispatchToken)` 或 `postFutureFailure(PlayerSessionKey, long dispatchToken, String cause)`，向 `ConcurrentLinkedQueue<AsyncEvent>` 投递不可变 `AsyncEvent`；**绝不直接读写任何 `HashMap` 或 `PlayerState` 字段**。
2. **服务端主线程职责**：
   - 每个 Tick 开头（Step 0）、每次 `settleSessionOnDisconnect()`、每次 `onServerStop()` 前，由主线程执行 `drainAsyncEvents()` 消费收件箱，统一完成 `inFlightRecords` 移除、`inFlightChunkBytes` 扣减、终态落入有界 `historyRing` 与统计计数更新。
   - 所有可变访问方法入口均强制执行 `assertMainThread()`；任何工作线程若试图绕过事件队列直接调用主线程方法，立即抛出 `IllegalStateException`（由 `CONC-10` 实测验证）。
3. **唯一终态与幂等语义**：
   - `inFlightRecords` 是活跃异步任务的**唯一权威集合**。一个 `dispatchToken` 一旦从 `inFlightRecords` 移除（无论因首次成功、首次失败、断连清算还是停服清算），后续所有重复、冲突或晚到回调查无此 token（或 `sessionKey` 不匹配），一律递增 `lateOrDuplicateCallbackIgnoredCount` 并幂等忽略。
4. **特殊边界收尾**：
   - **玩家断连（`settleSessionOnDisconnect(player)`）**：先排空已入队事件，再从 `activeSessions` 移除该 `PlayerSessionKey`，仅清算属于该精确 `(playerUuid, connectionEpoch)` 的 `IN_FLIGHT` 任务并置 `SETTLED_ON_DISCONNECT`，绝不触碰同一 UUID 的其他连接会话。
   - **服务器停服（`onServerStop()`）**：原子设置 `volatile boolean serverStopped = true`，后续 EventLoop 调用 `postFuture*()` 直接返回 `false` 并计入 `droppedEventsAfterStop`（不抛异常、不堆积内存）；主线程排空既有事件后，将所有剩余 `IN_FLIGHT` 与 `QUEUED` 记录清算为 `SETTLED_ON_SHUTDOWN` 并清空活跃表。
   - **事件投递失败/停服后晚到**：`ConcurrentLinkedQueue.offer()` 在正常 JVM 内存内永不阻塞；停服后以 `false` 显式拒收。

> **验证边界声明**：本版本 `CONC-01`～`CONC-10` 使用真实 Java 多线程 `ExecutorService`（4 个并发工作线程竞争投递 + 主线程交错执行 `drainTick` / `Forget` / `DimensionSwitch` / `Disconnect` / `Reconnect` / `onServerStop`）验证并发状态所有权，**不代表真实 Netty `EventLoop` / `ChannelFuture` I/O 已验证**（真实 Netty 集成属于 Gate 4，当前 `NOT RUN`）。

---

## 4. P0-02：发送提交事务状态机与两阶段预留

### 4.1 完整状态转换图

```text
QUEUED
  │  prepareDispatch()  [检查连接/未隔离/generation/QUEUED/可写]
  ▼
PREPARED ──────── 失败 ──► STALE_GENERATION / CANCELLED_TOKEN / UNWRITABLE / CLOSED
  │  validateBeforeReserve()  [检查队列尾token/零欠债/tracker.canReserve/I7/ledger容量]
  ▼
VALIDATED ─────── 失败 ──► 零变更返回 FAILED（不调用 sink.dispatch）
  │  reserveForDispatch()  [锁定 BudgetReservation + tracker.markReserved(RESERVED)]
  ▼
RESERVED ──────── 失败 ──► 释放部分预留，零变更返回 FAILED
  │  sink.dispatch()  [L2 网络写出调用，捕获任何同步 RuntimeException]
  ▼
DISPATCHING
  ├── 同步拒绝 (UNWRITABLE / CLOSED) 或同步异常 (SYNC_WRITE_EXCEPTION)
  │     └──► RELEASE_RESERVATION (释放 BudgetReservation + RESERVED -> QUEUED)
  │           └──► handlePreReserveFailure() (暂停 / 断连清队 / 异常隔离)
  ▼
CHANNEL_ACCEPTED  [L2 唯一不可逆边界：数据已被 Netty 管线接受]
  │  commitReservation()  [纯内存终结，无业务校验异常]
  ├── 正常路径 ──► COMMITTED -> IN_FLIGHT (唯一 DRR/Ledger/队列扣费提交点)
  │                 ├── L3 EventLoop 回调成功 ──► FUTURE_SUCCEEDED (仅释放 inFlightChunkBytes)
  │                 └── L3 EventLoop 回调失败 ──► FUTURE_FAILED (仅释放 inFlightChunkBytes，不重入队，不回滚账本)
  └── 极端不可恢复内部故障 (如 InternalError / OOM 级异常)
        └──► FAIL-STOP ISOLATION:
             1. 若已接受 chunk 仍在队尾则立即移除（杜绝重复发送）
             2. 终结 BudgetReservation（字节已离开调度器进入 Netty，保持 I8 守恒）
             3. 标记 SETTLED_ON_POST_ACCEPT_FAULT，丢弃剩余队列并隔离该玩家连接
```

### 4.2 四个写入/送达语义层级严格区分

| 层级 | 定义 | 是否扣除 DRR/Ledger 预算 | 失败时处理 |
|---|---|---|---|
| **L1：调用发送接口前** | `prepareDispatch` / `validateBeforeReserve` / `reserveForDispatch` | **否**（仅可逆预留） | 释放预留，恢复原状 |
| **L2：Channel 接受写入（`CHANNEL_ACCEPTED`）** | `writeAndFlush` 同步返回且未抛异常、连接未关且可写 | **是（唯一扣费与出队提交点）** | 若 L2 前被拒/抛异常则完全回滚预留；若 L2 后发生不可恢复内部异常则 fail-stop 隔离 |
| **L3：`ChannelFuture` 异步完成** | Netty EventLoop 通知 OS socket 写入完成或失败 | **否（绝不重复扣费，绝不回滚）** | 仅主线程结算 `IN_FLIGHT` 状态与 `inFlightChunkBytes`；失败**绝不盲目重入队** |
| **L4：客户端实际收到并加载区块** | 客户端 TCP ACK 与渲染完成 | **否（服务端不可同步观测）** | 不属于发送调度账本范围；`ChannelFuture` 成功 **$\neq$** 客户端完成区块加载 |

---

## 5. P1：会话身份、有界内存与公平准入设计

### 5.1 连接级会话身份 `PlayerSessionKey`
- 定义：`public final class PlayerSessionKey { UUID playerUuid; long connectionEpoch; }`（`connectionEpoch` 单调递增 `>= 1`）。
- 同一玩家（相同 `playerUuid`）断线重连时获得 `connectionEpoch + 1`。
- `AsyncDispatchTracker.activeSessions`、`TokenRecord`、`AsyncEvent` 及调度器全部三个 RR 环均以 `PlayerSessionKey` 为键，**彻底消除按 `playerName` 索引导致的重连串话风险**（`CONC-08` 与 `CORE-01` 已验证）。

### 5.2 有界内存生命周期管理
- **活跃表（永不淘汰未完成任务）**：
  - `queuedRecords`：仅含当前在队列中的 `QUEUED` / `RESERVED` token；
  - `inFlightRecords`：仅含活跃 `IN_FLIGHT` token，**绝不允许因容量淘汰**（`SOAK-1M` 中 4 个常驻 `IN_FLIGHT` token 跨越 1,000,000 次淘汰仍保持精确追踪）；
  - `inFlightBytesBySession`：O(1) 按会话维护在途字节校验和。
- **有界历史窗口**：
  - `historyRing` + `historyLookup`：默认容量 `16,384`（FIFO 淘汰最老终态诊断条目）；
  - `InvariantChecker` I7 滑动窗口：默认容量 `65,536`；
  - 累计吞吐与错误统计全部使用 O(1) 标量计数器（`totalRegistered`, `totalCommittedInFlight`, `asyncSuccessCount`, `asyncFailureCount`, `historyEvictedCount` 等）。
- **淘汰后幂等性证明**：`dispatchToken` 64 位单调递增永不复用；任意已淘汰旧 token 的晚到回调在 `inFlightRecords.get(token)` 必返回 `null`，直接走幂等忽略分支，不触发任何状态变更或下溢（`SOAK-1M` 已实测验证）。

### 5.3 公平活跃玩家准入（`maxActivePlayersPerTick`）
- 调度器维护独立的 O(1) `LinkedHashSet<PlayerSessionKey> admissionRrOrder`（与 `normalRrOrder` / `oversizedRrOrder` 解耦）。
- 每 tick 按 `admissionRrOrder` 顺序扫描在线玩家：
  - `isolated` 与 `NET_PAUSED` 玩家不占用准入名额，保持原相对位置且账本严格冻结；
  - 空队列玩家归零 deficit 且不占用准入名额；
  - 有待发区块的健康/节流玩家计入 `eligibleCount`，前 `maxActivePlayersPerTick` 名进入本 tick `admittedByKey` 参与量子分配与调度；
  - 若 `eligibleCount > maxActivePlayersPerTick`，递增可观测告警指标 `admissionOverloadTicks`，并将本 tick 已准入玩家切片移至 `admissionRrOrder` 尾部，确保本 tick 被排除的玩家在下个 tick **必然排在队头优先准入**。
- **统计分离**：分别输出 `Admission JFI`（准入次数公平性）、`maxUnadmittedTicks`（最大连续未获准入 tick）与 `Dispatch JFI`（发送字节公平性）、`maxWaitTicks`（最大等待 tick）。

---

## 6. 独立 Core 模块隔离与逐 Tick 差分测试契约

### 6.1 模块目录结构（保持根工程 1.2.5-p4 ForgeGradle 零改动）

```text
teleport-netopt/
├── core/                                      # 独立纯 Java 17 Core 模块 (v2.2.3 新增)
│   ├── settings.gradle                        # 独立 Gradle rootProject ('teleport-netopt-core')
│   ├── build.gradle                           # java-library, --release 17, 0 外部依赖, verifyZeroForbiddenDependencies
│   ├── scripts/
│   │   ├── build-core.ps1                     # Windows 纯 JDK 17 离线构建 + 禁令扫描 + 自测 + 差分对拍
│   │   └── build-core.sh                      # Linux/macOS 等价脚本
│   └── src/
│       ├── main/java/com/teleportnetopt/core/ # 6 个纯 Java 17 核心类
│       └── test/java/com/teleportnetopt/core/ # CoreSelfTest (零 JUnit 依赖)
├── tnp-bench/drr-model/                       # 独立 DRR 参考模型 + 10 套验证套件（含 CoreReferenceDifferentialTest）
├── src/                                       # 1.2.5-p4 Forge 生产源码（严格未修改）
├── build.gradle / settings.gradle             # 1.2.5-p4 ForgeGradle 配置（严格未修改）
└── docs/design/                               # v2.2.3 规范、审计、测试与公平性报告
```

### 6.2 逐 Tick 差分测试契约（`TickStateComparator`）
每个 tick 强制对比全部 11 类状态字段：
- **全服字段**：`bgBytes`, `gcChunks`, `bpEffBytes`, `globalDebtBefore`, `debtRepaid`, `globalByteDebt`, `bytesConsumed`, `chunksConsumed`, `bytesLeft`, `chunksLeft`, `tier2Committed`, `oversizedCommitted`, `committedTokensInOrder`；
- **逐玩家会话字段**：`netState`（含 `NET_PAUSED`）, `quantumBytes`, `quantumChunks`, `byteDeficit`, `byteDebt`, `chunkDeficit`, `queueTokenOrder`（由优到劣完整队列顺序）, `committedTokensThisTick`, `inFlightTokenStates`, `inFlightChunkBytes`, `totalSentBytes`, `totalSentChunks`。

一旦任一字段出现偏差，`DifferentialMismatchException` 立即中止并输出 6 项完整诊断上下文：
1. `firstMismatchTick`；2. `mismatchField`；3. `referenceExpected`；4. `coreActual`；5. `tickInputEvents`；6. `previousTickSnapshot`。

---

## 7. 保留的既有规范章节（v2.2.1 / v2.2.2 已通过审查，保持不变）

以下已通过前序审查的规范在 v2.2.3 中保持不变（完整定义详见历史基线 [v2.2.1 Spec](history/Teleport%20NetOpt%202.0.0%20Engineering%20Design%20Specification%20v2.2.1.md)）：
- P0/P1/P2 切比雪夫分档与双维共享预算回收算法（`ADV-1`, `ADV-2` 验证）；
- CPU 缩放 `cpuScale ∈ [0.50, 1.00]`、`B_G >= 64 KiB` 硬下界与 `B_P_effective = min(B_P, B_G)`（`ADV-3`, `ADV-8` 验证）；
- 压缩协议安全：移除自定义 `compressionThreshold`，严格沿用登录协商阈值，仅在线调节压缩等级，禁用接管自动恢复原版默认等级；
- `ThreadLocal` 压缩缓冲（256 KiB 上限、60s 空闲缩容、`BUFFER_EPOCH` 惰性失效）；
- 连续传送会话生命周期（`sessionStartedAt` / `lastTeleportAt` / `sessionDeadline` / Chunk 单位 `pruneFarChunks`）；
- 四套预设（`AUTO / BALANCED / LOW_CPU / NARROWBAND`）与永不关闭的 5 项安全底线（背压、队容上限、全服硬预算、DisconnectGuard、FailureIsolation）；
- 五类网络字节指标口径分离与 S8 $\Delta_{\text{bytes}} \le +2.0\%$ 验收公式。

---

## 8. Forge 47.4.29 待验证清单（Gate 4，全部仍为 `NOT RUN`）

| 编号 | 待实机/字节码验证项 | 当前状态 |
|---|---|---|
| **V1～V4** | `ServerGamePacketListenerImpl.send(Packet, PacketSendListener)` / `ChunkMap.updateChunkTracking` / `CompressionEncoder` 1.20.1 Forge 47.4.29 字节码签名与 Mixin 注入点 | **NOT RUN** |
| **V5～V7** | 真实 Netty `Channel.isWritable()` / `bytesBeforeUnwritable()` / `ChannelFuture` 异步回调线程与 `FlushConsolidationHandler` 控制包延迟 | **NOT RUN** |
| **V8, V10** | 原版 `CompressionEncoder` 在线 `setLevel` 与 `handlerRemoved` 生命周期兼容性；真实客户端 1.20.1 协议解码无断连验证 | **NOT RUN** |
| **MB-1～6** | `PlayerChunkQueue` 64～8192 队列规模排序/Swap-Remove/GC 微基准 | **NOT RUN** |
| **S1～S10** | 真实 Forge 服务端 `tnp-bench` v2 基准与 30 分钟 Soak 稳定性测试 | **NOT RUN** |
