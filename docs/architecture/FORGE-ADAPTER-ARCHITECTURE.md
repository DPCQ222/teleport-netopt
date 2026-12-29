# Stage B — Forge Adapter Architecture & Interface Specification

> **架构定位**：Minecraft `1.20.1` / Forge `47.4.29` / Java `17` 纯服务端 2.0.0 适配层设计（客户端零安装、不修改协议、不依赖 1.20.2+ API）。  
> **严格隔离铁律**：禁止将 `ServerPlayer`、`ServerLevel`、`LevelChunk`、`ChunkHolder`、`Connection`、`Channel`、`FriendlyByteBuf` 传入 `com.teleportnetopt.core.*`；Core 仅接收纯 Java 原语与不可变值对象。  
> **阶段边界**：本轮仅定义独立模块 `forge-adapter/` 的纯接口契约、协调骨架与测试替身，**不编写生产 Mixin，不接入原版区块发送管线**。

---

## 1. 五层总体架构与数据所有权边界

```mermaid
flowchart TD
    MC["Minecraft 1.20.1 / Forge 47.4.29\n(ChunkMap, ServerPlayer, ServerLevel, Connection)"]
    FA["Forge Adapter (forge-adapter/)\n对象转换 / 会话与代号 / 包构造 / 原版状态桥 / 回退决策\n严格归属: Minecraft Server Thread"]
    CORE["Teleport NetOpt Core (core/)\nFairChunkScheduler (DRR) / PlayerChunkQueue (FIFO+距离) / AsyncDispatchTracker\n严格归属: Core 主线程 (= Server Thread) + 无锁 MPSC 收件箱"]
    NA["Netty Adapter (netty-adapter/ & ChunkDeliveryPort)\n公开 Channel API 背压观测 / 写入请求 / ChannelPromise 监听\n执行线程: 写入触发在 Server Thread，I/O 与回调在 Netty EventLoop"]
    NET["网络交付层\nConnection.send -> Netty Pipeline (encoder/compress/prepender/encrypt) -> OS TCP"]

    MC -->|"生命周期事件 / 区块就绪 / Forget (Server Thread)"| FA
    FA -->|"纯 Java 模型 (PlayerSessionKey, cx, cz, gen, estBytes)"| CORE
    CORE -->|"DispatchTransport.dispatch(PlayerState, ChunkTask)"| FA
    FA -->|"Opaque PreparedChunkPacket + SessionKey + dispatchToken"| NA
    NA -->|"writeAndFlush + ChannelFutureListener"| NET
    NET -.->|"EventLoop 异步回调: postFutureSuccess / Failure (MPSC Inbox)"| CORE
    FA -.->|"安全回退直通 (仅在证明安全路径允许)"| MC
```

### 各层绝对职责划分（`VERIFIED` — 由独立构建守卫任务静态强制）

| 层级 | 独占职责 | 禁止触碰的对象 / 行为 |
|---|---|---|
| **Forge Adapter (`forge-adapter/`)** | Forge 生命周期接入、UUID+Epoch 会话转换、区块任务创建/取消、`generation` 递增、延迟/按需构造 Minecraft 区块包、Server Thread 边界断言、原版状态同步、安全回退控制 | 禁止修改 DRR/Tier-2 算法；禁止在 Netty EventLoop 访问 `ServerLevel`/`LevelChunk`/`ServerPlayer`；禁止将 Minecraft 对象传给 Core |
| **Core (`core/`)** | DRR 公平调度、P0/P1/P2 双维预算、FIFO/距离队列管理、两阶段预留账本、Token 终态机、无锁 MPSC 异步收件箱 | 零 `net.minecraft`、零 `net.minecraftforge`、零 `io.netty`、零 `fastutil`、零 `org.spongepowered`、零 `java.lang.reflect`（`VERIFIED`） |
| **Netty Adapter (`netty-adapter/`)** | 公开 `Channel` API（`isOpen/isActive/isWritable/bytesBeforeUnwritable/bytesBeforeWritable`）、写入提交与同步失败检测、将 `ChannelPromise` 结果转为纯 Java 事件投递 Core 收件箱 | 禁止访问 `channel.unsafe().outboundBuffer()`；禁止在 EventLoop 回调中直接修改 Core 可变字段或调用 Minecraft API；禁止将 `ACCEPTED` 或 `Promise 成功` 宣称为客户端收到 |

