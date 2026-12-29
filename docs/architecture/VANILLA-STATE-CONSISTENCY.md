# Stage D (Part 1) — Vanilla State Consistency Model

> **核心目标**：精确建模 Minecraft `1.20.1` / Forge `47.4.29` 原版状态、Teleport NetOpt Core 状态、Netty Promise 状态与客户端真实状态之间的映射关系与不可违背一致性不变量。  
> **实证基础**：阶段 A [VANILLA-CHUNK-SEND-PIPELINE.md](VANILLA-CHUNK-SEND-PIPELINE.md) 字节码事实（原版 1.20.1 **无已发送集合、无待发队列**，仅凭 `lastSectionPos` 与 `viewDistance` 几何判定）。

---

## 1. 七阶段交付语义严格分级表（禁止任何跨级混同）

| 级次 | 阶段名称 | 权威状态源 | 服务端可见性 | 是否可标记为“已送达客户端”？ | 状态标注 |
|---:|---|---|---|---|---|
| **L1** | **Core 接受任务 (`ENQUEUED`)** | `FairChunkScheduler` + `ForgeChunkTaskRegistry` | Server Thread 同步可见 | **否**（未扣 DRR 预算、未构造包、未触碰网络） | `VERIFIED` |
| **L2** | **Core 提交任务 (`COMMITTED / IN_FLIGHT`)** | `TickBudgetLedger` 已扣费、`PlayerChunkQueue` 已移除、`AsyncDispatchTracker` 置 `IN_FLIGHT` | Server Thread 同步可见 | **否**（仅代表调度器已提交配额） | `VERIFIED` |
| **L3** | **Netty 接受写入 (`NETTY_ACCEPTED`)** | `Channel.write/writeAndFlush` 返回未同步失败的 `ChannelFuture` | Server Thread（调用返回）/ EventLoop（执行） | **否**（包仍在 Netty Outbound Buffer / Pipeline 队列中） | `VERIFIED` |
| **L4** | **Promise 成功 (`PROMISE_SUCCEEDED`)** | `ChannelFutureListener` 收到 `isSuccess()==true` → MPSC 收件箱 → Server Thread 结算 | 异步回传，1 Tick 内在 Server Thread 可见 | **否**（仅表示 OS 内核发送缓冲接受了字节，不代表对端收到） | `VERIFIED` |
| **L5** | **TCP 数据发送（OS 内核网络栈）** | 操作系统 TCP 协议栈分段、重传与对端 TCP ACK | JVM / Netty **不可直接观测** | **否**（即使对端内核收到 TCP 段，应用层未必解码完成） | `VERIFIED` |
| **L6** | **客户端收到区块字节** | 远端客户端 Netty `CompressionDecoder` + `PacketDecoder` | **服务端不可观测**（MC 1.20.1 无区块级 S2C/C2S ACK 协议） | 客户端内存已收包，尚未安装到世界缓存 | `VERIFIED` |
| **L7** | **客户端完成区块加载** | 远端客户端 `ClientChunkCache.replaceWithPacketData()` + 渲染重建 | **服务端不可观测** | 唯一真正代表客户端可站立/渲染的状态 | `VERIFIED` |

---

## 2. 六类状态集合的精确关系与阴影窗口

| 状态集合 | MC 1.20.1 / Forge 47.4.29 真实形态 | 生命周期与一致性风险 |
|---|---|---|
| **原版“已发送区块”集合** | **不存在物理集合（`VERIFIED`）**；等价于隐式几何集合 $V_{\text{watch}}(p) = \{(cx, cz) \mid \text{isChunkInRange}(cx, cz, p.\text{lastSectionPos}, \text{viewDist}) \land \text{chunk.isTicking}\}$ | **关键推论**：只要区块进入 $V_{\text{watch}}(p)$，原版即认为“已触发发送”，绝不会因队列丢弃而自动重试。 |
| **原版“待发送队列”** | **不存在（`VERIFIED`）**；1.20.1 为即时同步 `Connection.send` | 延迟队列完全由 Teleport NetOpt Core 独占引入，因此“原版认为在视距内但 Core 尚未发出”的差集 $V_{\text{watch}} \setminus S_{\text{committed}}$ 必须由 `VanillaStateBridge` 显式追踪！ |
| **Core Pending Token ($Q_{\text{pending}}$)** | `PlayerChunkQueue` + `AsyncDispatchTracker.queuedRecords` | 尚未进入网络，**唯一可安全被 Forget 抵消、被同坐标替换、或经安全回退直通原版的集合**。 |
| **Core InFlight Token ($Q_{\text{inflight}}$)** | `AsyncDispatchTracker.inFlightRecords` | 已经由 Netty 接受写入，**严禁重发、严禁取消原版后续 Forget**。 |
| **Netty Promise** | `ChannelFuture` 挂载的 `ChannelFutureListener` | 存在于 Netty EventLoop，可能早于或晚于玩家断连/停服触发；所有结果必须经由 MPSC 收件箱回到 Server Thread 结算。 |
| **客户端已收但服务端未结算态** | $L6/L7$ 先于 $L4$ 结算的瞬态窗口 | 在 `ChannelPromise` 成功回调尚未被下个 Server Thread Tick `drainAsyncEvents()` 消费的 ≤50 ms 窗口内，客户端可能已收到区块并开始移动，而服务端 `tracker` 仍显示 `IN_FLIGHT`。此时若服务端收到 `Forget`，因任务已不在 $Q_{\text{pending}}$，Adapter 直接放行 `ClientboundForgetLevelChunkPacket`，顺序完全正确（区块包先到、Forget 后到）。 |

