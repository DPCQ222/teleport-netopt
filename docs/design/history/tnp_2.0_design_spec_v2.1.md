# Teleport NetOpt 2.0.0 Engineering Design Specification v2.1

> **文档状态**：v2.1 架构修订版（等待人工审查；**未修改任何生产源码，未启动编码**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **平台约束**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不改协议）  
> **保留的六大升级方向**：① 闭环自适应 + 预设兜底；② 双维区块调度 + 全服公平 + 背压 + `Forget` 抵消；③ 动态压缩 + 协议安全热重载；④ 移除 `entity_track` 与 `TeleportAck`、保留断连/隔离安全底线；⑤ 统一纳管传送/跨维度/重生/登录突发；⑥ `configVersion=2` 配置迁移与强化 `/tnp` 可观测性。

---

## 1. v2 → v2.1 修订溯源表

| 编号 | 级别 | 修订项 | 变更原因 | 影响范围 |
|---|---|---|---|---|
| V21-1 | **P0** | **压缩阈值按连接固定，`/tnp reload` 仅对新连接生效**；明确区分“压缩阈值”与“压缩等级” | 1.20.1 压缩阈值是登录阶段协商的帧协议边界，运行期对已有连接篡改阈值存在代理/严格客户端兼容性隐患；而压缩等级仅改变 RFC 1950 zlib 内部编码努力度，可安全在线切换 | `mixin/CompressionEncoderMixin`, `net/NetTuning`, `command/TnpCommand`, 第 5 节 |
| V21-2 | **P0** | **移除脚下 7×7 直通绕过，改为 P0 / P1 / P2 三级优先级调度** | 直通（`ENQ_INSTANT`）会绕过全服硬上限与单连接背压：12 人同时登录时 `12×49=588` 个区块会瞬间击穿全服出口预算 | `core/ChunkPriority`, `core/FairChunkScheduler`, `core/PlayerChunkQueue`, `config`, 第 4、6 节 |
| V21-3 | **P0** | **重审 DRR 与超大区块债务**：区分 Tier-1（超单玩家上限）与 Tier-2（超全服上限）超大包、增加债务偿还期正常流保护、放弃无证明的“绝对零饥饿”宣称、补充两套逐 tick 数值模拟 | v2 未区分单玩家与全服两级超大包，连续 Tier-2 超大包可能长期挤压正常玩家，且混淆了长期速率、服务公平性与排空时间三类指标 | `core/FairChunkScheduler`, 第 4 节 |
| V21-4 | **P1** | **重定义 `wireBytes`**：拆分为 `protocolFrameBytes`（模组内可精确计算）与 `actualOutboundBytes`（OS/客户端基准侧实测） | `CompressionEncoder` 无法感知加密层、第三方出站 Handler 与 TCP/IP 协议栈开销，原 `wireBytes` 定义不严谨 | `net/NetStats`, `/tnp net`, 第 2、8 节 |
| V21-5 | **P1** | **精确重述 `PlayerChunkQueue` 复杂度**：逐操作区分最坏 `O(n)`、期望/均摊 `O(1)` 与惰性排序 `O(n log n)` | 避免笼统宣称“O(1) 队列”，明确 Swap-Remove、扩容与重排的真实开销 | `core/PlayerChunkQueue`, 第 3.2 节 |
| V21-6 | **P1** | **修正 `AdaptiveController` 的 `/tnp reload` 恢复逻辑** | v2 在 `DEGRADED_STATIC` 下执行 `/tnp reload` 会无条件回到 `ACTIVE_AUTO`，忽略新配置里的静态预设或 `enabled=false` | `core/AdaptiveController`, 第 7.2 节 |
| V21-7 | **P1** | **重审 `ThreadLocal` 压缩缓冲生命周期与内存上限** | `1 MiB` 缓冲在 2–3 GiB G1GC 堆中属巨型对象（Humongous），且多 IO 线程只增不减可常驻数十 MiB；现收紧上限至 `256 KiB` 并加空闲缩容与关服代际释放 | `net/NetTuning`, 第 5.3 节 |
| V21-8 | **P1** | **明确 `minTeleportIntervalMs` 与连续传送会话合并的关系** | 1.2.5-p4 在 `dt < minTeleportIntervalMs` 时直接跳过检测，若窗口内紧接跨维度传送会漏丢旧维度队列；v2.1 规定跨维度/重生强制绕过防抖，同维度防抖期内做会话合并并按需裁剪远端区块 | `diag/TeleportMonitor`, 第 6.5 节 |
| V21-9 | **P1** | **补齐 S7～S10 可重复采样口径与量化验收条件** | 明确每项指标的采集源、采样频率、冷热轮剔除与通过阈值，不虚构任何实测结果 | `tnp-bench` v2, 第 8 节 |

---

## 2. 更新后的总体架构与字节口径

### 2.1 架构与数据流图

```mermaid
flowchart TD
    subgraph Adapter["Forge 1.20.1 适配层 (mixin / adapter / net)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(每连接固定阈值 + 动态压缩等级)"]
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
        AC["AdaptiveController\n(正交组合 + resolveTargetMode 恢复)"]
        DRR["FairChunkScheduler<K,T>\n(P0/P1/P2 分级 DRR + 两级超大包债务)"]
        PQ["PlayerChunkQueue<T>\n(HashMap索引 + ArrayList惰性排序 + Forget 抵消)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning\n(volatile 策略 + 256KiB ThreadLocal缓冲 + Flush合并)"]
        NS["NetStats\n(LongAdder: compressedBytes / protocolFrameBytes)"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk(全入队, 无直通绕过) / ForgetChunk"| DRR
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

### 2.2 四类字节口径严格定义（P1-4）

全模组统一使用 **IEC 二进制单位（`KiB = 1024 B`, `MiB = 1048576 B`）描述内存与队列配额**，使用 **SI 十进制网络单位（`Mbps = 10^6 bit/s`）描述链路带宽**，按标准 `20 tick/s` 换算。

| 字节口径 | 精确定义 | 采集位置与线程 | 用途 | 局限与边界说明 |
|---|---|---|---|---|
| **`estimatedPayloadBytes`** | 区块包未压缩负载估算字节（主线程入队时尚未经过 Netty 编码和压缩） | `ChunkBridge` 入队时（主线程）：优先读 `ClientboundLevelChunkWithLightPacket` 区块数据字节 + 光照区段估算（**API 细节待验证 V1**），回退 `8192 B` | DRR 字节配额、`inFlightChunkBytes` 估算、`/tnp status` 队列内存估算 | 仅用于主线程调度与量级估算，**不等于真实网络流量** |
| **`compressedBytes`** | zlib `Deflater` 输出的纯压缩体字节（不含长度 VarInt） | `CompressionEncoderMixin#encode`（Netty EventLoop）：`out.writerIndex() - payloadStart` | `/tnp net` 压缩比（`compressedBytes / rawInputBytes`）、按压缩等级统计效率 | 仅统计走压缩分支的包；透传包不计入 |
| **`protocolFrameBytes`** | MC 协议压缩层输出加上可计算外层帧长前缀的字节数：<br>• 压缩分支：`varIntSize(bodyLen) + varIntSize(rawLen) + compressedBytes`<br>• 透传分支：`varIntSize(bodyLen) + 1 + rawBytes`<br>（其中 `bodyLen` 为写入 `out` 的总字节数） | `CompressionEncoderMixin#encode` 末尾（Netty EventLoop） | `/tnp net` 协议层吞吐（`MiB/s` / `Mbps`）、在线热态流量观测 | **不含** TCP/IP 头（40~60 B/段）、第三方出站 Handler 修改及潜在加密开销（`CipherEncoder` AES/CFB8 是否保长标为**待验证 V7**）；压缩接管关闭时标明“未接管，不统计” |
| **`actualOutboundBytes`** | 实际离开服务器网络协议栈 / 抵达客户端 TCP socket 的字节数 | **仅在独立基准测试工具（`tnp-bench` v2）中采集**：OS `/proc/net/dev` TX 差分与客户端 `socket.on('data')` 累计 | S7~S10 基准对照、窄带流量增幅（≤ +2%）最终验收判据 | 模组生产热路径不插入额外最底层 Netty 字节计数 Handler，避免增加每包开销 |

