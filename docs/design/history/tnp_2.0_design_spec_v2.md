# Teleport NetOpt 2.0.0 Engineering Design Specification v2

> **文档状态**：第二轮架构修订版（等待人工审查；**未修改任何生产源码，未启动编码**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **平台约束**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不改协议）  
> **保留的六大升级方向**：① 闭环自适应 + 预设兜底；② 双维区块调度 + 全服公平 + 背压 + `Forget` 抵消；③ 动态压缩 + 在线热重载；④ 移除 `entity_track` 与 `TeleportAck`、保留断连/隔离安全底线；⑤ 统一纳管传送/跨维度/重生/登录突发；⑥ `configVersion=2` 配置迁移与强化 `/tnp` 可观测性。

---

## 0. v1 → v2 修订溯源表（变更原因与影响范围）

| 编号 | 级别 | 修订项 | 变更原因 | 影响范围 |
|---|---|---|---|---|
| R1 | **P0** | 移除 `channel.unsafe().outboundBuffer()`，改用 Netty 公开 API + 自有在途字节计量 | `Channel.Unsafe` 属 Netty 内部 API，存在 `outboundBuffer()==null`、非标准传输不兼容及跨版本风险 | `net/ConnectionFlowMeter`, `core/ConnectionBackpressureModel`, `opt/ChunkScheduler`, `config` |
| R2 | **P0** | 明确区块字节预算、超大单包例外与全服硬上限的层级关系 | v1 同时要求“单玩家至少放 1 个”和“全服字节硬上限”，多人同时遇超大模组区块时会互相矛盾或永久饥饿 | `core/FairChunkScheduler`, `core/PacingPolicy`, `config` 校验规则 |
| R3 | **P0** | 补全登录、传送、跨维度、重生四条完整生命周期时序图 | v1 仅文字说明触发源，未明确事件/发包/队列清理的先后时序，存在旧维度包泄漏或漏截首包风险 | `diag/TeleportMonitor`, `TeleportNetOpt.TnpEvents`, `ServerGamePacketListenerImplMixin` |
| R4 | **P0** | 明确 `Deflater` 生命周期、线程归属、热重载与协议安全验证 | v1 未交代关闭接管时如何恢复 `Deflater` 默认级别、多线程可见性及 zlib 头一致性验证路径 | `mixin/CompressionEncoderMixin`, `net/NetTuning`, L1/L3 验证矩阵 |
| R5 | **P1** | 重新设计 `core` 包，使队列与调度算法完全不依赖 MC / Forge / Netty / fastutil | v1 将 `PlayerChunkQueue`/`ChunkScheduler` 放在 `opt` 且耦合 fastutil/Netty，无法纯 Java 单测和跨平台复用 | `core/*` 与 `adapter/*` 边界重划 |
| R6 | **P1** | 引入明确的 **Deficit Round Robin (DRR)** 全服公平调度算法 | v1 仅给“按比例分配”原则，缺乏可证明无饥饿、适配变长区块包的具体算法 | `core/FairChunkScheduler`, `core/PlayerChunkQueue` |
| R7 | **P1** | 将全服 CPU 压力与单连接网络背压正交分离建模 | 避免单一玩家弱网影响全服策略，或全服高 CPU 时错误对拥塞连接切低压缩雪上加霜 | `core/CpuPressureModel`, `core/ConnectionBackpressureModel`, `core/AdaptiveController` |
| R8 | **P1** | 明确区分 `estimatedPayloadBytes` / `compressedBytes` / `wireBytes` 并核对全部带宽换算 | v1 混用未压缩/压缩字节口径，且窄带换算与单位（MiB vs MB vs Mbps）不够严谨 | 全文指标、`NetStats`、`ChunkScheduler`、配置默认值 |
| R9 | **P2** | 增加 `AdaptiveController` 状态机、自动降级与异常恢复 | 防止传感器异常、异常 tick 尖峰或 Netty 回调故障导致自适应逻辑震荡或锁死 | `core/AdaptiveController`, `/tnp status` |
| R10 | **P2** | 增加独立性能基准测试工具（`tnp-bench` v2）设计 | 1.2.5-p4 基准缺单 tick 尖峰采样、缺多玩家登录洪峰/不对称慢客户端/低核 CPU 场景 | `bench/` 独立工具与 L4 验收标准 |
| R11 | 额外 | 配置默认值一致性审查、饥饿/残留审查、Forge 47.4.29 API 核对与**待验证**标注 | 消除隐性参数冲突，杜绝未经字节码验证的 API 臆断 | 第 6、9、10 节 |

---

## 1. 总体架构与纯 Java Core 边界（P1-5）

### 1.1 分层原则（不为了纯 Java 而过度抽象）
- **`com.teleportnetopt.core`（纯 JDK 17，零 MC / Forge / Netty / fastutil 依赖）**：
  - 只放**真正有算法复杂度且需要脱离 MC 跑单元测试**的模块：队列、DRR 调度器、CPU 压力模型、连接背压模型、自适应控制器、预设与坐标工具。
  - **禁止过度抽象**：不引入通用 DI 框架、不给简单 POJO 套 3 层接口工厂；Core 与 Adapter 之间只用 2 个极简泛型/回调契约：`QueuedChunk<T>`（携带不透明 payload `T`）和 `ChunkDispatchSink<K, T>`（单方法接口返回 `SendStatus`）。
- **`com.teleportnetopt.adapter` / `mixin` / `net` / `diag` / `command`（Forge 1.20.1 适配层）**：
  - 负责监听 Forge 事件、提取 `ServerPlayer` 坐标与维度、从公开 Netty API 采集信号、调用 `Connection.send`、执行 `Deflater` 压缩与 `/tnp` 命令输出。

### 1.2 架构与数据流图

