# Teleport NetOpt v2.2.5 — Read-Only Forge / Minecraft 1.20.1 Network Bytecode Audit (P6)

> **审计性质**：严格只读字节码核验（**未编写任何生产 Mixin，未修改 `src/`，未接管原版区块发送管线**）  
> **字节码提取工具**：`javap -p -c`（JDK `21.0.12.1 LTS`）  
> **重要版本诚实声明（必须明确记录）**：
> - 本机 `.gradle/caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/` 实际缓存的官方映射制品为 **`forge-1.20.1-47.2.0_mapped_official_1.20.1.jar`**，**本机离线缓存中不存在 `47.4.29` 制品**。
> - 本文所有字节码偏移量（bc）与签名均直接取自本地 `1.20.1-47.2.0_mapped_official_1.20.1.jar` 的真实 `javap -p -c` 反汇编输出，**零猜测**。
> - Minecraft 1.20.1 原版网络核心类（`Connection`, `CompressionEncoder`, `CompressionDecoder`, `ServerGamePacketListenerImpl`）在 1.20.1 Forge 小版本间通常保持原版字节码，但对于 Forge 补丁涉及的方法（如 `ChunkMap.updateChunkTracking`、`ServerPlayer.changeDimension`）以及 `47.2.0 → 47.4.29` 之间可能新增的 Forge 补丁，**在后续启动任何 Mixin 开发前必须在真实 `forge-1.20.1-47.4.29` JAR 上执行一次 `javap` 差分复核**。

---

## 1. 原版区块发送与卸载调用路径（实证字节码）

### 1.1 区块发送路径（Chunk Load → Wire）
```text
ChunkMap.updateChunkTracking(ServerPlayer, ChunkPos, MutableObject<ClientboundLevelChunkWithLightPacket>, boolean wasLoaded, boolean isLoaded)
  │  [bc 11..56: isLoaded && !wasLoaded -> getVisibleChunkIfPresent -> getTickingChunk]
  ▼
ChunkMap.playerLoadedChunk(ServerPlayer, MutableObject<ClientboundLevelChunkWithLightPacket>, LevelChunk)
  │  [bc 0..28: 惰性构造 new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null)]
  │  [bc 31..43: player.trackChunk(chunk.getPos(), packet)]
  │  [bc 67..262: 紧随其后扫描 entityMap 发送实体追踪/拴绳/乘客包]
  ▼
ServerPlayer.trackChunk(ChunkPos, Packet<?>)
  │  [bc 0..8: this.connection.send(packet)]
  ▼
ServerGamePacketListenerImpl.send(Packet<?>)
  │  [bc 0..9: this.send(packet, null)]
  ▼
ServerGamePacketListenerImpl.send(Packet<?>, PacketSendListener)
  │  [bc 0..9: this.connection.send(packet, listener); 任何 Throwable 包装为 ReportedException 抛出]
  ▼
Connection.send(Packet<?>, PacketSendListener)
  │  [bc 0..17: isConnected() == true -> flushQueue() -> sendPacket(packet, listener)]
  │  [bc 20..38: isConnected() == false -> queue.add(new PacketHolder(packet, listener))]
  ▼
Connection.sendPacket(Packet<?>, PacketSendListener)
  │  [bc 72..126: 若 channel.eventLoop().inEventLoop() 则直接 doSendPacket；否则 channel.eventLoop().execute(() -> doSendPacket(...))]
  ▼
Connection.doSendPacket(Packet<?>, PacketSendListener, ConnectionProtocol, ConnectionProtocol)
     [bc 11..21: ChannelFuture f = this.channel.writeAndFlush(packet)]
     [bc 23..41: 若 listener != null，挂 GenericFutureListener -> onSuccess() / onFailure()]
     [bc 42..52: 挂 ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE]
```

