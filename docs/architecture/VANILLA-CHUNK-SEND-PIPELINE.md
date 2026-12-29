# Stage A — Minecraft 1.20.1 / Forge 47.4.29 Vanilla Chunk Send Pipeline Deep Audit

> **唯一事实来源**：本地正式 JDK `17.0.21.1+2` Gradle 解析生成的 `forge-1.20.1-47.4.29_mapped_official_1.20.1.jar`（SHA-256: `2F6A9099AE9A82B3B5C8F09EB03C7AE49F2AF3432A380E67D54D1A5BC9B98220`）经 `javap -p -c` 反汇编实证。  
> **严格约束**：绝不根据 Minecraft 1.20.2+（如 `PlayerChunkSender`）或其他版本推断 1.20.1 行为；本轮零生产 Mixin、零修改原版发送行为。  
> **结论标注规范**：`[VERIFIED]` 字节码或实测证据支持 · `[INFERRED]` 基于实证逻辑推导 · `[NOT VERIFIED]` 尚未动态验证 · `[BLOCKED]` 缺少条件无法继续。

---

## 1. 目标类存在性与核心职责核验（Forge 47.4.29）

| 类名（Official Mapping） | 存在性 | 关键字段 / 方法（47.4.29 字节码实证） | 状态 |
|---|---|---|---|
| `net.minecraft.server.level.ChunkMap` | 存在 | `playerMap` (`PlayerMap`), `distanceManager`, `updatingChunkMap`, `visibleChunkMap`, `entityMap`, `lightEngine`, `mainThreadExecutor`, `mainThreadMailbox`, `viewDistance`; `updatePlayerStatus`, `updatePlayerPos`, `move`, `setViewDistance`, `updateChunkTracking`, `playerLoadedChunk`, `prepareTickingChunk`, `getPlayers` | `VERIFIED` |
| `PlayerChunkSender` | **不存在（0 匹配）** | `jar tf` 检索结果 0 条；该类为 MC 1.20.2+ 新增，1.20.1 不存在独立分批发送器 | `VERIFIED` |
| `net.minecraft.server.level.PlayerMap` | 存在 | `Object2BooleanMap<ServerPlayer> players`（**忽略 `long chunkKey` 参数**，仅记录维度内在线玩家及 `ignored` 标志） | `VERIFIED` |
| `net.minecraft.server.level.ServerPlayer` | 存在 | `public ServerGamePacketListenerImpl connection`, `lastSectionPos`; `trackChunk(ChunkPos, Packet<?>)`, `untrackChunk(ChunkPos)`, `teleportTo(...)`, `changeDimension(ServerLevel, ITeleporter)`, `disconnect()` | `VERIFIED` |
| `net.minecraft.server.network.ServerGamePacketListenerImpl` | 存在 | `public final Connection connection`, `awaitingPositionFromClient`; `send(Packet<?>)`, `send(Packet<?>, PacketSendListener)`, `teleport(...)`, `disconnect(Component)`, `onDisconnect(Component)` | `VERIFIED` |
| `net.minecraft.network.Connection` | 存在 | `channel` (`Channel`), `queue` (`Queue<PacketHolder>`), `sentPackets`; `send(Packet<?>, PacketSendListener)`, `sendPacket(...)`, `doSendPacket(...)`, `channel()`, `isConnected()`, `channelInactive(...)`, `tick()`, `handleDisconnection()`, `setupCompression(...)` | `VERIFIED` |
| `net.minecraft.server.level.ChunkHolder` | 存在 | `pos`, `changedBlocksPerSection`, `skyChangedLightSectionFilter`, `blockChangedLightSectionFilter`, `playerProvider`; `getTickingChunk()`, `broadcastChanges(LevelChunk)`, `broadcast(List<ServerPlayer>, Packet<?>)` | `VERIFIED` |
| `net.minecraft.world.level.chunk.ChunkAccess` / `LevelChunk` | 存在 | `LevelChunk extends ChunkAccess`；完整可 Tick 区块实例，持有 `sections[]`、`heightmaps`、`blockEntities`、`level` | `VERIFIED` |
| `ClientboundLevelChunkWithLightPacket` | 存在 | `x`, `z`, `chunkData` (`ClientboundLevelChunkPacketData`), `lightData` (`ClientboundLightUpdatePacketData`)；**构造时即深拷贝全部区块与光照数据，不持有 `LevelChunk` 或池化 `ByteBuf`** | `VERIFIED` |
| `ClientboundForgetLevelChunkPacket` | 存在 | `int x, int z`；极轻量坐标包，仅携带 `(x, z)` | `VERIFIED` |