```mermaid
flowchart TD
    subgraph Adapter["Forge 1.20.1 适配层 (mixin / forge / adapter)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(每连接 EventLoop 独占 Deflater)"]
        EV["TnpEvents\n(Tick START/END / Login / Respawn / DimChange / Quit)"]
        FLOW["NettyFlowObserver\n(公开 API: isWritable / bytesBeforeUnwritable)"]
    end

    subgraph Guard["安全底线层 (保留 1.2.5-p4 已验证逻辑)"]
        DG["DisconnectGuard\n(权威 isConnected volatile 链 + containsEntityLifecycle)"]
        ISO["FailureIsolation\n(区块 SEND_FAILED -> 清队 + 隔离 + 断连)"]
    end

    subgraph Core["纯 Java Core (零 MC/Forge/Netty/fastutil 依赖)"]
        CPU["CpuPressureModel\n(全服 MSPT EMA + 滞回)"]
        BP["ConnectionBackpressureModel\n(单连接 3 态背压机)"]
        AC["AdaptiveController\n(正交组合 + 降级/恢复状态机)"]
        DRR["FairChunkScheduler<K,T>\n(DRR 全服公平 + 超大包债务)"]
        PQ["PlayerChunkQueue<T>\n(HashMap索引 + ArrayList惰性排序 + Forget O(1)抵消)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning (volatile 策略读取 + 缓冲复用 + Flush合并)"]
        NS["NetStats (LongAdder 分桶统计: compressed/wire)"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk / ForgetChunk"| DRR
    EV -->|"tickMs"| CPU
    FLOW -->|"writable / headroom / inFlight"| BP
    CPU --> AC
    BP --> AC
    AC -->|"volatile AdaptivePolicy"| NT
    AC -->|"单连接背压态 + CPU 缩放"| DRR
    DRR --> PQ
    DRR -->|"SEND_FAILED"| ISO
    CE <--> NT
    CE --> NS
```

### 1.3 类清单（保持精简）

| 层级 | 类名 | 核心职责 |
|---|---|---|
| `core` | `Preset` | `AUTO` / `BALANCED` / `LOW_CPU` / `NARROWBAND` 默认参数模板 |
| `core` | `ChunkKey` | `long` 打包 `(cx, cz)`、解包、距离平方计算 |
| `core` | `QueuedChunk<T>` | `(long key, int cx, int cz, int generation, int estimatedPayloadBytes, T payload)` |
| `core` | `PlayerChunkQueue<T>` | 纯 Java：`HashMap<Long, Integer>` 映射索引 + `ArrayList<QueuedChunk<T>>`，O(1) 去重与 `Forget` 抵消；惰性降序排序，尾部 `O(1)` 弹出最近区块 |
| `core` | `CpuPressureModel` | 全服 MSPT EMA 与 `CPU_NORMAL / CPU_ELEVATED / CPU_CRITICAL` 滞回状态机 |
| `core` | `ConnectionBackpressureModel` | 单连接 `NET_HEALTHY / NET_THROTTLED / NET_PAUSED` 滞回状态机 |
| `core` | `AdaptiveController` | 组合 CPU + 单连接背压 + 预设 + `ACTIVE_AUTO / DEGRADED_STATIC / BYPASSED` 异常降级恢复 |
| `core` | `FairChunkScheduler<K, T>` | DRR 全服公平调度 + 双维预算 + 超大包债务 + 维度代际校验 |
| `adapter` | `ChunkBridge` | 连接 `ServerPlayer` / `Connection` 与 `FairChunkScheduler<UUID, ClientboundLevelChunkWithLightPacket>`，采集公开 Netty 信号与在途字节 |
| `adapter` | `DisconnectGuard` | 保留 1.2.5-p4 的 `cancelOffThreadIfClosed` 与主线程断连/隔离拦截 |
| `mixin` | `ServerGamePacketListenerImplMixin` | 精简为 1 个 `@Inject`，显式 `instanceof ClientboundLevelChunkWithLightPacket` / `ClientboundForgetLevelChunkPacket` |
| `mixin` | `CompressionEncoderMixin` | 动态 `Deflater.setLevel()`、热重载阈值、零分配 VarInt 写回、接管关闭时恢复默认级别 |
| `net` | `NetTuning`, `NetStats` | 动态压缩策略、线程局部缓冲复用、登录后 Flush 合并、按档位分桶的 `compressedBytes` / `wireBytes` 统计 |
| `config` | `TnpConfig`, `Settings`, `ConfigMigrator` | `configVersion=2` 不可变快照、参数交叉校验钳位、1.x 自动备份迁移 |
| `diag` | `TeleportMonitor`, `TeleportSession`, `TeleportSnapshot`, `PacketKind`, `PacketMeter`, `MeterRegistry`, `SnapshotStore` | 4 类突发会话管理、异步有界快照、补齐 `TeleportEntity`/`SetEquipment` 分类 |
| `command` | `TnpCommand` | `/tnp status | net | dump | reload | preset` |

---

## 2. 字节口径与带宽换算标准（P1-8 & 额外核对）

为消除 1.2.5-p4 与 v1 中的口径混淆，2.0 严格区分三种字节计量，全模组代码、日志、配置和 `/tnp` 输出统一采用 **IEC 二进制单位（`KiB = 1024 B`, `MiB = 1048576 B`）描述内存/配额**，采用 **SI 十进制网络单位（`Mbps = 10^6 bit/s`）描述链路速率**，固定按标准 `20 tick/s` 换算：

| 字节口径 | 物理含义 | 采集位置与线程 | 用途 | 备注 |
|---|---|---|---|---|
| **`estimatedPayloadBytes`** | 区块包未压缩负载估算字节（主线程入队时尚未经过 Netty 编码和压缩） | `ChunkBridge` 入队时（主线程）：优先读取 `ClientboundLevelChunkWithLightPacket` 内已序列化的区块数据字节 + 光照区段估算（**API 细节待验证，见第 10 节**）；不可用时回退固定均值 `8192 B` | DRR 字节配额（`maxChunkBytesPerTick` / `globalMaxBytesPerTick`）、单玩家在途估算（`inFlightChunkBytes`）、`/tnp status` 队列内存估算 | 绝不用于声称“真实网络流量” |
| **`compressedBytes`** | zlib `Deflater` 输出的纯压缩体字节（不含外层 VarInt 长度前缀） | `CompressionEncoderMixin#encode`（Netty EventLoop 线程）：`out.writerIndex() - payloadStart` | `NetStats` 压缩率（`compressedBytes / rawInputBytes`）、不同压缩级别（2 vs 6）收益对比 | 透传包不计入 `compressedBytes` |
| **`wireBytes`** | 实际写出到下一层帧编码器的协议字节：`VarInt(uncompressedLen) + compressedBytes`（压缩分支）或 `VarInt(0) + rawBytes`（透传分支） | `CompressionEncoderMixin#encode` 末尾（Netty EventLoop 线程）：`out.writerIndex() - frameStart`（外层 `Varint21FrameEncoder` 另加 1~3 B 帧头，误差 < 0.5%） | `/tnp net` 真实出站吞吐（`MiB/s` 与 `Mbps`）、S8 窄带基准对比 | 仅在压缩接管开启时直接统计；接管关闭时标明“未接管，无 wireBytes 统计” |

### 带宽换算核对表（基于 1.2.5-p4 实测压缩比：6 级 ≈ 8.4%，2 级 ≈ 10.3%）