---

## 3. 核心类职责与 `PlayerChunkQueue` 复杂度分析（P1-5）

### 3.1 核心类职责表（保持精简，不过度抽象）

| 层级 | 类名 | 职责 |
|---|---|---|
| `core` | `Preset` | `AUTO` / `BALANCED` / `LOW_CPU` / `NARROWBAND` 四套配置模板 |
| `core` | `ChunkPriority` | 枚举 `P0`（落脚核心）、`P1`（近景交互）、`P2`（远景视距）及按切比雪夫距离分档函数 |
| `core` | `ChunkKey` | `long` 打包 `(cx, cz)`、解包、切比雪夫距离与欧氏距离平方工具 |
| `core` | `QueuedChunk<T>` | 不可变条目 `(long key, int cx, int cz, int generation, int estimatedPayloadBytes, T payload)` |
| `core` | `PlayerChunkQueue<T>` | 纯 Java 区块队列：维护 `ArrayList<QueuedChunk<T>>` + `HashMap<Long, Integer>` 索引，支持同坐标去重、`Forget` 抵消、惰性分级距离排序 |
| `core` | `CpuPressureModel` | 全服 MSPT EMA（单 tick 耗时钳位 `[0.1, 200.0] ms`）与 `CPU_NORMAL / ELEVATED / CRITICAL` 三态滞回 |
| `core` | `ConnectionBackpressureModel` | 单连接 `NET_HEALTHY / THROTTLED / PAUSED` 三态滞回（仅吃公开信号与在途估算字节） |
| `core` | `AdaptiveController` | 正交组合 CPU 与单连接背压、`resolveTargetMode` 状态机、异常自动降级与恢复 |
| `core` | `FairChunkScheduler<K, T>` | P0/P1/P2 三级 DRR 全服公平调度、单玩家/全服两级超大包债务、维度代际校验 |
| `adapter` | `ChunkBridge` | 衔接 `ServerPlayer` / `Connection` 与 `FairChunkScheduler<UUID, ClientboundLevelChunkWithLightPacket>`，采集公开 Netty 信号（`isWritable` / `bytesBeforeUnwritable`）与在途区块字节 |
| `adapter` | `DisconnectGuard` | 保留 1.2.5-p4 已验证的主线程/非主线程断连保护与 `containsEntityLifecycle` |
| `mixin` | `ServerGamePacketListenerImplMixin` | 精简为 1 个 `@Inject`：显式 `instanceof ClientboundLevelChunkWithLightPacket`（修复 1.2.5-p4 混合 Bundle 强转崩溃）与 `ClientboundForgetLevelChunkPacket`（触发队列抵消） |
| `mixin` | `CompressionEncoderMixin` | 连接期固定阈值 + 运行期动态 `Deflater.setLevel()` + 零分配 VarInt 写入 + 关闭接管时恢复 `DEFAULT_COMPRESSION` |
| `net` | `NetTuning`, `NetStats` | 压缩等级策略读取、`256 KiB` 上限 `ThreadLocal` 缓冲（含空闲缩容）、登录后 `FlushConsolidationHandler`、`LongAdder` 分桶统计 |
| `config` | `TnpConfig`, `Settings`, `ConfigMigrator` | `configVersion=2` 不可变快照、交叉校验钳位、1.x 旧配置 `.v1.bak` 自动备份迁移 |
| `diag` | `TeleportMonitor`, `TeleportSession`, `TeleportSnapshot`, `PacketKind`, `PacketMeter`, `MeterRegistry`, `SnapshotStore` | 4 类突发会话管理、连续传送合并与滚动策略、有界异步落盘、补齐 `TeleportEntity`/`SetEquipment` 分类 |
| `command` | `TnpCommand` | `/tnp status | net | dump | reload | preset` |

### 3.2 `PlayerChunkQueue<T>` 精确时间复杂度说明

内部存储为 `ArrayList<QueuedChunk<T>> items` + `HashMap<Long, Integer> keyToIndex`（队列大小上界 $n \le \text{maxQueuedChunks}$，默认 $1024$）。为避免 `ArrayList` 头部删除造成 $O(n)$ 搬移，排序按 **`(priority DESC, distSq DESC)`**（即**最高优先级、最近区块位于数组末尾**），出队从末尾弹出。

| 操作 | 常见/期望复杂度 | 最坏复杂度 | 触发条件与精确说明 |
|---|---|---|---|
| `enqueue(chunk)`（同坐标替换） | **期望 O(1)** | O(n) | `HashMap.get` 定位已有索引后原地 `items.set(idx, chunk)`；仅哈希极端冲突退化 O(n) |
| `enqueue(chunk)`（新坐标追加） | **均摊 O(1)** | O(n) | `items.add` + `keyToIndex.put`，触发扩容或 rehash 时 O(n)；置 `orderDirty = true` |
| `cancelByKey(key)`（`ForgetLevelChunk` 抵消） | **期望 O(1)** | O(n) | 查到 `idx` 后将末尾元素 `last` **Swap-Remove** 到 `idx`，更新 `keyToIndex.put(last.key, idx)` 并移除末尾；置 `orderDirty = true`（同一 tick 来 100 个 Forget 仅置脏 1 次，不会重排 100 次） |
| `ensureOrdered(px, pz)`（惰性分档排序） | **未脏且未跨区块：O(1)**<br>**脏或跨区块：O(n log n)** | **O(n log n)** | 仅在 `orderDirty || px != lastSortX || pz != lastSortZ` 时执行 TimSort 并线性重建 `keyToIndex`（$O(n)$）；每玩家每 tick 至多执行 1 次（$n \le 1024$） |
| `peekBest()` / `pollBest()`（取最高优先最近区块） | **已排序时：O(1)** | O(n)（哈希冲突） | 直接读/弹 `items.get(size - 1)` / `items.remove(size - 1)`，无数组左移；同时更新 `totalEstimatedBytes` |
| `pruneFar(px, pz, keepRadiusSq)`（同维度连传裁剪） | **O(n)** | **O(n)** | 单趟原地过滤并重建 `keyToIndex`；仅同维度连续传送时调用，非每 tick 热路径 |
| `clear()`（跨维度丢弃 / 断连清理） | **O(n)** | **O(n)** | 清空 `items` 与 `keyToIndex` 引用（归零 `totalEstimatedBytes`） |

> **说明**：`HashMap<Long, Integer>` 存在 `Long` 装箱（单玩家突发窗口约 280 次入队，总量极小）；若 L1 微基准发现装箱成为瓶颈，可替换为同接口的纯 Java 开放寻址 `long[]/int[]` 哈希表，不改变任何外部契约。

---

## 4. P0/P1/P2 三级优先级 DRR 调度与超大包债务分析（P0-2 & P0-3）

### 4.1 P0 / P1 / P2 三级区块优先级（取消直通绕过）

在活跃突发窗口内，**不再存在绕过调度器的 `ENQ_INSTANT` 直通路径**。所有区块统一进入 `PlayerChunkQueue`，按切比雪夫距离 $d_\infty = \max(|cx - px|, |cz - pz|)$ 划分为三档：