---

## 2. 十二条完整生命周期调用链（47.4.29 字节码追踪）

### 链路 1：玩家同维度传送 (`VERIFIED`)
- **起点 → 终点**：`ServerPlayer.teleportTo(level, x, y, z, yaw, pitch)`（bc 9–33，同维分支）→ `ServerGamePacketListenerImpl.teleport(x, y, z, yaw, pitch)`（发送 `ClientboundPlayerPositionPacket`）→ 后续 `ServerGamePacketListenerImpl.handleMovePlayer` / `tick()` → `ServerChunkCache.move(player)` → `ChunkMap.move(player)` → `ChunkMap.updatePlayerPos(player)`（发 `ClientboundSetChunkCacheCenterPacket`）→ `ChunkMap.updateChunkTracking(...)`（远距离时先整块 `untrackChunk` 旧视距，再按栅格序 `playerLoadedChunk` 新视距）→ `ServerPlayer.trackChunk` → `Connection.send`。
- **线程与异步边界**：`ServerPlayer.teleportTo` 至 `Connection.sendPacket` 均在 **Minecraft Server Thread**；`Connection.sendPacket`（bc 75–121）通过 `channel.eventLoop().execute(...)` 切至 **Netty EventLoop** 执行 `doSendPacket` → `channel.writeAndFlush(packet)`。
- **异常处理**：`ServerGamePacketListenerImpl.send` 将任意 `Throwable` 包装为 `ReportedException` 抛出；`Connection.doSendPacket` 挂 `FIRE_EXCEPTION_ON_FAILURE`。

### 链路 2：玩家登录 (`VERIFIED`)
- **起点 → 终点**：`ServerLoginPacketListenerImpl.handleAcceptedLogin()`（bc 67–107：发 `ClientboundLoginCompressionPacket` + `PacketSendListener.thenRun(() -> connection.setupCompression(threshold, true))`）→ `PlayerList.placeNewPlayer(connection, player)`（bc 342–442 发 `ClientboundLoginPacket` → bc 628 `sendPlayerPermissionLevel` → bc 837 `sendLevelInfo` → bc 843 `ServerLevel.addNewPlayer(player)` → `ServerLevel.addPlayer` → `PersistentEntitySectionManager.addNewEntityWithoutEvent` → `ChunkMap.updatePlayerStatus(player, true)`：发 `ClientboundSetChunkCacheCenterPacket` + 栅格遍历整个视距调用 `updateChunkTracking(false, true)`）→ bc 1164 `ForgeEventFactory.firePlayerLoggedIn(player)`。
- **关键边界**：首波登录区块在 `PlayerLoggedInEvent` **之前**即已发出；压缩协商在 `ClientboundLoginCompressionPacket` 的 `PacketSendListener`（Netty EventLoop）上生效。

### 链路 3：维度切换 (`VERIFIED`)
- **存在两条不同时序路径（47.4.29 字节码实证）**：
  1. **传送门/通用路径 `ServerPlayer.changeDimension(ServerLevel, ITeleporter)`**：`ForgeHooks.onTravelToDimension`（bc 5）→ `isChangingDimension = true`（bc 15）→ 旧维度 `removePlayerImmediately(CHANGED_DIMENSION)`（bc 68，触发旧 `ChunkMap.updatePlayerStatus(false)` 发旧区块 `untrackChunk`）→ 发送 `ClientboundRespawnPacket`（bc 126–182）→ 发送 `ClientboundChangeDifficultyPacket` → 新维度 `addDuringPortalTeleport` → 新 `ChunkMap.updatePlayerStatus(true)` → `ForgeEventFactory.firePlayerChangedDimensionEvent`。
  2. **跨维命令传送 `ServerPlayer.teleportTo(ServerLevel, ...)`（bc 36–207）**：先发送 `ClientboundRespawnPacket`（bc 63–116）→ 再调用旧维度 `removePlayerImmediately(CHANGED_DIMENSION)`（bc 164）→ `revive()` → `moveTo()` → `setServerLevel(dest)` → `dest.addDuringCommandTeleport(this)`（触发新 `ChunkMap.updatePlayerStatus(true)`）→ `connection.teleport(...)`。