---

## 3. 五大状态一致性不变量（`VERIFIED` — 阶段 F 全部测试强制断言）

1. **不变量 C1（零永久区块空洞）**：  
   对于任意在线且未切维的玩家 $p$ 与任意 $(cx, cz) \in V_{\text{watch}}(p)$，经 Adapter 受理的区块任务只能处于以下合法状态之一：`QUEUED`、`IN_FLIGHT`、`PROMISE_SUCCEEDED`、`BYPASSED_VANILLA`，或已被合法终结（`CANCELLED_FORGET` 当且仅当离开 $V_{\text{watch}}(p)$、`EXPIRED_GENERATION` 当且仅当切维/重生、`CANCELLED_UNLOADED` 当且仅当 `ChunkHolder` 已卸载、`DISCONNECT_RECOVERY` 触发单玩家断连重连）。**绝不允许仍处于 $V_{\text{watch}}(p)$ 且仍加载的区块被静默丢弃**。
2. **不变量 C2（单任务至多提交一次）**：  
   每个 `dispatchToken` 从 `QUEUED -> RESERVED -> IN_FLIGHT` 的网络提交最多执行一次；`IN_FLIGHT` 或终态任务绝不可被再次提交或由回退路径重复发包。
3. **不变量 C3（区块与 Forget 严格保序）**：  
   同一 `(session, cx, cz)` 上：
   - 若 Forget 到达时存在排队中的 `T_queued`，必须立即取消 `T_queued`（保证 `T_queued` 永不晚于 Forget 发出）；
   - 若该坐标此前已有 `SUBMITTED_IN_FLIGHT` / `PROMISE_SUCCEEDED` / `BYPASSED_VANILLA` 发送历史，必须放行 `ClientboundForgetLevelChunkPacket` 至网络（保证客户端卸载旧块且 Forget 在已发块之后到达）；
   - 若该坐标仅排队过且从未提交网络，取消 `T_queued` 后可安全抵消无需冗余 Forget（`INFERRED` 安全优化；放行冗余 Forget 亦被原版客户端无害忽略，默认保守策略可按是否曾发送精确判定）。
4. **不变量 C4（维度 / 重生代号绝对隔离）**：  
   任何旧 `generation` 或旧 `dimensionId` 的排队任务必须在 `ClientboundRespawnPacket` 下发前全部清除，绝不允许任何旧维度区块包在 `ClientboundRespawnPacket` 之后提交网络。
5. **不变量 C5（单线程状态同步）**：  
   `VanillaStateBridge` 与所有 Minecraft 原版对象的读写 100% 限制在 Minecraft Server Thread，绝不因 Netty EventLoop 回调而跨线程修改。

---

## 4. 延迟窗口内原版伴随包的兼容性边界

| 伴随事件 | 延迟期间的表现 | 本架构处理结论 | 状态 |
|---|---|---|---|
| **方块更新 / 光照更新 (`ChunkHolder.broadcastChanges`)** | 因原版 `getPlayers()` 看几何范围，方块/光照更新可能在区块出队前发出；采用 **阶段 C 延迟构造（出队瞬间采样 `LevelChunk`）**，区块包送达客户端时自带最新完整方块与光照快照，自动覆盖期间被客户端忽略的增量更新。 | **安全闭合**（前提：采用延迟构造而非入队提前缓存） | `VERIFIED`（设计闭环）/ `NOT VERIFIED`（实机多玩家验证） |
| **实体追踪 (`ChunkMap.playerLoadedChunk`)** | 实体包不延迟、随原版直发；1.20.1 客户端允许先建实体后收区块地形，区块到达后实体即落地恢复正常。 | **接受原版行为**（严禁重引入 1.2.x 已废弃的 `entity_track` 延迟队列） | `VERIFIED` |
| **第三方 Mod `ChunkWatchEvent.Watch` 监听包** | 若生产接入点选在 `ServerPlayer.trackChunk` 之后（方案 B/C），`fireChunkWatch` 在区块尚未出队时已触发，部分依赖“客户端已有区块才发自定义区块数据”的 Mod 可能出现自定义数据被客户端丢弃的风险！详见 [PRODUCTION-INTEGRATION-OPTIONS.md](PRODUCTION-INTEGRATION-OPTIONS.md) 方案 A vs B vs C 评估。 | **明确标记为接入点选型核心风险** | `VERIFIED`（字节码确认 `fireChunkWatch` 位置）/ `NOT VERIFIED`（第三方 Mod 实测） |
