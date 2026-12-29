# Teleport NetOpt 2.0 工程设计文档

> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 重构演进）  
> **运行环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装）  
> **状态**：设计待确认（确认后进入分阶段实现）

---

## 1. 升级目标与设计原则

基于 `1.2.5-p4` 的源码审查与性能基准报告，2.0 解决四个核心结构性问题：

1. **解决“弱 CPU vs 窄带”二选一矛盾**：用实时闭环自适应（MSPT CPU 压力 + Netty 写缓冲背压）动态调节区块流速与 zlib 压缩级别，同时提供显式预设兜底，消除 1.2.5-p4 在 20 Mbit 窄带下 `+14%` 流量的负收益。
2. **升级区块调度精度与多玩家公平性**：从“单玩家固定个数限速”升级为 **双维配额（个数 + 字节）+ 全服公平出口总配额 + 单连接 Netty 背压暂停 + `ForgetLevelChunk` 队列抵消**，并把触发范围扩展到 **传送 + 跨维度 + 重生 + 登录初始区块洪峰**。
3. **大幅瘦身、聚焦高价值核心**：移除默认关闭的 `entity_track` 实体延迟队列（~1,300 行高风险状态机）和纯只读反射的 `TeleportAck`（消除硬编码 SRG `f_9766_` 反射与 `handleMovePlayer` 注入点），同时完整保留 1.2.5-p4 验证通过的 **断连/失败隔离安全底线**，并修复混合 `BundlePacket` 强转 `ClassCastException` 等源码隐患。
4. **核心逻辑与平台解耦**：将调度算法、背压决策、配额分配抽离至无 MC/Forge 依赖的 `core` 包，既支持纯 Java 单元测试，也为后续移植 NeoForge 1.21+ / Fabric 预留清晰边界。

---

## 2. 总体架构与数据流

```mermaid
flowchart TD
    subgraph Adapter["Forge / MC 1.20.1 适配层 (mixin + forge)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(动态 Deflater + 零分配 VarInt)"]
        EV["TnpEvents\n(Tick / Login / Respawn / Quit / Reload)"]
    end

    subgraph Guard["安全底线层 (保留 1.2.5-p4 验证成果)"]
        DG["DisconnectGuard\n(isConnected volatile 链 + containsEntityLifecycle)"]
        ISO["FailureIsolation\n(区块提交失败 -> 清队 + 隔离 + 断连)"]
    end

    subgraph Core["核心调度引擎 (纯 Java，无 MC 强依赖)"]
        AC["AdaptiveController\n(MSPT EMA + Netty 背压 -> 实时策略)"]
        CS["ChunkScheduler\n(全服公平配额 + 双维预算 + Forget 抵消)"]
        PQ["PlayerChunkQueue\n(ChunkPos O(1) 索引 + 惰性排序)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning\n(动态级别/热重载阈值/输入缓冲复用/Flush合并)"]
        NS["NetStats\n(LongAdder 零分配统计)"]
    end

    subgraph Diag["观测与诊断 (diag + command)"]
        DM["BurstMonitor & PacketMeter"]
        SS["SnapshotStore (有界异步落盘)"]
        CMD["/tnp status | net | dump | reload | preset"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk / ForgetChunk"| CS
    EV -->|"Login / Respawn / Teleport / Tick"| DM
    EV -->|"MSPT 样本"| AC
    CS <-->|"单连接 isWritable / pendingBytes"| AC
    CS --> PQ
    AC -->|"目标压缩档位"| NT
    CE --> NT
    CE --> NS
    DM --> CS
    DM --> SS
    CMD --> CS
    CMD --> AC
    CMD --> NT
    CS -->|"SEND_FAILED"| ISO
```

---

## 3. 包与类结构规划（相对 1.2.5-p4 变更清单）

### 3.1 新增与重构模块

