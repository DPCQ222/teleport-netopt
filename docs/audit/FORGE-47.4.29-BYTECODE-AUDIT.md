# Teleport NetOpt — Forge 47.4.29 Read-Only Bytecode Audit

> **审计对象（真实目标制品）**：`forge-1.20.1-47.4.29_mapped_official_1.20.1.jar`  
> **制品 SHA-256**：`2F6A9099AE9A82B3B5C8F09EB03C7AE49F2AF3432A380E67D54D1A5BC9B98220`  
> **反汇编工具**：`javap -p -c`（Eclipse Temurin JDK `17.0.21.1+2`）  
> **对比基线**：已与旧版缓存 `forge-1.20.1-47.2.0_mapped_official_1.20.1.jar` 完成逐方法字节码差分；**绝不以 47.2.0 审计结果代替 47.4.29**。  
> **只读承诺**：未编写任何 2.0.0 生产 Mixin，未修改 `src/` 下 1.2.5-p4 生产代码，未接管原版区块发送管线。

---

## 1. 审计总览与状态标记表（`VERIFIED` / `NOT VERIFIED` / `CHANGED` / `RISK`）

| 核验项 | 目标类（Official Mapping） | 47.4.29 状态 | 相对 47.2.0 变化 | 关键发现与风险摘要 |
|---|---|---|---|---|
| **1. `ChunkMap`** | `net.minecraft.server.level.ChunkMap` | **`VERIFIED` / `CHANGED`** | 5 个非发送路径方法变化（`getChunkDebugData`, `getChunkRangeFuture`, `saveAllChunks` 及 2 个 lambda） | 区块发送核心 `updateChunkTracking`、`playerLoadedChunk`、`move` 与 `playerMap` 字段签名及字节码**完全稳定**。 |
| **2. `PlayerChunkSender`** | （不存在） | **`VERIFIED`（确认不存在）** | 不适用 | 在 `forge-1.20.1-47.4.29_mapped_official_1.20.1.jar` 中执行 `jar tf` 匹配 `PlayerChunkSender` 结果为 **0 条**。`PlayerChunkSender` 属于 Minecraft **1.20.2+** 新增类；1.20.1 全部区块下发由 `ChunkMap.updateChunkTracking -> playerLoadedChunk -> ServerPlayer.trackChunk` 直接驱动。 |
| **3. 玩家区块加载管理** | `ChunkMap` (`playerMap`, `updateChunkTracking`, `playerLoadedChunk`, `updatePlayerPos`) & `ServerPlayer` (`trackChunk`, `untrackChunk`) | **`VERIFIED`** | `ServerPlayer` 字节码 100% `IDENTICAL` | `trackChunk(ChunkPos, Packet<?>)` 与 `untrackChunk(ChunkPos)` 均直达 `ServerGamePacketListenerImpl.send(...)`；`playerLoadedChunk` 在 `trackChunk` 返回后立即同步发送实体追踪包。 |
| **4. 网络连接与发包** | `net.minecraft.network.Connection` & `ServerGamePacketListenerImpl` | **`VERIFIED` / `CHANGED` / `RISK`** | `Connection.sendPacket`（+3 字节偏移，`String.valueOf` 编码差异）与 `exceptionCaught`（+4 字节偏移）；`ServerGamePacketListenerImpl` 仅变更交互/载具到达校验，**`send()` 未变** | **高风险边界（RISK）**：`Connection.send` 在 `!isConnected()` 时**静默入内部 `queue` 而不抛异常、不触发 `PacketSendListener.onFailure()`**；未来 Adapter 必须先验 `isConnected() && channel().isActive()`。 |
| **5. Netty Channel 与背压** | `Connection.channel()`, `io.netty` `4.1.82.Final` | **`VERIFIED` / `RISK`** | 绑定版本确认为 **`4.1.82.Final`** | 原版 `Connection` **完全无背压检查**（不读 `isWritable()`，`tick()` 无条件 `channel.flush()`）；公开方法 `public io.netty.channel.Channel channel()` 可供 Adapter 使用公开 API，无需触碰 `unsafe().outboundBuffer()`。 |
| **6. 区块数据包发送与压缩** | `CompressionEncoder`, `CompressionDecoder`, `ServerLoginPacketListenerImpl.handleAcceptedLogin` | **`VERIFIED` / `RISK`** | `CompressionEncoder` / `CompressionDecoder` 100% `IDENTICAL`；`ServerLoginPacketListenerImpl` 仅 `getUserName()` 变化 | **高风险协议边界（RISK）**：登录阶段 `handleAcceptedLogin` 发送 `ClientboundLoginCompressionPacket(threshold)` 并通过 `PacketSendListener.thenRun(() -> connection.setupCompression(threshold, true))` 协商阈值；客户端 `CompressionDecoder.decode` 强校验 `uncompressedLen >= threshold` 且 `<= 8,388,608`，否则直接抛出 `DecoderException` 断线。**严禁单方面更改已协商阈值**。 |
| **7. 玩家断连生命周期** | `Connection.channelInactive`, `Connection.tick`, `Connection.handleDisconnection`, `ServerGamePacketListenerImpl.disconnect`, `ServerGamePacketListenerImpl.onDisconnect`, `ServerPlayer.disconnect` | **`VERIFIED` / `RISK`** | 均未变 | `channelInactive()` 在 **Netty EventLoop 线程** 触发并关闭 Channel，直到下一服务端主线程 `Connection.tick() -> handleDisconnection() -> onDisconnect()` 才清理玩家状态，存在跨线程窗口（RISK），需主线程单所有权收件箱 + `isConnected()` 前置校验双保险。 |
| **8. 维度切换生命周期** | `ServerPlayer.changeDimension(ServerLevel, ITeleporter)` | **`VERIFIED` / `RISK`** | `ServerPlayer` 100% `IDENTICAL` | **高风险时序边界（RISK）**：`ClientboundRespawnPacket` 在 `PlayerChangedDimensionEvent` 触发**之前**即已通过 `ServerGamePacketListenerImpl.send(...)` 下发；仅监听 Forge 事件会导致旧维度区块泄漏到 Respawn 之后。 |
| **9. 登录与重生生命周期** | `PlayerList.placeNewPlayer`, `PlayerList.respawn`, `ServerLoginPacketListenerImpl.handleAcceptedLogin` | **`VERIFIED` / `RISK`** | `PlayerList` 仅 `getPlayerStats` / `getPlayerAdvancements` 变化；`placeNewPlayer` 与 `respawn` 100% 未变 | `placeNewPlayer` 顺序：`ClientboundLoginPacket` → `sendPlayerPermissionLevel` → `sendLevelInfo` → `ServerLevel.addNewPlayer`（触发首波区块下发）→ `firePlayerLoggedIn`；`respawn` 顺序：`ClientboundRespawnPacket` → `sendLevelInfo` → `sendPlayerPermissionLevel` → `addRespawnedPlayer` → `firePlayerRespawnEvent`。`addNewPlayer`/`addRespawnedPlayer` 均早于对应 Forge 事件（RISK）。 |