| 优先级 | 覆盖范围（默认值） | 区块数（每玩家） | 语义定位 | 调度与预算约束 |
|---|---|---|---|---|
| **P0（落脚核心）** | $d_\infty \le \text{p0RadiusChunks}$（默认 `1`，即 **3×3**） | 9 | 防止玩家卡进空气、掉虚空或触发 `moved wrongly` 回弹的最小地形集 | 享受第一顺位优先配额（存在 P1/P2 竞争时最高占全服预算 `p0MaxSharePercent = 80%`；无竞争时可占 100%），**仍严格受 `globalMaxChunksPerTick`、`globalMaxBytesPerTick` 与单连接 `NET_PAUSED` 约束** |
| **P1（近景交互）** | $1 < d_\infty \le \text{p1RadiusChunks}$（默认 `3`，补齐原 **7×7**） | 40 | 玩家起步移动与近景视场（与 P0 合计即原 7×7 范围） | 享受第二顺位配额（自动继承 P0 未用完的预算；存在 P2 竞争时 P0+P1 合计最高占 `90%`） |
| **P2（远景视距）** | $d_\infty > \text{p1RadiusChunks}$（视距外圈） | ~232（VD=8） | 远处地形铺展，按 `drainTargetTicks` 平滑排空 | 享受剩余全部预算（**Work-Conserving**：P0/P1 排空后 100% 归 P2，不浪费带宽） |

#### 多人同时登录时如何保证脚下区块公平分配
设 12 名玩家在同一 tick 同时登录（`globalMaxChunksPerTick = 96`，`globalMaxBytesPerTick = 1536 KiB`，假设每区块平均 `40 KiB`，均处于 `NET_HEALTHY`）：
- **Tick 1**：无 P1/P2 抢占外部已在线玩家时，P0 轮询可使用 100% 预算（若同时有老玩家传送，P0 占 80% = 76 区块，老玩家 P1/P2 保底 20% = 20 区块）。在 P0 Pass 中，调度器从 `p0RrCursor` 开始**每人每轮发 1 个最近区块**：
  - 第 1 轮（12 个区块）：全部 12 人都在 **50 ms（Tick 1）内收到自己脚下精确的 `(0,0)` 区块**；
  - 第 2~3 轮（受 `1536 KiB / 40 KiB = 38` 个字节上限约束）：Tick 1 共发出 38 个 P0 区块（每人 3~4 个核心区块）；
- **Tick 2**：剩余 70 个 P0 区块中再按字节配额发 38 个（每人累计 6~7 个）；
- **Tick 3**：最后 32 个 P0 区块全部发完（150 ms 内全员集齐 3×3），同 tick 剩余 `256 KiB` 立即级联进入 P1 Pass，按 DRR 公平启动 7×7 铺展。
- 若其中 1 名玩家处于 `NET_PAUSED`，他不消耗配额也不累加 deficit，其余 11 名健康玩家不受其阻塞。

---

### 4.2 DRR 算法与两级超大区块债务模型

#### 4.2.1 两级超大包定义（消除单玩家上限与全服上限的矛盾）
记每 tick 全服经 CPU 缩放后的字节配额为 $B_G = \lfloor \text{globalMaxBytesPerTick} \times \text{cpuScale} \rfloor$，单玩家单 tick 字节上限为 $B_P = \text{maxChunkBytesPerTick}$（配置强制 $B_P \le B_G$）。对队首区块大小 $s$：

- **正常包**：$s \le B_P$。须同时满足：`playerByteDeficit >= s`、`playerChunkDeficit >= 1`、`globalBytesLeft >= s`、`globalChunksLeft >= 1`。
- **Tier-1 超大包（超单玩家上限，但不超全服上限）**：$B_P < s \le B_G$。
  - **触发条件**：该玩家 `playerByteDebt == 0`、`oversizedSentThisTick == 0`、`globalByteDebt == 0`、`globalChunksLeft >= 1` 且 `globalBytesLeft >= s`（若本 tick 已被前面正常包花掉一部分导致 `globalBytesLeft < s`，则等下一 tick 开头优先轮询，**绝不为 Tier-1 制造全服债务**）。
  - **记账**：从 `globalBytesLeft` 扣减 $s$；该玩家超出自身本 tick quantum 的部分 `max(0, s - playerByteDeficit)` 记入该玩家的 **`playerByteDebt`**（由该玩家后续 tick 的自身 byte quantum 逐步偿还，**不惩罚其他正常玩家**）。
- **Tier-2 超级超大包（单包即超过全服单 tick 上限）**：$s > B_G$（如极少数 1.8 MiB 复杂模组区块）。
  - **触发条件**：必须在 tick 刚开始尚未发任何包（`globalBytesUsed == 0`）、`globalByteDebt == 0`、`debtRepaidThisTick == 0`（**正常流量保护门：上一 tick 若刚用于偿还全服债务，本 tick 禁止再发 Tier-2，确保正常玩家至少获得 1 tick 喘息窗口**）、`oversizedSentThisTick == 0` 且该玩家 `playerByteDebt == 0`。
  - **记账**：放出该包；超出全服单 tick 上限的部分 `s - B_G` 记入 **`globalByteDebt`**；同时超出该玩家自身 quantum 的部分记入 **`playerByteDebt`**；本 tick `globalBytesLeft` 归零。

#### 4.2.2 数学性质与三个独立指标的严格区分

1. **长期出口速率约束（有数学证明）**：
   设第 $t$ 个 tick 实际发送字节为 $Y_t$，tick 末全服债务为 $D_t$（$D_0 = 0$）。每 tick 开头先偿还债务：$\text{avail}_t = \max(0, B_G - D_{t-1})$，$D'_t = \max(0, D_{t-1} - B_G)$。
   - 若本 tick 未发 Tier-2 超大包：$Y_t \le \text{avail}_t$ 且 $D_t = D'_t$，故 $Y_t + D_t - D_{t-1} \le B_G$。
   - 若本 tick 发了 1 个大小为 $s > B_G$ 的 Tier-2 超大包（前提必有 $D_{t-1} = 0$）：$Y_t = s$，$D_t = s - B_G$，故 $Y_t + D_t - D_{t-1} = s + (s - B_G) - 0$？**注意！这里正是校验数学严谨性的地方**：
     - 设 $S(t)$ 为累计发出的字节，第 $t$ tick 发出 $s$ 后，债务 $D_t = s - B_G$ 会让后续 $\lceil (s - B_G)/B_G \rceil$ 个 tick 的可用额度总计扣减 $D_t$。
     - 正确的势能守恒式是 **$Y_t - D_t + D_{t-1} \le B_G$**（验证：
       - 未发 Tier-2 且 $D_{t-1} \le B_G$：$D_t = 0$，$Y_t \le B_G - D_{t-1} \Rightarrow Y_t - 0 + D_{t-1} \le B_G$；
       - 未发 Tier-2 且 $D_{t-1} > B_G$：$Y_t = 0$，$D_t = D_{t-1} - B_G \Rightarrow 0 - (D_{t-1} - B_G) + D_{t-1} = B_G$；
       - 发 Tier-2（$D_{t-1} = 0$）：$Y_t = s$，$D_t = s - B_G \Rightarrow s - (s - B_G) + 0 = B_G$！）。
     - 对 $t = 1 \dots T$ 望远镜求和得：
       $$\sum_{t=1}^{T} Y_t \le T \cdot B_G + D_T \le T \cdot B_G + \max(0, s_{\max} - B_G)$$
     - 只要单包大小有上界 $s_{\max}$（MC 1.20.1 协议单包未压缩上限，精确常量标为**待验证 V8**），长期平均出口速率严格满足：
       $$\limsup_{T \to \infty} \frac{1}{T} \sum_{t=1}^{T} Y_t \le B_G$$
2. **服务公平性（独立于速率约束）**：
   - 在健康活跃集合 $A$ 中，正常包通过 DRR 量子与 `rrCursor` 轮转实现字节级近似公平；超大包通过独立的 `oversizedRrCursor` 轮转，且 Tier-1 超大包仅扣减发送者自身 `playerByteDebt`，不侵占他人配额；Tier-2 超大包通过 `debtRepaidThisTick == 0` 保护门确保任意两次 Tier-2 之间至少留出 1 个正常流量 tick。
3. **队列排空时间（独立于速率约束与公平性）**：
   - `drainTargetTicks` 是**无竞争时的单玩家目标排空时长**。当并发人数 $|A|$ 较大（$\sum \text{demand} > B_G$）或存在大量超大模组区块时，实际排空时间受 $\sum \text{queuedBytes} / B_G$ 下界物理约束，**必然大于** `drainTargetTicks`。