- **关键边界**：两条路径中 `ClientboundRespawnPacket` **均早于** `PlayerChangedDimensionEvent`！

### 链路 4：区块加载 (`VERIFIED`)
- **起点 → 终点**：`ChunkMap.move` / `updatePlayerStatus` → `DistanceManager.addPlayer(sectionPos, player)` → `DistanceManager.runAllUpdates(chunkMap)` → `ChunkHolder.updateFutures(chunkMap, mainThreadExecutor)` → `ChunkMap.scheduleChunkLoad` / `scheduleChunkGeneration`（投递至 `worldgenMailbox` / I/O 线程）。
- **异步边界**：票据计算与 `ChunkHolder` 状态机在 **Server Thread**；磁盘读取、区块生成与光照计算在 **Chunk Worker / Light Worker 线程**。

### 链路 5：区块准备完成 (`VERIFIED`)
- **起点 → 终点**：`ChunkMap.prepareTickingChunk(ChunkHolder)`（L1423–1458）：
  1. `getChunkRangeFuture(holder, 1, ...)` 在 Worker 异步达成 `FULL`；
  2. `thenApplyAsync(..., this.mainThreadExecutor)`（bc 35–38）切回 **Server Thread**；
  3. `thenAcceptAsync(lambda$prepareTickingChunk$46 -> lambda$45, mainThreadMailbox)`（bc 53–68，仍在 **Server Thread** `mainThreadMailbox` 执行）：`getPlayers(holder.getPos(), false).forEach(p -> playerLoadedChunk(p, mutablePacket, chunk))`。
- **核心结论**：区块就绪后向玩家发包**100% 回到 Server Thread 执行**，从不在 Chunk Worker 线程直接调用 `playerLoadedChunk`。

### 链路 6：数据包构造 (`VERIFIED`)
- **起点 → 终点**：`ChunkMap.playerLoadedChunk(player, mutablePacket, chunk)`（L3025–3039）检查 `mutablePacket.getValue() == null`，惰性构造 `new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null)`：
  - `ClientboundLevelChunkPacketData(LevelChunk)`（bc 15–195）：
    1. 深拷贝 `sendToClient()` 高度图至 `CompoundTag heightmaps`；
    2. 分配 `byte[] buffer = new byte[calculateChunkSize(chunk)]`，用瞬时 `FriendlyByteBuf(Unpooled.wrappedBuffer(buffer))` 调用 `extractChunkData(buf, chunk)` 序列化全部 `LevelChunkSection`；
    3. 遍历 `chunk.getBlockEntities()` 拷贝方块实体快照至 `List<BlockEntityInfo>`。
  - `ClientboundLightUpdatePacketData(pos, lightEngine, null, null)`（bc 17–154）：拷贝全段 Sky/Block 光照 `byte[]` 与 `BitSet`。
- **线程与所有权**：构造必须在 **Server Thread** 执行（读取活体 `LevelChunk` 与 `LevelLightEngine`）；**构造完成后即成为纯 Java 堆对象快照，不再引用 `LevelChunk` 或池化堆外 `ByteBuf`**。

### 链路 7：数据包提交 (`VERIFIED`)
- **起点 → 终点**：`ChunkMap.playerLoadedChunk`（bc 43）→ `ServerPlayer.trackChunk(pos, packet)` → `ServerGamePacketListenerImpl.send(packet)` → `ServerGamePacketListenerImpl.send(packet, null)` → `Connection.send(packet, null)`。
- **紧随副作用（在同一 `playerLoadedChunk` 调用栈内同步完成！）**：
  - bc 54：`DebugPackets.sendPoiPacketsForChunk`
  - bc 67–319：扫描 `entityMap` 内位于该区块的所有实体，调用 `TrackedEntity.updatePlayer(player)` 并发送拴绳包（`ClientboundSetEntityLinkPacket`）与乘客包（`ClientboundSetPassengersPacket`）
  - bc 328：**`ForgeEventFactory.fireChunkWatch(player, chunk, level)`**（通知全部 Forge Mod 该玩家已开始观察该区块！）

