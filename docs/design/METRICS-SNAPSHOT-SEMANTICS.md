# Teleport NetOpt v2.2.5 — Metrics Snapshot Consistency Semantics

> **适用类**：`com.teleportnetopt.core.AsyncDispatchTracker`（及参考模型 `drrmodel.AsyncDispatchTracker`）  
> **核心原则**：**绝不为了跨线程读取一致性而引入阻塞服务端主线程的锁**；必须诚实、显式区分两类快照的一致性语义，禁止将弱一致快照宣称为严格原子快照。

---

## 1. 两类快照语义定义

### A. Weakly Consistent Snapshot（弱一致跨线程快照）
- **接口**：`snapshotWeaklyConsistent()`（`snapshotMetrics()` 为其兼容别名）
- **标签**：`SnapshotConsistency.WEAKLY_CONSISTENT`
- **调用线程**：任意线程安全（监控线程、`/tnp status` 异步采集器、诊断 Exporter），零锁。
- **语义说明**：
  - 将主线程最近一次发布的不可变 `publishedSnapshot`（由 `publishEpoch` 标识发布版本）与实时跨线程读取的 `isServerStopped()`、`acceptedEventsBeforeStop.get()`、`droppedEventsAfterStop.get()`、`eventInbox.size()` 组合为新的不可变 `TrackerMetricsSnapshot` 返回。
  - **明确不保证跨字段原子一致性**：例如某异步生产者刚刚完成 `postFutureSuccess()` 但主线程尚未执行下一轮 `drainAsyncEvents()` 时，同一张弱一致快照中可能同时观察到 `acceptedEventsBeforeStop = 1`、`pendingInboxSize = 1`、而 `inFlightCount = 1` 且 `asyncSuccessCount = 0`；甚至在主线程刚发布完 `publishedSnapshot` 与调用方读取 `eventInbox.size()` 之间，两者来自略有差异的观察时刻（瞬时滞后 ≤ 1 个主线程 Tick 周期）。
- **适用场景**：常规运维监控、状态展示、Prometheus/日志周期采集。
- **禁止用途**：严禁拿弱一致快照的跨字段等式（如 `asyncSuccessCount + asyncFailureCount == acceptedEventsBeforeStop`）作为跨线程严格不变量断言。

### B. Main-Thread Consistent Snapshot（主线程边界一致快照）
- **接口**：
  - `snapshotMainThreadConsistent()`（**仅主线程可调用**，入口强制 `assertMainThread()`；立即在当前主线程边界构造、发布并返回快照）；
  - `lastPublishedMainThreadSnapshot()`（任意线程无锁读取最近一次主线程发布的原始 `volatile` 引用，**不混入实时原子字段**，保留当时主线程发布边界的一致视图，但可能滞后于最新事件）。
- **标签**：`SnapshotConsistency.MAIN_THREAD_CONSISTENT`
- **语义说明**：
  - **主线程独占字段组**（`queuedRecordCount`, `inFlightCount`, `historySize`, `totalRegistered`, `totalCommittedInFlight`, `asyncSuccessCount`, `asyncFailureCount`, `lateOrDuplicateCallbackIgnoredCount`, `disconnectRaceSettledCount`, `shutdownSettledCount`, `historyEvictedCount`）在同一主线程方法内连续采样，**彼此之间严格互斥一致**（无并发写干扰）。
  - **跨线程生产者并发字段组**（`acceptedEventsBeforeStop`, `droppedEventsAfterStop`, `pendingInboxSize`, `serverStopped`）由无锁生产者异步更新：在**运行期（`serverStopped == false`）**，即使在主线程采样，这些字段仍可能与生产者并发推进；**只有在 `onServerStop()` 通过静默栅栏并完成最终 `drainAsyncEvents()` 之后**，主线程独占字段组与生产者字段组才同时达到全局静止精确一致。
- **适用场景**：Tick 级调度诊断、主线程内部不变量校验、停服后置对账。

---

## 2. 逐字段数据来源、更新时间与一致性矩阵