---

## 2. `forge-adapter/` 模块目录结构

完全遵循任务书建议分包，无需额外冗余抽象层（`VERIFIED` — 已在阶段 F 原型中以真实 JDK 17 + Gradle 8.1.1 编译验证）：

```text
forge-adapter/
├── build.gradle                              # 依赖 core (includeBuild)，内置零 Mixin/零原版入侵检查与测试任务
├── settings.gradle
└── src/
    ├── main/java/com/teleportnetopt/forge/
    │   ├── bootstrap/                        # ForgeAdapterBootstrap（组装与初始化失败安全降级入口）
    │   ├── bridge/                           # ForgeLifecycleBridge, VanillaStateBridge, ForgeThreadExecutor
    │   ├── chunk/                            # ForgeChunkSource, ForgeChunkTask, ForgeChunkTaskFactory,
    │   │                                     # ForgeChunkPacketFactory, PreparedChunkPacket
    │   ├── lifecycle/                        # ForgeChunkLifecycleState, ForgeChunkTaskRegistry（Token<->Task 双向映射）
    │   ├── network/                          # ForgeDispatchCoordinator, ForgeFallbackController, ChunkDeliveryPort, DeliveryResult
    │   ├── player/                           # ForgePlayerSession, ForgePlayerSessionRegistry
    │   └── diagnostics/                      # ForgeAdapterDiagnostics（纯 Java 不可变诊断快照）
    └── test/java/com/teleportnetopt/forge/
        ├── fakes/                            # FakeForgeChunkSource, FakePlayerSession, FakePacketFactory,
        │                                     # FakeVanillaStateBridge, FakeForgeThreadExecutor, FakeChunkDeliveryPort
        ├── ForgeBridgeContractTest.java      # FORGE-BRIDGE-01 .. 10
        ├── ForgeLifecycleIntegrationTest.java# FORGE-LIFECYCLE-01 .. 10
        ├── ForgeThreadBoundaryTest.java      # FORGE-THREAD-01 .. 08
        ├── ForgeFallbackSafetyTest.java      # FORGE-FALLBACK-01 .. 08
        └── ForgeAdapterTestRunner.java
```

- **设计理由**：阶段 F 原型阶段 `forge-adapter/` 不引入 `ForgeGradle` 与 `net.minecraft.*` 直接依赖，而是以纯 Java 17 接口边界 + 不可变值对象定义全部 9 个适配契约；未来经人工审查批准进入真实 Forge 接入阶段时，仅需在同一包体系下新增薄实现类（如 `Mc1201ForgeChunkSource`、`Mc1201PacketFactory`）即可零侵入对接真实 `ServerLevel`/`ServerPlayer`/`Connection`，无需改动接口或 Core。

---

## 3. 九大核心接口契约规范

> 通用前提：以下所有涉及 Minecraft 世界/玩家/区块状态的接口均强制要求运行在 **Minecraft Server Thread**（通过 `ForgeThreadExecutor.assertServerThread()` 守卫），仅 `ChunkDeliveryPort` 的 `ChannelPromise` 回调允许由 **Netty EventLoop** 经 `AsyncDispatchTracker.postFuture*()` 异步回传。

### 3.1 `ForgeChunkSource`（`chunk/`）
- **职责**：按需查询指定维度与区块坐标是否仍处于可发送状态（对应原版 `ChunkMap.getVisibleChunkIfPresent(pos) -> getTickingChunk()`），并估算序列化字节大小。
- **输入**：`String dimensionId, int chunkX, int chunkZ`（纯 Java 坐标，不暴露 `ServerLevel`/`ChunkHolder`）。
- **输出**：`ChunkSnapshotAvailability`（`READY` + `estimatedPayloadBytes` / `NOT_LOADED` / `UNLOADING` / `DIMENSION_CLOSED`）。
- **线程要求**：**仅限 Minecraft Server Thread**；禁止跨线程调用。
- **数据所有权**：只读借用原版 `ChunkMap`/`LevelChunk` 元数据，**不保留 `LevelChunk` 引用**。
- **生命周期**：与 `MinecraftServer` 同寿命，关服后标记不可用。
- **失败语义**：维度关闭或区块已卸载返回 `NOT_LOADED`/`DIMENSION_CLOSED`（绝不抛空指针）；底层异常包装为受检故障交由 `ForgeFallbackController`。
- **允许异步调用**：**否（禁止）**。