| 参数 / 场景 | 每 tick 未压缩上限 (`estimatedPayloadBytes`) | 每秒未压缩速率 (20 tick/s) | 预计 6 级压缩 `wireBytes` 速率 | 预计 2 级压缩 `wireBytes` 速率 |
|---|---|---|---|---|
| 单玩家默认上限 `384 KiB/tick` | `393,216 B` | `7.50 MiB/s` (`7.86 MB/s`) | `~0.63 MiB/s` (**`~5.3 Mbps`**) | `~0.77 MiB/s` (**`~6.5 Mbps`**) |
| 全服 `narrowband` 预设 `512 KiB/tick` | `524,288 B` | `10.00 MiB/s` (`10.49 MB/s`) | `~0.84 MiB/s` (**`~7.0 Mbps`**) | 不启用 2 级 |
| 全服默认 `auto`/`balanced` `1536 KiB/tick` | `1,572,864 B` | `30.00 MiB/s` (`31.46 MB/s`) | `~2.52 MiB/s` (**`~21.1 Mbps`**) | `~3.09 MiB/s` (**`~25.9 Mbps`**) |
| 全服 `low_cpu` 预设 `2048 KiB/tick` | `2,097,152 B` | `40.00 MiB/s` (`41.94 MB/s`) | `~3.36 MiB/s` (**`~28.2 Mbps`**) | `~4.12 MiB/s` (**`~34.6 Mbps`**) |

> **核对修正**：v1 文档曾将 `narrowband` 写为 `256 KiB/tick ≈ 5 MB/s` 未压缩，按 8.4% 压缩率折合线速仅 `~3.5 Mbps`，对 20 Mbps 家宽服过于保守（会无谓拖慢地形到位）。v2 修正 `narrowband` 全服默认上限为 **`512 KiB/tick`（wire 约 7.0 Mbps，留足实体与非区块包余量）**。

---

## 3. 无 Unsafe 依赖的背压观测与正交建模（P0-1 & P1-7）

### 3.1 彻底移除 `channel.unsafe().outboundBuffer()`
v2 **禁止**任何业务代码调用 `Channel.unsafe()`。单连接网络背压观测改为**两层公开/自有信号组合**：

1. **层 A：Netty 公开 API（零分配，覆盖全部出站包）**
   - `boolean writable = channel.isWritable();`（当出站缓冲超过 Netty `WriteBufferWaterMark.high()` 时为 `false`）
   - `long headroom = channel.bytesBeforeUnwritable();`（距触发不可写还剩多少字节；已不可写时为 `0`）
   - `long highWater = channel.config().getWriteBufferHighWaterMark();`（只读查询，**不篡改**通道水位，避免与第三方网络模组冲突）
2. **层 B：自有在途区块字节计量（`inFlightChunkBytes`，覆盖高水位较大的场景）**
   - 仅在 `ChunkBridge` 派出区块包时累加 `inFlightChunkBytes += chunk.estimatedPayloadBytes`（每 tick 仅 2~48 次，无高频小包压力）；
   - 通过 `PacketSendListener` 回调在写完成/失败时扣减对应字节（**注：`PacketSendListener#onSuccess` 在 1.20.1 `Connection` 中的精确触发时机标注为待验证**；若验证发现 `onSuccess` 在入队而非真正 flush 完成后触发，则退化为在登录后挂载的极轻量 `ChannelOutboundHandler` 中仅对区块大包绑定完成回调，或按单连接滑动窗口估算，同时配 `inFlightDecay` 防止极端异常下计数泄漏）。
   - 玩家退出、断连或进入失败隔离时，立即归零 `inFlightChunkBytes`。

### 3.2 CPU 压力与单连接背压正交分离建模

#### 模型 1：`CpuPressureModel`（全服单例，主线程每 tick 更新）
- 采样：`TickEvent.ServerTickEvent` `START` 记 `System.nanoTime()`，`END` 算 `tickMs = (end - start) / 1e6`。
- 平滑：$\text{msptEma} = 0.15 \cdot \text{tickMs} + 0.85 \cdot \text{msptEma}$（单次异常毛刺先钳位在 `[0.1, 200.0] ms`，防止单次 GC 停顿把 EMA 打穿）。
- 三态滞回：
  - `CPU_NORMAL` → `CPU_ELEVATED`：`msptEma >= cpuHighMspt`（默认 `35.0 ms`）持续 `>= 5 tick`
  - `CPU_ELEVATED` → `CPU_NORMAL`：`msptEma <= cpuLowMspt`（默认 `25.0 ms`）持续 `>= 20 tick`
  - `CPU_ELEVATED` → `CPU_CRITICAL`：`msptEma >= cpuCriticalMspt`（默认 `45.0 ms`）持续 `>= 5 tick`
  - `CPU_CRITICAL` → `CPU_ELEVATED`：`msptEma <= cpuHighMspt`（`35.0 ms`）持续 `>= 20 tick`

#### 模型 2：`ConnectionBackpressureModel`（单连接独立实例）
- 三态滞回（配置严格满足 `warnResume < warnTrigger < pauseResume < pauseTrigger`）：
  - **`NET_PAUSED`**：`!writable` **或** `inFlightChunkBytes >= backpressurePauseBytes`（默认 `512 KiB`）
    - 恢复到 `NET_THROTTLED`：`writable == true` **且** `inFlightChunkBytes <= backpressureResumeBytes`（默认 `256 KiB`）
  - **`NET_THROTTLED`**：`headroom < highWater / 2` **或** `inFlightChunkBytes >= backpressureWarnBytes`（默认 `192 KiB`）
    - 恢复到 `NET_HEALTHY`：`writable == true` **且** `headroom >= highWater * 3 / 4` **且** `inFlightChunkBytes <= backpressureWarnResumeBytes`（默认 `128 KiB`）
  - **`NET_HEALTHY`**：上述均未触发。

#### 正交组合决策矩阵（`preset = auto`）

| 全服 CPU 态 \ 单连接网络态 | `NET_HEALTHY` | `NET_THROTTLED` | `NET_PAUSED` |
|---|---|---|---|
| **`CPU_NORMAL`** | 压缩 **6 级**，全服配额 `1.0x`，单连接 `1.0x` | 压缩 **6 级**，单连接字节配额 `0.5x` | 压缩 **6 级**，**暂停推送该连接区块** |
| **`CPU_ELEVATED`** | 压缩 **2 级**（省 CPU），全服配额 `1.0x`，单连接 `1.0x` | 压缩 **6 级**（网络优先），单连接 `0.5x` | 压缩 **6 级**，**暂停推送该连接区块** |
| **`CPU_CRITICAL`** | 压缩 **2 级**，全服出口总配额缩放 **`0.75x`** | 压缩 **6 级**，全服 `0.75x` 且单连接 `0.5x` | 压缩 **6 级**，**暂停推送该连接区块** |