| 包与类 | 职责 | 平台依赖 |
|---|---|---|
| `core/Preset.java` | 定义 `AUTO` / `BALANCED` / `LOW_CPU` / `NARROWBAND` 4 套预设的参数模板 | 纯 Java |
| `core/AdaptiveController.java` | 维护 MSPT EMA、全服背压状态与滞回冷却（防震荡），输出当前推荐压缩级别与全服出口缩放系数 | 纯 Java |
| `core/PacingPolicy.java` | 双维预算公式（修复 `drainTargetTicks` 被下限吞掉的问题）+ 全服公平配额分配算法 | 纯 Java |
| `core/ChunkKey.java` | 区块坐标 `long` 编解码与距离平方工具 | 纯 Java |
| `opt/PlayerChunkQueue.java` | 单玩家区块队列：`Long2ObjectLinkedOpenHashMap`（O(1) 去重与 `ForgetLevelChunk` 抵消）+ 惰性距离排序（仅玩家移动 ≥ 1 区块时重排） | MC/fastutil |
| `opt/ChunkScheduler.java` | 取代原 `DeferredPackets`：只管理区块调度、双维预算排空、Netty 背压检查、失败隔离与统计计数 | MC/Netty |
| `opt/DisconnectGuard.java` | 从原 Mixin/DeferredPackets 抽离的断连与非主线程保护（权威 `isConnected()` + 补充 `hasDisconnected()` + `containsEntityLifecycle`） | MC/Netty |
| `config/ConfigMigrator.java` | 检测 `configVersion`；若发现 1.x 旧配置，自动备份为 `teleport_netopt-common.toml.v1.bak` 并输出迁移提示 | Forge/NIO |

### 3.2 保留并演进的模块

| 类 | 2.0 演进点 |
|---|---|
| `TeleportNetOpt.java` | 监听新增 `PlayerRespawnEvent`；`PlayerLoggedInEvent` 同时负责安装 Flush 合并与触发登录突发窗口（若开启）；`ServerTickEvent` 采样 `START -> END` 耗时喂给 `AdaptiveController` |
| `mixin/ServerGamePacketListenerImplMixin.java` | **精简为 1 个 `@Inject`**：移除 `tnp$watchPositionPacket` 与 `tnp$observeTeleportAck`；拦截点显式检查 `packet instanceof ClientboundLevelChunkWithLightPacket`（**修复混合 Bundle 强转崩溃隐患**）与 `packet instanceof ClientboundForgetLevelChunkPacket`（触发队列抵消） |
| `mixin/CompressionEncoderMixin.java` | 支持运行期 `Deflater.setLevel()` 动态切换（缓存 `tnp$activeLevel` 仅变化时调用）；阈值改为 `Math.max(this.tnp$negotiatedThreshold, NetTuning.compressionThreshold())` 实现在线热重载；直接向 `ByteBuf` 写 VarInt 消除每包 `new FriendlyByteBuf(out)` |
| `net/NetTuning.java` | 接入 `AdaptiveController` 的实时压缩级别判定（结合单连接背压状态），支持热重载生效 |
| `net/NetStats.java` | 增加按压缩级别分桶计数与动态切换次数统计，修正原固定 `2.9x` 估算公式（仅在低级别压缩时按对应系数估算） |
| `diag/PacketKind.java` | 保留 `containsEntityLifecycle`（64 节点 / 深度 4 / 保守命中）；补齐 `ClientboundTeleportEntityPacket` 与 `ClientboundSetEquipmentPacket` 的分类归属 |
| `diag/TeleportMonitor.java` | 演进为统一突发会话管理器（支持 `TELEPORT` / `DIMENSION` / `RESPAWN` / `LOGIN` 4 种触发原因），移除所有 `entitySuppress*` 状态 |
| `diag/TeleportSession.java` & `TeleportSnapshot.java` | 移除实体延迟字段，新增 `triggerReason`、背压暂停 tick 数、估算排空字节、抵消区块数等指标 |
| `diag/SnapshotStore.java` & `MeterRegistry.java` & `PacketMeter.java` | 基本保持不变（1.2.5-p4 的有界异步写盘与零分配计量已经很成熟） |
| `compat/CompatCheck.java` | 保持不变（继续自动识别 ChunkSending / Krypton / C2ME） |
| `command/TnpCommand.java` | 强化 `/tnp status` 实时区块队列与背压/自适应视图；新增 `/tnp preset <name>` 运行时快速切预设（可选持久化或临时生效）；精简测试子命令，移除旧实体队列专属测试命令 |
| `opt/FaultInject.java` | 保留区块发送失败与断连测试注入能力（仅 `-Dtnp.fault.test=true` 激活） |

