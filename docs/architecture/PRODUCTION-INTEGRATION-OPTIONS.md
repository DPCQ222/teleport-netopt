# Stage G — Production Integration Point Evaluation (Option A vs B vs C)

> **评估基准**：Minecraft `1.20.1` · Forge `47.4.29`（字节码 SHA-256 `2F6A9099...`）· Eclipse Temurin JDK `17.0.21.1+2` · Teleport NetOpt 2.0.0 Core & Forge Adapter 原型（36/36 接口测试 PASS）。  
> **严格声明**：本文件仅做工程评估与架构决策建议；**本阶段未编写任何生产 Mixin，未经人工审查批准严禁进入生产接入**。

---

## 1. 三种生产接入方案架构定位

| 方案 | 注入 / 拦截位置（MC 1.20.1 / Forge 47.4.29） | 区块包构造时机 | 伴随副作用 (`entityMap` & `fireChunkWatch`) 触发时机 |
|---|---|---|---|
| **方案 A（原版调度器外围任务桥接）** | `ChunkMap.playerLoadedChunk(player, mutablePacket, chunk)` 入口（构造 `ClientboundLevelChunkWithLightPacket` 之前）+ `ChunkMap.updateChunkTracking` Forget 分支 + 只读观测 `ClientboundRespawnPacket` | **延迟构造（出队提交瞬间在 Server Thread 构造）** | **延迟至区块实际出队提交瞬间执行**（或经 `ForgeDispatchCoordinator` 提交后同步触发） |
| **方案 B（数据包构造后发送协调层）** | `ServerPlayer.trackChunk(ChunkPos, Packet<?>)` 与 `ServerPlayer.untrackChunk(ChunkPos)` + 只读观测 `ClientboundRespawnPacket` | **提前构造**（`playerLoadedChunk` 已构造完 `ClientboundLevelChunkWithLightPacket`） | **提前触发**（`trackChunk` 返回后原版立刻发送实体追踪与 `ChunkWatchEvent.Watch`） |
| **方案 C（网络写入入口发送协调层）** | `ServerGamePacketListenerImpl.send(Packet<?>, PacketSendListener)` 或 `Connection.send(...)`（1.2.5-p4 旧路径） | **提前构造** | **提前触发** |

---

## 2. 八维度深度对比评估矩阵