### 3.2 `ForgePlayerSession`（`player/`）
- **职责**：封装单个玩家连接的纯 Java 会话视图，桥接 `(playerUUID, connectionEpoch)` 与当前位置/维度/代号/连接状态。
- **输入 / 输出**：提供 `PlayerSessionKey sessionKey()`, `String playerName()`, `String dimensionId()`, `int chunkX()`, `int chunkZ()`, `int viewDistance()`, `int currentGeneration()`, `boolean isConnectionOpen()`, `boolean isAlive()`, `boolean isChangingDimension()`，以及 `int incrementGeneration(String reason)`。
- **线程要求**：可变字段读写**仅限 Server Thread**；`sessionKey()` 为不可变值对象，可供 EventLoop 回调捕获。
- **数据所有权**：由 `ForgePlayerSessionRegistry` 独占创建与销毁；每次 TCP 新连接严格递增 `connectionEpoch`；绝不向 Core 暴露 `ServerPlayer` 或 `Connection`。
- **生命周期**：连接接入（早于 `addNewPlayer`）创建 → 断连/停服时销毁；重连必建新实例与新 `connectionEpoch`。
- **失败语义**：已关闭会话的任何写入/入队尝试返回 `SESSION_CLOSED`。
- **允许异步调用**：仅不可变 `sessionKey()` 可在 EventLoop 读；所有状态访问**禁止异步调用**。

### 3.3 `ForgeChunkTaskFactory`（`chunk/`）
- **职责**：在 Server Thread 上将原版区块追踪请求转换为适配器侧任务对象 `ForgeChunkTask`（承载 `PlayerSessionKey`, `dimensionId`, `cx`, `cz`, `generation`, `estimatedPayloadBytes`, `createdAtTick`），并在 Core 分配 `dispatchToken` 后绑定双向映射。
- **输入**：`ForgePlayerSession session, int cx, int cz, long estimatedPayloadBytes, long currentTick`。
- **输出**：`ForgeChunkTask`（纯 Java 不可变元数据，**不持有 `LevelChunk` 或 `Packet<?>`**）。
- **线程要求**：**仅限 Server Thread**。
- **数据所有权**：创建后所有权移交 `ForgeChunkTaskRegistry`。
- **生命周期**：任务入队前创建 → 到达任意终态（`FUTURE_SUCCEEDED` / `FUTURE_FAILED` / `CANCELLED_FORGET` / `EXPIRED_GENERATION` / `REPLACED` / `ABORTED_DISCONNECT` / `FALLBACK_BYPASSED`）后从活跃映射移除。
- **失败语义**：参数非法（`estimatedPayloadBytes <= 0` 或会话已关闭或 `generation` 不匹配）拒绝创建并记录诊断计数。
- **允许异步调用**：**否（禁止）**。

