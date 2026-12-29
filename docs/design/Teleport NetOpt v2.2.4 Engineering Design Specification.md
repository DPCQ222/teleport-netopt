# Teleport NetOpt v2.2.4 Engineering Design Specification

> **文档状态**：v2.2.4（基于基线 Commit `34fe1143eb542d646059735921a85a00d2849225` 的定点修复版；**未修改 `src/` 下 1.2.5-p4 生产源码，未创建任何 Forge Mixin，未接入真实 Netty 发送管线**）  
> **目标环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不修改协议）  
> **配套交付物**：
> - 工程审计与准入结论：[Teleport NetOpt v2.2.4 Engineering Audit Report.md](Teleport%20NetOpt%20v2.2.4%20Engineering%20Audit%20Report.md)
> - 完整实机测试日志：[TEST-RESULTS-v2.2.4.md](TEST-RESULTS-v2.2.4.md)
> - 公平性与压力指标报表：[FAIRNESS-RESULTS.md](FAIRNESS-RESULTS.md)
> - 修改前后文件清单：[FILE-MANIFEST-v2.2.4.md](FILE-MANIFEST-v2.2.4.md)
> - SHA-256 校验清单：[SHA256SUMS-v2.2.4.txt](SHA256SUMS-v2.2.4.txt)

---

## 1. v2.2.3 → v2.2.4 定点修订溯源表

| 任务项 | 级别 | 根因与修复设计 | 修改文件 | 验证套件 |
|---|---|---|---|---|
| **P1-01** | **最高优先级** | **消除停服与异步事件投递竞态**：将非原子的 `if (serverStopped) ... offer()` 替换为基于 64 位打包 `AtomicLong lifecycleState`（Bit 63 = `STOP_BIT`，Bits 0..62 = `activeProducerCount`）的可线性化关闭协议。生产者无锁 CAS 抢占槽位并完成 `offer()` 后释放；`onServerStop()` 原子置位 `STOP_BIT` 后进入静默等待栅栏直至 `activeProducerCount == 0`，再执行最终 `drainAsyncEvents()` 并清算剩余任务，严格保证停服后 `pendingInboxSize == 0` 且停服前已接受事件零丢失 | `core/.../AsyncDispatchTracker.java`, `tnp-bench/drr-model/AsyncDispatchTracker.java`, `core/.../FairChunkScheduler.java` | `SHUTDOWN-RACE-01`～`05`（Core & Reference 双端实测） |
| **P1-02** | **P1** | **强化 Core 与 Reference 逐 Tick 差分测试**：保留 `DIFF-01`～`04`，新增固定随机种子的 `DIFF-05`（500 tick 随机到达/尺寸）、`DIFF-06`（5,000 玩家公平准入 + 动态增删 40 完整快照 tick）、`DIFF-07`（200 tick Tier-2 + 普通混合）、`DIFF-08`（150 tick Forget/重入队/维度切换交错）、`DIFF-09`（150 tick `NET_PAUSED` + 连续 CPU 缩放）、`DIFF-10`（150 tick 异步成功/失败/重复回调/同 UUID 重连交错），每 tick 比较完整状态快照并在差异时输出 6 项诊断上下文 | `tnp-bench/drr-model/CoreReferenceDifferentialTest.java` | `DIFF-01`～`DIFF-10`（10/10 PASS） |
| **P1-03** | **P1** | **明确 Tracker 读取线程边界**：审计全部公开 getter，对全部非原子可变字段读取方法（Core 14 个、Reference 16 个）强制执行 `assertMainThread()`；新增不可变记录 `TrackerMetricsSnapshot` 并由主线程通过 `volatile publishedSnapshot` 发布，跨线程监控统一调用线程安全的 `snapshotMetrics()`，杜绝 EventLoop 或监控线程直接读取内部 `HashMap` 或 `PlayerState` | `core/.../AsyncDispatchTracker.java`, `tnp-bench/drr-model/AsyncDispatchTracker.java`, `FairChunkScheduler.java`, `ReferenceScheduler.java` | `THREAD-READ-01`, `THREAD-READ-02`, `REF-THREAD-READ` |
| **P2** | **P2** | **补充多随机种子、异构包尺寸、长周期队列积压与多规模准入测试**：新增 `StressFairnessSuite`（`FAIR-11`～`FAIR-14`），覆盖 5 随机种子稳定性、相同到达率下 8～1800 KiB 异构包尺寸对比、3,000 tick 四阶段队列积压趋势与恢复排空、以及 `N ∈ {100, 500, 1000, 2500, 5000}` 活跃人数准入公平性扫描 | `tnp-bench/drr-model/StressFairnessSuite.java` | `FAIR-11`～`FAIR-14`（4/4 PASS） |