> **关键设计不变量**：**网络拥塞永远优先于 CPU 降压缩**——绝不在一条已经背压的连接上切 2 级压缩（那会多发 14% 流量，进一步恶化拥塞）。

---

## 4. 全服公平调度（DRR）与预算层级关系（P0-2 & P1-6）

### 4.1 预算三层层级与超大包债务规则（彻底消除预算矛盾）
1. **配置不变量（强制钳位）**：
   - `minChunkBudgetPerTick <= maxChunkBudgetPerTick <= globalMaxChunksPerTick`
   - `maxChunkBytesPerTick <= globalMaxBytesPerTick`
2. **正常区块（`chunkBytes <= maxChunkBytesPerTick`）**：
   - 必须同时满足：玩家 `chunkDeficit >= 1`、玩家 `byteDeficit >= chunkBytes`、全服本 tick 剩余 `globalChunksLeft >= 1` 且 `globalBytesLeft >= chunkBytes`。
3. **超大区块单包例外（`chunkBytes > maxChunkBytesPerTick`，如 600 KiB ~ 2 MiB 复杂模组区块）**：
   - 正常判断会永远放不出去（饥饿），v1 的“每玩家强制放 1 个”又会击穿全服上限。
   - **v2 债务借支规则**：
     - 全服维护跨 tick 结转的 `long globalByteDebt`（初始 0）。
     - 每个 tick 开始时，先用本 tick 总额度偿还历史债务：`effectiveGlobalBytes = max(0, scaledGlobalMaxBytesPerTick - globalByteDebt)`，同时 `globalByteDebt = max(0, globalByteDebt - scaledGlobalMaxBytesPerTick)`。
     - 当轮询到的某玩家队首区块 $c$ 为超大包（$s > \text{maxChunkBytesPerTick}$）：
       - 仅当 `oversizedSentThisTick == 0` **且** `globalByteDebt == 0` **且** `globalChunksLeft >= 1` 时放行该包（**全服每 tick 最多放行 1 个超大包**）；
       - 若 $s > \text{globalBytesLeft}$，超出部分 `s - globalBytesLeft` 记入 `globalByteDebt`（由后续 tick 偿还），同时清零本 tick 剩余 `globalBytesLeft` 与该玩家 `byteDeficit`。
   - **数学保证**：任意超大包在有限 tick 内必然发出（**零饥饿**），且跨 tick 的长期平均出口速率严格不超过 `globalMaxBytesPerTick`（**无上限矛盾**）。

### 4.2 Deficit Round Robin (DRR) 算法步骤（每 tick 主线程执行）

1. **筛选活跃队列集合 $A$**：
   - 仅包含 `!queue.isEmpty()` 且 `backpressure != NET_PAUSED` 且 `!isolated` 的玩家；
   - **`NET_PAUSED` 的玩家不累加 deficit**（防止恢复瞬间一次性泄洪）。
2. **计算每玩家目标需求**：
   - 若 `drainTargetTicks > 0`：`left = max(8, drainTargetTicks - session.drainTicks)`，`needChunks[i] = clamp(ceil(queue.size / left), minChunkBudgetPerTick, maxChunkBudgetPerTick)`；
   - 若 `drainTargetTicks == 0`：`needChunks[i] = minChunkBudgetPerTick`。
3. **计算全服本 tick 可用配额与单玩家 Quantum**：
   - `G_c = round(globalMaxChunksPerTick * cpuScale)`；`G_b = effectiveGlobalBytes`；
   - 若 $\sum needChunks[i] \le G_c$，则 `qChunks[i] = needChunks[i]`；
   - 否则（竞争态）：
     - 若 $|A| \le G_c$：每人先保底 `floor = min(minChunkBudgetPerTick, G_c / |A|)`，剩余按 `needChunks[i]` 权重比例分配；
     - 若 $|A| > G_c$（极端多人并发，如 120 人同时传送而 `G_c = 96`）：从 `rrCursor` 开始连续选取 `G_c` 个玩家每人分得 `1` 个区块配额，下 tick `rrCursor` 向前推进，保证**绝对无饥饿**。
   - 字节 Quantum：`baseByteQ = min(maxChunkBytesPerTick, G_b / |A|)`；处于 `NET_THROTTLED` 的玩家取 `0.5 * baseByteQ`，其让出的字节额度平分给同 tick 内的 `NET_HEALTHY` 玩家（不超过 `maxChunkBytesPerTick`）。
4. **累加赤字并执行 DRR 轮询**：
   - 对每个 $i \in A$：`chunkDeficit[i] = min(maxChunkBudgetPerTick, chunkDeficit[i] + qChunks[i])`，`byteDeficit[i] = min(2 * maxChunkBytesPerTick, byteDeficit[i] + qBytes[i])`。
   - 从 `rrCursor` 起循环遍历 $A$，每次只尝试给当前玩家发 **1 个区块**（队尾弹出最近区块，发送后扣减 `chunkDeficit`、`byteDeficit`、`globalChunksLeft`、`globalBytesLeft`），直到本轮无人可发或全服配额耗尽。
   - 推进 `rrCursor = (rrCursor + 1) % max(1, |A|)`；队列排空的玩家立即清零 `chunkDeficit` / `byteDeficit`。
5. **发送失败处理**：
   - 若 `sink.dispatch(...)` 返回 `SEND_CLOSED`：直接清理该玩家队列并记 `chunkClosedDrops`。
   - 若返回 `SEND_FAILED`：停止该玩家排空，调用 `FailureIsolation` 清队 + 标记隔离 + 断开坏连接（不影响同 tick 其他健康玩家）。

---

## 5. 四大完整生命周期时序图（P0-3）

### 5.1 玩家登录初始区块洪峰（`TRIGGER_LOGIN`）

```mermaid
sequenceDiagram
    participant C as Client
    participant MC as Server/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant SCH as FairChunkScheduler

    C->>MC: Login Handshake + LoginCompressionPacket
    MC->>C: setupCompression(negotiatedThreshold)
    MC->>EV: PlayerLoggedInEvent
    EV->>EV: NetTuning.installFlushHandler(pipeline)
    alt triggers.throttleLoginBurst == true
        EV->>SCH: openSession(player, TRIGGER_LOGIN, dimGen++)
    end
    Note over MC,MIX: 待验证: 首批区块是在 PlayerLoggedInEvent 之前还是之后发送
    MC->>MIX: send(LevelChunkWithLightPacket) x N
    MIX->>SCH: enqueue(chunk, dimGen)
    alt 落在 instantRadiusChunks (7x7)
        SCH-->>MIX: ENQ_INSTANT (立即放行)
        MIX->>C: 直发脚下区块
    else 外圈区块
        SCH-->>MIX: ENQ_QUEUED (入队，ci.cancel)
    end
    loop ServerTickEvent.END (每 tick)
        EV->>SCH: drainTick(DRR + Backpressure)
        SCH->>C: Connection.send(chunk) + 记录 inFlightChunkBytes
    end
    SCH->>EV: 队列空且观测窗结束 -> SnapshotStore.writeAsync
```