### 3.3 移除的模块

| 移除项 | 理由 |
|---|---|
| `opt/TeleportAck.java` | 1.2.0 起已是纯只读反射观测，依赖硬编码 SRG `f_9766_` 且占用 `handleMovePlayer` 注入点，无行为收益 |
| `DeferredPackets.java` 中的实体延迟车道（~1,300 行） | 默认关闭（`suppressEntitySpawn = false`），实测收益不稳定且状态机复杂度占全模组 70% |

---

## 4. 核心子系统详细设计

### 4.1 闭环自适应控制器（`AdaptiveController`）

#### 输入信号
1. **CPU 压力（服务端级）**：
   - 在 `TickEvent.ServerTickEvent` 的 `START` 与 `END` 记录纳秒差 `tickMs`，维护指数移动平均：
     $$\text{msptEma} = 0.15 \times \text{tickMs} + 0.85 \times \text{msptEma}$$
   - `msptEma >= cpuHighMspt`（默认 `35.0 ms`）视为 **CPU 紧张**；`msptEma <= cpuLowMspt`（默认 `25.0 ms`）恢复 **CPU 充裕**（10 ms 滞回区间防止抖动）。
2. **网络背压（单连接级，O(1) 零分配读取）**：
   - 读取 Netty `Channel`：
     - `boolean writable = channel.isWritable();`
     - `long pending = channel.unsafe().outboundBuffer() != null ? channel.unsafe().outboundBuffer().totalPendingWriteBytes() : 0L;`
   - 当 `!writable || pending >= backpressurePauseBytes`（默认 `512 KiB`）时，判定该连接处于 **拥塞背压态**。
   - 当 `pending >= backpressureWarnBytes`（默认 `128 KiB`）时，判定该连接处于 **轻度拥塞态**。

#### 决策矩阵（`preset = auto` 时）

| 场景状态 | 单连接压缩级别 | 区块调度行为 |
|---|---|---|
| 正常低负载（CPU 充裕 + 链路健康） | `6`（原版高压缩，**消除窄带 +14% 流量代价**） | 按目标排空时间平滑发送 |
| 突发/高 CPU + 链路健康（`msptEma >= 35ms` 且 `pending < 128 KiB`） | `2`（快速压缩，省 ~65% 压缩 CPU） | 维持平滑发送，若全服极度过载按配额上限封顶 |
| 单连接轻度拥塞（`pending >= 128 KiB`） | 强制切回 `6`（高压缩省带宽） | 该连接字节预算减半 |
| 单连接严重背压（`!writable \|\| pending >= 512 KiB`） | 强制 `6` | **暂停向该连接推送队列区块**，等待缓冲回落到低水位（`256 KiB`）后恢复（防抖） |

> [!NOTE]
> **滞回与冷却**：压缩级别切换在连接级保留至少 `20 tick`（1 秒）的最小保持时间（但从 `2 -> 6` 的拥塞急救切换可立即生效），防止在阈值边缘反复 `Deflater.setLevel()`。

#### 显式预设行为（可覆盖 `auto`）
- `auto`（默认）：完整启用上述闭环自适应。
- `balanced`：固定中等压缩 `4`，启用 Netty 背压暂停与双维配额，不动态切压缩级别。
- `low_cpu`：面向 2~4 核弱 CPU VPS，固定快速压缩 `2` + 较宽松的字节配额，仍保留背压防爆内存。
- `narrowband`：面向家宽/窄带上行，固定高压缩 `6` + 更低的 `globalMaxBytesPerTick`（默认 `256 KB/tick` ≈ `5 MB/s`）与更敏感的背压水位。

---

### 4.2 双维区块调度器（`ChunkScheduler` + `PlayerChunkQueue`）

