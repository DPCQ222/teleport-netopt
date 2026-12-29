# Teleport NetOpt — Netty Adapter Runtime Validation Report (`NETTY-01` .. `NETTY-16`)

> **执行时间**：2026-12-29  
> **测试环境**：Eclipse Temurin OpenJDK `17.0.21.1+2` LTS · Gradle `8.1.1` · 真实 Netty `4.1.82.Final`（`io.netty.channel.embedded.EmbeddedChannel`）  
> **被测模块**：[NettyChunkTransportAdapter.java](../../netty-adapter/src/main/java/com/teleportnetopt/netty/NettyChunkTransportAdapter.java) + [NettyEmbeddedChannelIntegrationTest.java](../../netty-adapter/src/test/java/com/teleportnetopt/netty/NettyEmbeddedChannelIntegrationTest.java)  
> **构建与测试命令**：`java -Xmx1G -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain -p netty-adapter clean build --no-daemon --console=plain`（`BUILD SUCCESSFUL in 10s`，0 compiler warnings）  
> **边界声明**：本报告覆盖真实 Netty `4.1.82.Final` `EmbeddedChannel` / `ChannelFuture` / `ChannelPromise` / `WriteBufferWaterMark` / `ChannelOutboundBuffer` 行为验证，**不等同于真实 OS TCP Socket 传输、内核发送缓冲区拥塞或真实客户端收包端到端测试**。

---

## 1. Netty 版本与依赖隔离核验

- **Netty 实际版本**：`io.netty:netty-{transport,buffer,common,codec,handler,resolver}:4.1.82.Final`（与 Minecraft 1.20.1 / Forge `47.4.29` 随附 Netty 版本一致，见 [JDK17-BUILD-REPORT.md](JDK17-BUILD-REPORT.md) `compileClasspath` 依赖树实测核验）。
- **依赖边界检查**：
  - `core/`：`verifyZeroForbiddenDependencies` PASS（0 引用 `io.netty`, `net.minecraft`, `net.minecraftforge`, `fastutil`, `org.spongepowered`, `java.lang.reflect`）。
  - `netty-adapter/`：`verifyNoMinecraftOrForgeDependencies` PASS（0 引用 `net.minecraft`, `net.minecraftforge`, `org.spongepowered`）。
  - 仅使用公开 Netty API：`Channel.isOpen()`, `Channel.isActive()`, `Channel.isWritable()`, `Channel.bytesBeforeUnwritable()`, `Channel.bytesBeforeWritable()`, `Channel.write()`, `Channel.writeAndFlush()`, `ChannelFuture.addListener()`，**零依赖 `channel.unsafe().outboundBuffer()`**。

---

## 2. 本轮发现并修复的真实 Netty Adapter 缺陷

