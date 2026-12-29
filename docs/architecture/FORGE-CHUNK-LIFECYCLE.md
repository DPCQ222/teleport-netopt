# Stage C — Real Chunk Task Lifecycle, Token Mapping & Memory Ownership Design

> **设计依据**：基于阶段 A [VANILLA-CHUNK-SEND-PIPELINE.md](VANILLA-CHUNK-SEND-PIPELINE.md) 的 Forge `47.4.29` 实证字节码与阶段 B [FORGE-ADAPTER-ARCHITECTURE.md](FORGE-ADAPTER-ARCHITECTURE.md) 的九大接口契约。  
> **核心原则**：在任务全生命周期中，**延迟构造数据包（Lazy Packet Construction on Server Thread）**，**绝不在队列中持有 `LevelChunk` 或池化 `ByteBuf`**，确保每个 `dispatchToken` 最多成功提交网络一次。

---

## 1. 十二阶段完整任务生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> CREATED : 1. Task Created (Server Thread)
    CREATED --> ENQUEUED : 2. Enqueued in Core & Registry (token assigned)
    CREATED --> BYPASSED_VANILLA : Queue Full / Adapter Degraded (before capture)
    ENQUEUED --> WAITING_SCHEDULE : 3. Waiting DRR / P0-P1-P2 Priority
    WAITING_SCHEDULE --> BUDGET_RESERVED : 4. Prepared + Validated + Budget & Token Reserved
    WAITING_SCHEDULE --> CANCELLED_FORGET : 8. Forget cancels queued token
    WAITING_SCHEDULE --> EXPIRED_GENERATION : 9/11. Dimension Switch / Respawn (gen++)
    WAITING_SCHEDULE --> REPLACED : Same (cx,cz) re-enqueued (new token)
    WAITING_SCHEDULE --> ABORTED_DISCONNECT : 10. Player Disconnect
    WAITING_SCHEDULE --> ABORTED_SHUTDOWN : 12. Server Stop
    BUDGET_RESERVED --> WAITING_SCHEDULE : Sync Unwritable / Backpressure (reservation rolled back)
    BUDGET_RESERVED --> CANCELLED_UNLOADED : Chunk unloaded before packet build (rolled back)
    BUDGET_RESERVED --> SUBMITTED_IN_FLIGHT : 5. Packet Built + Netty ACCEPTED + Core COMMITTED
    BUDGET_RESERVED --> ABORTED_SYNC_FAULT : Sync Write Fault / Closed (rolled back + isolate/disconnect)
    SUBMITTED_IN_FLIGHT --> PROMISE_SUCCEEDED : 6. ChannelPromise Success -> MPSC Inbox -> Server Thread drain
    SUBMITTED_IN_FLIGHT --> PROMISE_FAILED : 7. ChannelPromise Failure -> MPSC Inbox -> Server Thread drain
    SUBMITTED_IN_FLIGHT --> SETTLED_DISCONNECT : 10. Disconnect while IN_FLIGHT
    SUBMITTED_IN_FLIGHT --> SETTLED_SHUTDOWN : 12. Server Stop while IN_FLIGHT
