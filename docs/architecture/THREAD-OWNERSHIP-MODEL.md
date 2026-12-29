# Stage E — Thread Ownership & Concurrency Audit Model

> **核心不变量**：Minecraft `1.20.1` 的世界、实体、区块、玩家对象均非线程安全；本架构采用**严格单主线程所有权（Single Main-Thread Ownership = Minecraft Server Thread）+ 单向无锁 MPSC 异步结果收件箱**模型，**零跨线程业务锁、零死锁可能、零跨线程访问 `LevelChunk`**。

---

## 1. 五类线程角色与关系图

```mermaid
flowchart LR
    subgraph CW["Chunk Worker / Light Worker Threads"]
        W1["磁盘读取 / 区块生成 / 光照计算"]
    end

    subgraph ST["Minecraft Server Thread (== Core Main Thread)"]
        S1["ChunkMap.prepareTickingChunk 回调\nupdateChunkTracking / move / respawn"]
        S2["ForgeLifecycleBridge\nForgeChunkTaskFactory / Registry\nVanillaStateBridge / FallbackController"]
        S3["FairChunkScheduler (Core)\nPlayerChunkQueue / TickBudgetLedger\nAsyncDispatchTracker (Mutable Maps)"]
        S4["ForgeChunkPacketFactory\n(延迟构造 ClientboundLevelChunkWithLightPacket)"]
        S5["Server Thread 每 Tick 排空 MPSC 收件箱\ntracker.drainAsyncEvents()"]
    end

    subgraph EL["Netty EventLoop Thread(s) (Async Event Producers)"]
        E1["Connection.doSendPacket\nchannel.writeAndFlush(packet)"]
        E2["PacketEncoder / CompressionEncoder\n(分配并释放网络 ByteBuf)"]
        E3["ChannelFutureListener / PacketSendListener\nonSuccess() / onFailure()"]
    end

    W1 -->|"mainThreadExecutor / mainThreadMailbox\n(原版异步切回主线程)"| S1
    S1 --> S2
    S2 -->|"纯 Java 参数"| S3
    S3 -->|"出队提交瞬间"| S4
    S4 -->|"不可变堆快照 Packet\nConnection.send()"| E1
    E1 --> E2 --> E3
    E3 -.->|"唯一合法反向路径:\n无锁 MPSC postFutureSuccess/Failure\n(带 shutdown 门闩与活跃生产者计数)"| S5
    S5 --> S3
```

---

## 2. 线程权限与数据所有权严格边界矩阵（`VERIFIED`）

| 操作 / 对象 | Minecraft Server Thread (`== Core Main Thread`) | Netty EventLoop Thread | Chunk Worker Thread | 强制守卫机制 |
|---|---|---|---|---|
| 读取/操作 `ServerLevel`、`ChunkMap`、`ChunkHolder`、`LevelChunk`、`LevelLightEngine` | **允许（独占）** | **严禁** | 仅原版未发布 `ProtoChunk` 生成期 | `ForgeThreadExecutor.assertServerThread()` |
| 构造 `ClientboundLevelChunkWithLightPacket`（`ForgeChunkPacketFactory`） | **允许（独占）** | **严禁** | **严禁** | `ForgeThreadExecutor.assertServerThread()` |
| 操作 `ForgePlayerSession`、`ForgeChunkTaskRegistry`、`VanillaStateBridge`、`ForgeFallbackController` | **允许（独占）** | **严禁** | **严禁** | `ForgeThreadExecutor.assertServerThread()` |
| 读写 `FairChunkScheduler`、`PlayerChunkQueue`、`TickBudgetLedger`、`AsyncDispatchTracker` 非原子 Map/字段 | **允许（独占）** | **严禁** | **严禁** | `AsyncDispatchTracker.assertMainThread()`（`THREAD-READ-01` 已验证 14/14 拦截） |
| 读 `Channel.isOpen()` / `isActive()` / `isWritable()` / `bytesBeforeUnwritable()` | **允许（线程安全读）** | **允许** | **严禁** | Netty 公开 volatile/原子状态 API |
| 调用 `Connection.send(packet, listener)` | **允许（经 `eventLoop.execute` 切换）** | **允许** | **严禁** | 阶段 A 字节码 `Connection.sendPacket` bc 75–121 实证 |
| 执行 `PacketEncoder` / `CompressionEncoder` / `deflater.setLevel` / `writeAndFlush` | **严禁直接执行** | **允许（单 Channel EventLoop 独占）** | **严禁** | Netty Pipeline 线程模型 |
| 执行 `ChannelFutureListener` / `PacketSendListener.onSuccess/onFailure` | 不触发于主线程（除非 `EmbeddedChannel` 同步测试） | **允许：仅限调用 `tracker.postFutureSuccess/Failure(sessionKey, token)`** | **严禁** | 回调仅捕获不可变 `(PlayerSessionKey, long token)`，不持有任何 Minecraft 对象引用 |
| 跨线程监控读取指标 | **允许** | **允许（仅限不可变 `TrackerMetricsSnapshot`）** | **允许（仅限快照）** | `snapshotWeaklyConsistent()` / `lastPublishedMainThreadSnapshot()`（`METRICS-01..05` 已验证） |