#### 1. O(1) 获取区块真实字节大小
在 MC 1.20.1 中，`ClientboundLevelChunkWithLightPacket` 构造时已经把区块数据序列化进了 `ClientboundLevelChunkPacketData` 的内部 `byte[]`。
- 入队时通过 `packet.getChunkData().getReadBuffer().readableBytes()` 加上光照区段估算，即可在 **O(1)** 拿到接近真实的未压缩字节数 `estBytes`（无需二次序列化，零拷贝），彻底告别“所有区块一律按 8 KB 估算”的粗放口径。

#### 2. 修复 `drainTargetTicks` 公式与双维预算
1.2.5-p4 中 `budget = Math.max(chunkBudgetPerTick(10), need)` 导致调大 `drainTargetTicks` 无效。2.0 拆分下限与目标：
- `minChunkBudgetPerTick` 默认降为 **`2`**（仅保证队列不饿死），不再是 `10`；
- 计算单玩家本 tick 需求：
  - 个数需求：`needChunks = ceil(queuedChunks / max(8, drainTargetTicks - spentTicks))`
  - 夹紧范围：`targetChunks = clamp(needChunks, minChunkBudgetPerTick, maxChunkBudgetPerTick)`
  - 字节上限：单玩家单 tick 累计放出字节不超过 `maxChunkBytesPerTick`（默认 `384 KiB`，但**每 tick 至少放行 1 个区块**，防止超大模组区块卡死队列）。

#### 3. 全服公平总出口配额
当多名玩家同时传送或重启集体登录时，所有活跃会话共享全服总出口上限：
- `globalMaxChunksPerTick`（默认 `96`）
- `globalMaxBytesPerTick`（默认 `1536 KiB` ≈ `30 MB/s` 未压缩，压缩后约 `3~4 MB/s`）
- **分配策略**：每 tick 先过滤掉处于 Netty 背压暂停态的玩家，剩余活跃玩家按 **加权公平（优先保底每玩家 `minChunkBudgetPerTick`，余量按各玩家 `needChunks` 比例分配）** 瓜分全服配额，确保不会出现“后传送的玩家饿死”或“8 人同时传送把全服带宽打穿”。

#### 4. `ForgetLevelChunk` 抵消与惰性排序
- `PlayerChunkQueue` 内部以 `Long2ObjectLinkedOpenHashMap<ChunkEntry>`（`key = ChunkPos.asLong(x, z)`）存储：
  - 同坐标重复入队：直接替换为最新区块包并更新 `estBytes`（避免 S4 连续跨维度传送重复下发）。
  - 收到 `ClientboundForgetLevelChunkPacket(x, z)`：**O(1) 从队列中直接移除该区块包**，累记 `cancelledByForget`；原 Forget 包照常放行（协议安全），彻底杜绝“先 Forget 后发旧区块”的幽灵区块与带宽浪费。
- **惰性距离排序**：记录上次排序时玩家的区块坐标 `(lastSortChunkX, lastSortChunkZ)` 及队列版本号 `version`。仅当 `sortByDistance=true` 且（玩家移动到新区块 或 队列新增了区块）时才重建排序列表；出队采用游标/尾部弹出，避免每 tick `O(N log N)` 全量重排与 `ArrayList.subList().clear()` 搬移。

#### 5. 触发范围与登录突发
- `TRIGGER_TELEPORT`：单 tick 位移 > `teleportDistanceThreshold`（32 格），保留发包口 `ensureSessionForBurst` 同 tick 抢跑机制。
- `TRIGGER_DIMENSION`：维度变化（跨维度时丢弃旧维度队列）。
- `TRIGGER_RESPAWN`：`PlayerRespawnEvent` 触发（覆盖近距离重生）。
- `TRIGGER_LOGIN`：`PlayerLoggedInEvent` 触发（受 `triggers.throttleLoginBurst` 独立开关控制，默认 `true`），使用较温和的登录窗口（如 `instantRadiusChunks = 3`, `drainTargetTicks = 40`），让重启后多人同时进服不再瞬间打爆服务端。

#### 6. 混合 Bundle 安全修复
- 在 `ServerGamePacketListenerImplMixin` 中，区块入队分支**不再依赖 `kind == PacketKind.CHUNK`**，而是严格判定：
  ```java
  if (packet instanceof ClientboundLevelChunkWithLightPacket chunkPacket) { ... }
  else if (packet instanceof ClientboundForgetLevelChunkPacket forgetPacket) { ... }
  ```