4. **关于“饥饿”的诚实边界声明（不宣称绝对零饥饿）**：
   - 本算法在**静态有限活跃集合 $|A|$、单包大小有界 $s \le s_{\max}$ 且玩家不持续处于 `NET_PAUSED`** 的前提下，能保证每个活跃玩家的队首区块在有限 tick 内必被服务（无永久阻塞）。
   - **已知退化边界**：① 若服内持续不断涌入新登录玩家且 P0 占满 80% 预算，现有玩家的 P2 吞吐会降至 20% 导致排空大幅拉长；② 若单个玩家队列连续全是 `3 MiB` 超级超大包，全服每发 1 包需静默 1 tick 偿债 + 1 tick 正常流保护，极端延迟不可避免；③ 若某玩家持续处于 `NET_PAUSED`，该玩家会主动暂停直至网络恢复或原版 KeepAlive 超时。

---

### 4.3 具体数值模拟案例（P0-3 必须交付）

统一参数：$B_G = 1536\text{ KiB/tick}$，$B_P = 384\text{ KiB/tick}$，$G_c = 96$，所有玩家均为 `NET_HEALTHY`、无 P0/P1 差异（同级竞争演示）。

#### 模拟案例 A：多玩家同时出现 Tier-1 超大包（$B_P < s \le B_G$）
- 玩家 A、B、C 队首各有 1 个 **`600 KiB`** 超大区块，后续为 `40 KiB` 正常区块；玩家 D 全部为 `40 KiB` 正常区块。
- 4 人平分每 tick 字节 quantum：$q = \min(384, 1536/4) = 384\text{ KiB/tick}$。

| Tick | Tick 初 `globalByteDebt` | 谁发超大包（`oversizedRrCursor`） | A 动作 & 末 `debt/def` | B 动作 & 末 `debt/def` | C 动作 & 末 `debt/def` | D 动作 & 末 `def` | 全服发出总字节 / 剩余 |
|---|---|---|---|---|---|---|---|
| **1** | `0` | **A** (`600 KiB`) | 发 1 个 `600 KiB`；`debt=216`（`600-384`） | 队首 `600` 被当 tick 单超大包上限拦；`def=384` | 同 B；`def=384` | 发 9 个 `40 KiB` = `360 KiB`；`def=24` | `960 KiB` / 剩 `576` |
| **2** | `0` | **B** (`600 KiB`) | 偿还 `debt 216`，净剩 `def=168` → 发 4×`40`=`160 KiB`；`def=8` | 发 1 个 `600 KiB`；`debt=216`（`def` 归零后仍欠） | 等轮次；`def=768`（封顶 `2*B_P`） | `def=408` → 发 10×`40`=`400 KiB`；`def=8` | `1160 KiB` / 剩 `376` |
| **3** | `0` | **C** (`600 KiB`) | `def=392` → 发 9×`40`=`360 KiB`；`def=32` | 偿还 `debt 216`，净剩 `def=168` → 发 4×`40`=`160 KiB`；`def=8` | 发 1 个 `600 KiB`；`debt=0`（`768>=600`，剩 `def=168` 但本 tick 已发超大包暂停） | `def=392` → 发 9×`40`=`360 KiB`；`def=32` | `1480 KiB` / 剩 `56` |
| **4** | `0` | 无 | 正常 DRR 发 `360 KiB` | 正常 DRR 发 `360 KiB` | 正常 DRR 发 `360 KiB` | 正常 DRR 发 `360 KiB` | `1440 KiB` / 剩 `96` |

- **结论**：A/B/C 的 `600 KiB` 超大包在 3 tick 内按轮次全部发出，`globalByteDebt` 始终为 `0`，正常玩家 D 每 tick 稳定获得 `360~400 KiB` 服务，**完全不受其他玩家 Tier-1 超大包拖累**。

#### 模拟案例 B：连续 Tier-2 超级超大包（$s > B_G$）+ 正常流保护边界
- 玩家 A、B 队首各有 **2 个连续的 `1800 KiB`** 超级超大区块；玩家 C 有大量 `40 KiB` 正常区块。
- 每人基础 quantum：$q = 384\text{ KiB/tick}$。

| Tick | 初 `globalByteDebt` | `debtRepaidThisTick` | 本 tick 可用全服字节 | 调度动作 | 末 `globalByteDebt` | 玩家个人债务状态 |
|---|---|---|---|---|---|---|
| **1** | `0` | `0` | `1536 KiB` | Tick 初直接由 `oversizedRrCursor` 放行 **A 的第 1 个 `1800 KiB`**；本 tick 结束 | **`264 KiB`** (`1800-1536`) | A `debt=1416` (`1800-384`), B `debt=0`, C `def=384` |
| **2** | `264` | **`264` (>0, 触发正常流保护门)** | `1272 KiB` (`1536-264`) | 禁止 Tier-2！仅服务正常流：**C 发 19×`40`=`760 KiB`**（C 累计 `def=768` 封顶）；B 队首是 Tier-2 等待 | **`0 KiB`** | A `debt=1032` (`1416-384`), B `debt=0`, C `def=8` |
| **3** | `0` | `0` | `1536 KiB` | 允许 Tier-2：`oversizedRrCursor` 放行 **B 的第 1 个 `1800 KiB`** | **`264 KiB`** | A `debt=648`, B `debt=1416`, C `def=392` |
| **4** | `264` | **`264` (正常流保护门)** | `1272 KiB` | 禁止 Tier-2：**C 发 19×`40`=`760 KiB`** | **`0 KiB`** | A `debt=264`, B `debt=1032`, C `def=16` |
| **5** | `0` | `0` | `1536 KiB` | A 仍在还个人债（`debt=264>0`）、B 仍在还个人债（`debt=1032>0`）→ 无合格 Tier-2！**C 发 10×`40`=`400 KiB`** | **`0 KiB`** | A `debt=0` (`def=120`), B `debt=648`, C `def=0` |
| **6** | `0` | `0` | `1536 KiB` | A 还清个人债，放行 **A 的第 2 个 `1800 KiB`** | **`264 KiB`** | A `debt=1296` (`1800-504`), B `debt=264`, C `def=384` |

- **数值校验**：
  - 6 个 tick 总发出字节 = `1800 + 760 + 1800 + 760 + 400 + 1800 = 7320 KiB`；
  - 理论守恒上界 = $6 \times 1536 + D_6 = 9216 + 264 = 9480\text{ KiB}$，满足 $7320 \le 9480$，平均速率 `1220 KiB/tick <= 1536 KiB/tick`；
  - 正常玩家 C 在 6 个 tick 内稳定发出 `1920 KiB`（48 个正常区块），在两批连续超级超大包轰炸下仍保持 `320 KiB/tick` 服务，**未被饿死**；
  - 单玩家 A 连续发送 2 个 `1800 KiB` 超大包间隔 5 tick（$\approx 1800 / 384$），符合自身字节配额节奏。

---

## 5. 压缩协议安全设计、生命周期与 `ThreadLocal` 审查（P0-1 & P1-7）

### 5.1 严格区分“压缩阈值”与“压缩等级”

| 维度 | 压缩阈值 (`compressionThreshold`) | 压缩等级 (`normalCompressionLevel` / `burstCompressionLevel`) |
|---|---|---|
| **协议属性** | **连接级帧契约**（决定走 `dataLength=0` 透传还是 `dataLength>0` zlib 分支，在登录阶段由 `ClientboundLoginCompressionPacket` 协商） | **编码器内部算力参数**（RFC 1950 标准 zlib 流，等级 1~9 解压格式完全等价，对端无感知） |
| **连接期内是否可变** | **不可变（Fixed per connection）**：在 `CompressionEncoder#<init>(int negotiated)` 时一次性确定 `final` 等效阈值，连接存活期永不修改 | **可在线动态调整**：由 `AdaptiveController` + 单连接背压在 EventLoop 线程上通过 `Deflater.setLevel()` 实时调整 |
| **`/tnp reload` 生效范围** | **仅对后续新建立的连接生效**；已在线连接保持原阈值（`/tnp net` 会显式提示已有连接使用旧阈值数） | **对所有已在线连接与新连接立即生效** |
| **下界与默认安全** | `<init>` 时只允许 `Math.max(negotiatedThreshold, cfg.network.compressionThreshold)`；默认值 `256` 与原版 `server.properties` 默认值一致，默认完全不偏离协商值（**提高阈值对第三方代理/客户端的兼容性标为待验证 V9**） | 仅允许 `1~9` 或 `-1`（不接管）；禁用 `0`（避免无压缩包装反而增体积）；始终 `nowrap = false`（带标准 zlib 头） |