### 1.2 区块卸载路径（Forget）
- `ChunkMap.updateChunkTracking`（bc `64..88`）：当 `!isLoaded && wasLoaded` 时，先调用 `player.untrackChunk(chunkPos)`，随后触发 `ForgeEventFactory.fireChunkUnWatch(player, chunkPos, level)`。
- `ServerPlayer.untrackChunk(ChunkPos)`（bc `0..29`）：仅在 `this.isAlive()` 为真时构造 `new ClientboundForgetLevelChunkPacket(pos.x, pos.z)` 并调用 `this.connection.send(packet)`。

### 1.3 架构边界启示
- **单一出口确认**：无论是 `trackChunk` 还是 `untrackChunk`，均经由 `ServerGamePacketListenerImpl.send(Packet, PacketSendListener)` 汇入 `Connection.send(...)`。
- **实体追踪与区块发送解耦确认**：`ChunkMap.playerLoadedChunk` 在 `trackChunk` 返回后立即下发实体包；因此 2.0.0 保持不延迟 `entity_track`（仅对 `ClientboundLevelChunkWithLightPacket` 限速与 `ClientboundForgetLevelChunkPacket` 抵消）不会破坏原版实体追踪路径。

---

## 2. 线程归属与 `ChannelFuture` 完成语义（关键发现）

| 操作 | 实际执行线程（字节码实证） | 字节码证据 |
|---|---|---|
| `ChunkMap.updateChunkTracking` / `playerLoadedChunk` / `ServerPlayer.trackChunk` / `ServerGamePacketListenerImpl.send` | **Minecraft 服务端主线程** | 在服务端 Tick 中直接调用 |
| `Connection.sendPacket`（自服务端主线程调用时） | 服务端主线程检查 `channel.eventLoop().inEventLoop()` 为 `false`，通过 `channel.eventLoop().execute(...)` **跨线程投递** | `Connection.sendPacket` bc `72..126` |
| `Connection.doSendPacket`（含 `channel.writeAndFlush`） | **Netty EventLoop 线程** | `Connection.lambda$sendPacket$8` -> `doSendPacket` bc `11..21` |
| `PacketSendListener.onSuccess()` / `PacketSendListener.onFailure()` | **Netty EventLoop 线程**（由 Netty `GenericFutureListener` 回调） | `Connection.doSendPacket` bc `27..41` & `lambda$doSendPacket$9` bc `0..52` |
| `Connection.channelInactive()` | **Netty EventLoop 线程**（调用 `disconnect("disconnect.endOfStream")`） | `Connection.channelInactive` bc `0..9` |
| `Connection.tick()` → `handleDisconnection()` → `ServerGamePacketListenerImpl.onDisconnect()` | **Minecraft 服务端主线程** | `Connection.tick` bc `27..45` & `handleDisconnection` bc `40..90` |

### 重大风险与未来适配边界（字节码新发现）
1. **与 Core 无锁 MPSC 收件箱 100% 契合**：未来 Forge Adapter 无需碰触 Netty 私有内部结构，只需在调用 `Connection.send(packet, customPacketSendListener)` 时传入自定义 `PacketSendListener`，在其 `onSuccess()` / `onFailure()`（Netty EventLoop 线程）中直接调用 `AsyncDispatchTracker.postFutureSuccess()` / `postFutureFailure()` 即可！
2. **必须防范 `Connection.send` 在断连时的静默入队陷阱**：
   - `Connection.send`（bc `0..39`）在 `!isConnected()` 时**不会抛异常，也不会触发 `PacketSendListener.onFailure()`**，而是静默把包放进 `Connection.queue`！
   - 若未来 Adapter 在未校验 `connection.isConnected()`（`channel != null && channel.isOpen()`）时提交区块，将导致 `IN_FLIGHT` token 永远等不到 `PacketSendListener` 回调。
   - **适配规范要求**：`ForgeDispatchTransport.isConnectionOpen()` 与 `dispatch()` 必须先检查 `connection.isConnected()` 且 `connection.channel().isActive()`，不满足时直接返回 `CHANNEL_CLOSED`。