| 字段 | 类型 | 数据来源 | 更新线程与时机 | 主线程组内原子性 | 运行期跨线程滞后/偏差说明 |
|---|---|---|---|---|---|
| `consistency` | `SnapshotConsistency` | 构造时固定枚举 | 生成快照时 | 不可变 | 明确标识 `WEAKLY_CONSISTENT` 或 `MAIN_THREAD_CONSISTENT` |
| `publishEpoch` | `long` | 主线程单调递增计数器 | 每次 `publishMetricsSnapshot()` / `snapshotMainThreadConsistent()` | 是（单调递增） | 弱一致快照反映最近一次主线程发布序号 |
| `serverStopped` | `boolean` | `lifecycleState` Bit 63 (`AtomicLong`) | `onServerStop()` 原子置位 | 单调（`false → true` 不可逆） | 弱一致快照读实时值；主线程快照读发布瞬间值 |
| `queuedRecordCount` | `int` | `queuedRecords.size()` | 主线程入队/预留/出队/取消/停服 | **是** | 跨线程最多滞后至上次主线程发布点 |
| `inFlightCount` | `int` | `inFlightRecords.size()` | 主线程提交/drain/断连/停服 | **是** | 跨线程最多滞后至上次主线程发布点 |
| `historySize` | `int` | `historyRing.size()` | 主线程写入终态记录时 | **是** | 受 `historyCapacity` 上限封顶 |
| `historyCapacity` | `int` | `final int` | 构造期固定 | 常量 | 永不变 |
| `totalRegistered` | `long` | 主线程标量计数 | `registerQueued()` | **是** | 单调递增 |
| `totalCommittedInFlight` | `long` | 主线程标量计数 | `finalizeReservedToInFlight()` | **是** | 单调递增 |
| `asyncSuccessCount` | `long` | 主线程标量计数 | `drainAsyncEvents()` 首次成功 | **是** | 单调递增 |
| `asyncFailureCount` | `long` | 主线程标量计数 | `drainAsyncEvents()` 首次失败 | **是** | 单调递增 |
| `lateOrDuplicateCallbackIgnoredCount` | `long` | 主线程标量计数 | `drainAsyncEvents()` 忽略重复/晚到 | **是** | 单调递增 |
| `disconnectRaceSettledCount` | `long` | 主线程标量计数 | `settleSessionOnDisconnect()` | **是** | 单调递增 |
| `shutdownSettledCount` | `long` | 主线程标量计数 | `onServerStop()` | **是** | 单调递增 |
| `historyEvictedCount` | `long` | 主线程标量计数 | `recordTerminal()` 淘汰最老条目 | **是** | 单调递增 |
| `acceptedEventsBeforeStop` | `long` | `AtomicLong` | 生产者 `postEvent()` 成功 `offer()` 后 | 生产者原子递增 | 弱一致快照实时读取，可超前于上次主线程 `drain` |
| `droppedEventsAfterStop` | `long` | `AtomicLong` | 生产者 `postEvent()` 见 `STOP_BIT` 拒收后 | 生产者原子递增 | 停服后可持续增长（反映晚到回调量） |
| `pendingInboxSize` | `int` | `ConcurrentLinkedQueue.size()` | 生产者 `offer()` / 主线程 `poll()` | **弱一致近似值（O(n)）** | 运行期并发读写时为瞬时近似值；停服完成后恒为 `0` |

---

## 3. 自动发布边界与跨线程读取安全边界

1. **主线程自动发布点**（无需任何跨线程锁，仅单次 `volatile` 引用写入）：
   - `AsyncDispatchTracker` 构造完成时（`publishEpoch = 1`）；
   - 每次 `drainAsyncEvents()` 结束时；
   - 每次 `settleSessionOnDisconnect()` 结束时；
   - `onServerStop()` 最终清算完成后；
   - 每次 `FairChunkScheduler.drainTick()` / `ReferenceScheduler.drainTick()` 结束时。
2. **安全边界硬规则**：
   - 所有跨线程读取方法（`snapshotWeaklyConsistent`、`snapshotMetrics`、`lastPublishedMainThreadSnapshot`、`isServerStopped`、`pendingInboxSize`、`acceptedEventsBeforeStop`、`droppedEventsAfterStop`）**严禁触碰任何内部 `HashMap`、`ArrayDeque` 或 `PlayerState` 实例**。
   - `TrackerMetricsSnapshot` 是 Java `record` 且所有组件均为基本类型或不可变枚举，具备深度不可变性，发布后永不被后续状态变化修改。
   - 所有直接读取非原子可变字段的 getter 及 `snapshotMainThreadConsistent()` 强制 `assertMainThread()`，非主线程调用必抛 `IllegalStateException`。

---

## 4. 停服阶段快照语义

| 停服阶段 | `serverStopped` | `pendingInboxSize` | `inFlightCount` / `queuedRecordCount` | `droppedEventsAfterStop` |
|---|---|---|---|---|
| **停服前（RUNNING）** | `false` | 实时近似值 `>= 0` | 反映最近一次主线程发布 | `0` |
| **静默栅栏等待期（STOPPING）** | `true`（`STOP_BIT` 已置位） | 可能短暂 `> 0`（停服前入场生产者仍在完成 `offer()`） | 反映停服前发布点 | 新到的停服后回调开始递增 |
| **停服完成后（STOPPED）** | `true` | **恒为 `0`**（线性化保证） | **恒为 `0` / `0`** | 可随晚到事件继续单调递增；主线程所有已结算计数冻结不变 |