### 5.2 `Deflater` 生命周期与线程归属
- **线程独占**：每个玩家连接独享 1 个 `CompressionEncoder` 实例，其 `encode()` 由 Netty 保证在**单个 EventLoop 线程**串行执行；`tnp$deflater`、`tnp$activeLevel`、`tnp$connectionThreshold`、`tnp$outBuf`（`8 KiB`）全部由该线程独占访问，**零锁、零竞态**。
- **跨线程策略发布**：主线程只写 `volatile Settings.Snapshot` 与 `volatile AdaptivePolicy`，EventLoop 线程仅做无锁 `volatile` 读。
- **热重载关闭接管时的状态还原**：若 `/tnp reload` 将 `network.enabled` 改为 `false` 或 `normalCompressionLevel` 改为 `-1`，下一次 `encode()` 进入时若发现 `tnp$activeLevel != Deflater.DEFAULT_COMPRESSION`，**先调用一次 `tnp$deflater.setLevel(Deflater.DEFAULT_COMPRESSION)` 并将 `tnp$activeLevel` 复位**，然后再 `return` 交还原版 `CompressionEncoder#encode`，防止原版继续以残留的 2 级压缩运行。
- **异常安全**：`deflate` 循环包裹在 `try / finally` 中无条件执行 `tnp$deflater.reset()`，杜绝单包异常污染后续 zlib 状态流。
- **零分配 VarInt**：内联 `writeVarInt(ByteBuf, int)` 消除每包 `new FriendlyByteBuf(out)` 包装对象。
- **销毁归属**：`tnp$deflater` 与原版字段指向同一实例，本模组不主动调用 `end()`（原版 `handlerRemoved` 行为见**待验证 V6**）。

### 5.3 `ThreadLocal` 输入缓冲区生命周期与内存上限（P1-7）
- **原 `1.2.5-p4` 风险**：`MAX_CACHED_INPUT = 1 MiB` 且只增不减。在 2–3 GiB 堆的 G1GC 中（默认 Region = 1 MiB），`>= 512 KiB` 数组属于 **Humongous 对象**；在 32 核多 Netty IO 线程机器上，每线程常驻 `1 MiB` 可永久钉死数十 MiB 堆内存。
- **v2.1 改进**：
  1. **缓存上限收紧为 `256 KiB`（`262,144 B`）**：严格低于 1 MiB G1 Region 的 Humongous 阈值（`512 KiB`），同时覆盖 >99% 常规区块包（40~160 KiB）；极少数 `> 256 KiB` 大包走一次性分配、不进缓存。
  2. **调用线程约束**：仅允许在 `CompressionEncoderMixin#encode`（Netty EventLoop 线程）调用，杜绝任意临时业务线程污染 `ThreadLocal`。
  3. **空闲缩容 + 关服代际释放**：
     - 包装为轻量 `BufferSlot { byte[] buf; int epoch; int opsSinceCheck; long lastLargeTouchNanos; }`；
     - 每 1,024 次调用检查一次（摊薄 `nanoTime` 开销）：若当前 `buf.length > 64 KiB` 且超过 `60 s` 未遇到 `> 64 KiB` 的包，缩容回 `64 KiB`；
     - `ServerStoppedEvent` 递增静态 `volatile int BUFFER_EPOCH`；任意残留线程下次触碰发现 `slot.epoch != BUFFER_EPOCH` 时立即释放旧数组（并供单人切档/测试复用 JVM 时清理）。
  4. **内存上界**：即使 32 个 Netty IO 线程全部满载，最坏常驻上界仅为 `32 × 256 KiB = 8 MiB`（空闲 60 秒后回落至 `<= 2 MiB`）。

---

## 6. 四大生命周期时序与连续传送合并规则（P0-3 & P1-8）

### 6.1 登录初始区块洪峰（`TRIGGER_LOGIN`，含 P0/P1/P2 优先级）

```mermaid
sequenceDiagram
    participant C as Client
    participant MC as Server/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant SCH as FairChunkScheduler

    C->>MC: Login Handshake + LoginCompressionPacket(negotiatedThreshold)
    MC->>C: setupCompression -> CompressionEncoder(固定连接阈值)
    MC->>EV: PlayerLoggedInEvent
    EV->>EV: NetTuning.installFlushHandler(pipeline)
    alt triggers.throttleLoginBurst == true
        EV->>SCH: openSession(player, TRIGGER_LOGIN, dimGen++)
    end
    Note over MC,MIX: 待验证 V2: 首批区块是在 PlayerLoggedInEvent 之前还是之后推送
    MC->>MIX: send(LevelChunkWithLightPacket) x N
    MIX->>SCH: enqueue(chunk, dimGen) [全部入队，无直通绕过]
    loop ServerTickEvent.END (DRR 三级优先级)
        EV->>SCH: Pass1(P0 3x3) -> Pass2(P1 7x7余部) -> Pass3(P2 外圈)
        SCH->>C: Connection.send(chunk) [受全服硬上限 + 单连接背压约束]
    end
    SCH->>EV: 队列排空且观测窗满 -> SnapshotStore.writeAsync
```

### 6.2 同维度传送与连续传送（`TRIGGER_TELEPORT`）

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
    alt dt < minTeleportIntervalMs (同维度防抖合并)
        MON->>SCH: 复用当前会话，更新目标坐标；若偏移超视距则 pruneFarChunks
    else dt >= minTeleportIntervalMs (会话滚动)
        MON->>SCH: pruneFarChunks(keepRadius=(vd+2)*16)
        MON->>MON: finish(prevSession) -> openSession(TRIGGER_TELEPORT, same dimGen)
    end
    MIX->>SCH: enqueue(chunk, dimGen) [同坐标替换，无直通绕过]
    opt 原版卸载旧区域区块
        MC->>MIX: send(ForgetLevelChunkPacket(cx, cz))
        MIX->>SCH: cancelByKey(cx, cz) [期望 O(1) Swap-Remove 抵消]
        MIX->>C: 放行 ForgetLevelChunkPacket
    end
    loop ServerTickEvent.END
        MON->>SCH: DRR(P0 -> P1 -> P2) -> Connection.send(chunk)
    end
```

### 6.3 跨维度传送（`TRIGGER_DIMENSION`，强制绕过防抖）

```mermaid
sequenceDiagram
    participant MC as ServerPlayer/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler
    participant C as Client

    MC->>C: ClientboundRespawnPacket (客户端清空旧维度区块)
    MC->>EV: PlayerChangedDimensionEvent (与发包口 dimChanged 双重触发，幂等)
    Note over EV,MON: 强制绕过 minTeleportIntervalMs 防抖！绝不合并旧维度会话
    EV->>MON: onDimensionChanged(player)
    MON->>SCH: clear(uuid) + dimGen++ [旧维度排队区块全部丢弃]
    MON->>MON: finish(prevSession, droppedChunks)
    MON->>SCH: openSession(player, TRIGGER_DIMENSION, new dimGen)
    MC->>MIX: 新维度 LevelChunkWithLightPacket
    MIX->>SCH: enqueue(chunk, new dimGen)
    loop ServerTickEvent.END
        MON->>SCH: DRR 排空 (过滤任何 gen != currentGen 的异常残留)
        SCH->>C: Connection.send(newDimChunk)
    end