| 评估维度 | 方案 A：`ChunkMap.playerLoadedChunk` 外围桥接 | 方案 B：`ServerPlayer.trackChunk` 协调层 | 方案 C：`ServerGamePacketListenerImpl` / `Connection.send` 入口 | 依据标注 |
|---|---|---|---|---|
| **1. 兼容性（第三方 Mod & 客户端）** | 客户端 100% 兼容；对依赖 `ChunkWatchEvent.Watch` 在区块送达后下发自定义数据包的第三方 Mod **最友好**；但与改写 `ChunkMap` 的 Mod（如 Chunk Sending / Immersive Portals）需通过 `CompatCheck` 主动让出。 | 客户端 100% 兼容；与 C2ME 等区块生成 Mod 几乎无注入冲突；但 `ChunkWatchEvent.Watch` 先于区块包送达，可能令部分自定义同步包在客户端区块未就绪时被丢弃。 | 客户端 100% 兼容；但极易与网络栈/加密/压缩 Mod（如 Krypton）以及调用 `send(packet, customListener)` 的 Mod 冲突；若下沉到 `Connection.send` 还面临登录压缩协商顺序风险。 | `VERIFIED`（字节码）+ `INFERRED` |
| **2. 重复发送风险** | **极低**：单一入口拦截，出队时通过 `ForgeChunkTaskRegistry` + Core I7/I10 保证单 Token 至多一次提交；同坐标覆写与 Forget 均在发包前闭合。 | **低**：同方案 A 享有 Core I7/I10 保障；但如果某 Mod 绕过 `trackChunk` 直调 `connection.send(chunkPacket)`，可能出现旁路双发。 | **中**：拦截面涵盖所有直调 `send` 的包，但若调用方自带 `PacketSendListener` 或异步重入，极易在失败回退路径引发二次发包风险。 | `VERIFIED` |
| **3. 原版状态一致性** | **最优**：(1) 延迟构造自动吸收排队期间的方块/光照变更，避免旧快照覆盖新方块；(2) `ChunkWatchEvent.Watch` 与实体关联在真实发包时刻触发；(3) 满队预捕获直通直接落回原版无损执行。唯一残留差异是 `ChunkHolder.broadcastChanges()` 仍按几何范围广播（已被延迟构造自动愈合）。 | **中等（有已知瑕疵）**：排队期间 `ClientboundLevelChunkWithLightPacket` 快照已冻结，期间被客户端丢弃的方块更新不会出现在旧快照中；且 `ChunkWatchEvent.Watch` 过早触发。 | **较差**：除包含方案 B 的全部一致性瑕疵外，还需在全流量通道上小心维护 `ClientboundSetChunkCacheCenterPacket`、`ClientboundRespawnPacket`、`ClientboundForgetLevelChunkPacket` 与其他控制包的相对顺序。 | `VERIFIED`（阶段 A 字节码） |
| **4. 线程安全** | **最优**：阶段 A 字节码证明 `ChunkMap.updateChunkTracking` 与 `prepareTickingChunk` 回调 **100% 运行在 Minecraft Server Thread**，零异步调用者风险；延迟构造严格在 Server Thread 读取 `LevelChunk`。 | **优**：`ServerPlayer.trackChunk` / `untrackChunk` 原版仅由 `ChunkMap` 在 Server Thread 调用，风险极低；仍须加 `assertServerThread` 守卫。 | **风险较高**：部分第三方 Mod 会在异步线程调用 `ServerGamePacketListenerImpl.send()`；且 `Connection.send` 跨 Server Thread 与 Netty EventLoop，必须加线程分流保护。 | `VERIFIED` |
| **5. 性能与内存开销** | **最优**：仅在区块事件上触发（零热路径污染）；**延迟构造避免每玩家缓存 1,024 个 ~40 KiB `byte[]`（节省 ~40 MiB/人 临时堆内存）**；出队前已卸载区块直接跳过，节省无意义的序列化与压缩 CPU。 | **中等**：零非区块包热路径开销，但提前构造会在跨维度/传送突发期为每名玩家在堆上滞留 20～40 MiB `byte[]` 快照，增加 G1GC 晋升压力。 | **最差**：全服所有 S2C 数据包（实体移动、方块更新、粒子、心跳，调用量比区块包高 2～3 个数量级）均需经过拦截判断，同时承担提前构造的堆内存滞留。 | `VERIFIED`（47.4.29 `ClientboundLevelChunkPacketData` 字节码 + 阶段 7 基准） |
| **6. 回退难度** | **低（清晰安全）**：`ForgeFallbackController` 置 `DISABLED_PASSTHROUGH` 时，入口直接 `return` 让原版 `playerLoadedChunk` 继续执行；`QUEUED` 未提交任务在 Server Thread 补调原版直通。 | **低**：禁用时直接落回 `this.connection.send(packet)`；已有排队任务可直接写出缓存包。 | **中～高**：需还原原始 `PacketSendListener`、处理异步线程回退且不可干扰登录/断开/压缩控制包。 | `VERIFIED` |
| **7. Mixin 冲突风险** | **中（可控）**：`ChunkMap.playerLoadedChunk` 为 `private` 方法，部分区块调度 Mod 会 Mixin 此处；可通过 `CompatCheck` 自动让出与非破坏性 `@Inject(cancellable = true)` 降低冲突。 | **极低**：`ServerPlayer.trackChunk` / `untrackChunk` 为 2 行公开方法，社区 Mod 极少冲突。 | **高**：`ServerGamePacketListenerImpl.send` 与 `Connection.send` 是网络/反作弊/性能优化 Mod 最高频冲突点。 | `INFERRED`（基于 Forge 生态与 47.4.29 签名） |
| **8. Forge 更新适配成本** | **中高（已隔离）**：MC 1.20.2+ 将 `playerLoadedChunk` 重构为 `PlayerChunkSender`；但本架构已将 1.20.1 细节完全封装在 `ForgeChunkSource` + `ForgeChunkPacketFactory` 之后，Core 与 Coordinator 零改动。 | **中**：`trackChunk` 在 1.20.2 同样随 `PlayerChunkSender` 调整。 | **中**：`Connection.send` 跨版本存在签名微调（47.2.0 → 47.4.29 已实证偏移 +3B），且 1.20.2+ 引入 Configuration 协议阶段。 | `VERIFIED`（阶段 A 字节码） |

---

## 3. 明确架构选型结论