### 5.2 同维度传送与连续传送（`TRIGGER_TELEPORT`）

```mermaid
sequenceDiagram
    participant MC as ServerPlayer/ChunkMap
    participant MIX as SGP_Mixin
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler
    participant C as Client

    MC->>MC: teleportTo(x2, y2, z2) (位移 > 32 格)
    MC->>MIX: 同 tick 推送首个 LevelChunkWithLightPacket
    MIX->>MON: ensureSessionForBurst(player)
    MON->>MON: 检测到距上 tick 位置 > 32 格
    opt 上一次同维度窗口仍在运行 (连续传送)
        MON->>SCH: pruneFarChunks(player, keepRadius = (viewDist + 2) * 16)
        Note over SCH: 保留新视距内已排队区块，仅裁掉视距外旧区块
        MON->>MON: finish(prevSession)
    end
    MON->>SCH: openSession(player, TRIGGER_TELEPORT, same dimGen)
    MIX->>SCH: enqueue(chunk) (同坐标 O(1) 替换旧包)
    opt 原版卸载旧区域区块
        MC->>MIX: send(ForgetLevelChunkPacket(cx, cz))
        MIX->>SCH: cancelQueuedChunk(player, cx, cz) [O(1) 抵消]
        MIX->>C: 放行 ForgetLevelChunkPacket
    end
    loop ServerTickEvent.END
        MON->>SCH: drainTick(DRR) -> Connection.send(chunk)
    end
```

### 5.3 跨维度传送（`TRIGGER_DIMENSION`）

```mermaid
sequenceDiagram
    participant MC as ServerPlayer/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler
    participant C as Client

    MC->>C: ClientboundRespawnPacket (客户端清空旧维度所有区块)
    MC->>EV: PlayerChangedDimensionEvent (与发包口双保险)
    EV->>MON: onDimensionChanged(player)
    MON->>SCH: dropAllChunks(player) + dimGen++
    Note over SCH: 旧维度所有排队区块立即丢弃，generation 递增杜绝残留
    MON->>MON: finish(prevSession, droppedChunks)
    MON->>SCH: openSession(player, TRIGGER_DIMENSION, new dimGen)
    MC->>MIX: 新维度 LevelChunkWithLightPacket
    MIX->>SCH: enqueue(chunk, new dimGen)
    loop ServerTickEvent.END
        MON->>SCH: drainTick(DRR) (丢弃任何 gen != currentGen 的异常残留)
        SCH->>C: Connection.send(newDimChunk)
    end
```

### 5.4 死亡重生（`TRIGGER_RESPAWN`）

```mermaid
sequenceDiagram
    participant MC as PlayerList/ChunkMap
    participant EV as TnpEvents
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler
    participant C as Client

    MC->>EV: PlayerRespawnEvent (新 ServerPlayer 实例)
    EV->>MON: onRespawn(newPlayer)
    alt 跨维度重生
        MON->>SCH: dropAllChunks(uuid) + dimGen++
    else 同维度重生
        MON->>SCH: pruneFarChunks(newPlayer, keepRadius)
    end
    alt triggers.throttleRespawnBurst == true
        MON->>SCH: openSession(newPlayer, TRIGGER_RESPAWN, dimGen)
    end
    Note over EV,C: 注意: Respawn 后 Connection 复用同一 Channel，无需重装 FlushConsolidationHandler
    MC->>C: 新位置脚下 7x7 直通，外圈经 DRR 平滑下发
```

---

## 6. 动态压缩 `Deflater` 生命周期、线程归属与协议安全（P0-4）

### 6.1 线程归属与无锁设计
- **`CompressionEncoder` 实例与 `tnp$deflater`**：每个 TCP 连接独享 1 个 `CompressionEncoder` 实例，由 Netty 保证该连接所有 `encode()` 在**同一个 EventLoop 线程**上串行执行——**无多线程竞争，无需任何锁**。
- **`NetTuning.INPUT_BUFFER`**：`ThreadLocal<byte[]>`（单线程上限 `1 MiB`，超限走一次性分配），归属各 EventLoop 线程。
- **跨线程读配置/策略**：主线程通过 `volatile Settings.Snapshot` 与 `volatile AdaptivePolicy` 发布不可变快照；EventLoop 线程仅做无锁 `volatile` 读。

### 6.2 `Deflater` 状态机与在线热重载生效方式
1. **初始化（`<init>(int threshold)`）**：
   - `@Redirect` 捕获 `new Deflater()` 保存到 `this.tnp$deflater`（继续沿用 1.2.5-p4“零 `@Shadow` 字段”原则，规避 ForgeGradle/MixinGradle 字段 refmap 缺失）；
   - 记录 `this.tnp$negotiatedThreshold = threshold`（协议下界，绝不可低于它）；
   - 记录 `this.tnp$activeLevel = initialLevel`；初始化 `this.tnp$lastSwitchNanos = 0L`。
2. **每包 `encode()` 热路径**：
   - 若 `!NetTuning.compressionTakeover()`（例如 `/tnp reload` 关闭了 `network.enabled` 或将 `normalCompressionLevel` 设为 `-1`）：
     - 若 `this.tnp$activeLevel != Deflater.DEFAULT_COMPRESSION`：先执行一次 `this.tnp$deflater.setLevel(Deflater.DEFAULT_COMPRESSION); this.tnp$activeLevel = Deflater.DEFAULT_COMPRESSION;`，再 `return` 交还原版 `encode`，**确保关闭接管后原版确实回到 6 级而非卡在旧级别**。
   - 计算热重载生效阈值：`int threshold = Math.max(this.tnp$negotiatedThreshold, cfg.network.compressionThreshold);`
   - 若 `size < threshold`：直接调用内联 `writeVarInt(out, 0)` + `out.writeBytes(msg)`（零 `FriendlyByteBuf` 分配），记录 `NetStats.recordPassthrough(wireBytes)`，`ci.cancel()`。
   - 若 `size >= threshold`：
     - 查询本连接目标级别 `int target = NetTuning.targetLevelFor(ctx.channel(), cfg)`（结合 `AdaptivePolicy` 与本连接背压态）；
     - **防抖切换**：当 `target != tnp$activeLevel` 且满足（`target > tnp$activeLevel` 拥塞急救立即切 **或** 距上次切换 ≥ 1 秒）时，调用 `this.tnp$deflater.setLevel(target); this.tnp$activeLevel = target;`；
     - 执行 `setInput` → `finish` → `deflate` 循环，`finally` 中**无条件 `this.tnp$deflater.reset()`**；
     - 记录 `NetStats.recordCompressed(target, size, compressedBytes, wireBytes, elapsedNanos)`，`ci.cancel()`。