- 彻底消除第三方模组发送混合 `BundlePacket` 时触发 `ClassCastException` 的隐患。

---

### 4.3 动态网络栈（`CompressionEncoderMixin` + `NetTuning`）

1. **动态 `Deflater.setLevel()` 切换**：
   - 在 `CompressionEncoderMixin` 中新增 `@Unique private int tnp$activeLevel = -1;` 与 `@Unique private int tnp$negotiatedThreshold = -1;`。
   - 每次 `encode` 前向 `NetTuning.effectiveCompressionLevel(ctx.channel())` 查询目标级别：
     - 若 `targetLevel != this.tnp$activeLevel`，在 `deflater.setInput(...)` 之前调用 `this.tnp$deflater.setLevel(targetLevel)` 并更新 `tnp$activeLevel`（JDK `Deflater.setLevel` 在已 `reset()` 的状态下是 O(1) 赋值，无 native 重新分配）。
2. **在线热重载阈值**：
   - 每次 `encode` 使用 `int threshold = Math.max(this.tnp$negotiatedThreshold, NetTuning.compressionThreshold());`，既保证绝不低于握手协商阈值（协议安全），又让 `/tnp reload` 立即对所有已在线玩家生效。
3. **零分配 VarInt 写入**：
   - 在 `CompressionEncoderMixin` 内联 10 行标准 `writeVarInt(ByteBuf out, int value)`，替代每包 `new FriendlyByteBuf(out)`，进一步降低高频小包场景下的年轻代分配。

---

## 5. 2.0 完整配置清单与迁移策略

文件：`config/teleport_netopt-common.toml`

### 5.1 1.x -> 2.0 迁移机制（`ConfigMigrator`）
- 2.0 配置新增 `general.configVersion = 2`。
- 启动读取时，若发现配置文件存在但**不含 `general.configVersion`**（或版本 `< 2`）且包含 1.x 旧节（如 `[entity_track]` / `[entity_queue]`）：
  1. 自动将旧文件复制备份为 `config/teleport_netopt-common.toml.v1.bak`；
  2. 保留可安全映射的用户自定义值（`general.enabled`、`chunk_budget.instantRadiusChunks`、`chunk_budget.maxQueuedChunks`、`network.flushConsolidate`、`diagnostics.autoSnapshot`）；
  3. 日志打印清晰 `WARN` 告知已备份并切换至 2.0 默认结构。

### 5.2 2.0 配置全量表