```

### 12 个生命周期阶段逐项定义（`VERIFIED` 契约）

| 阶段 | 执行线程 | 状态变迁 | 关键动作与不变量 |
|---|---|---|---|
| **1. 任务创建** | Server Thread | `— -> CREATED` | `ForgeChunkTaskFactory` 校验会话开启、未切换维度、区块在原版视距且 `ChunkSource` 为 `READY`，提取纯 Java 元数据 `(sessionKey, dimId, cx, cz, generation, estimatedPayloadBytes, createdTick)`。**不构造 `Packet`，不持有 `LevelChunk`**。 |
| **2. 入队** | Server Thread | `CREATED -> ENQUEUED` | 调用 `FairChunkScheduler.enqueueChunk(...)` 获得单调递增 `dispatchToken > 0`；若同 `(cx, cz)` 已存在旧排队任务，Core 自动替换旧任务，Adapter 同步将旧任务标记 `REPLACED` 并移出活跃表。若因队列满返回 `-1`，交由 `ForgeFallbackController` 决定同步直通原版（绝不静默丢弃）。 |
| **3. 等待调度** | Server Thread | `ENQUEUED -> WAITING_SCHEDULE` | 仅在 Core `PlayerChunkQueue` 中按 P0/P1/P2 + 距离（或 `sortByDistance=false` 严格 FIFO）排队；期间可被 Forget、同坐标覆写、维度切换、重生或断连在 O(1) 内取消。 |
| **4. 预算预留** | Server Thread | `WAITING -> BUDGET_RESERVED` | `FairChunkScheduler.attemptDispatch` 完成 `prepareDispatch` + `validateBeforeReserve` 后，建立两阶段 `DispatchReservation`（锁定 `TickBudgetLedger` 字节/区块额度并置 Tracker `RESERVED`）。 |
| **5. 网络提交** | Server Thread（构造+提交）→ EventLoop（写出） | `RESERVED -> SUBMITTED_IN_FLIGHT` | `ForgeDispatchCoordinator.dispatch()` 二次校验会话/维度/`generation` + `isChunkInVanillaViewRange` → 调用 `ForgeChunkPacketFactory.buildPacket()` 在 Server Thread 构造瞬态 `PreparedChunkPacket` → 校验 `Channel` 打开且可写 → 调用 `ChunkDeliveryPort.deliver()` 提交并挂异步回调 → 仅当同步返回 `ACCEPTED` 时 Core 执行 `commit`（移出队列、扣减 DRR/Ledger、Tracker 置 `IN_FLIGHT`）。 |
| **6. Promise 成功** | Netty EventLoop（投递）→ Server Thread（结算） | `IN_FLIGHT -> PROMISE_SUCCEEDED` | Netty `ChannelFutureListener` 仅调用 `tracker.postFutureSuccess(sessionKey, token)` 入 MPSC 收件箱；下个 Server Thread Tick `drainAsyncEvents()` 将状态迁至 `FUTURE_SUCCEEDED`、释放 `inFlightChunkBytes`、回收 Registry 映射。**不重复扣 DRR**。 |
| **7. Promise 失败** | Netty EventLoop（投递）→ Server Thread（结算） | `IN_FLIGHT -> PROMISE_FAILED` | EventLoop 投递 `postFutureFailure` → Server Thread 迁至 `FUTURE_FAILED`、释放 `inFlightChunkBytes`、递增 `asyncWriteFailures`。**严禁盲目自动重入队**（见第 2 节问答 #9）。 |
| **8. Forget** | Server Thread | `WAITING -> CANCELLED_FORGET` / `IN_FLIGHT -> 放行原版 Forget` | 若该 `(cx, cz)` 当前在队列中未提交：取消该精确 `dispatchToken` 并抵消（**无需发送已取消块的包**；若此前从未发过该坐标，也无需多余 Forget，若历史曾发过同一坐标则仍放行 Forget 清理客户端旧块）。若该坐标已 `IN_FLIGHT` 或已发送：绝不撤销已发包，直接放行 `ClientboundForgetLevelChunkPacket` 到连接，确保先发块后卸载顺序。 |
| **9. Generation 过期** | Server Thread | `WAITING -> EXPIRED_GENERATION` | `task.generation != session.currentGeneration()` 时：入队直接拒收；已在队列中的在维度切换/重生瞬间批量清除；即使因极端路径残留，也会在 `prepareDispatch` 阶段以 `STALE_GENERATION` 拦截并移除，绝不构造包、绝不提交网络。 |
| **10. 玩家断连** | Netty EventLoop（触发）+ Server Thread（清理） | `WAITING -> ABORTED_DISCONNECT` / `IN_FLIGHT -> SETTLED_DISCONNECT` | 主线程 `onPlayerDisconnect` 清空队列、清零 deficit/debt、结算该 `(UUID, epoch)` 在途字节、注销 Session 与 Registry；旧连接晚到回调因 `connectionEpoch` 失配被 Core 幂等忽略。 |
| **11. 维度切换** | Server Thread | `WAITING -> EXPIRED_GENERATION`（`gen++`） | **必须在 `ClientboundRespawnPacket` 下发前/同步点触发**（不可只等 `PlayerChangedDimensionEvent`，阶段 A `VERIFIED`）：立即清空旧维度全部排队任务、递增 `currentGeneration++`、清零 deficit、更新 `dimensionId`。 |
| **12. 服务端停止** | Server Thread | `ALL -> ABORTED_SHUTDOWN / SETTLED_SHUTDOWN` | 执行 Core 线性化关闭门闩（拒绝新异步事件 → 等待在途生产者静默 → 最终 drain → 结算所有 `IN_FLIGHT` → 清空全部队列与 Registry），确保 `pendingInboxSize == 0`、`inFlightCount == 0`、`0 ms` 卡死。 |

---

## 2. 十二项关键设计问题逐项回答

1. **谁负责创建任务？**  
   **`ForgeChunkTaskFactory`（在 Minecraft Server Thread 上，由 `ForgeLifecycleBridge` 触发）**。Core 绝不主动拉取或创建 Minecraft 任务（`VERIFIED`）。
2. **谁持有真实区块数据？**  
   **始终且仅由 Minecraft 原版 `ServerLevel` / `ChunkMap` / `ChunkHolder` 持有活体 `LevelChunk`**。`ForgeChunkTask` 仅存 `(sessionKey, dimId, cx, cz, generation, estimatedPayloadBytes)`；Core 仅存 `ChunkTask` 纯数字字段（`VERIFIED`）。
3. **什么时候构造 Minecraft 区块数据包？**  
   **在阶段 5（Core 选中该任务并完成预算预留后的出队提交瞬间，仍在 Minecraft Server Thread 上）由 `ForgeChunkPacketFactory` 按需延迟构造**（对比阶段 A 字节码：原版是在 `ChunkMap.playerLoadedChunk` 入队点提前构造）。
4. **数据包能否安全延迟构造？**  
   **能，且显著优于入队时提前构造（`VERIFIED` 依据阶段 A 字节码）**：
   - `ClientboundLevelChunkWithLightPacket.<init>` 在 Server Thread 上执行完整深拷贝（不依赖调用时是否在 `updateChunkTracking` 栈内）；
   - 延迟构造避免了队列中 1,024 个区块占用 ~40 MiB `byte[]` 堆内存；
   - 延迟构造自动吸收了排队等待期间发生的全部方块更新与光照变化，消除“提前快照过时导致客户端丢失方块变更”的同步瑕疵。
   - **前提边界**：必须在 `ChunkHolder.getTickingChunk() != null` 且仍在 `isChunkInVanillaViewRange` 内才构造；若延迟期间区块已卸载，直接中止该任务而不发包。
5. **延迟期间区块数据是否可能变化？**  
   **可能且必然会变化**（玩家挖掘/红石/流体/光照更新）。采用延迟构造时，出队瞬间采样到的是**最新一致的 `LevelChunk` + `LevelLightEngine` 快照**；若未来迫不得已选择方案 B/C（缓存已构造包），则必须接受期间方块更新被客户端丢弃、产生短暂视觉陈旧的风险（标注为 `INFERRED` 风险）。
6. **延迟期间玩家是否可能切换维度？**  
   **可能**。维度切换在 `ClientboundRespawnPacket` 点立刻执行 `onDimensionSwitch()`：清空队列、清除 Registry、递增 `currentGeneration++`；即使存在极端竞态，出队前 `task.generation != session.currentGeneration()` 与 `!task.dimensionId().equals(session.dimensionId())` 双重校验会 100% 拦截旧维度任务（`VERIFIED`）。
7. **任务取消时如何处理原版状态？**  
   严格区分两类取消：
   - **合法视距外/切维/断连取消**（原版已发出 `untrackChunk` / `Respawn` / `Disconnect`）：原版自身已不再认为玩家需要该区块，直接清理 Core 与 Registry 即可，状态 100% 一致。
   - **非原版发起的内部取消**（如构造前区块意外卸载）：原版 `ChunkHolder` 已无 ticking chunk，不发包一致；但若是**区块仍在视距且已加载**却因 Core 故障/满队无法排队，则**严禁静默取消**，必须经 `ForgeFallbackController` 走直通原版或断连恢复（`VERIFIED`）。
8. **Promise 成功之前能否标记为已发送？**  
   **严禁标记为“网络已送达”或“客户端已收到”**！在 `ACCEPTED` 时仅可标记为 `SUBMITTED_IN_FLIGHT`（Core 已提交预算，Netty 已接收写请求）；只有在 `ChannelPromise` 成功事件回到 Server Thread 结算后，才标记为 `PROMISE_SUCCEEDED`（本地写出成功，仍不等于客户端收到！）（`VERIFIED`）。
9. **Promise 失败如何恢复？**  
   **严禁在 Adapter/Core 中盲目自动重入队重发**（`VERIFIED` 架构铁律）：
   - 在真实 TCP / Netty 管线中，`ChannelPromise` 失败通常意味着 `ClosedChannelException`、`IOException: Broken pipe / Connection reset` 或编码器异常（且 `Connection.doSendPacket` 挂载的 `FIRE_EXCEPTION_ON_FAILURE` 会触发 `Connection.exceptionCaught` 主动断连）；
   - 盲目重发会违背与后续 Forget/Respawn/方块包的相对顺序，还可能引发无限失败循环与双倍扣费；
   - 正确处理：结算 `FUTURE_FAILED`、释放 `inFlightChunkBytes`、递增失败统计；若连接仍在开启状态且连续异步失败超阈值，交由 `ForgeFallbackController` 判定是否触发单玩家安全断连（详见阶段 D）。
10. **如何防止旧 Generation 重新提交？**  
    三道防线：`enqueueChunk` 拒绝 `gen != currentGeneration` → `onDimensionSwitch` 立刻 `drainAllForClear()` 并 `currentGeneration++` → `prepareDispatch` 与 `ForgeChunkPacketFactory` 出队前再次校验 `task.generation == session.currentGeneration()`（`VERIFIED`）。
11. **如何防止同一任务重复发送？**  
    三道防线：Core 两阶段预留（`QUEUED -> RESERVED -> IN_FLIGHT`，每个 `dispatchToken` 在 `AsyncDispatchTracker` 中最多一次提交，不变量 I7/I10）+ `ForgeChunkTaskRegistry` 活跃坐标去重（同坐标新入队先退役旧 Token）+ `ACCEPTED` 后同步失败拦截（`NETTY-DEFECT-01` 修复，确保同步失败不会误提交，成功提交后必从队列移除）（`VERIFIED`）。
12. **如何避免区块卸载早于区块数据交付？**  
    - 情况 A：区块仍在 Core 队列未发，收到 `Forget(cx, cz)` → `onForgetChunk` 取消该排队 `dispatchToken`，区块包**永远不会被发送**；若该坐标之前从未向客户端发送过，可直接抵消不发 Forget；若曾发送过旧版本，放行 Forget 清理客户端旧块（**绝对不会出现先发 Forget 再发旧区块包**）。
    - 情况 B：区块已经进入 `SUBMITTED_IN_FLIGHT`（已在 Netty 写队列中），随后收到 `Forget(cx, cz)` → 区块包已在 Netty FIFO 出站管线前面，此时放行 `ClientboundForgetLevelChunkPacket` 进入同一 Netty Channel，TCP + Netty 严格 FIFO 保证**区块包必先于 Forget 到达客户端**，绝不倒置（`VERIFIED`）。

---

## 3. 稳定三元映射表（`Core dispatchToken ↔ Forge Chunk Task ↔ Minecraft Chunk Packet`）

```text
[Core: long dispatchToken (monotonic > 0)]
        │  1 : 1  (owned by ForgeChunkTaskRegistry on Server Thread)
        ▼