---

## 2. 逐类真实 `47.4.29` 字节码细节（类名、字段、签名、调用链与线程归属）

### 2.1 `net.minecraft.server.level.ChunkMap`（`VERIFIED / CHANGED`）
- **关键字段**：`private final net.minecraft.server.level.PlayerMap playerMap;`（L69）
- **关键方法签名（47.4.29 实证）**：
  - `protected void updateChunkTracking(ServerPlayer, ChunkPos, MutableObject<ClientboundLevelChunkWithLightPacket>, boolean wasLoaded, boolean isLoaded)`（L1768）
  - `private void playerLoadedChunk(ServerPlayer, MutableObject<ClientboundLevelChunkWithLightPacket>, LevelChunk)`（由 `updateChunkTracking` bc 53 调用）
  - `public void move(ServerPlayer)` / `private SectionPos updatePlayerPos(ServerPlayer)`
- **调用链与线程归属**：全部在 **Minecraft 服务端主线程** 执行。`updateChunkTracking` 在 `isLoaded && !wasLoaded` 时调用 `playerLoadedChunk` → `player.trackChunk(chunkPos, packet)`，紧接着发送同区块内实体追踪包；在 `!isLoaded && wasLoaded` 时调用 `player.untrackChunk(chunkPos)` 并触发 `ForgeEventFactory.fireChunkUnWatch`。
- **47.2.0 → 47.4.29 差异核验**：仅 `getChunkDebugData`、`getChunkRangeFuture`、`saveAllChunks` 及 2 个调试 lambda 因 `javac` 字符串拼接指令（`String.valueOf` + `makeConcatWithConstants`）变化；上述区块追踪/发包核心方法字节码 **0 变化**。