```

### 6.4 死亡重生（`TRIGGER_RESPAWN`，强制绕过防抖）

```mermaid
sequenceDiagram
    participant MC as PlayerList/ChunkMap
    participant EV as TnpEvents
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler
    participant C as Client

    MC->>EV: PlayerRespawnEvent (强制绕过 minTeleportIntervalMs 防抖)
    EV->>MON: onRespawn(newPlayer)
    alt 跨维度重生
        MON->>SCH: clear(uuid) + dimGen++
    else 同维度重生
        MON->>SCH: pruneFarChunks(newPlayer, keepRadius)
    end
    alt triggers.throttleRespawnBurst == true
        MON->>SCH: openSession(newPlayer, TRIGGER_RESPAWN, dimGen)
    end
    MC->>C: 按 P0(3x3) -> P1(7x7) -> P2(视距) 经 DRR 平滑下发
```

### 6.5 `minTeleportIntervalMs` 与连续传送会话合并规则（P1-8）

| 场景 | 时间间隔 `dt = now - lastTeleportAt` | 处理行为 | 原因 |
|---|---|---|---|
| **跨维度传送**（`dimChanged == true`） | **任意 `dt`（强制绕过防抖）** | 立即丢弃旧维度队列、`dimGen++`、结算旧会话、开启新 `TRIGGER_DIMENSION` 会话 | 即使在同维度传送后 200 ms 进传送门，也绝不能把旧维度区块混入新维度（修复 1.2.5-p4 隐性残留风险） |
| **死亡重生**（`PlayerRespawnEvent`） | **任意 `dt`（强制绕过防抖）** | 按是否跨维度丢弃或裁剪旧队列，开启 `TRIGGER_RESPAWN` 会话 | 重生必然更换重生点与玩家实体实例，不可被 500 ms 前的传送防抖吞掉 |
| **同维度连续跳变（合并态）** | `dt < minTeleportIntervalMs`（默认 `< 500 ms`） | **会话合并**：保留当前活跃 `TeleportSession`，不发重复快照、不重置 `drainTicks`、更新玩家最新坐标用于 P0/P1/P2 距离计算；若新坐标距旧落点 `> teleportDistanceThreshold`，额外执行一次 `pruneFarChunks` 裁掉旧落点视距外区块 | 防止插件双次 `/tp`、坐标微调或载具/传送门抖动刷爆快照与反复重置窗口 |
| **同维度连续传送（滚动态）** | `minTeleportIntervalMs <= dt < 窗口结束` | **会话滚动**：执行 `pruneFarChunks`（保留新视距内已排队区块）、结算并落盘旧会话、开启新 `TRIGGER_TELEPORT` 会话并重置 `budgetTicksLeft` / `drainTicks` | 为新目的地提供完整排空窗口与独立诊断快照 |

---

## 7. 配置默认值、交叉校验与 `AdaptiveController` 状态机（P1-6）

### 7.1 2.0.0 配置全量表（`configVersion = 2`）

| Section | Key | 默认值 | 允许范围 | 说明 |
|---|---|---|---|---|
| `general` | `configVersion` | `2` | `2` | 检测到无此键或 `<2` 时自动备份旧文件为 `.v1.bak` 并提示迁移 |
| `general` | `enabled` | `true` | bool | 总开关（关闭 = 全线程透明，含非主线程断连保护） |
| `general` | `preset` | `"auto"` | `auto` / `balanced` / `low_cpu` / `narrowband` | 调度与压缩预设 |
| `general` | `metricsEnabled` | `true` | bool | 是否统计 S2C 包分布 |
| `triggers` | `teleportDistanceThreshold` | `32.0` | `8.0 ~ 512.0` | 单 tick 位移触发阈值（格） |
| `triggers` | `minTeleportIntervalMs` | `500` | `0 ~ 10000` | 同维度会话合并防抖窗口（ms；跨维度与重生强制绕过） |
| `triggers` | `throttleLoginBurst` | `true` | bool | 是否纳管玩家登录初始区块洪峰 |
| `triggers` | `throttleRespawnBurst` | `true` | bool | 是否纳管玩家死亡重生区块洪峰 |
| `chunk_scheduler` | `minChunkBudgetPerTick` | `2` | `0 ~ 64` | 单玩家每 tick 最低区块下限（0 = 关闭区块节流） |
| `chunk_scheduler` | `drainTargetTicks` | `40` | `0 ~ 200` | 无竞争时单玩家目标排空时长（tick；0 = 固定速率） |
| `chunk_scheduler` | `maxChunkBudgetPerTick` | `48` | `1 ~ 256` | 单玩家每 tick 区块数上限 |
| `chunk_scheduler` | `maxChunkBytesPerTick` | `393216` | `32768 ~ 4194304` | 单玩家每 tick `estimatedPayloadBytes` 上限（`384 KiB`） |
| `chunk_scheduler` | `globalMaxChunksPerTick` | `96` | `8 ~ 1024` | 全服每 tick 区块总硬上限 |
| `chunk_scheduler` | `globalMaxBytesPerTick` | `1572864` | `65536 ~ 16777216` | 全服每 tick `estimatedPayloadBytes` 总硬上限（`1536 KiB` = `1.5 MiB`，6 级压缩后约 `21.1 Mbps`） |
| `chunk_scheduler` | `p0RadiusChunks` | `1` | `0 ~ 4` | **P0 落脚核心半径**（切比雪夫半径 `1` = 3×3） |
| `chunk_scheduler` | `p1RadiusChunks` | `3` | `1 ~ 8` | **P1 近景交互半径**（切比雪夫半径 `3` = 7×7，含 P0） |
| `chunk_scheduler` | `p0MaxSharePercent` | `80` | `50 ~ 95` | 存在 P1/P2 竞争时 P0 最多占全服每 tick 预算比例（保底 20% 给 P1/P2；无竞争时 P0 可用 100%） |
| `chunk_scheduler` | `teleportWindowTicks` | `40` | `0 ~ 200` | 突发窗口维持时长（tick） |
| `chunk_scheduler` | `maxQueuedChunks` | `1024` | `64 ~ 8192` | 单玩家区块队列上限 |
| `chunk_scheduler` | `sortByDistance` | `true` | bool | 惰性按优先级与距离由近到远排序 |
| `chunk_scheduler` | `maxBackpressurePauseTicks` | `200` | `40 ~ 1200` | 单连接持续 `NET_PAUSED` 超此时长停止续期等待，交原版超时兜底 |
| `adaptive` | `cpuLowMspt` | `25.0` | `5.0 ~ 80.0` | CPU 恢复正常低水位（ms） |
| `adaptive` | `cpuHighMspt` | `35.0` | `10.0 ~ 95.0` | CPU 紧张高水位（ms） |
| `adaptive` | `cpuCriticalMspt` | `45.0` | `15.0 ~ 120.0` | CPU 临界缩放水位（ms） |
| `adaptive` | `backpressureWarnResumeBytes` | `131072` | `16384 ~ 2097152` | `THROTTLED -> HEALTHY` 恢复水位（`128 KiB`） |
| `adaptive` | `backpressureWarnBytes` | `196608` | `32768 ~ 4194304` | `HEALTHY -> THROTTLED` 触发水位（`192 KiB`） |
| `adaptive` | `backpressureResumeBytes` | `262144` | `65536 ~ 4194304` | `PAUSED -> THROTTLED` 恢复水位（`256 KiB`） |
| `adaptive` | `backpressurePauseBytes` | `524288` | `131072 ~ 8388608` | `THROTTLED -> PAUSED` 触发水位（`512 KiB`） |
| `network` | `enabled` | `true` | bool | 网络栈调优开关 |
| `network` | `normalCompressionLevel` | `6` | `-1, 1~9` | 正常/拥塞时压缩等级（`-1` = 关闭压缩接管；支持热重载） |
| `network` | `burstCompressionLevel` | `2` | `1~9` | CPU 紧张且链路健康时快速压缩等级（支持热重载） |
| `network` | `compressionThreshold` | `256` | `64 ~ 65536` | 连接压缩阈值下限（**仅对新连接生效，不修改已在线连接**） |
| `network` | `flushConsolidate` | `true` | bool | 登录后启用 Netty Flush 合并 |
| `network` | `flushConsolidateAfter` | `16` | `2 ~ 256` | Flush 合并触发次数 |
| `network` | `forceCompressionOverride` | `false` | bool | 检测到 Krypton 系时是否强制接管 |
| `diagnostics` | `snapshotBeforeSeconds` / `After` | `5` / `5` | `0 ~ 10` | 快照前后观测窗口（秒） |
| `diagnostics` | `autoSnapshot` / `snapshotAsync` | `true` / `true` | bool | 异步有界落盘开关（主线程永不写盘） |
| `diagnostics` | `maxSnapshotBytes` / `keepSnapshotFiles` / `snapshotQueueCapacity` | `1048576` / `50` / `128` | 同 1.2.5-p4 | 单快照体积、保留数、异步写队列容量 |

#### 交叉校验强制钳位规则（`Settings.reload()` 执行并打 `WARN`）
1. `maxChunkBudgetPerTick = max(minChunkBudgetPerTick, maxChunkBudgetPerTick)`；
2. `globalMaxChunksPerTick = max(maxChunkBudgetPerTick, globalMaxChunksPerTick)`；
3. `globalMaxBytesPerTick = max(maxChunkBytesPerTick, globalMaxBytesPerTick)`；
4. `p1RadiusChunks = max(p0RadiusChunks, p1RadiusChunks)`；
5. `cpuLowMspt < cpuHighMspt < cpuCriticalMspt`（若倒置，以 `cpuHighMspt` 为基准拉齐至少 `5.0 ms` 间隔）；
6. `warnResume < warn < pauseResume < pause`（若倒置，自动退回默认四档比例并打 `WARN`）；
7. `burstCompressionLevel <= normalCompressionLevel`（当 `normalCompressionLevel > 0` 时生效）。

### 7.2 修正后的 `AdaptiveController` 状态机与 `/tnp reload` 恢复逻辑（P1-6）

引入统一目标态解析函数 **`resolveTargetMode(cfg, compatYielded)`**：
- `!cfg.enabled || compatYielded` → `BYPASSED`
- `cfg.preset == Preset.AUTO` → `ACTIVE_AUTO`
- 其他预设（`BALANCED` / `LOW_CPU` / `NARROWBAND`） → `STATIC_LOCKED(cfg.preset)`

```mermaid
stateDiagram-v2
    [*] --> BYPASSED : resolveTargetMode == BYPASSED
    [*] --> ACTIVE_AUTO : resolveTargetMode == ACTIVE_AUTO
    [*] --> STATIC_LOCKED : resolveTargetMode == STATIC_LOCKED

    ACTIVE_AUTO --> DEGRADED_STATIC : 连续故障 >= 5 次\n(传感器异常/NaN/Netty抛错)
    DEGRADED_STATIC --> ACTIVE_AUTO : 连续健康 200 tick 且 target==ACTIVE_AUTO
    DEGRADED_STATIC --> STATIC_LOCKED : reload/preset 使 target==STATIC_LOCKED
    DEGRADED_STATIC --> BYPASSED : reload 使 target==BYPASSED
    ACTIVE_AUTO --> STATIC_LOCKED : reload/preset 切固定预设
    STATIC_LOCKED --> ACTIVE_AUTO : reload/preset 切 auto
    ACTIVE_AUTO --> BYPASSED : reload 关闭开关
    STATIC_LOCKED --> BYPASSED : reload 关闭开关
    BYPASSED --> ACTIVE_AUTO : reload 开启且 preset==auto
    BYPASSED --> STATIC_LOCKED : reload 开启且为固定预设