### 3.1 首选方案：**方案 A（`ChunkMap.playerLoadedChunk` 外围任务桥接 + 延迟构造）+ `ClientboundRespawnPacket` 只读边界观测**
- **选择依据**：
  1. 唯一能同时满足 **延迟构造（零 ~40 MiB/人快照积压 + 吸收延迟期间方块/光照修改）** 与 **`ChunkWatchEvent.Watch` 语义对齐** 的方案；
  2. 100% 运行在 Minecraft Server Thread，彻底规避异步 Mod 发包干扰；
  3. 与阶段 B/C 设计的 9 大接口（`ForgeChunkSource`、`ForgeChunkPacketFactory`、`VanillaStateBridge`）无缝一一对应，Core 零改动；
  4. **重要协同设计**：由于阶段 A 实证 `ServerPlayer.changeDimension` 与 `PlayerList.respawn` 均在 Forge 事件之前发出 `ClientboundRespawnPacket`，方案 A 配套一个**纯只读、零拦截**的 `ClientboundRespawnPacket` 边界通知触发 `ForgeLifecycleBridge.onDimensionSwitchOrRespawn()`，确保旧维度任务绝不泄漏。

### 3.2 备选方案：**方案 B（`ServerPlayer.trackChunk` / `untrackChunk` 协调层）**
- **适用条件**：若后续受控 Modpack 兼容性实测中发现特定主流性能 Mod 与 `ChunkMap.playerLoadedChunk` 存在不可调和的 Mixin 冲突，可启用方案 B 作为可切换备选实现（仅替换 `ForgeChunkPacketFactory` 为已构造包持有器，Core 与 `ForgeDispatchCoordinator` 协议保持不变），但必须明确标注其“堆内存占用上升 + 延迟期间快照陈旧”的工程权衡。

### 3.3 不推荐方案：**方案 C（拦截 `ServerGamePacketListenerImpl.send` / `Connection.send` 全流量接管区块包）**
- **拒绝依据**：热路径污染所有 S2C 数据包、跨线程 Mod 调用风险高、与网络栈 Mod 冲突面最大、且兼具方案 B 的快照陈旧与 `ChunkWatchEvent` 过早触发缺陷。2.0.0 不应沿用 1.2.5-p4 的方案 C 拦截模式。

---

## 4. 未解决风险与生产接入准入判定

### 未解决风险清单（诚实披露）
1. **`[NOT VERIFIED]` 多玩家真机联机与延迟窗口交互**：在真实 MC 1.20.1 多人客户端下，方案 A 延迟触发 `ChunkMap.playerLoadedChunk`（连带延迟该区块实体初始追踪与 `ChunkWatchEvent.Watch`）对玩家落脚手感、红石机关及常见 Mod（如 Create、AE2、FTB Chunks）的兼容性尚未实机验证。
2. **`[NOT VERIFIED]` `ChunkMap.playerLoadedChunk` 与多玩家共享 `MutableObject<ClientboundLevelChunkWithLightPacket>` 优化的权衡**：原版 `prepareTickingChunk` 对同时观察同一新加载区块的多名玩家复用了同一个 `MutableObject` 避免重复序列化；方案 A 改为按玩家延迟构造后，多人同时站在同一新区块时会分别序列化（可通过短期 Tick 内 `(dim, cx, cz, tick)` 瞬态缓存优化，但需实测验证内存与 CPU 收益）。
3. **`[NOT VERIFIED]` 真实 TCP 拥塞与 `Connection.send(packet, PacketSendListener)` 实机背压**：`EmbeddedChannel` 测试无法替代真实高丢包/低带宽 WAN 连接下的 OS TCP 缓冲区拥塞行为。
4. **`[VERIFIED 已知限制]` `ChunkHolder.broadcastChanges()` 提前广播**：即使采用方案 A，由于 `ChunkMap.updatePlayerPos` 已更新 `lastSectionPos`，排队期间的 `ClientboundBlockUpdatePacket` 仍会发给客户端（由客户端静默忽略，随后被延迟构造的完整区块包覆盖修正）。

### 生产接入准入建议：**建议先通过人工审查，再分两步受控验证，当前暂缓直接生产接管**
- **当前判定**：架构状态一致性在纯 Java 17 接口原型与 47.4.29 字节码层面已形成闭环（`36/36` 原型测试 + `30/30` Core + `16/16` Netty 全部 PASS），**但缺少真实 Minecraft 1.20.1 多人客户端联机验证与第三方 Mod 实测**。
- **下一阶段建议（需人工明确批准后方可启动）**：
  1. **Step 1（Shadow Observe Mode — 零拦截只读挂载）**：在独立开发分支为方案 A 编写最小只读探针，在真实 Forge `47.4.29` 服务端接入真实 MC 1.20.1 客户端，观测登录/传送/切维/重生/Forget 的精确事件顺序与计数，验证与本设计书 100% 吻合；
  2. **Step 2（Feature-Flagged Opt-In Dispatch）**：仅在 Shadow Observe 零偏差通过后，经人工二次批准再以默认关闭开关接入方案 A 真实调度并完成多人联机 + 30 分钟联机 Soak 回归。