### 2.2 `PlayerChunkSender`（`VERIFIED — 确认不存在于 MC 1.20.1 / Forge 47.4.29`）
- 实证命令：`jar tf forge-1.20.1-47.4.29_mapped_official_1.20.1.jar | Select-String "PlayerChunkSender"` → **0 匹配**。
- 工程结论：任何针对 `PlayerChunkSender` 的 Mixin 或适配假设在 MC 1.20.1 / Forge 47.4.29 下均不适用（该类为 MC 1.20.2 区块发送重构产物）；未来 2.0.0 Forge Adapter 必须面向 1.20.1 的 `ChunkMap` / `ServerPlayer.trackChunk` / `ServerGamePacketListenerImpl.send` 路径设计。

### 2.3 `net.minecraft.server.level.ServerPlayer`（`VERIFIED — IDENTICAL`）
- **关键字段**：`public net.minecraft.server.network.ServerGamePacketListenerImpl connection;`（L9）
- **关键方法签名（47.4.29 实证）**：
  - `public void trackChunk(ChunkPos, Packet<?>)`（L3985）→ 调用 `this.connection.send(packet)`
  - `public void untrackChunk(ChunkPos)`（L3993）→ `isAlive()` 时发送 `ClientboundForgetLevelChunkPacket`
  - `public Entity changeDimension(ServerLevel, ITeleporter)`（L1686）→ 先发 `ClientboundRespawnPacket`，后触发 `PlayerChangedDimensionEvent`
  - `public void teleportTo(double, double, double)`（L3162）、`public boolean teleportTo(ServerLevel, double, double, double, Set<RelativeMovement>, float, float)`（L3201）、`public void teleportTo(ServerLevel, double, double, double, float, float)`（L3770）
  - `public void disconnect()`（L2803）
- **线程归属**：全部在 **服务端主线程**。

### 2.4 `net.minecraft.server.players.PlayerList` & `ServerLoginPacketListenerImpl`（`VERIFIED / CHANGED / RISK`）
- **`ServerLoginPacketListenerImpl.handleAcceptedLogin()`（47.4.29 实证）**：
  - bc `67..107`：若 `server.getCompressionThreshold() >= 0`，向 `connection` 发送 `new ClientboundLoginCompressionPacket(threshold)` 并挂载 `PacketSendListener.thenRun(() -> connection.setupCompression(server.getCompressionThreshold(), true))`。
  - **RISK**：在 `ClientboundLoginCompressionPacket` 刷出完成前，严禁延迟 flush（否则后续登录成功包可能抢在 `setupCompression` 安装前以明文写出导致客户端断连）。
- **`PlayerList.placeNewPlayer(Connection, ServerPlayer)`（L126）**：
  - 实证指令序列：bc `342..442` 构造并发送 `ClientboundLoginPacket` → bc `628` `sendPlayerPermissionLevel` → bc `837` `sendLevelInfo` → bc `843` `ServerLevel.addNewPlayer(player)`（**此时即触发首波区块下发**）→ bc `1164` `ForgeEventFactory.firePlayerLoggedIn(player)`。
  - **RISK**：首波登录区块在 `PlayerLoggedInEvent` 之前已开始下发；未来 2.0.0 登录突发接管需在 `addNewPlayer` 之前/连接初始化时建立 `PlayerSessionKey` 与背压监听，不能只等 `PlayerLoggedInEvent`。
- **`PlayerList.respawn(ServerPlayer, boolean)`（L1042）**：
  - 实证指令序列：bc `467..542` 构造并发送 `ClientboundRespawnPacket` → bc `670` `sendLevelInfo` → bc `676` `sendPlayerPermissionLevel` → bc `683` `ServerLevel.addRespawnedPlayer(newPlayer)` → bc `733` `ForgeEventFactory.firePlayerRespawnEvent(newPlayer, keepEverything)`。
  - **RISK**：重生时新建了 `ServerPlayer` 实例但复用同一 `Connection`（同连接 TCP，新 `generation`）；若不在 `ClientboundRespawnPacket` 点重置队列并递增 `generation`，旧实体残留区块任务可能错发至重生后客户端。