### 3.4 `ForgeChunkPacketFactory`（`chunk/`）
- **职责**：在**实际出队提交瞬间**（Server Thread）构造真实 Minecraft 区块数据包（封装为不透明 `PreparedChunkPacket`，包含 `dispatchToken`, `cx`, `cz`, `generation`, `actualPayloadBytes`, 以及底层对 `ClientboundLevelChunkWithLightPacket` 的不透明引用）。
- **输入**：`ForgePlayerSession session, ForgeChunkTask task`。
- **输出**：`PacketBuildResult`（`OK(PreparedChunkPacket)` / `CHUNK_UNAVAILABLE` / `STALE_GENERATION` / `BUILD_FAILED(Throwable)`）。
- **线程要求**：**严格仅限 Server Thread**（因为 `ClientboundLevelChunkWithLightPacket.<init>` 必须读取活体 `LevelChunk` 与 `LevelLightEngine`）。
- **数据所有权**：返回的不透明 `PreparedChunkPacket` 仅持有深拷贝堆快照（47.4.29 字节码 `VERIFIED`：无 `LevelChunk` 引用、无池化 `ByteBuf`），所有权一次性移交 `ChunkDeliveryPort`，发送提交后立即清除适配器侧引用以利 GC。
- **生命周期**：仅在 `prepare -> dispatch` 瞬态存活，绝不在 Core 队列中长期驻留。
- **失败语义**：区块已卸载返回 `CHUNK_UNAVAILABLE`（取消任务不发空包）；构造异常返回 `BUILD_FAILED` 交由 `ForgeFallbackController`。
- **允许异步调用**：**否（禁止）**。

### 3.5 `ForgeLifecycleBridge`（`bridge/`）
- **职责**：统一承接 Forge / Minecraft 12 类生命周期事件并转化为确定性的 Adapter + Core 状态转移（登录、同维传送、跨维切换、重生、视距变更、区块进入/离开视距、区块就绪、Forget、断连、服务端 Tick、停服）。
- **输入**：标准化生命周期信号（`onPlayerJoin`, `onChunkWatchRequested`, `onChunkForgetRequested`, `onDimensionSwitchOrRespawn`, `onPlayerPositionUpdated`, `onPlayerDisconnect`, `onServerTick`, `onServerStopping`）。
- **输出**：结构化受理结果（`BridgeActionResult`: `ENQUEUED(token)`, `CANCELLED(token)`, `BYPASSED_VANILLA`, `IGNORED_STALE`, `REJECTED_CLOSED`, `FALLBACK_REQUIRED`）。
- **线程要求**：**仅限 Server Thread**；入口首行执行 `executor.assertServerThread()`。
- **数据所有权**：协调 `ForgePlayerSessionRegistry`、`ForgeChunkTaskRegistry` 与 `ForgeDispatchCoordinator`，不直接操作 Netty `Channel`。
- **生命周期**：随 `ForgeAdapterBootstrap` 启动/停服。
- **失败语义**：任何未预期异常由 `ForgeFallbackController` 捕获并记录；严禁吞掉线程违例。
- **允许异步调用**：**否（禁止）**。

### 3.6 `VanillaStateBridge`（`bridge/`）
- **职责**：隔离适配器对原版几何/追踪状态的只读查询与有限通知边界，显式跟踪“原版认为在视距内 (`vanillaWatching`)”与“本适配器已确认提交 (`adapterCommitted`)”之间的差异，防止静默制造区块空洞。
- **输入 / 输出**：
  - `boolean isChunkInVanillaViewRange(ForgePlayerSession session, int cx, int cz)`（对应原版 `ChunkMap.isChunkInRange`）；
  - `boolean isChunkLoadedAndTicking(String dimensionId, int cx, int cz)`；
  - `void recordAdapterQueued(PlayerSessionKey, int cx, int cz, long token)` / `recordAdapterCommitted(...)` / `recordAdapterSettled(...)` / `recordVanillaForgetObserved(...)`；
  - `boolean passThroughVanillaChunk(ForgePlayerSession session, int cx, int cz, String reason)`（仅在经证明安全的直通回退点使用，如 `ENQUEUE_REJECTED_BEFORE_CAPTURE`）；
  - `boolean passThroughVanillaForget(ForgePlayerSession session, int cx, int cz)`（当该坐标**已经提交网络**而不再处于队列中时，必须放行 `ClientboundForgetLevelChunkPacket` 至原版发送）。
- **线程要求**：**仅限 Server Thread**。
- **数据所有权**：仅持有纯 Java 坐标集合与状态枚举，不修改原版 `ChunkMap.playerMap` 或 `ServerPlayer.lastSectionPos`。
- **生命周期**：随会话创建/维度切换/断连/停服清理。
- **失败语义**：原版直通失败（如连接已关）返回 `false`，不重试。
- **允许异步调用**：**否（禁止）**。