---

## 2. P1-01：可线性化停服与异步事件投递协议

### 2.1 状态编码
```java
// Bit 63: STOP_BIT (Long.MIN_VALUE) — 0 表示运行中，1 表示正在停服或已停服
// Bits 0..62: ACTIVE_PRODUCER_MASK (Long.MAX_VALUE) — 当前处于 [CAS入场 -> offer -> 释放] 窗口内的生产者数量
private final AtomicLong lifecycleState = new AtomicLong(0L);
private final Object shutdownWaitMonitor = new Object();
```

### 2.2 生产者路径（`postFutureSuccess` / `postFutureFailure`，热路径零锁）
1. **无锁 CAS 门禁**：循环读取 `s = lifecycleState.get()`。
   - 若 `(s & STOP_BIT) != 0`：递增 `droppedEventsAfterStop` 并返回 `false`（线性化于停服之后，**绝不触碰 `eventInbox`**）。
   - 否则执行 `compareAndSet(s, s + 1)`。一旦成功，该事件**线性化于停服之前**，`onServerStop()` 必然等待本次 `offer()` 完成后再执行最终排空。
2. **投递事件**：执行 `eventInbox.offer(ev)` 并递增 `acceptedEventsBeforeStop`。
3. **释放槽位（`finally` 保证异常安全）**：执行 `long after = lifecycleState.decrementAndGet()`。仅当 `after == STOP_BIT`（即已进入停服且本线程是最后一个离开的生产者）时，进入 `synchronized (shutdownWaitMonitor)` 唤醒主线程。

### 2.3 主线程停服路径（`onServerStop()`）
1. **原子关门**：执行 `assertMainThread()`，通过 CAS 原子置位 `STOP_BIT`（多次调用幂等）。自此瞬间起，任何新生产者均无法通过 CAS 门禁。
2. **静默栅栏（Quiescence Barrier）**：循环等待直至 `(lifecycleState.get() & ACTIVE_PRODUCER_MASK) == 0`。使用 `shutdownWaitMonitor.wait(5L)` 配合最后离开生产者的 `notifyAll()`，并在等待结束后恢复线程中断标志。
3. **最终排空**：调用 `drainAsyncEvents(Integer.MAX_VALUE)`，此时所有已返回 `true` 的生产者均已建立 happens-before 并完成 `offer()`，因此 100% 的停服前已接受事件都会在 `activeSessions` 销毁前完成精确状态结算（`FUTURE_SUCCEEDED` / `FUTURE_FAILED`）。
4. **剩余清算与快照发布**：将未收到回调的残留 `IN_FLIGHT` 与 `QUEUED` 标记为 `SETTLED_ON_SHUTDOWN`，清零 `inFlightChunkBytes`，清空活跃 Map，调用 `publishMetricsSnapshot()`。

### 2.4 停服后置不变量
当 `onServerStop()` 返回后，以下五项性质恒成立：
1. `pendingInboxSize() == 0`（且此后永不再增长）；
2. `inFlightCount() == 0` 且 `queuedRecordCount() == 0`；
3. $\forall p,\; p.\text{inFlightChunkBytes} == 0$（无下溢、无残留）；
4. 全部停服前返回 `true` 的事件均已被消费结算（无丢失、无重复结算）；
5. 全部停服后调用返回 `false` 并计入 `droppedEventsAfterStop`。

---

## 3. P1-03：Tracker 读取线程边界规范