```

- **核心修正**：`/tnp reload` 与 `200 tick` 健康自动恢复均**不再硬编码跳转至 `ACTIVE_AUTO`**，而是清零 `faultStreak` 后严格跳转至 `resolveTargetMode(currentCfg, compatYielded)`，确保恢复目标与当前 `preset` 和 `enabled` 状态 100% 一致。

---

## 8. 测试与基准验证矩阵（P1-9：含 S7～S10 可重复采样与验收口径）

> **声明**：下表全部为**待执行的验收标准（Pass Criteria）**，非已测结果；不得在编码与实测前虚构任何性能数据。

### 8.1 L1～L3 功能与协议安全验证

| 层级 | 验证内容 | 验收标准 |
|---|---|---|
| **L1 纯 Java 单元测试** (`./gradlew test`) | ① `PlayerChunkQueue` 入队去重、`Forget` Swap-Remove、惰性重排、远端裁剪；<br>② `FairChunkScheduler` 复现第 4.3 节案例 A/B 逐 tick 数值，验证 `globalByteDebt` 守恒、P0/P1/P2 优先级配额、$|A|>G_c$ 无饥饿；<br>③ `AdaptiveController` 验证 `DEGRADED_STATIC` 下 `/tnp reload` 切 `narrowband`/`enabled=false` 正确落入目标态；<br>④ 单 `Deflater` 1,000 次 `6↔2↔4↔1` 动态切换 + `Inflater` 逐字节还原测试 | 全部单测 100% 通过，0 异常 |
| **L2 构建与字节码校验** | Java 17 `./gradlew clean test build reobfJar` + `verifyRefmap` | `major version: 61`，refmap 包含 2 个 Mixin 完整 SRG 映射，0 未解析目标 |
| **L3 实机协议安全与回归** | Forge 47.4.29 + `minecraft-protocol@1.68.0`：<br>① 混合 `BundlePacket` 含区块包不抛 `ClassCastException`；<br>② 传送中反复 `/tnp preset low_cpu` ↔ `narrowband` 与 `/tnp reload`（同时改 `compressionThreshold`）：验证已在线连接阈值不变、新连接采用新阈值、0 解码断线；<br>③ 关闭压缩接管后原版恢复 6 级；<br>④ 500 ms 内“同维度传送 → 进下界传送门”验证旧维度队列 0 残留；<br>⑤ 1.x 旧 TOML 自动备份为 `.v1.bak`；<br>⑥ 1.2.5-p4 `containsEntityLifecycle` 9 种形态与非主线程断连回归 | 0 `ClassCastException`、0 协议断线、0 跨维度旧包、0 队列泄漏 |

### 8.2 L4 独立性能基准矩阵（`tnp-bench` v2，S7～S10 采样与验收口径）

**通用实验纪律**：每组冷启动服务端（A = 原版 Forge + spark，B = TNP 2.0 `auto`，C = 对应显式预设）；相同世界副本、JVM 参数（`-Xms2G -Xmx3G` G1GC）与视距；每次实验剔除第 1 次预热轮，取后续 **3 次稳态重复**计算 P50 / P95 / Max；所有带宽验收以 `actualOutboundBytes` 为最终口径，辅以 `/tnp net` 的 `protocolFrameBytes` 交叉核对。

| 场景 | 可重复实验配置 | 精确采样口径 | 量化验收条件（Pass Criteria） |
|---|---|---|---|
| **S7**<br>12 人同时登录洪峰 | 12 机器人于 `200 ms` 内分批连入预生成主世界出生点（`view-distance=8`），静置等待所有区块到位，重复 3 轮 | • 客户端：`socket` `actualOutboundBytes` 按 `100 ms` 分桶聚合总峰值；每机器人记录 P0(3×3) 集齐耗时、P0+P1(7×7) 集齐耗时、95% 视距区块到位耗时<br>• 服务端：`/tnp status` (1 Hz) 核查每 tick 实发区块数与 `globalMaxChunksPerTick` | 1. 聚合 100 ms 峰值速率相对 A 组压降 **≥ 60%**<br>2. 12 机器人 P0(3×3) 集齐 P95 **≤ 300 ms**，P0+P1(7×7) 集齐 P95 **≤ 800 ms**<br>3. 12 机器人间 P0+P1 耗时 `Max / Min` 比值 **≤ 1.5x**（证明 DRR 公平）<br>4. 0 掉线、0 协议错、服务端日志 0 次突破 `globalMaxChunksPerTick` |
| **S8**<br>20 Mbps / 25 ms WAN 窄带对照 | `tc qdisc add dev lo root netem delay 25ms rate 20mbit`，4 机器人跑 S1/S2/S3；对比 A（原版）、B（`auto`）、C（`narrowband`） | • 客户端：全场景累计 `actualOutboundBytes` 总字节、每批地形到位 P50<br>• 服务端：`/tnp net` 按压缩等级分桶包数与 `protocolFrameBytes`<br>• OS：`/proc/net/dev` `lo` TX 核对 | 1. B 组与 C 组总 `actualOutboundBytes` 相对 A 组增幅 **≤ +2.0%**（根治 1.2.5-p4 的 +14%）<br>2. 地形到位 P50 相对 A 组劣化 **≤ +10%**<br>3. `/tnp net` 显示拥塞窗口内 **≥ 95%** 压缩包处于 6 级 |
| **S9**<br>不对称慢客户端背压 | 4 机器人同时执行 S2/S3；Bot 0 通过 Node 令牌桶 `socket.pause()/resume()` 限速 **`1 Mbps`（125 KB/s）**，Bots 1~3 不限速；对照“4 健康机器人同跑 B 组”基线 | • 客户端：Bots 1~3 地形到位 P50/P95；Bot 0 是否保持在线<br>• 服务端：`/tnp status` (1 Hz) 记录 `NET_PAUSED` 累计 tick 数与在队字节<br>• JVM：`-Xlog:gc*` 比较 GC 后堆峰值与 `VmRSS` | 1. Bot 0 明确触发 `NET_PAUSED`（暂停计数 > 0）<br>2. 健康 Bots 1~3 地形到位 P50 相比无慢客户端基线劣化 **≤ 10%**<br>3. GC 后堆峰值与 `VmRSS` 增量 **≤ +50 MiB**（无出站缓冲膨胀）<br>4. 0 `SEND_FAILED` 误伤健康连接 |
| **S10**<br>2 核 CPU 受限容器 | 容器限定 `--cpus=2`（或 `taskset -c 0,1`），4~8 机器人执行 S2/S3（`view-distance=10` 制造压缩算力压力）；对比 A、B（`auto`）、C（`low_cpu`） | • 服务端：`/tnp status` (1 Hz) 记录 `msptEma`、最近 1 秒单 tick 最大耗时 `maxTickMs`、CPU 状态跃迁计数；`/tnp net` 记录 2 级与 6 级压缩包数<br>• 对照：`/forge tps` (1 Hz 100-tick 均值) + `/proc/<pid>/stat` (10 Hz CPU%) | 1. 当高负载触发 `msptEma >= cpuHighMspt` 时，B 组确实跃迁至 `CPU_ELEVATED` 且 2 级压缩包数 > 0<br>2. 突发结束且 `msptEma <= cpuLowMspt` 满 20 tick 后自动回落至 6 级<br>3. 如实记录 B/C 相对 A 的 `maxTickMs` P95、`/forge tps` P95 与 CPU% 差值（不预设虚假收益；仅当压缩确实成为瓶颈时验证收益方向为正） |
| **Soak**<br>30 分钟长跑稳定性 | 沿用 1.2.5-p4 长跑流程（每 30 s 全员传送、每 6 轮跨维度、每 5 分钟踢出重连）对比 A/B | `-Xlog:gc*`、`/tnp status`、服务端日志 | 堆曲线趋势与 A 组平台一致、0 `ERROR/Exception`、断连重连后队列与在途计数归零 |

---

## 9. 尚未解决的问题清单与 Forge 47.4.29 待验证项

以下所有涉及 MC 1.20.1 / Forge 47.4.29 / Netty 内部实现细节的条目，在现有源码中**无法直接证明**，统一标为 **待验证**，必须在 Phase 2 编写适配层代码前用 `javap -c` 或 Forge 47.4.29 实机探针逐一核实：

| 编号 | 待验证项 / 未决问题 | 验证方法 | 不符预期时的降级/备选方案 |
|---|---|---|---|
| **V1** | `ClientboundLevelChunkWithLightPacket#getChunkData().getReadBuffer()` 精确签名，以及是否修改共享 `ByteBuf` 的 `readerIndex` 或每次新建包装 | `javap -c` 反编译 `ClientboundLevelChunkPacketData` | 优先改读只读 `byte[]` 长度（或安全只读访问器）；若不可直接访问则回退按区段数估算或固定 `8192 B` |
| **V2** | `PlayerEvent.PlayerLoggedInEvent` 与 `ChunkMap#updatePlayerStatus` 首次推送初始区块包的精确先后时序 | Forge 47.4.29 实机带时间戳日志验证 | 若首批区块早于 `PlayerLoggedInEvent` 发送，在 `ServerGamePacketListenerImplMixin` 首次见到未初始化玩家 `CHUNK` 包时即时开启 `TRIGGER_LOGIN` 会话（`FlushConsolidationHandler` 仍死守在 `PlayerLoggedInEvent` 安装） |
| **V3** | `PlayerEvent.PlayerRespawnEvent` / `PlayerChangedDimensionEvent` 相对 `ClientboundRespawnPacket` 与新维度区块发送的时序 | Forge 47.4.29 实机日志核对 | 以发包口 `ensureSessionForBurst` 的 `dimChanged` 判定与事件回调双保险、保证幂等 |
| **V4** | `PacketSendListener#onSuccess()` 在 1.20.1 `Connection#doSendPacket` 中是否绑定到 Netty `ChannelFutureListener`（真实写出完成）还是仅在入队时调用 | `javap -c` 反编译 `net.minecraft.network.Connection` | 若 `onSuccess` 非写完成回调，则放弃 `PacketSendListener` 扣减，改为仅依赖公开 Netty API（`isWritable` / `bytesBeforeUnwritable`）或登录后极轻量出站 Handler 仅对大包（`>= 4 KiB`）挂完成回调，并加超时衰减防泄漏 |
| **V5** | Forge 47.4.29 `ServerConnectionListener` 对 Netty `Channel` 配置的默认 `WriteBufferWaterMark` 实际高低水位值 | 实机连接时打印 `channel.config().getWriteBufferHighWaterMark()` / `LowWaterMark()` | 根据实测水位校准 `NET_THROTTLED` 的 `headroom` 比例阈值，仍不篡改通道默认水位 |
| **V6** | 原版 `CompressionEncoder` 在 `handlerRemoved` 时是否显式调用 `deflater.end()` | `javap -c` 反编译 `net.minecraft.network.CompressionEncoder` | 原版已调则绝不重复调；未调则评估由 JVM Cleaner 还是安全钩子释放 |
| **V7** | `online-mode=true` 时 `CipherEncoder`（AES/CFB8）是否严格保持字节长度不变 | `javap -c` 检查 `CipherEncoder` | 在 `/tnp net` 中明确标注 `protocolFrameBytes` 为加密前协议帧字节 |
| **V8** | MC 1.20.1 `CompressionDecoder` / `Varint21FrameDecoder` 的单包未压缩最大字节常量（`8 MiB` 还是 `2 MiB`） | `javap -c` 反编译 `CompressionDecoder` | 用实测常量作为 Tier-2 超大包债务理论最坏上界 `s_max` |
| **V9** | 将 `compressionThreshold` 设高于 `server.properties` 协商值（如协商 256、TNP 设 512）时，在原版 1.20.1 客户端与 Velocity / BungeeCord 代理下是否 100% 放行 `dataLength == 0` 的大透传包 | 实机客户端 + Velocity 协议源码核对 | 若任意主流代理拒绝 `dataLength==0 && size>=negotiatedThreshold`，则彻底移除 `compressionThreshold` 配置项，完全沿用 `server.properties` 协商值 |
| **Q1** | `/tnp preset <name>` 是否只做内存临时切换，还是同步写回 `teleport_netopt-common.toml`？（当前暂定临时切换，需人工拍板） | 人工确认 | 确定后落入 `TnpCommand` 实现 |