3. **`PacketSendListener.onFailure()` 可返回回退包**：`Connection.lambda$doSendPacket$9`（bc `18..52`）在失败时调用 `listener.onFailure()`，若返回值非 `null` 会二次 `writeAndFlush`；我们的未来 Adapter 应始终返回 `null`（绝不盲目重发区块包，只向 Core 投递 `FUTURE_FAILED`）。

---

## 3. Netty Channel 生命周期、Pipeline 结构与原版背压现状

### 3.1 原版 Pipeline 顺序（`Connection.configureSerialization` bc `5..101`、`setEncryptionKey` bc `5..63`、`setupCompression` bc `4..249`）
- **Outbound（发包方向）**：`Connection` → `unbundler` (`PacketBundleUnpacker`) → `encoder` (`PacketEncoder`) → `compress` (`CompressionEncoder`, 登录后可选插入在 `encoder` 之前) → `prepender` (`Varint21LengthFieldPrepender`) → `encrypt` (`CipherEncoder`, 加密后插入在 `prepender` 之前) → Socket。
- **Inbound（收包方向）**：Socket → `decrypt` (`CipherDecoder`) → `splitter` (`Varint21FrameDecoder`) → `decompress` (`CompressionDecoder`, 插入在 `decoder` 之前) → `decoder` (`PacketDecoder`) → `bundler` (`PacketBundlePacker`) → `Connection`。

### 3.2 原版背压判断方式（实证结果）
- **原版 `Connection` 完全没有背压控制**：`Connection.sendPacket` 与 `doSendPacket` 全程未调用 `channel.isWritable()` 或 `bytesBeforeUnwritable()`，且 `Connection.tick()`（bc `45..61`）每 tick 无条件调用 `channel.flush()`。
- **公开访问路径已确认**：`Connection` 提供公开方法 `public io.netty.channel.Channel channel()`（`Connection.txt` L937），未来 Netty/Forge Adapter 可直接通过公开 API `ch.isWritable()`、`ch.bytesBeforeUnwritable()`、`ch.bytesBeforeWritable()` 观测背压，完全不需要访问 `channel.unsafe().outboundBuffer()`。

---

## 4. 玩家断连与维度切换状态变化（实证字节码）

### 4.1 断连路径
1. **主动踢人（`ServerGamePacketListenerImpl.disconnect`, bc `0..53`）**：发送 `ClientboundDisconnectPacket`（带 `thenRun(() -> connection.disconnect(reason))`）→ `connection.setReadOnly()` → `server.executeBlocking(connection::handleDisconnection)`。
2. **对端断开（`Connection.channelInactive`, bc `0..9`）**：Netty EventLoop 调用 `connection.disconnect("disconnect.endOfStream")` → `channel.close().awaitUninterruptibly()` → 下个服务端主线程 Tick `Connection.tick()` 调用 `handleDisconnection()` → `ServerGamePacketListenerImpl.onDisconnect()`（bc `80..101`: `player.disconnect()` → `PlayerList.remove(player)`）。
3. **适配边界**：在主线程 `onDisconnect` / `PlayerLoggedOutEvent` 触发 `FairChunkScheduler.onPlayerDisconnect(session)`，同时每次发送前由 `connection.isConnected()` 封堵 `channelInactive` 与主线程 `handleDisconnection` 之间的竞态窗口。

### 4.2 维度切换路径（`ServerPlayer.changeDimension`, bc `2..207`）
1. 触发 `ForgeHooks.onTravelToDimension(this, destDim)`（bc `5`）并置位 `this.isChangingDimension = true`（bc `15`）。
2. 从旧维度移除：`serverLevel().removePlayerImmediately(this, RemovalReason.CHANGED_DIMENSION)`（bc `68`）。
3. 立即经 `ServerGamePacketListenerImpl.send(...)` 发送 **`ClientboundRespawnPacket`**（bc `126..182`）与 `ClientboundChangeDifficultyPacket`（bc `186..207`）。
4. **重大适配发现**：`ClientboundRespawnPacket` 在 `PlayerChangedDimensionEvent` 触发**之前**就已经发出！未来 Forge Adapter 必须在观测到 `ClientboundRespawnPacket` 发送时（而不仅仅依赖 `PlayerChangedDimensionEvent`）立刻执行 `onDimensionSwitch(player)`（清空旧维度排队区块并递增 `currentGeneration++`），彻底消除旧维度区块在 `ClientboundRespawnPacket` 之后泄漏到线路上的窗口。