3. **释放与防泄漏**：
   - `tnp$deflater` 与原版 `CompressionEncoder` 持有的是同一对象引用，本模组**不额外调用 `end()`**，完全沿用原版生命周期（原版在 `handlerRemoved` 时是否显式 `end()` 标注为**待验证**）。

### 6.3 协议安全验证方案
- **不变量 1（zlib 头一致）**：始终使用 `nowrap = false`（标准 zlib 头 + Adler-32 校验），绝不使用 raw deflate。
- **不变量 2（阈值下界）**：生效阈值恒满足 `effectiveThreshold >= negotiatedThreshold`，杜绝客户端 `Badly compressed packet - size below threshold`。
- **L1 单元测试**：构造单 `Deflater` 实例，连续 1,000 次在 `6 → 2 → 4 → 6 → 1 → 6` 间动态调用 `reset()` + `setLevel()` + `finish()` 压缩随机/区块样本，再用 `Inflater` 解压逐字节比对，断言 0 异常、100% 还原。
- **L3 实机协议测试**：真实 `minecraft-protocol@1.68.0` 客户端在连续传送过程中，服务端反复执行 `/tnp preset low_cpu` ↔ `/tnp preset narrowband` ↔ `/tnp reload`（切换 `compressionThreshold = 256 ↔ 1024`），断言 0 解码断线、0 `incorrect header check`。

---

## 7. `AdaptiveController` 状态机、自动降级与异常恢复（P2-9）

```mermaid
stateDiagram-v2
    [*] --> BYPASSED : general.enabled=false 或 Compat让出
    [*] --> ACTIVE_AUTO : preset=auto
    [*] --> STATIC_LOCKED : preset=balanced/low_cpu/narrowband

    ACTIVE_AUTO --> DEGRADED_STATIC : 连续故障 >= 5 次\n(传感器异常/NaN/Netty抛错)
    DEGRADED_STATIC --> ACTIVE_AUTO : 连续健康 >= 200 tick (10s)\n或 /tnp reload
    ACTIVE_AUTO --> STATIC_LOCKED : /tnp preset <固定预设>
    STATIC_LOCKED --> ACTIVE_AUTO : /tnp preset auto
    ACTIVE_AUTO --> BYPASSED : enabled=false
    STATIC_LOCKED --> BYPASSED : enabled=false
    DEGRADED_STATIC --> BYPASSED : enabled=false
    BYPASSED --> ACTIVE_AUTO : enabled=true & preset=auto
    BYPASSED --> STATIC_LOCKED : enabled=true & 固定预设
```

- **降级触发条件**：
  1. Tick 耗时采样出现非法值（`< 0`、`NaN`、单次异常跳转 `> 30,000 ms` 连续出现）或传感器调用抛异常；
  2. Netty 公开状态读取在多个连接上连续抛 `RuntimeException`（累计 ≥ 5 次）。
- **降级行为（`DEGRADED_STATIC`）**：
  - 自动退回安全静态策略（固定压缩 `6` 级、禁用动态降压缩、区块调度按固定 `balanced` 参数运行），限流打印 1 条 `WARN` 并在 `/tnp status` 显式标出 `自适应状态: 已降级（原因：...）`。
- **自动恢复**：
  - 降级期间持续做轻量健康探针；连续 `200 tick`（10 秒）无新异常，或管理员执行 `/tnp reload` 时自动清零故障计数并恢复 `ACTIVE_AUTO`。

---

## 8. 独立性能基准测试工具设计（`tnp-bench` v2）（P2-10）

基于现有 `tnp-bench-p4/scripts/` 独立演进为 `tnp-bench-v2/`（不打进模组 JAR，零生产耦合）：

### 8.1 组件结构
- `orchestrator.py`：统一管理服务端冷启动、配置注入、预热轮剔除、场景编排、超时回收与端口清理。
- `bots.js`（Node.js + `minecraft-protocol@1.68.0`）：
  - 支持 1~32 并发协议机器人；
  - 新增 `--throttle-bot <id>:<kbps>` 能力：利用 Node `socket.pause()` / 令牌桶 `setTimeout(resume)` 精准模拟单个弱网慢客户端（用于 S9）。
- `sampler.py`：
  - OS/JVM 指标：`/proc/<pid>/stat`（10 Hz CPU）、`VmRSS`、`-Xlog:gc*` 全量 GC 停顿；
  - **补齐 1.2.5-p4 单 tick 尖峰盲区**：除 `/forge tps` 外，每秒轮询 `/tnp status` 解析 `msptEma` 与**最近 1 秒单 tick 最大耗时（`maxTickMs`）**，真实衡量单 tick 尖峰压降。
- `analyze.py`：输出机器可读 `summary.json` + Markdown 对照报告，自动校验验收红线（如 S8 窄带 `wireBytes` 增幅 ≤ +2%）。

### 8.2 2.0 基准场景矩阵（保留 S1~S6 + 新增 S7~S10）

| 场景 | 内容 | 验证目标 |
|---|---|---|
| S1~S6 | 沿用 1.2.5-p4（单人连传 / 4人同区 / 4人分区 / 跨维度 / 实体增删 / 实体区传送） | 回归对比，确保无退化 |
| **S7** | **8~12 机器人同时登录洪峰**（冷连入服） | 验证登录突发调度压降客户端瞬时峰值 ≥ 65%，且全服 DRR 公平分配无饿死 |
| **S8** | **20 Mbps / 25 ms RTT WAN 窄带对照**（`tc netem` on `lo`） | 验证 2.0 `auto` / `narrowband` 相比原版 `wireBytes` 增幅 **≤ +2%**（彻底消除 1.2.5-p4 的 `+14%` 负收益） |
| **S9** | **不对称慢客户端背压**（1 机器人限速 1 Mbps，3 机器人全速，4 人同时传送） | 验证慢客户端触发 `NET_PAUSED`，3 个健康客户端地形到位 P50 劣化 **< 10%**，服务端堆无异常飙升 |
| **S10** | **低核受限容器对照**（`--cpus=2` 或 `taskset -c 0,1`） | 验证 2 核高负载下 `auto` 正确切至 2 级压缩，实测 MSPT P95 / `maxTickMs` 明显改善 |
| **Soak** | **30 分钟长跑 + 定时踢出重连**（对比原版基线） | 堆曲线与原版平台一致、0 泄漏、0 异常、队列与在途计数归零 |