| 类别 | 方法列表 | 线程契约 | 实现机制 |
|---|---|---|---|
| **跨线程生产者写入** | `postFutureSuccess`, `postFutureFailure` | 任意 EventLoop / 工作线程安全 | 无锁 CAS `lifecycleState` + `ConcurrentLinkedQueue` |
| **跨线程只读监控** | `snapshotMetrics()` | 任意线程安全（监控/命令/诊断） | 读取主线程发布的不可变 `volatile TrackerMetricsSnapshot` + 原子计数，**零接触内部 `HashMap` / `PlayerState`** |
| **原子状态查询** | `isServerStopped()`, `pendingInboxSize()`, `historyCapacity()`, `acceptedEventsBeforeStop()`, `droppedEventsAfterStop()` | 任意线程安全 | `AtomicLong` / `ConcurrentLinkedQueue.size()` / `final int` |
| **主线程独占读/写** | `stateOf`, `sessionOfInFlight`, `inFlightStatesFor`, `expectedInFlightBytesFor`, `queuedRecordCount`, `inFlightCount`, `historySize`, `totalRegistered`, `totalCommittedInFlight`, `asyncSuccessCount`, `asyncFailureCount`, `lateOrDuplicateCallbackIgnoredCount`, `disconnectRaceSettledCount`, `shutdownSettledCount`, `forgetWhileInFlightCount`, `historyEvictedCount`, `drainAsyncEvents`, `register*`, `mark*`, `settle*`, `onServerStop`, `publishMetricsSnapshot` | **仅服务端主线程** | 入口强制 `assertMainThread()`，越界立即抛出 `IllegalStateException` |

---

## 4. P1-02：Core 与 Reference 逐 Tick 差分测试矩阵（DIFF-01 ～ DIFF-10）

| 编号 | 场景 | 固定种子 | Tick 数 | 关键验证点 |
|---|---|---:|---:|---|
| `DIFF-01` | Case A（3×Tier-1 600 KiB + 1×Normal） | 确定性 | 5 | Tier-1 个人债务、稳定 RR 环、队列顺序 |
| `DIFF-02` | Case B（2×Tier-2 1800 KiB + 1×Normal） | 确定性 | 10 | Tier-2 全服债务、正常流保护门 |
| `DIFF-03` | 混合生命周期（CPU 缩放/暂停/Forget/跨维/增删） | 确定性 | 10 | 全生命周期联合一致性 |
| `DIFF-04` | 人为注入单 tick 偏差 | 确定性 | 2 | 验证强制输出全部 6 项诊断字段 |
| `DIFF-05` | 长周期随机到达与随机尺寸（8～1800 KiB） | `22405L` | 500 | 8 玩家随机突发，3,746 次提交逐 tick 零差异 |
| `DIFF-06` | **5,000 活跃玩家公平准入 + 动态增删 (+200/-200)** | `22406L` | 40 | 每 tick 对比全部 5,000+ 玩家完整快照，100% 过载轮转一致 |
| `DIFF-07` | Tier-2（1800/2100 KiB）与普通流（40/520 KiB）混合 | `22407L` | 200 | 53 次 Tier-2 触发下全服/个人账本与队列顺序一致 |
| `DIFF-08` | Forget、同坐标重入队、跨维切换高频交错 | `22408L` | 150 | 97 次 Forget + 75 次维度切换，新旧 token/generation 完全一致 |
| `DIFF-09` | `NET_PAUSED`/`THROTTLED` 切换 + 连续 CPU 缩放抖动 | `22409L` | 150 | `cpuScale ∈ [0.40, 1.05]` 钳位与暂停账本冻结完全一致 |
| `DIFF-10` | 异步成功/失败/重复回调 + 同 UUID 断线重连交错 | `22410L` | 150 | 682 成功 / 212 失败 / 443 重复 / 12 重连，`inFlightTokenStates` 逐 tick 一致 |

---

## 5. 保留的不变架构与未验证边界

- 保留 v2.2.3 全部 DRR 算法、两阶段预留状态机、P0/P1/P2 双维预算、压缩协议安全、`ThreadLocal` 缓冲、四套预设与五项安全底线，未做任何削弱或架构推倒。
- **未执行测试边界（详见审计报告与 `TEST-RESULTS-v2.2.4.md`）**：真实 Netty `EventLoop` / `ChannelFuture` 集成、Forge 47.4.29 字节码核对（`V1`～`V8`, `V10`）、`PlayerChunkQueue` 微基准（`MB-1`～`MB-6`）、本地 Gradle 8.1.1（受本机 JDK 21 限制）及 Gate 4 实机压测（`S1`～`S10`）全部保持 `NOT RUN`。