### 3.7 `ForgeThreadExecutor`（`bridge/`）
- **职责**：显式封装 Minecraft Server Thread 身份校验与跨线程投递边界（对应原版 `MinecraftServer.isSameThread()` / `MinecraftServer.execute(Runnable)`）。
- **输入 / 输出**：`boolean isServerThread()`, `void assertServerThread(String operation)`, `boolean executeOnServerThread(Runnable task)`（停服后返回 `false` 拒绝入队）。
- **线程要求**：`isServerThread()` 与 `executeOnServerThread()` **允许任意线程调用**；`assertServerThread()` 在非主线程立即抛出 `IllegalStateException`。
- **数据所有权**：仅维护线程引用与停服关闭标志。
- **生命周期**：服务端启动绑定主线程，停服时关闭投递入口。
- **失败语义**：非主线程调用主线程 API 立即 fail-fast 抛 `IllegalStateException`，绝不静默跨线程执行。
- **允许异步调用**：**是**（仅 `isServerThread` 与 `executeOnServerThread`）。

### 3.8 `ForgeDispatchCoordinator`（`network/`）
- **职责**：核心粘合层——实现 Core 的 `FairChunkScheduler.DispatchTransport`，在 Core 选定待发 `ChunkTask` 时，在 **Server Thread** 上完成：
  1. 校验会话存活、未切换维度、`generation` 匹配、区块仍处于原版视距且已就绪；
  2. 通过 `ForgeChunkPacketFactory` 按需构造 `PreparedChunkPacket`；
  3. 校验 `ChunkDeliveryPort` 连接打开且可写（背压检查）；
  4. 移交 `ChunkDeliveryPort.deliver(sessionKey, token, packet, completionCallback)`；
  5. 仅在 `DeliveryResult == ACCEPTED` 时返回 `DispatchOutcome.ACCEPTED` 让 Core 完成账本提交；
  6. `completionCallback`（运行在 **Netty EventLoop**）**唯一允许的操作**是调用 `AsyncDispatchTracker.postFutureSuccess/Failure(sessionKey, token)`，绝不触碰任何 Forge/Minecraft 对象！
- **输入 / 输出**：协调 `FairChunkScheduler.drainTickNoSnapshot(...)` 与 `ForgeChunkTaskRegistry`。
- **线程要求**：所有调度与提交方法**严格仅限 Server Thread**；异步结果回调仅向 Core MPSC 收件箱投递。
- **数据所有权**：持有 `FairChunkScheduler`、`ForgeChunkTaskRegistry` 与 `ForgeFallbackController` 引用。
- **生命周期**：随 `ForgeAdapterBootstrap` 启动，停服时按线性化顺序关闭异步回调 → 排空 Core 收件箱 → 清理全部会话与任务映射。
- **失败语义**：见 `FALLBACK-AND-FAILURE-MODEL.md`。
- **允许异步调用**：**否**（除内部传递给 `ChunkDeliveryPort` 的无状态 EventLoop 回调 lambda 仅调用 `tracker.postFuture*`）。

### 3.9 `ForgeFallbackController`（`network/`）
- **职责**：统一管理 9 类异常场景下的健康状态机（`ACTIVE` / `DEGRADED_BYPASS_NEW` / `DISABLED_PASSTHROUGH` / `FAIL_STOP_DISCONNECT`），严格执行**“已证明安全才允许自动回退，未证明安全路径标记 `BLOCKED` 拒绝静默回退”**原则。
- **输入**：`FallbackTrigger`（初始化失败、调度异常、Netty 不可用、Channel 关闭、Promise 失败、Token 不一致、跨线程违例、队列满）+ 受影响会话/任务上下文。
- **输出**：`FallbackDecision`（`BYPASS_TO_VANILLA`, `PAUSE_BACKPRESSURE`, `CLEANUP_SESSION`, `DISCONNECT_SESSION`, `GLOBAL_PASSTHROUGH_NEW_ONLY`, `BLOCKED_UNSAFE_FALLBACK`）。
- **线程要求**：状态迁移**仅限 Server Thread**；只读模式查询允许跨线程读取 `volatile` 枚举。
- **数据所有权**：独占故障计数与降级状态。
- **生命周期**：贯穿服务端全周期，支持受控恢复（仅在零悬空 Token 时允许重置）。
- **失败语义**：无法保证“不重复发包且不造空洞”的场景必须返回 `BLOCKED_UNSAFE_FALLBACK` 或升级为单玩家 `DISCONNECT_SESSION`（详见阶段 D）。
- **允许异步调用**：仅只读状态查询允许异步；决策与状态变更**禁止异步调用**。