| Section | Key | 默认值 | 范围 | 说明 |
|---|---|---|---|---|
| `general` | `configVersion` | `2` | 2 | 配置结构版本号（勿手改） |
| `general` | `enabled` | `true` | bool | 总开关（关闭 = 全线程透明，含非主线程断连保护） |
| `general` | `preset` | `"auto"` | `auto` / `balanced` / `low_cpu` / `narrowband` | 调度与压缩模式预设 |
| `general` | `metricsEnabled` | `true` | bool | 是否统计 S2C 包分布 |
| `triggers` | `teleportDistanceThreshold` | `32.0` | 8.0 ~ 512.0 | 单 tick 位移触发阈值（格） |
| `triggers` | `minTeleportIntervalMs` | `500` | 0 ~ 10000 | 连续触发防抖间隔（ms） |
| `triggers` | `throttleLoginBurst` | `true` | bool | 是否纳管玩家登录初始区块洪峰 |
| `triggers` | `throttleRespawnBurst` | `true` | bool | 是否纳管玩家重生区块洪峰 |
| `chunk_scheduler` | `minChunkBudgetPerTick` | `2` | 0 ~ 64 | 每 tick 单玩家最低区块放行下限（0 = 关闭区块节流） |
| `chunk_scheduler` | `drainTargetTicks` | `40` | 0 ~ 200 | 目标排空时长（tick；0 = 固定速率） |
| `chunk_scheduler` | `maxChunkBudgetPerTick` | `48` | 1 ~ 256 | 单玩家每 tick 区块数上限 |
| `chunk_scheduler` | `maxChunkBytesPerTick` | `393216` | 32768 ~ 4194304 | 单玩家每 tick 字节预算上限（默认 384 KiB） |
| `chunk_scheduler` | `globalMaxChunksPerTick` | `96` | 8 ~ 1024 | 全服每 tick 区块总出口上限 |
| `chunk_scheduler` | `globalMaxBytesPerTick` | `1572864` | 65536 ~ 16777216 | 全服每 tick 字节总出口上限（默认 1.5 MiB） |
| `chunk_scheduler` | `instantRadiusChunks` | `3` | 0 ~ 16 | 玩家脚下直通半径（区块，3 = 7x7） |
| `chunk_scheduler` | `teleportWindowTicks` | `40` | 0 ~ 200 | 突发窗口维持时长（tick） |
| `chunk_scheduler` | `maxQueuedChunks` | `1024` | 64 ~ 8192 | 单玩家区块队列上限 |
| `chunk_scheduler` | `sortByDistance` | `true` | bool | 惰性按距离由近到远排序 |
| `adaptive` | `cpuHighMspt` | `35.0` | 10.0 ~ 100.0 | 触发快速压缩的 MSPT EMA 高水位（ms） |
| `adaptive` | `cpuLowMspt` | `25.0` | 5.0 ~ 90.0 | 恢复高压缩的 MSPT EMA 低水位（ms） |
| `adaptive` | `backpressureWarnBytes` | `131072` | 32768 ~ 4194304 | 单连接轻度拥塞水位（默认 128 KiB） |
| `adaptive` | `backpressurePauseBytes` | `524288` | 65536 ~ 8388608 | 单连接暂停推区块水位（默认 512 KiB） |
| `adaptive` | `backpressureResumeBytes` | `262144` | 32768 ~ 4194304 | 单连接恢复推区块低水位（默认 256 KiB） |
| `network` | `enabled` | `true` | bool | 网络栈调优开关 |
| `network` | `normalCompressionLevel` | `6` | -1, 1~9 | 正常/拥塞时的压缩级别（-1 = 保持原版不接管） |
| `network` | `burstCompressionLevel` | `2` | 1~9 | CPU 紧张且链路健康时的快速压缩级别 |
| `network` | `compressionThreshold` | `256` | 64 ~ 65536 | 最小压缩阈值（支持热重载，仅可高于握手值） |
| `network` | `flushConsolidate` | `true` | bool | 登录后启用 Netty Flush 合并 |
| `network` | `flushConsolidateAfter` | `16` | 2 ~ 256 | Flush 合并触发次数 |
| `network` | `forceCompressionOverride` | `false` | bool | 检测到 Krypton 系时是否强制接管 |
| `diagnostics` | `snapshotBeforeSeconds` | `5` | 0 ~ 10 | 快照回看秒数 |
| `diagnostics` | `snapshotAfterSeconds` | `5` | 0 ~ 10 | 快照后记秒数 |
| `diagnostics` | `autoSnapshot` | `true` | bool | 突发窗口结束是否自动落盘 |
| `diagnostics` | `maxSnapshotBytes` | `1048576` | 65536 ~ 8388608 | 单快照体积上限 |
| `diagnostics` | `keepSnapshotFiles` | `50` | 1 ~ 500 | 保留快照文件数 |
| `diagnostics` | `snapshotAsync` | `true` | bool | 异步写盘开关（false = 跳过落盘，主线程永不写盘） |
| `diagnostics` | `snapshotQueueCapacity` | `128` | 8 ~ 256 | 异步写队列容量 |

---

## 6. `/tnp` 命令与可观测性升级

保留权限等级 2（OP），提供 5 条运维子命令：

- `/tnp status`（重点补齐 1.2.5-p4 缺失指标）：
  - **运行模式**：开关状态、当前预设（`auto`/`balanced`/`low_cpu`/`narrowband`）、当前 MSPT EMA 与 CPU 状态（充裕/紧张）、当前动态压缩档位；
  - **区块队列实时态**：全服在队区块总数、估算待发总字节、历史峰值区块数/字节、累计 `Forget` 抵消数、直通/溢出计数；
  - **背压与公平配额**：当前处于 Netty 背压暂停的玩家数、累计背压暂停 tick 数、最近 1 秒全服出口配额利用率（%）；
  - **安全底线计数**：区块发送失败/隔离数、断连取消（主线程 / 非主线程）、非主线程发包计数；
  - **快照与兼容状态**：异步写盘队列、检测到的第三方网络/区块模组。