---

## 3. 并发安全与防竞态证明（对应 6 项核心问题）

### 3.1 Promise 回调如何回到 Core？(`VERIFIED`)
- 唯一路径：`ChannelFutureListener`（Netty EventLoop 线程）捕获不可变值对象 `PlayerSessionKey` 与 `long dispatchToken`，调用 `AsyncDispatchTracker.postFutureSuccess(key, token)` 或 `postFutureFailure(key, token, reason)`。
- 该方法通过 **无锁生命周期状态字 `AtomicInteger lifecycleState`**（CAS 递增活跃生产者计数，非阻塞、零锁竞争）向 `ConcurrentLinkedQueue<AsyncEvent> eventInbox`（MPSC 无锁收件箱）投递事件；随后在下一服务端 Tick 开始时由 **Server Thread** 在 `FairChunkScheduler.drainTick*()` 首行执行 `tracker.drainAsyncEvents(Integer.MAX_VALUE)` 统一顺序消费。

### 3.2 停服时如何关闭异步生产者且不遗漏事件？(`VERIFIED`)
- 采用 `AsyncDispatchTracker.onServerStop()` 线性化关闭协议（已由 `SHUTDOWN-RACE-01..05` 与 `NETTY-14` 验证）：
  1. Server Thread 将 `lifecycleState` 从 `OPEN (0)` 原子置位关闭标志 `STOP_BIT`（`SHUTTING_DOWN`）；
  2. 所有此后进入的 Netty EventLoop 回调在 CAS 尝试增加生产者计数时立即看到 `STOP_BIT` 并返回 `false`（递增 `droppedEventsAfterStop`，绝不再向 `eventInbox` 写入）；
  3. 已在置位前通过检查的在途生产者继续完成 `eventInbox.offer(ev)` 并在 `finally` 递减活跃生产者计数；
  4. Server Thread 自旋等待活跃生产者计数归零（静默屏障 Quiescence Barrier），再执行最终全量 `drainAsyncEvents()` 清算停服前全部已接受事件；
  5. 最后将 `lifecycleState` 置为 `STOPPED`，结算所有剩余 `IN_FLIGHT` Token，保证 `pendingInboxSize == 0` 且 `inFlightCount == 0`。

### 3.3 如何避免死锁？(`VERIFIED`)
- **全链路零互斥锁嵌套**：
  - Server Thread **绝不在持有锁的情况下等待 Netty EventLoop**（不调用 `ChannelFuture.sync()` / `await()`）；
  - Netty EventLoop **绝不获取 Server Thread 锁，也绝不同步等待 `MinecraftServer.executeBlocking`**（仅做无锁 `offer` 到 MPSC 收件箱）；
  - 停服静默屏障仅等待纯内存 `offer()` 临界区（纳秒级无 I/O、无锁），绝不等待网络发送或外部回调，因此不存在任何环路等待条件。

### 3.4 如何避免重复回调与旧会话污染？(`VERIFIED`)
- **Token 级单次终态机**：`AsyncDispatchTracker` 中每个 `dispatchToken` 只能从 `IN_FLIGHT` 迁移到终态一次（`FUTURE_SUCCEEDED` / `FUTURE_FAILED` / `SETTLED_ON_DISCONNECT` / `SETTLED_ON_SHUTDOWN`）；后续任何针对同一 Token 的重复或冲突回调均因不在 `inFlightRecords` 中而被幂等忽略并计入 `lateOrDuplicateCallbackIgnoredCount`（`NETTY-13` 验证 40x 重复回调 0 下溢）。
- **Epoch 级会话隔离**：`PlayerSessionKey = (playerUUID, connectionEpoch)` 随每次重连严格递增；旧连接的晚到回调即使携带合法 Token 或伪造相同 UUID，也会因 `sessionKey` 不匹配被 100% 拒绝（`CORE-01`、`NETTY-05`、`FORGE-THREAD-06` 验证）。

### 3.5 如何绝对避免跨线程访问 `LevelChunk`？(`VERIFIED`)
1. `ForgeChunkTask` 与 Core `ChunkTask` **在类型系统层面完全不包含 `LevelChunk` 字段**；
2. `ForgeChunkSource` 与 `ForgeChunkPacketFactory` 在方法入口强制调用 `executor.assertServerThread(...)`，任何从 Netty EventLoop 或 Chunk Worker 发起的调用立即 fail-fast 抛出 `IllegalStateException`（`FORGE-THREAD-01..05` 验证）；
3. `ClientboundLevelChunkWithLightPacket` 在 Server Thread 构造完成即成为自包含纯 Java 字节快照（阶段 A 字节码实证），跨越至 Netty EventLoop 编码时完全不触碰 `LevelChunk` 或 `ServerLevel`。

### 3.6 第三方 Mod 异步发包边界（`NOT VERIFIED` — 运行时风险提示）
- 少数第三方 Forge Mod 可能在异步线程违规调用 `ServerGamePacketListenerImpl.send(packet)`；未来若生产接入涉及 `send()` 边界，必须在入口检测 `!executor.isServerThread()` 时**直接放行原版并记录只读异步计数**，严禁将非主线程调用直接切入 Core 主线程数据结构。