[Forge Adapter: ForgeChunkTask (sessionKey, dimId, cx, cz, gen, estBytes, state)]
        │  1 : 0..1  (constructed lazily ONLY at dispatch instant on Server Thread)
        ▼
[Transient Delivery: PreparedChunkPacket -> ClientboundLevelChunkWithLightPacket]
```

| 规则项 | 确定性语义 |
|---|---|
| **Token 创建时机** | `FairChunkScheduler.enqueueChunk()` 成功入队时分配严格递增 `long`（永不复用）。 |
| **Token 唯一性** | 全服生命周期全局唯一；单调递增计数器，不存在跨会话/跨重连/跨坐标复用的可能。 |
| **Token 失效时机** | 进入任意终态：`FUTURE_SUCCEEDED`、`FUTURE_FAILED`、`CANCELLED_FORGET`、`REPLACED`、`EXPIRED_GENERATION`、`ABORTED_DISCONNECT`、`ABORTED_SHUTDOWN`、`ABORTED_SYNC_FAULT`。进入终态后立即从 `ForgeChunkTaskRegistry` 活跃表删除。 |
| **同坐标替换规则** | 同一 `PlayerSessionKey` + 同一 `(cx, cz)` 已有排队 Token `T_old` 时，新入队生成 `T_new`：Core 原位替换并退还/更新 `totalEstimatedBytes`，`T_old` 标记 `REPLACED` 移出 Registry，`T_new` 排入最新位置（`FIFO-04` 已验证）。正在 `IN_FLIGHT` 的旧 Token 不被队列替换影响，继续按原 Token 结算。 |
| **Forget 处理** | 仅取消当前仍在队列中的 `T_queued`（不影响已 `IN_FLIGHT` 的更早 Token，也不污染未来重新进入视野生成的 `T_next`——`FIX-01 / FIX-08` 已验证）。 |
| **Generation 切换** | 跨维度或重生触发 `session.incrementGeneration()` → 销毁全部旧 `generation` 排队任务与 Registry 条目；旧 `IN_FLIGHT` 任务保持仅由 Core 结算在途字节（因客户端已收到 `ClientboundRespawnPacket` 清空旧缓存），新旧 `generation` 互不干扰。 |
| **重连处理** | 同 UUID 玩家断连重连生成新 `PlayerSessionKey(uuid, epoch + 1)`；旧 `epoch` 全部排队任务立即 `ABORTED_DISCONNECT`，旧连接晚到回调因 `epoch` 不匹配被 100% 忽略（`CORE-01 / NETTY-05` 已验证）。 |

---

## 4. `LevelChunk` 生命周期、数据快照与 `ByteBuf` 所有权分析（`VERIFIED` 47.4.29 字节码）

| 对象 | 创建线程 | 持有者 | 释放 / GC 责任 | 关键安全红线 |
|---|---|---|---|---|
| **`LevelChunk`** | Chunk Worker（生成）→ Server Thread（托管） | 原版 `ChunkHolder` / `ChunkMap` | 原版 `ChunkMap.processUnloads` 卸载 | **严禁跨线程访问；严禁在 `ForgeChunkTask` 或 Core 队列中持有强引用**（否则阻塞原版区块卸载造成严重内存泄漏）。 |
| **`ClientboundLevelChunkWithLightPacket`**（含 `byte[] buffer`、`CompoundTag heightmaps`、`List<BlockEntityInfo>`、`lightData`） | **Server Thread**（`ForgeChunkPacketFactory` 在出队瞬间调用原版构造器） | 瞬态交由 `Connection.send` → Netty Outbound 队列 | 纯 Java 堆对象，编码完成写出后由 JVM GC 自动回收（**零引用 `LevelChunk`、零堆外内存**） | 构造必须在 Server Thread 完成；构造完毕后可安全跨越至 Netty EventLoop 执行 `write(FriendlyByteBuf)`（原版 `Connection.sendPacket` 标准模式）。 |
| **瞬时包装 `Unpooled.wrappedBuffer(byte[])`**（`ClientboundLevelChunkPacketData.getWriteBuffer()`） | Server Thread（仅构造器内） | 构造器局部变量 | 仅包装 Java `byte[]`，无堆外引用计数泄漏风险 | 构造器返回即失效，不对外暴露。 |
| **出站网络 `ByteBuf`**（`PacketEncoder.encode` / `CompressionEncoder.encode` 分配的池化堆外 `ByteBuf`） | **Netty EventLoop** | Netty Outbound Pipeline | **完全由 Netty Pipeline 负责 `release()`**；Adapter 若走 `Connection.send(Packet<?>, PacketSendListener)`，**绝不手动 `alloc` 或 `release` 网络 `ByteBuf`**；仅在纯 `NettyChunkTransportAdapter` 测试层手动分配时必须保证异常分支 `if (buf.refCnt() > 0) buf.release()`（`NETTY-16` 已验证 `refCnt == 0`）。 | 禁止在 Server Thread 与 EventLoop 之间共享可变池化 `ByteBuf` 引用。 |