---

## 9. 配置全量清单、默认值一致性审查与边界问题审计

### 9.1 2.0 配置全量表（`configVersion = 2`）

| Section | Key | 默认值 | 范围 | 说明 |
|---|---|---|---|---|
| `general` | `configVersion` | `2` | `2` | 配置结构版本；检测到无此键或 `<2` 时自动备份旧文件为 `.v1.bak` |
| `general` | `enabled` | `true` | bool | 总开关（关闭 = 全线程透明，含非主线程断连保护） |
| `general` | `preset` | `"auto"` | `auto` / `balanced` / `low_cpu` / `narrowband` | 预设模式（`/tnp preset` 可运行期切换） |
| `general` | `metricsEnabled` | `true` | bool | 是否统计 S2C 包分布 |
| `triggers` | `teleportDistanceThreshold` | `32.0` | `8.0 ~ 512.0` | 单 tick 位移触发阈值（格） |
| `triggers` | `minTeleportIntervalMs` | `500` | `0 ~ 10000` | 连续触发防抖间隔（ms） |
| `triggers` | `throttleLoginBurst` | `true` | bool | 是否纳管玩家登录初始区块洪峰 |
| `triggers` | `throttleRespawnBurst` | `true` | bool | 是否纳管玩家死亡重生区块洪峰 |
| `chunk_scheduler` | `minChunkBudgetPerTick` | `2` | `0 ~ 64` | 单玩家每 tick 最低区块下限（0 = 关闭区块节流） |
| `chunk_scheduler` | `drainTargetTicks` | `40` | `0 ~ 200` | 目标排空时长（tick；0 = 退回固定速率） |
| `chunk_scheduler` | `maxChunkBudgetPerTick` | `48` | `1 ~ 256` | 单玩家每 tick 区块数上限 |
| `chunk_scheduler` | `maxChunkBytesPerTick` | `393216` | `32768 ~ 4194304` | 单玩家每 tick `estimatedPayloadBytes` 上限（默认 `384 KiB`） |
| `chunk_scheduler` | `globalMaxChunksPerTick` | `96` | `8 ~ 1024` | 全服每 tick 区块总出口上限 |
| `chunk_scheduler` | `globalMaxBytesPerTick` | `1572864` | `65536 ~ 16777216` | 全服每 tick `estimatedPayloadBytes` 总上限（默认 `1536 KiB` = `1.5 MiB`） |
| `chunk_scheduler` | `instantRadiusChunks` | `3` | `0 ~ 16` | 脚下直通半径（区块，3 = 7x7） |
| `chunk_scheduler` | `teleportWindowTicks` | `40` | `0 ~ 200` | 突发窗口维持时长（tick） |
| `chunk_scheduler` | `maxQueuedChunks` | `1024` | `64 ~ 8192` | 单玩家区块队列上限 |
| `chunk_scheduler` | `sortByDistance` | `true` | bool | 惰性按距离由近到远排序 |
| `chunk_scheduler` | `maxBackpressurePauseTicks` | `200` | `40 ~ 1200` | 单连接持续 `NET_PAUSED` 超过此时长（默认 10s）后停止扩窗等待，交由原版连接超时兜底 |
| `adaptive` | `cpuLowMspt` | `25.0` | `5.0 ~ 80.0` | CPU 恢复正常低水位（ms） |
| `adaptive` | `cpuHighMspt` | `35.0` | `10.0 ~ 95.0` | CPU 紧张高水位（ms） |
| `adaptive` | `cpuCriticalMspt` | `45.0` | `15.0 ~ 120.0` | CPU 临界缩放水位（ms） |
| `adaptive` | `backpressureWarnResumeBytes` | `131072` | `16384 ~ 2097152` | `THROTTLED -> HEALTHY` 恢复水位（`128 KiB`） |
| `adaptive` | `backpressureWarnBytes` | `196608` | `32768 ~ 4194304` | `HEALTHY -> THROTTLED` 触发水位（`192 KiB`） |
| `adaptive` | `backpressureResumeBytes` | `262144` | `65536 ~ 4194304` | `PAUSED -> THROTTLED` 恢复水位（`256 KiB`） |
| `adaptive` | `backpressurePauseBytes` | `524288` | `131072 ~ 8388608` | `THROTTLED -> PAUSED` 触发水位（`512 KiB`） |
| `network` | `enabled` | `true` | bool | 网络栈调优总开关 |
| `network` | `normalCompressionLevel` | `6` | `-1, 1~9` | 正常/拥塞时的压缩级别（`-1` = 保持原版不接管） |
| `network` | `burstCompressionLevel` | `2` | `1~9` | CPU 紧张且链路健康时的快速压缩级别 |
| `network` | `compressionThreshold` | `256` | `64 ~ 65536` | 最小压缩阈值（支持热重载，不低于握手协商值） |
| `network` | `flushConsolidate` | `true` | bool | 登录后启用 Netty Flush 合并 |
| `network` | `flushConsolidateAfter` | `16` | `2 ~ 256` | Flush 合并触发次数 |
| `network` | `forceCompressionOverride` | `false` | bool | 检测到 Krypton 系时是否强制接管 |
| `diagnostics` | `snapshotBeforeSeconds` / `After` | `5` / `5` | `0 ~ 10` | 快照前后窗口（秒） |
| `diagnostics` | `autoSnapshot` / `snapshotAsync` | `true` / `true` | bool | 异步落盘开关（`snapshotAsync=false` = 跳过落盘，主线程永不写盘） |
| `diagnostics` | `maxSnapshotBytes` / `keepSnapshotFiles` / `snapshotQueueCapacity` | `1048576` / `50` / `128` | 同 1.2.5-p4 | 快照体积、保留数、异步队列上限 |