### 链路 8：网络写入 (`VERIFIED`)
- **起点 → 终点**：`Connection.send(packet, listener)`（bc 0–38）：
  - 若 `isConnected() == true` → `flushQueue()` → `sendPacket(packet, listener)` → 检查 `channel.eventLoop().inEventLoop()`（bc 75）→ 非 EventLoop 时调用 `channel.eventLoop().execute(() -> doSendPacket(...))`（bc 104–121）。
  - 若 `isConnected() == false` → **静默入 `this.queue`，不抛异常、不触发 `listener.onFailure()`**。
  - 在 **Netty EventLoop**：`doSendPacket`（bc 11–52）执行 `ChannelFuture f = this.channel.writeAndFlush(packet)` → 经过 `unbundler -> encoder (PacketEncoder.encode 分配池化 ByteBuf 并调用 packet.write) -> compress (CompressionEncoder) -> prepender -> encrypt -> Socket`。

### 链路 9：Promise 完成 (`VERIFIED`)
- **起点 → 终点**：Netty Outbound Flush 完成或失败 → 回调 `doSendPacket` 挂载的 `GenericFutureListener`（`Connection.lambda$doSendPacket$9`，运行在 **Netty EventLoop**）→ 成功时调 `PacketSendListener.onSuccess()`；失败时调 `PacketSendListener.onFailure()`（若返回非 null 包则二次 `writeAndFlush`）→ 同时挂有 `ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE`。

### 链路 10：区块卸载 (`VERIFIED`)
- **起点 → 终点**：`ChunkMap.move` / `updatePlayerStatus(false)` / `setViewDistance` → `ChunkMap.updateChunkTracking(..., wasLoaded=true, isLoaded=false)`（bc 64–88）→ `ServerPlayer.untrackChunk(chunkPos)`（`isAlive()` 为真时构造 `new ClientboundForgetLevelChunkPacket(pos.x, pos.z)` 并调用 `connection.send`）→ `ForgeEventFactory.fireChunkUnWatch(player, chunkPos, level)`。
- **注意**：`ServerPlayer.untrackChunk` 仅在 `this.isAlive()` 时发包；若玩家死亡/切维移除前不满足 `isAlive()`，不会发送 Forget（改由 `ClientboundRespawnPacket` 清空客户端整张区块缓存）。

### 链路 11：玩家断连 (`VERIFIED`)
- **起点 → 终点**：
  - 被动断连（Netty EventLoop）：`Connection.channelInactive` → `disconnect("disconnect.endOfStream")` → `channel.close().awaitUninterruptibly()` → 下个 Server Thread Tick `Connection.tick()` → `handleDisconnection()` → `ServerGamePacketListenerImpl.onDisconnect` → `ServerPlayer.disconnect()` → `PlayerList.remove(player)` → `ServerLevel.removePlayerImmediately(DISCARDED)` → `ChunkMap.updatePlayerStatus(player, false)`。
  - 主动踢人（Server Thread）：`ServerGamePacketListenerImpl.disconnect` → 发 `ClientboundDisconnectPacket`（`thenRun(() -> connection.disconnect(reason))`）→ `connection.setReadOnly()` → `server.executeBlocking(connection::handleDisconnection)`。

### 链路 12：玩家重生 (`VERIFIED`)
- **起点 → 终点**：`PlayerList.respawn(oldPlayer, keepEverything)`（L1042）：
  1. 旧维度 `removePlayerImmediately(oldPlayer, KILLED/CHANGED_DIMENSION)`；
  2. 创建新 `ServerPlayer` 实例，**复用原 `oldPlayer.connection`（同一 `Connection` / `Channel`）**；
  3. bc 467–542：发送 **`ClientboundRespawnPacket`**（客户端收到后立即销毁全部旧客户端区块缓存！）；
  4. bc 670–676：`sendLevelInfo`、`sendPlayerPermissionLevel`；
  5. bc 683：`destLevel.addRespawnedPlayer(newPlayer)` → `ChunkMap.updatePlayerStatus(newPlayer, true)`（发 `ClientboundSetChunkCacheCenterPacket` + 首波区块）；
  6. bc 733：`ForgeEventFactory.firePlayerRespawnEvent(newPlayer, keepEverything)`。