### 2.5 `net.minecraft.server.network.ServerGamePacketListenerImpl`（`VERIFIED / CHANGED`）
- **关键字段**：`public final net.minecraft.network.Connection connection;`（L15），`private Vec3 awaitingPositionFromClient;`（L61）
- **关键方法签名**：`public void send(Packet<?>)`、`public void send(Packet<?>, PacketSendListener)`、`public void onDisconnect(Component)`、`public void disconnect(Component)`、`public void teleport(...)`
- **47.2.0 → 47.4.29 差异**：仅变更 `handleMoveVehicle`、`handleUseItemOn`、`handleInteract` 并新增 `private boolean testPlayerCanReach(BlockPos)`（Forge 交互距离补丁）；`send(...)`、`onDisconnect(...)`、`disconnect(...)` 与 `teleport(...)` 均 **0 变化**。

### 2.6 `net.minecraft.network.Connection`（`VERIFIED / CHANGED / RISK`）
- **关键方法与线程归属**：
  - `public void send(Packet<?>, PacketSendListener)`（L301）：服务端主线程或异步 Mod 线程调用；`isConnected() == true` 时调用 `flushQueue()` + `sendPacket(...)`；**`isConnected() == false` 时静默入 `this.queue`，不抛异常、不触发 `listener.onFailure()`（高风险 RISK）**。
  - `private void sendPacket(Packet<?>, PacketSendListener)`（L324）：`47.4.29` 相对 `47.2.0` 仅因 `String.valueOf` 多出 3 字节偏移（`bc 75`: `channel.eventLoop().inEventLoop()`；`bc 104`: `channel.eventLoop().execute(...)`）。**主线程发包必定经 `EventLoop.execute` 切换至 Netty EventLoop 线程执行 `doSendPacket`**。
  - `private void doSendPacket(...)`（L383）：在 **Netty EventLoop 线程** 执行 `channel.writeAndFlush(packet)` 并挂载 `GenericFutureListener` 回调 `PacketSendListener.onSuccess()` / `onFailure()`（**同样运行在 Netty EventLoop 线程**！这验证了 Core MPSC 无锁收件箱设计的绝对必要性）。
  - `public void channelInactive(ChannelHandlerContext)`（L132）：**Netty EventLoop 线程** 触发。
  - `public void tick()`（L462）→ `handleDisconnection()`：**服务端主线程** 触发，且每 Tick 无条件 `channel.flush()`，无 `isWritable()` 检查。
  - `public io.netty.channel.Channel channel()`：公开方法，可供 Adapter 安全读取 `isOpen()` / `isActive()` / `isWritable()` / `bytesBeforeUnwritable()` / `bytesBeforeWritable()`。

### 2.7 `CompressionEncoder` & `CompressionDecoder`（`VERIFIED — IDENTICAL / RISK`）
- **`CompressionEncoder`**：持有 `private final Deflater deflater = new Deflater()` 与 `private int threshold`；每次 `encode()` 在 Netty EventLoop 线程执行压缩并 `deflater.reset()`，**未覆写 `handlerRemoved()`**。
- **`CompressionDecoder`**：`validateDecompressed == true` 时强校验解压长度 `>= this.threshold` 且 `<= 8,388,608`（8 MiB），否则抛出 `DecoderException` 强制断连。
- **工程约束（RISK）**：严禁在线单方面修改已协商的 `threshold`；未来动态调级只能在同一 Netty EventLoop 线程的 `encode()` 内安全调用 `deflater.setLevel(level)`。

---

## 3. 待实机动态验证项（静态字节码无法单独闭合）

- **第三方 Mod 异步调用 `ServerGamePacketListenerImpl.send()`**：需在未来集成阶段通过运行时线程断言监测；
- **Krypton 等网络栈 Mod 替换 `CompressionEncoder` / Pipeline 顺序**：静态原版字节码不包含第三方 Mod 注入后的动态 Pipeline，需延续 `CompatCheck` 自动让出机制。