### 9.2 配置默认值一致性与边界审计结论
1. **默认数值链路全校验**：
   - 区块数：`min (2) <= max (48) <= global (96)` ✅
   - 字节数：`playerMax (384 KiB) <= globalMax (1536 KiB)` ✅（4 人并发刚好满载，不互相挤压）
   - CPU 水位：`low (25.0) < high (35.0) < critical (45.0)` ✅（每档 10 ms 滞回）
   - 背压水位：`warnResume (128 KiB) < warn (192 KiB) < pauseResume (256 KiB) < pause (512 KiB)` ✅（修复了 v1 中 `resume(256) > warn(128)` 无显式低滞回的问题）
   - 压缩级别：`burst (2) <= normal (6)` ✅
   - **运行时交叉校验**：`Settings.reload()` 在构造不可变快照时若发现用户手改导致顺序倒置（如 `cpuLow >= cpuHigh` 或 `globalMaxBytes < playerMaxBytes`），自动按约束钳位并打 `WARN` 日志，绝不静默失效。
2. **饥饿、公平性失效与跨维度残留审计**：
   - **人数超全服区块上限（$|A| > G_c$）**：DRR `rrCursor` 跨 tick 轮转，保证最坏每 $\lceil |A| / G_c \rceil$ tick 获得一次发包机会，**无饥饿**。
   - **超大模组区块**：通过 `globalByteDebt` 单包例外机制放行并由后续 tick 偿还，**无饥饿且不破坏长期速率上限**。
   - **死链接 / 长期背压防死锁**：若玩家持续 `NET_PAUSED` 超过 `maxBackpressurePauseTicks`（默认 200 tick = 10s），**绝不**强行向已堵塞通道 `flushChunks`（那会把内存彻底打爆），而是停止续期、记日志并保持暂停，等待连接恢复可写或原版 30s KeepAlive 超时断连清理。
   - **跨维度旧队列残留**：每个 `QueuedChunk` 绑定整型 `dimensionGeneration`；跨维度时同时在 `PlayerChangedDimensionEvent` 与发包口/tick `dimChanged` 触发 `dropAllChunks + generation++`，排空时额外校验 `chunk.generation == currentGeneration`，实现双重兜底零残留。

---

## 10. Mixin 注入点与 Forge 47.4.29 API 核对清单

严格区分 **已从 1.2.5-p4 源码/实测确认** 与 **待验证（编码前必须用 `javap` / Forge 47.4.29 实机核对）**：

### 10.1 已确认可用的 API 与 Mixin 注入点
- `ServerGamePacketListenerImpl#send(Packet, PacketSendListener)`（HEAD, cancellable=true）— 1.2.5-p4 已通过 `reobfJar` + `verifyRefmap` + 实机验证。
- `CompressionEncoder#<init>(int)`（`@Redirect NEW Deflater` + `@Inject RETURN`）与 `CompressionEncoder#encode(ChannelHandlerContext, ByteBuf, ByteBuf)`（HEAD, cancellable=true, require=0）— 1.2.5-p4 已验证。
- Forge 事件：`RegisterCommandsEvent`、`TickEvent.ServerTickEvent`（`Phase.START` / `Phase.END`）、`PlayerEvent.PlayerLoggedInEvent`、`PlayerEvent.PlayerLoggedOutEvent`、`ModConfigEvent.Reloading`、`ServerStoppedEvent` — 1.2.5-p4 已使用。
- 安全底线 API：`Connection#isConnected()`（volatile 链）、`ServerPlayer#hasDisconnected()`、`FlushConsolidationHandler(int, boolean)` — 1.2.5-p4 字节码已审查。
- 已知待修复隐患（1.2.5-p4 源码实证）：
  - `ServerGamePacketListenerImplMixin.java:198` 对 `kind == PacketKind.CHUNK` 直接强转 `(ClientboundLevelChunkWithLightPacket)`，2.0 改为显式 `instanceof`；
  - `PacketKind.java` 遗漏 `ClientboundTeleportEntityPacket` 与 `ClientboundSetEquipmentPacket`，2.0 补齐至 `classify` 与 `isLifecycleLeaf`。

### 10.2 待验证项（编码启动前必须核对，不假装已验证）

| 编号 | 待验证项 | 验证方法 | 若不符合预期时的备选方案 |
|---|---|---|---|
| **V1** | `ClientboundLevelChunkWithLightPacket#getChunkData().getReadBuffer().readableBytes()` 在 MC 1.20.1 中的精确签名，以及调用 `getReadBuffer()` 是否新建包装或修改共享 `ByteBuf` 的 `readerIndex` | `javap -c` 检查 `ClientboundLevelChunkPacketData` 字节码 | 若 `getReadBuffer()` 有副作用或仅返回新分配，改读公开数组长度或安全只读估算方法；最坏回退固定估算值并标注 |
| **V2** | `PlayerEvent.PlayerLoggedInEvent` 与原版 `ChunkMap#updatePlayerStatus` 首次推送初始区块包的先后顺序 | Forge 47.4.29 源码/实机加调试日志核对 | 若首批区块早于 `PlayerLoggedInEvent` 发送，在 `ServerGamePacketListenerImplMixin` 首次见到新玩家 `CHUNK` 包时自动开启 `TRIGGER_LOGIN` 会话（`FlushConsolidationHandler` 仍坚持在 `PlayerLoggedInEvent` 安装以保登录压缩协商安全） |
| **V3** | `PlayerEvent.PlayerRespawnEvent` 与 `PlayerEvent.PlayerChangedDimensionEvent` 在 Forge 47.4.29 中相对 `ClientboundRespawnPacket` 与新维度区块发送的时序 | Forge 47.4.29 实机日志核对 | 保留发包口 `ensureSessionForBurst` 的 `dimChanged` 判定作为主路径，事件回调作为同步兜底，确保两处幂等 |
| **V4** | `PacketSendListener#onSuccess()` 在 1.20.1 `Connection#doSendPacket` 中是否在 Netty `ChannelFuture` 真正写出完成后回调 | `javap -c` 检查 `net.minecraft.network.Connection` | 若 `onSuccess()` 仅在入队时调用，则改用登录后挂载的轻量 `ChannelOutboundHandler` 仅对区块包写回调，或仅以公开 Netty `isWritable()` + `bytesBeforeUnwritable()` 作为主信号 |
| **V5** | Forge 47.4.29 `ServerConnectionListener` 对 Netty `Channel` 配置的默认 `WriteBufferWaterMark` 实际数值 | 实机启动日志打印 `channel.config().getWriteBufferHighWaterMark()` / `LowWaterMark()` | 若默认高水位过低（如 64 KiB 频繁触发误判），调优 `NET_THROTTLED` 的 `headroom` 比例阈值，仍不修改通道默认水位 |
| **V6** | 原版 `CompressionEncoder` 在 `handlerRemoved` 时是否显式调用 `deflater.end()` | `javap -c` 检查 `CompressionEncoder` | 若原版已调用，本模组绝不重复调用；若原版未调用，评估是否在 `handlerRemoved` 安全释放以防 native 内存滞留 |