- `/tnp net`：显示网络层状态、各压缩级别命中包数与切换次数、真实输入/输出字节与压缩耗时。
- `/tnp dump <player>`：输出最近一次突发快照（含触发类型 `TELEPORT`/`DIMENSION`/`RESPAWN`/`LOGIN`、背压暂停与 Forget 抵消数）。
- `/tnp reload`：热重载配置，并**立即生效于已在线玩家的压缩阈值与动态策略**。
- `/tnp preset <auto|balanced|low_cpu|narrowband>`：运行时快速切换预设（即时生效，方便服主在高峰期应急测试；提示修改 toml 以持久化）。

---

## 7. 验证与基准测试矩阵

2.0 的验收沿用 1.2.5-p4 的严谨标准，分为四层：

| 验证层级 | 验证内容 | 通过标准 |
|---|---|---|
| **L1 纯 Java 单元测试** (`./gradlew test`) | `PacingPolicy`（验证 `drainTargetTicks` 调参线性生效、双维字节截断、全服公平配额分配）、`AdaptiveController`（滞回防震荡、背压优先于 CPU 降级）、`Preset` 覆盖 | 全部用例 100% 通过 |
| **L2 构建与字节码校验** | Java 17 `./gradlew clean build reobfJar` + `verifyRefmap` | major version 61，refmap 完整包含 2 个 Mixin 的 SRG 映射，0 未解析目标 |
| **L3 安全与回归实机测试** | Forge 47.4.29 + mineflayer/协议客户端：混合 `BundlePacket` 含区块包不崩、`ForgetLevelChunk` 队列抵消、`containsEntityLifecycle` 9 种形态、非主线程断连、总开关全线程透明、`/tnp reload` 在线热重载压缩参数、1.x 旧配置自动备份迁移 | 0 `ClassCastException` / 0 异常 / 队列归零 / 旧配置成功备份 |
| **L4 性能对照基准**（复用并扩展 `tnp-bench-p4`） | 除原有 S1~S6 与 30 分钟长跑外，新增：<br>• **S7（8 人同时登录洪峰）**：验证登录突发平滑<br>• **S8（20 Mbit / 25 ms WAN 窄带对照）**：对比原版 vs 2.0 `auto`/`narrowband`<br>• **S9（模拟单客户端限速拥塞）**：验证 Netty 背压暂停不拖垮其他玩家 | • S8 窄带总字节增幅 **≤ +2%**（消除 1.2.5-p4 的 +14% 负收益）<br>• S2/S7 客户端峰值压降 **≥ 65%**<br>• 30 分钟长跑堆曲线与原版一致、0 泄漏 |

---

## 8. 分阶段实施路线

1. **Phase 1：工程基座与纯 Java 核心层（`core` + 单元测试）**
   - 在 `C:\Users\Ricardo\.gemini\antigravity\scratch\teleport_netopt_2.0` 建立独立 2.0 工程，实现 `Preset`、`AdaptiveController`、`PacingPolicy`、`ChunkKey` 及 JUnit 单元测试。
2. **Phase 2：区块调度器与安全底线重构（`opt` + `mixin` + `config`）**
   - 实现 `PlayerChunkQueue`、`ChunkScheduler`、`DisconnectGuard`、`ConfigMigrator`、2.0 `TnpConfig`/`Settings`，精简 `ServerGamePacketListenerImplMixin` 并修复混合 Bundle 强转与 `PacketKind` 分类遗漏。
3. **Phase 3：动态网络栈与可观测性升级（`net` + `diag` + `command`）**
   - 重构 `CompressionEncoderMixin`、`NetTuning`、`NetStats`，升级 `TeleportMonitor`/`TeleportSession`/`TeleportSnapshot` 与 `/tnp` 全部子命令。
4. **Phase 4：编译、字节码与本地验证**
   - 执行 `./gradlew clean test build reobfJar`，核对 refmap 与字节码，准备实机与基准验证脚本。