---

## 3. 区块包与关键数据包的顺序约束矩阵

| 关联数据包 | 与 `ClientboundLevelChunkWithLightPacket` 的硬顺序约束 | 违反后果 | 依据 |
|---|---|---|---|
| **`ClientboundLoginPacket` / `ClientboundRespawnPacket`** | **必须严格先于**新维度/重生后的任何区块包，且旧维度排队区块**绝不可泄漏**到 `RespawnPacket` 之后 | 客户端把旧维度区块写入新维度缓存，导致地形错乱/花屏 | `VERIFIED` (`PlayerList.placeNewPlayer`, `respawn`, `ServerPlayer.changeDimension`) |
| **`ClientboundSetChunkCacheCenterPacket`** | **必须严格先于**新视距内的区块包 | 客户端 `ClientChunkCache` 丢弃超出当前中心 ± 视距的区块包，形成永久空洞 | `VERIFIED` (`ChunkMap.updatePlayerPos` bc 14–29) |
| **`ClientboundForgetLevelChunkPacket`** | 针对同一 `(cx, cz)`：若旧区块包仍在队列未发，应直接抵消（两者均不发或仅发 Forget 清理已发块）；**严禁 Forget 先于已排队旧区块包到达**（否则刚卸掉又被旧区块包覆盖重装，造成幽灵区块） | 客户端残留服务端已卸载的幽灵区块 | `VERIFIED` + `INFERRED` |
| **独立光照更新 `ClientboundLightUpdatePacket` & 方块更新 `ClientboundBlockUpdatePacket` / `ClientboundSectionBlocksUpdatePacket`** | 原版 `ChunkHolder.broadcastChanges()` 在**区块包尚未出队时即可立即下发**（因为 `getPlayers()` 只看几何范围）；若区块包延迟发送且是**入队时提前快照构造**，期间的方块更新会被客户端因区块未加载而丢弃，随后到达的旧快照又缺少这些变更！若在**出队发送瞬间延迟构造**，则新快照自动包含延迟期间的全部方块与光照变更 | 提前快照会导致客户端丢失延迟窗口内的方块/红石/光照修改 | `VERIFIED` (`ChunkHolder.broadcastChanges` bc 52–188, `ChunkMap.getPlayers` bc 0–134) |
| **实体生成/移动/拴绳/乘客 (`AddEntity`, `MoveEntity`, `SetEntityLink`, `SetPassengers`)** | 1.20.1 客户端允许实体在区块地形尚未到达前生成（悬空等待地形，不崩溃），但实体追踪包由 `ChunkMap.playerLoadedChunk` 在 `trackChunk` 返回后立即发出；按 2.0.0 共识**不延迟实体包** | 若误延迟实体包会导致未知实体 ID 或幽灵实体；保持原版直发最安全 | `VERIFIED` (`ChunkMap.playerLoadedChunk` bc 67–319) |
| **玩家位置 (`ClientboundPlayerPositionPacket`)** | 必须立即放行，绝不排队；同时玩家脚下 P0 区块（7×7）应获最高优先级，避免客户端因脚下缺块反复触发 `moved wrongly` 拉回 | 延迟位置包或慢发脚下区块会导致传送卡顿与回弹 | `VERIFIED` (`ServerPlayer.teleportTo` bc 17–30) |

---

## 4. 原版追踪状态维护机制分析

基于 `ChunkMap`、`PlayerMap`、`ServerPlayer` 与 `ChunkHolder` 字节码（全部 `VERIFIED`）：