---

## 5. `CompressionEncoder` 与 `CompressionDecoder` 协议安全字节码实证

1. **客户端解码阈值强制校验（`CompressionDecoder.decode`, bc `48..104`）**：
   - 当 `validateDecompressed == true`（客户端默认启用）且压缩包的解压长度 `uncompressedLen < this.threshold` 时，**直接抛出 `DecoderException` 导致客户端断连**；解压长度 `> 8,388,608`（8 MiB）同样抛出 `DecoderException`。
   - **字节码直接印证了 v2.2 架构决策**：服务端绝不可单方面修改已协商的 `threshold`；仅可动态调节 `deflater` 压缩等级。
2. **`CompressionEncoder` 实现细节（bc `0..176`）**：
   - 持有 `private final byte[] encodeBuf = new byte[8192]`、`private final Deflater deflater = new Deflater()`、`private int threshold`。
   - 每次压缩包均在堆上分配 `new byte[readableBytes]`（bc `89..91`），压缩完毕调用 `deflater.reset()`（bc `173`）。
   - **未覆写 `handlerRemoved()`**：原版依赖 JDK `Deflater` `Cleaner` 回收本地 zlib 内存；若未来动态调级或替换编码逻辑，绝不可在每包重复 `new Deflater()`，且必须在 `encode()` 内（Netty EventLoop 单线程独占）调用 `deflater.setLevel(targetLevel)`（紧跟在 `reset()` 之后或设置脏标志时仅在等级变化时调用）。

---

## 6. P5 正式构建与 Java 17 兼容性核验状态

| 检查项 | 实测结果 | 证据与说明 |
|---|---|---|
| Core 零禁令依赖扫描 | **PASS** | `core/src/` 11 个 Java 文件 0 引用 `net.minecraft`, `net.minecraftforge`, `io.netty`, `it.unimi.dsi.fastutil`, `org.spongepowered`, `java.lang.reflect` |
| Core 打包产物（`jar tf`） | **PASS** | `teleport-netopt-core-2.0.0-core-prototype-v2.2.5.jar`（`47,262 bytes`），仅包含 `META-INF/` 与 `com/teleportnetopt/core/*.class`，0 意外依赖类 |
| Core 字节码目标版本（`javap -v`） | **PASS** | `FairChunkScheduler` 与 `AsyncDispatchTracker` 均为 **`major version: 61, minor version: 0`（标准 Java 17 classfile）** |
| 全量测试（单元测试 + 差分 + 公平 + Netty EmbeddedChannel） | **PASS** | 在 `JDK 21.0.12.1 (--release 17 -Xlint:all -Werror)` 下 0 警告全部通过 |
| **正式 JDK 17 环境运行与 Gradle 构建** | **BLOCKED / 未完成** | 本机仅预装 `JDK 21.0.12.1 LTS`（未安装 JDK 17），且本地缓存的 `Gradle 8.1.1` 在 JDK 21 下报 `Unsupported class file major version 65`。按要求如实标记为 **未完成（BLOCKED）**，不将 JDK 21 `--release 17` 冒充为正式 JDK 17 构建 |
| **`forge-1.20.1-47.4.29` 增量字节码复核** | **待复核（仅完成 47.2.0 实证）** | 本机离线缓存为 `47.2.0`，待在具备 `47.4.29` 制品的环境执行 `javap` 增量比对 |