| 缺陷编号 | 根因 | 修复内容 | 验证用例 |
|---|---|---|---|
| **NETTY-DEFECT-01** | 在真实 Netty Pipeline 中，若出站 Handler 在 `write()` 中同步抛出 `RuntimeException`，`AbstractChannelHandlerContext.invokeWrite0()` 会捕获异常并直接返回已失败的 `ChannelFuture`（`future.isDone() && !future.isSuccess()`），而不会重新抛出给调用方。旧版 `NettyChunkTransportAdapter.dispatch()` 未检查该同步失败状态，仍返回 `ACCEPTED` 并挂载异步监听器，导致**同步写入失败被错误记为 Core 成功提交并扣除 DRR 预算**。 | 在 [NettyChunkTransportAdapter.java](../../netty-adapter/src/main/java/com/teleportnetopt/netty/NettyChunkTransportAdapter.java#L96-L108) `ch.write/writeAndFlush` 返回后立刻检查 `if (future.isDone() && !future.isSuccess())`，释放未归零 `ByteBuf`（`refCnt == 0`），按 `ClosedChannelException` 返回 `CHANNEL_CLOSED` 或否则返回 `SYNC_WRITE_EXCEPTION`，且**不挂载异步监听器**，使 Core 立即干净回滚预留账本。 | `NETTY-16`（PASS：0 提交、0 预算扣费、`ByteBuf.refCnt == 0`、干净隔离） |
| **NETTY-BUILD-01** | `netty-adapter/` 缺少独立 `settings.gradle`、`core` 复合构建依赖声明及 `nettyTest` Gradle 任务，无法以正式 Gradle `clean build` 独立验证。 | 新增 [netty-adapter/settings.gradle](../../netty-adapter/settings.gradle)（`includeBuild '../core'`），更新 [netty-adapter/build.gradle](../../netty-adapter/build.gradle) 接入 `core`、`verifyNoMinecraftOrForgeDependencies` 与 `nettyTest`。 | Formal JDK 17 Gradle 8.1.1 `-p netty-adapter clean build`（PASS） |

---

## 3. 五层发送语义严格边界定义

本系统严禁将以下五个物理与协议阶段混为一谈：

| 阶段 | 名称 | 可观测信号 | 归属线程 | 本模块语义与边界 |
|---|---|---|---|---|
| **Stage 1** | **Core 提交（`COMMITTED / IN_FLIGHT`）** | `FairChunkScheduler` 完成预留提交，`tracker` 置 `IN_FLIGHT` | 服务端主线程 | 仅表示调度账本已扣减本 Tick 预算且区块已移出队列，**不代表写入成功、不代表 TCP 发出、更不代表客户端已接收**。 |
| **Stage 2** | **Netty 写入请求接受（`ACCEPTED`）** | `ch.write()` / `ch.writeAndFlush()` 返回未同步失败的 `ChannelFuture` | 服务端主线程（触发）/ EventLoop（执行） | 仅表示 `ByteBuf` 已进入 Netty Pipeline / `ChannelOutboundBuffer`；由 `NETTY-07` 实证此时 `asyncSuccessCount == 0` 且任务仍为 `IN_FLIGHT`。 |
| **Stage 3** | **`ChannelPromise` 成功（`FUTURE_SUCCEEDED`）** | `ChannelFutureListener` 收到 `f.isSuccess() == true` 并投递至 Core MPSC 收件箱，由主线程 `drainAsyncEvents()` 结算 | 回调在 Netty EventLoop，状态迁移在服务端主线程 | 仅表示 Netty 已完成本地出站写出（内核 Socket 缓冲接受）；**不代表对端 TCP ACK 或客户端完成区块解码**。 |
| **Stage 4** | **TCP 数据发送（OS 内核网络栈）** | OS TCP 栈分段发送与重传 | OS 内核 | **超出 `EmbeddedChannel` 覆盖范围**（`EmbeddedChannel` 无真实 TCP Socket，本阶段在纯 Netty 单元/集成测试中为 `NOT RUN`）。 |
| **Stage 5** | **客户端收到并加载区块** | 客户端解码 `ClientboundLevelChunkWithLightPacket` 并渲染 | 远端 Minecraft 客户端 | 协议无区块级 ACK，服务端不可伪造“客户端已收到”状态。 |

---

## 4. `NETTY-01` ～ `NETTY-16` 逐项验证矩阵

| 用例编号 | 验证场景 | 关键断言 | 状态 |
|---|---|---|---|
| **NETTY-01** | 同步立即写入 & 延迟 `ChannelPromise` 正常完成 | 40 KiB / 64 KiB `ByteBuf` 真实写出，经 `ChannelFutureListener` 结算为 `FUTURE_SUCCEEDED`，`inFlight == 0` | **PASS** |
| **NETTY-02** | 异步 `ChannelPromise` 失败（`IOException`） | 失败事件进入 MPSC 收件箱 → `FUTURE_FAILED`，0 重入队，0 重复释放 | **PASS** |
| **NETTY-03** | `Channel.close()` 失败 3 个挂起 Future 并清理会话 | `ClosedChannelException` 失败全部挂起 Future，后续 2 个排队块 `DROPPED_QUEUE`，关闭后拒绝新写入 | **PASS** |
| **NETTY-04** | 真实 `WriteBufferWaterMark(32/64 KiB)` 触发背压并恢复 | 2 块后 `isWritable=false` → Core `NET_PAUSED` → `flush()` 后恢复 `NET_HEALTHY` 并排空 6/6 块 | **PASS** |
| **NETTY-05** | 重复/冲突/已取消/旧 Epoch 重连会话回调隔离 | 旧连接晚到回调 0 污染新连接（同 UUID 新 `connectionEpoch`） | **PASS** |
| **NETTY-06** | 50 轮并发 `ChannelPromise` 成功/失败 + `Channel.close()` 与停服交错 | 每轮 `pendingInboxSize == 0`、`inFlightCount == 0`、精确守恒、`lateDropped = 1,000` | **PASS** |
| **NETTY-07** | **Channel 正常写入五层语义边界验证** | 实证 `QUEUED -> Netty ACCEPTED (IN_FLIGHT, asyncSuccess=0) -> Inbox (main-thread未变) -> Main-thread drain -> FUTURE_SUCCEEDED` | **PASS** |
| **NETTY-08** | **Channel 不可写同步拒收与零扣费回滚** | 预填出站缓冲至 `!isWritable()` 后，Core 转 `NET_PAUSED`，`bytesLeft=1536KiB`、`chunksLeft=96`、`byteDebt=0`、任务保留 `QUEUED` | **PASS** |
| **NETTY-09** | **`WriteBufferWaterMark` 高低水位迟滞（32 / 64 KiB）** | 40 KiB 可写 → 70 KiB 超高水位翻 `false`，实测 `bytesBeforeWritable = 39,104`（指向 32 KiB 低水位而非 64 KiB），低于低水位后恢复并排空 4/4 块 | **PASS** |
| **NETTY-10** | **非主线程乱序 `ChannelPromise` 完成与单线程所有权守卫** | 独立 EventLoop 线程逆序完成 8 个 Promise，验证离主线程直读 `tracker.inFlightCount()` 被 `IllegalStateException` 拦截，8 事件全部安全经 MPSC 收件箱在主线程一次性结算 | **PASS** |
| **NETTY-11** | **多类型异常完成（`IOException` / `TimeoutException` / `IllegalStateException`）** | 全部转 `FUTURE_FAILED`，0 重入队，0 二次扣减 DRR 预算，0 新增个人债务 | **PASS** |
| **NETTY-12** | **`Channel.close()` 期间在途 + 排队 + 关闭后新写入处理** | 2 在途 `FUTURE_FAILED`、1 排队 `DROPPED_QUEUE`、关闭后直调 `dispatch()` 立即返回 `CHANNEL_CLOSED` 且零 `ByteBuf` 泄漏 | **PASS** |
| **NETTY-13** | **重复完成回调幂等性（`ChannelPromise.try*` + 40 次重复/冲突投递）** | 终态严格不可逆，40 次重复/冲突回调全被忽略（`lateOrDuplicateCallbackIgnoredCount == 40`），`inFlightChunkBytes == 0` 无下溢 | **PASS** |
| **NETTY-14** | **80 轮 × 5 线程高并发回调与 `onServerStop()` 线性化停服** | 每轮精确守恒 `async + stopSettled == 16`（总计 `async=20, stopSettled=1260`），停服后全部 2,540 次晚到回调被拒，`pendingInboxSize == 0` 恒成立 | **PASS** |
| **NETTY-15** | **10 轮连续水位震荡与背压恢复** | 10 次 `writable -> unwritable(NET_PAUSED) -> 0 writes -> flush -> NET_HEALTHY`，30/30 块全额送达，0 账本漂移，0 债务残留 | **PASS** |
| **NETTY-16** | **Netty 出站 Handler 同步异常零提交、零扣费、零 `ByteBuf` 泄漏** | 同步抛出 `IllegalStateException` 时 `totalSentChunks == 0`、`totalCommittedInFlight == 0`、`bytesLeft == 1536KiB`、`ByteBuf.refCnt() == 0`、触发干净隔离 | **PASS** |

---

## 5. 完整实机执行日志（Real JDK 17.0.21.1 + Gradle 8.1.1）

```text
> Task :verifyNoMinecraftOrForgeDependencies
verifyNoMinecraftOrForgeDependencies: PASS (0 forbidden references across netty-adapter/src/)

> Task :nettyTest
=== Teleport NetOpt v2.2.5 P4 Real Netty EmbeddedChannel Integration Suite ===
Netty EmbeddedChannel class: io.netty.channel.embedded.EmbeddedChannel (Package version: 4.1.82.Final)
NOTE: Real Netty EmbeddedChannel test (NOT full Minecraft/Forge dedicated server test).
[PASS] NETTY-01: Normal write (immediate ByteBuf & deferred ChannelPromise) completed via real ChannelFutureListener
[PASS] NETTY-02: Real ChannelFuture failure delivered to Core inbox -> FUTURE_FAILED, 0 re-enqueue, 0 double release
[PASS] NETTY-03: Real EmbeddedChannel close failed 3 pending futures, blocked new writes, and cleaned session
[PASS] NETTY-04: Real WriteBufferWaterMark (32/64KiB) triggered isWritable=false after 2 writes, paused Core, then recovered & drained all 6 chunks on flush
[PASS] NETTY-05: Duplicate/conflicting/cancelled/stale-session real ChannelFuture callbacks stayed 100% isolated
[PASS] NETTY-06: 50 rounds of concurrent real ChannelPromise success/fail + Channel.close() vs onServerStop passed (inbox=0, lateDropped=1000)
[PASS] NETTY-07: Strict boundary verified: QUEUED -> Netty ACCEPTED (IN_FLIGHT) -> Inbox -> Main-thread FUTURE_SUCCEEDED
[PASS] NETTY-08: Unwritable channel triggered NET_PAUSED with 0 budget charge, 0 debt, and token preserved QUEUED
[PASS] NETTY-09: WriteBufferWaterMark (32/64 KiB) hysteresis verified: high=64KiB flips false, bytesBeforeWritable=39104 targets low=32KiB, full recovery drained 4/4 chunks
[PASS] NETTY-10: 8 out-of-order ChannelPromise completions from non-main thread queued cleanly & settled exactly once
[PASS] NETTY-11: IOException/TimeoutException/RuntimeException promises settled FUTURE_FAILED with 0 re-enqueue & 0 DRR double-charge
[PASS] NETTY-12: Channel.close() failed pending promises, dropped queued tasks, and rejected post-close writes as CHANNEL_CLOSED
[PASS] NETTY-13: Duplicate ChannelPromise & 40x duplicate/conflicting inbox callbacks strictly idempotent with 0 underflow
[PASS] NETTY-14: 80 rounds x 5 threads shutdown race passed: async=20, stopSettled=1260, lateRejected=2540, inbox=0 always
[PASS] NETTY-15: 10 consecutive watermark pause/recovery cycles drained 30/30 chunks with 0 ledger drift & 0 leaks
[PASS] NETTY-16: Sync Netty outbound handler fault rolled back reservation (0 commits, 0 budget charge, ByteBuf refCnt=0, isolated cleanly)
ALL 16 NETTY EMBEDDEDCHANNEL INTEGRATION TESTS PASSED.

BUILD SUCCESSFUL in 10s
```