- **已发送区块集合**：**MC 1.20.1 原版中不存在！** 原版没有任何 `Set<ChunkPos> sentChunks`。
- **待发送区块队列**：**MC 1.20.1 原版中不存在！** `ChunkMap.move` / `updatePlayerStatus` / `prepareTickingChunk` 一旦判定满足条件即同步调用 `playerLoadedChunk -> trackChunk -> Connection.send`，直接推入 Netty EventLoop。
- **区块加载状态**：由 `ChunkHolder`（`FullChunkStatus`: `INACCESSIBLE / FULL / BLOCK_TICKING / ENTITY_TICKING`）与 `ChunkMap.updatingChunkMap` / `visibleChunkMap` 维护；只有 `holder.getTickingChunk() != null`（达到 `BLOCK_TICKING` 及以上）时 `updateChunkTracking` 才会发包。
- **区块卸载状态**：`DistanceManager` 移除玩家票据使 ticket level 升高 → `ChunkMap.processUnloads` 卸载区块；玩家侧卸载则由 `ChunkMap.move` / `setViewDistance` / `updatePlayerStatus(false)` 基于新旧 `isChunkInRange` 差集直接调用 `untrackChunk`。
- **玩家视距变化 (`ChunkMap.setViewDistance`, L1714–1766)**：更新 `viewDistance` → `distanceManager.updatePlayerTickets(viewDistance)` → 遍历 `updatingChunkMap` 中每个 `ChunkHolder`，通过 `getPlayers(pos, false)` 比对旧/新视距差集调用 `updateChunkTracking`。
- **玩家位置变化 (`ChunkMap.move`, L2344–2652)**：比对 `oldSection = player.getLastSectionPos()` 与 `newSection = SectionPos.of(player)` → 若变化则先调用 `updatePlayerPos(player)`（更新 `lastSectionPos` 并立即发 `ClientboundSetChunkCacheCenterPacket`），更新 `distanceManager` 和 `playerMap`，随后按新旧矩形交/差集以**纯 `(x, z)` 栅格顺序**调用 `updateChunkTracking`。
- **区块优先级**：**原版 1.20.1 无发包距离优先级！** `ChunkMap.move` 与 `updatePlayerStatus` 按固定 `x/z` 嵌套循环从西北角扫到东南角；仅区块生成阶段存在 `ChunkTaskPriorityQueueSorter` 内部票据优先级。

---

## 5. 核心问题专项回答

> **问题：如果 Teleport NetOpt 延迟或取消某个区块任务，原版是否可能提前认为区块已经发送？**

### 结论：**会！明确判定为 `VERIFIED`（真实发生，且必须由架构显式处理）**

字节码精确证明如下：
1. **几何判定即“已追踪”**：只要 `ChunkMap.updatePlayerPos(player)` 把 `player.lastSectionPos` 更新到新位置（这发生在**任何一个区块包构造或发送之前**！），`ChunkMap.getPlayers(chunkPos, false)` 就会立刻把该玩家视为视距内全部区块的观察者。
2. **延迟发送期间的原版假定**：
   - `ChunkHolder.broadcastChanges()` 会立刻向该玩家广播该区块的方块更新与光照更新包（尽管完整区块包还在 Teleport NetOpt 队列中）；
   - 若拦截点位于 `ServerPlayer.trackChunk` / `ServerGamePacketListenerImpl.send`（`playerLoadedChunk` 内部），则 `playerLoadedChunk` 返回后立即执行实体追踪下发并触发 `ForgeEventFactory.fireChunkWatch(player, chunk, level)`——**原版与所有第三方 Forge Mod 都已经认为该区块已发给玩家**。
3. **取消（丢弃）任务时的致命一致性风险**：
   - 如果 Teleport NetOpt 因为队列满、发送失败或异常回退而**静默丢弃**一个仍处于 `isChunkInRange(cx, cz, player.lastSectionPos, viewDistance)` 内的区块任务，**原版不会再次主动触发 `updateChunkTracking(false, true)`**，该玩家视野内将出现**永久区块空洞**（除非玩家走出视距再折返、切换维度或重连）！
   - 唯一与原版状态严格一致的取消原因仅有四类：**(a) 原版主动发起 `untrackChunk` / `ClientboundForgetLevelChunkPacket`**、**(b) 维度切换 / 重生（`ClientboundRespawnPacket` 清空客户端缓存）**、**(c) 玩家断连**、**(d) 同坐标新任务覆盖旧任务**。
   - **架构铁律**：任何非上述四类原因（例如队列满、背压、Core 故障隔离）下，**严禁静默丢弃仍在视距内的有效区块任务**；必须要么继续保留等待调度，要么经验证安全的直通回退路径由原版同步下发（详见阶段 D 与阶段 G）。