---

## 4. 现有 Core 与 Netty Adapter 的接口差距分析（`VERIFIED`）

对当前仓库 `core/` 与 `netty-adapter/` 源码逐行审阅，识别出 **4 项明确接口差距**（本轮严格不修改 `core/src/main/`，记录为未来生产接入前必须闭合的变更单）：

| 编号 | 现有实现位置 | 实际差距 | 架构影响与最小闭合方案 |
|---|---|---|---|
| **GAP-01** | [NettyChunkTransportAdapter.java](../../netty-adapter/src/main/java/com/teleportnetopt/netty/NettyChunkTransportAdapter.java#L89-L93) | `dispatch()` 直接分配 `Unpooled.buffer(payloadLen).writeZero(payloadLen)` 写入 `Channel`，**无法承载真实 Minecraft `Packet<?>` 走原版 `Connection.send(packet, PacketSendListener)` 编码/压缩/加密管线**。 | 在 `forge-adapter` 层引入 `ChunkDeliveryPort` 接口：生产接入时由 `Mc1201ConnectionDeliveryPort` 先校验 `connection.isConnected() && ch.isActive() && ch.isWritable()`，再调用 `connection.send(packet, customPacketSendListener)`，由 `PacketSendListener.onSuccess/onFailure` 投递 Core MPSC 收件箱。`NettyChunkTransportAdapter` 保留用于纯 Netty `EmbeddedChannel` 契约验证。 |
| **GAP-02** | [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java#L152-L167) | 当队列达到 `maxQueued` 时 `enqueueChunk` 返回 `-1L` 静默拒收；结合阶段 A 字节码结论，**若 Forge Adapter 吞掉被拒收的视距内区块，原版不会重发，导致永久区块空洞**。 | 在 `ForgeLifecycleBridge.onChunkWatchRequested` 捕获 `token <= 0`（且原因为队列满而非 stale/closed）时，由 `ForgeFallbackController` 显式判定 `BYPASS_TO_VANILLA`（通过 `VanillaStateBridge.passThroughVanillaChunk` 在入队拦截点前同步放行给原版），绝不静默丢失。 |
| **GAP-03** | [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java#L604-L614) | 发生 `SYNC_WRITE_EXCEPTION` 时 Core 清空该玩家整个队列并置 `p.isolated = true`（`failedDrops += dropped.size()`）；若仅隔离而不断开或恢复该玩家，原版仍认为这些区块在视距内，形成大面积空洞。 | `ForgeDispatchCoordinator` 实现 `DispatchTransport.onFailureIsolation(p, reason)` 回调，交由 `ForgeFallbackController` 对不可恢复的写异常/提交故障执行单玩家 `DISCONNECT_SESSION`（由原版安全断连并在重连时完整重建状态），严禁让玩家带着大面积空洞继续留在服内。 |
| **GAP-04** | [FairChunkScheduler.java](../../core/src/main/java/com/teleportnetopt/core/FairChunkScheduler.java#L529-L534) | `attemptDispatch()` 在 `prepareDispatch` 阶段发现 `STALE_GENERATION` 会自行 `pollExactTail` 并 `markSkippedStale`，但未回调外部 `ForgeChunkTaskRegistry` 清理任务映射。 | `ForgeDispatchCoordinator` 在每 Tick `drainTick` 后对账或通过 `onDimensionSwitch` 提前清空旧 `generation` 任务映射；若发现 `tracker.stateOf(token)` 已进入终态，立即从 `ForgeChunkTaskRegistry` 回收，保证零映射泄漏（已在阶段 F 原型与 `FORGE-LIFECYCLE-05` 验证）。 |
