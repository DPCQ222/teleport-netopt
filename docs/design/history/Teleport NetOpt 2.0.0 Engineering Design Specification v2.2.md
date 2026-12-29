# Teleport NetOpt 2.0.0 Engineering Design Specification v2.2

> **文档状态**：v2.2 定点架构修订版（等待人工审查；**未修改任何生产源码，未启动编码**）  
> **目标版本**：`2.0.0+1.20.1`（基于 `1.2.5-p4` 架构演进）  
> **目标环境**：Minecraft 1.20.1 / Forge 47.4.29 / Java 17 / 纯服务端（客户端零安装、不修改协议）  
> **配套数学审查报告**：[Teleport NetOpt v2.2 DRR Mathematical Audit.md](file:///C:/Users/Ricardo/.gemini/antigravity/brain/4a647311-4fee-4dca-add2-0ebb3aa3cdb6/Teleport%20NetOpt%20v2.2%20DRR%20Mathematical%20Audit.md)

---

## 1. v2.1 → v2.2 修订溯源表

| 编号 | 级别 | 修订项 | 变更原因 | 影响范围 |
|---|---|---|---|---|
| V22-1 | **P0** | **移除自定义 `compressionThreshold` 配置，完全使用登录协商阈值**；严格区分协议阈值、压缩等级、压缩接管状态三者 | v2.1 保留 `Math.max(negotiated, configured)` 不能保证客/服阈值一致，且缺乏经过验证的阈值同步机制 | `TnpConfig`, `Settings`, `CompressionEncoderMixin`, `NetTuning`, 第 8 节 |
| V22-2 | **P0** | **重新推导 DRR 单账本状态机与伪代码**：明确定义 13 个核心变量、确立 `playerByteDeficit == 0 \|\| playerByteDebt == 0` 互斥不变量、统一 Tier-1/Tier-2 均消费历史 deficit、重写案例 A/B 逐 tick 复算 | v2.1 案例 A/B 存在个人 `deficit` 与 `playerByteDebt` 记账不统一及 Tick 5 债务漏减错误 | `core/FairChunkScheduler`, 第 5 节, 独立数学审查报告 |
| V22-3 | **P0** | **修复 `PlayerChunkQueue` 比较器方向与索引一致性**：给出显式 Java 比较器语义、`enqueue`/`pollBest`/`cancelByKey` 伪代码、同 tick `Forget`/`enqueue` 确定性、generation 校验与单测用例 | v2.1 写 `priority DESC, distSq DESC` 又声称最近区块在数组末尾，存在描述歧义 | `core/PlayerChunkQueue`, 第 4 节 |
| V22-4 | **P0** | **修复 P0/P1/P2 双维度预算分配并重算 12 人登录案例**：区块数预算与字节预算独立计算、同时约束；`hasHeadP1`/`hasHeadP2` 基于队首需求动态生效并带 Work-Conserving 回收 | v2.1 将 `96` 区块 80% 混同于实际发送能力，忽略 `1536 KiB / 40 KiB = 38` 区块的字节瓶颈 | `core/FairChunkScheduler`, 第 6 节 |
| V22-5 | **P1** | **修复 CPU 缩放与单玩家预算边界**：明确 `B_P_eff = min(B_P_cfg, B_G)`、`cpuScale ∈ [0.50, 1.00]`、`B_G >= 64 KiB` 硬下界，以及按当 tick 有效预算重分类 Tier-1/Tier-2 | v2.1 未保证缩放后 $B_{P,\text{eff}} \le B_G$，也未说明 $B_G$ 缩小时已有全服债务能否偿还 | `core/FairChunkScheduler`, `core/AdaptiveController`, 第 7 节 |
| V22-6 | **P1** | **修正 `ThreadLocal` 缓冲生命周期说明**：不再将 G1 Region 写死为 1 MiB，明确 Humongous = `regionSize / 2`、`256 KiB` 为每线程缓存上限、`BUFFER_EPOCH` 仅为惰性失效 | v2.1 将 G1 Region 默认值过度简化且未区分“惰性失效”与“关服主动释放” | `net/NetTuning`, 第 9 节 |
| V22-7 | **P1** | **完善连续传送会话管理**：明确 `sessionStartedAt` / `lastTeleportAt` / `sessionDeadline` / `lastPosition`、会话最长寿命防无限延长、严格区分 Block 坐标与 Chunk 坐标 | v2.1 未限制连续合并无限延长会话，也未严格区分 `pruneFarChunks` 距离单位 | `diag/TeleportMonitor`, `diag/TeleportSession`, 第 10 节 |
| V22-8 | **P1** | **补齐四套预设完整参数对照表**，明确 `STATIC_LOCKED` 锁定范围及永不关闭的安全护栏 | v2.1 缺少 `AUTO / BALANCED / LOW_CPU / NARROWBAND` 的完整参数映射 | `core/Preset`, `config/Settings`, 第 11 节 |
| V22-9 | **P1** | **拆分网络字节统计口径**：区分 `protocolFrameBytes`、`clientReceivedProtocolBytes`、`interfaceTxBytes`，重写 S8 +2% 验收口径 | v2.1 将服务端网卡 TX 与客户端 socket 收包混称为 `actualOutboundBytes` | `net/NetStats`, `tnp-bench` v2, 第 12、13 节 |
| V22-10 | 额外审查 | 完成 14 项额外审查：显式标注旧 generation 跨维度包边界、`FlushConsolidationHandler` 行为边界、P0 长期抢占边界与单包阻塞边界 | 避免隐瞒设计局限与未验证假设 | 第 14、15 节 |

---

## 2. 完整架构

### 2.1 架构与数据流图

```mermaid
flowchart TD
    subgraph Adapter["Forge 1.20.1 适配层 (mixin / adapter / net)"]
        SGP["ServerGamePacketListenerImplMixin\n(唯一业务包拦截出口)"]
        CE["CompressionEncoderMixin\n(严格使用协商阈值 + 动态压缩等级)"]
        EV["TnpEvents\n(Tick START/END / Login / Respawn / DimChange / Quit)"]
        FLOW["NettyFlowObserver\n(仅公开 API: isWritable / bytesBeforeUnwritable)"]
    end

    subgraph Guard["安全底线层 (保留 1.2.5-p4 已验证逻辑，永不因预设关闭)"]
        DG["DisconnectGuard\n(权威 isConnected volatile 链 + containsEntityLifecycle)"]
        ISO["FailureIsolation\n(区块 SEND_FAILED -> 清队 + 隔离 + 断连)"]
    end

    subgraph Core["纯 Java Core (零 MC/Forge/Netty/fastutil 依赖)"]
        CPU["CpuPressureModel\n(全服 MSPT EMA + cpuScale in 0.50..1.00)"]
        BP["ConnectionBackpressureModel\n(单连接 3 态背压机)"]
        AC["AdaptiveController\n(正交组合 + resolveTargetMode 恢复)"]
        DRR["FairChunkScheduler<K,T>\n(P0/P1/P2 双维 DRR + 单账本债务)"]
        PQ["PlayerChunkQueue<T>\n(数组尾部出队 + 索引同步 + Forget 抵消)"]
    end

    subgraph Net["动态网络栈 (net)"]
        NT["NetTuning\n(volatile 等级策略 + 256KiB 缓存上限 + Flush合并)"]
        NS["NetStats\n(LongAdder: compressedBytes / protocolFrameBytes)"]
    end

    SGP -->|"非主线程 / 断连 / 隔离"| DG
    SGP -->|"Chunk(全入队, 无直通) / ForgetChunk"| DRR
    EV -->|"tickMs"| CPU
    FLOW -->|"writable / headroom / inFlight"| BP
    CPU --> AC
    BP --> AC
    AC -->|"volatile AdaptivePolicy"| NT
    AC -->|"单连接背压态 + cpuScale"| DRR
    DRR --> PQ
    DRR -->|"SEND_FAILED"| ISO
    CE <--> NT
    CE --> NS
```

### 2.2 模块边界约束
- **`com.teleportnetopt.core`**：纯 JDK 17（仅依赖 `java.util.*`），**严禁** import 任何 `net.minecraft.*`、`net.minecraftforge.*`、`io.netty.*`、`it.unimi.dsi.fastutil.*`。不引入 DI 框架或多余接口层，仅通过 `QueuedChunk<T>` 与单方法 `ChunkDispatchSink<K, T>` 与适配层交互。
- **`com.teleportnetopt.adapter` / `mixin` / `net` / `diag` / `config` / `command`**：负责 Forge 47.4.29 与 MC 1.20.1 绑定、Netty 公开 API 采集、安全底线与 `/tnp` 运维命令。

---

## 3. 核心类职责

| 层级 | 类名 | 核心职责 |
|---|---|---|
| `core` | `Preset` | `AUTO` / `BALANCED` / `LOW_CPU` / `NARROWBAND` 完整参数映射 |
| `core` | `ChunkPriority` | 枚举 `P0(0)`、`P1(1)`、`P2(2)`（整数值越小优先级越高）及基于区块切比雪夫距离的分档函数 |
| `core` | `ChunkKey` | 区块坐标 `pack(cx, cz)` / `unpackX` / `unpackZ`、区块切比雪夫距离与平方距离 |
| `core` | `QueuedChunk<T>` | 不可变条目 `(long key, int cx, int cz, int generation, long enqueueSeq, int estimatedPayloadBytes, T payload)` |
| `core` | `PlayerChunkQueue<T>` | 纯 Java 队列：维护 `ArrayList<QueuedChunk<T>> items` 与 `HashMap<Long, Integer> keyToIndex`，最佳元素位于尾部（`items.size() - 1`），支持 O(1) 尾部弹出、Swap-Remove 索引同步与 generation 过滤 |
| `core` | `CpuPressureModel` | 全服 MSPT EMA（单 tick 钳位 `[0.1, 200.0] ms`）、三态滞回与 `cpuScale ∈ [0.50, 1.00]` |
| `core` | `ConnectionBackpressureModel` | 单连接 `NET_HEALTHY / NET_THROTTLED / NET_PAUSED` 四水位滞回状态机 |
| `core` | `AdaptiveController` | 正交组合全服 CPU 与单连接背压、管理 `ACTIVE_AUTO / STATIC_LOCKED / DEGRADED_STATIC / BYPASSED` 与 `resolveTargetMode` |
| `core` | `FairChunkScheduler<K, T>` | 严格按第 5、6 节状态机与伪代码执行 P0/P1/P2 双维 DRR、单账本 `deficit/debt` 更新、Tier-1/Tier-2 超大包调度 |
| `adapter` | `ChunkBridge` | 衔接 `ServerPlayer` / `Connection` 与 `FairChunkScheduler`，提取区块负载估算、Netty 公开 API 背压信号与在途区块字节 |
| `adapter` | `DisconnectGuard` | 保留 1.2.5-p4 已验证的主/非主线程断连取消与 `containsEntityLifecycle` 递归预算扫描 |
| `mixin` | `ServerGamePacketListenerImplMixin` | 唯一业务发包 `@Inject`：显式 `instanceof ClientboundLevelChunkWithLightPacket`（修复混合 Bundle 强转崩溃）与 `ClientboundForgetLevelChunkPacket` |
| `mixin` | `CompressionEncoderMixin` | **完全沿用登录协商阈值** + 运行期动态 `Deflater.setLevel()` + 零分配 VarInt + 关闭接管时还原 `DEFAULT_COMPRESSION` |
| `net` | `NetTuning`, `NetStats` | `256 KiB` 上限 `ThreadLocal` 缓冲（空闲缩容 + 惰性代际失效）、登录后 Flush 合并、`compressedBytes` 与 `protocolFrameBytes` 统计 |
| `config` | `TnpConfig`, `Settings`, `ConfigMigrator` | `configVersion=2` 不可变快照、交叉校验钳位、1.x 旧配置 `.v1.bak` 备份 |
| `diag` | `TeleportMonitor`, `TeleportSession`, `TeleportSnapshot`, `PacketKind`, `PacketMeter`, `MeterRegistry`, `SnapshotStore` | 4 类突发会话管理、连续传送合并/上限/滚动、异步有界快照、补齐 `TeleportEntity`/`SetEquipment` 分类 |
| `command` | `TnpCommand` | `/tnp status | net | dump | reload | preset` |

---

## 4. `PlayerChunkQueue<T>` 算法与一致性设计（V22-3）

### 4.1 排序不变量与显式比较器定义
为了使 `pollBest()` 直接从 `ArrayList` **尾部**（`index = items.size() - 1`）弹出（避免头部删除导致 $O(n)$ 数组搬移），队列排序必须满足：
- **越差（低优先、越远、越晚入队）的元素排在数组前面（索引小）**；
- **越佳（高优先、越近、越早入队）的元素排在数组末尾（索引大，`size - 1` 为全队最佳元素）**。

定义显式 Java 比较器（设玩家当前区块坐标为 `(playerChunkX, playerChunkZ)`）：
```java
// 返回值 < 0 表示 a 排在 b 前面（a 比 b 更差）；返回值 > 0 表示 a 排在 b 后面（a 比 b 更佳）
int compareForTailBest(QueuedChunk<T> a, QueuedChunk<T> b,
                       int playerChunkX, int playerChunkZ,
                       int p0Radius, int p1Radius) {
    // 1. 优先级：P0(0) 优于 P1(1) 优于 P2(2)
    //    b.prio - a.prio：若 a=P0(0), b=P2(2)，返回 +2 > 0 => a 排在 b 后面（更靠近尾部）
    int prioA = ChunkPriority.of(a.cx, a.cz, playerChunkX, playerChunkZ, p0Radius, p1Radius).rank();
    int prioB = ChunkPriority.of(b.cx, b.cz, playerChunkX, playerChunkZ, p0Radius, p1Radius).rank();
    if (prioA != prioB) {
        return Integer.compare(prioB, prioA);
    }

    // 2. 同优先级：距离越近越优先（distSq 越小越靠近尾部）
    long distA = ChunkKey.distSqChunks(a.cx, a.cz, playerChunkX, playerChunkZ);
    long distB = ChunkKey.distSqChunks(b.cx, b.cz, playerChunkX, playerChunkZ);
    if (distA != distB) {
        return Long.compare(distB, distA);
    }

    // 3. 同距离：稳定入队序号 enqueueSeq 越小（越早入队）越优先（越靠近尾部）
    return Long.compare(b.enqueueSeq, a.enqueueSeq);
}
```
> **自检**：设 `a = (P0, dist=0, seq=1)`，`b = (P2, dist=25, seq=2)`。`compare(a, b) = Integer.compare(2, 0) = +1 > 0`，故排序后数组为 `[b, a]`，`items.get(size - 1)` 精确为 **`a`**。

### 4.2 核心操作伪代码（含索引同步、Swap-Remove 与 Generation 过滤）

```java
// 不变量：
//   1. items.size() == keyToIndex.size()
//   2. 对任意 0 <= i < items.size()：keyToIndex.get(items.get(i).key) == i
//   3. totalEstimatedBytes == sum(e.estimatedPayloadBytes for e in items)

boolean enqueue(QueuedChunk<T> chunk, int maxQueued, int currentGeneration) {
    if (chunk.generation != currentGeneration) {
        return false; // 拒绝旧 generation 区块入队
    }
    Integer existingIdx = keyToIndex.get(chunk.key);
    if (existingIdx != null) {
        QueuedChunk<T> old = items.get(existingIdx);
        totalEstimatedBytes += (chunk.estimatedPayloadBytes - old.estimatedPayloadBytes);
        items.set(existingIdx, chunk);
        // 坐标相同但 enqueueSeq/payload 更新，标记 orderDirty 保证同距离稳定序一致
        orderDirty = true;
        return true;
    }
    if (items.size() >= maxQueued) {
        return false; // 溢出，由调用方按溢出策略处理
    }
    int idx = items.size();
    items.add(chunk);
    keyToIndex.put(chunk.key, idx);
    totalEstimatedBytes += chunk.estimatedPayloadBytes;
    orderDirty = true;
    return true;
}

boolean cancelByKey(long key) {
    Integer idxObj = keyToIndex.remove(key);
    if (idxObj == null) {
        return false;
    }
    int idx = idxObj;
    int lastIdx = items.size() - 1;
    QueuedChunk<T> removed = items.get(idx);
    totalEstimatedBytes -= removed.estimatedPayloadBytes;

    if (idx != lastIdx) {
        // Swap-Remove：将末尾元素搬到 idx，并同步更新其索引
        QueuedChunk<T> moved = items.get(lastIdx);
        items.set(idx, moved);
        keyToIndex.put(moved.key, idx);
        orderDirty = true; // 仅发生搬移时破坏已有局部序
    }
    items.remove(lastIdx);
    return true;
}

void ensureOrdered(int playerChunkX, int playerChunkZ, int p0Radius, int p1Radius,
                   boolean sortByDistance, int currentGeneration) {
    // 若队列内混有旧 generation（防御性兜底），先线性剔除
    boolean purged = purgeStaleGenerationIfNeeded(currentGeneration);
    if (!sortByDistance) {
        return; // 非距离排序模式仍保持尾部最新/或反向 FIFO，按需处理
    }
    if (!orderDirty && !purged
            && playerChunkX == lastSortChunkX && playerChunkZ == lastSortChunkZ) {
        return; // O(1) 快速跳过
    }
    items.sort((a, b) -> compareForTailBest(a, b, playerChunkX, playerChunkZ, p0Radius, p1Radius));
    // 排序后 O(n) 线性重建索引，严格恢复不变量 2
    keyToIndex.clear();
    for (int i = 0, n = items.size(); i < n; i++) {
        keyToIndex.put(items.get(i).key, i);
    }
    lastSortChunkX = playerChunkX;
    lastSortChunkZ = playerChunkZ;
    orderDirty = false;
}

QueuedChunk<T> peekBest(int currentGeneration) {
    while (!items.isEmpty()) {
        QueuedChunk<T> best = items.get(items.size() - 1);
        if (best.generation != currentGeneration) {
            // 防御性过滤：旧 generation 绝不进入发送阶段
            pollRawTail();
            continue;
        }
        return best;
    }
    return null;
}

QueuedChunk<T> pollBest(int currentGeneration) {
    QueuedChunk<T> best = peekBest(currentGeneration);
    if (best == null) {
        return null;
    }
    return pollRawTail();
}

private QueuedChunk<T> pollRawTail() {
    int lastIdx = items.size() - 1;
    QueuedChunk<T> removed = items.remove(lastIdx);
    keyToIndex.remove(removed.key);
    totalEstimatedBytes -= removed.estimatedPayloadBytes;
    return removed;
}
```

### 4.3 同 tick `Forget` 与 `enqueue` 确定性行为
1. **先 `enqueue(k)` 后 `Forget(k)`（同 tick）**：`enqueue` 放入队列 → `cancelByKey(k)` 将其从队列移除 → `Forget` 包正常发往客户端；结果：区块不会在 `Forget` 之后发出。
2. **先 `Forget(k)` 后 `enqueue(k)`（同 tick）**：`cancelByKey(k)` 抵消任何更早的排队副本（或空操作）→ `Forget` 包立即发往客户端 → 新的 `enqueue(k)` 入队并在 tick 末排空发出；结果：客户端先卸载旧区块、后收到新区块，与原版时序完全等价。

### 4.4 对应单元测试清单（L1 必测）
1. `testPriorityAndDistanceOrder`：混入 P0/P1/P2、同距不同 `seq` 的 20 个区块，断言 `pollBest()` 严格按 `P0(近→远, seq小→大) → P1 → P2` 依次弹出。
2. `testSwapRemoveIndexIntegrity`：入队 10 个区块，依次取消首元素、中间元素、尾元素，每次操作后断言 `items.size() == keyToIndex.size()` 且全部 `keyToIndex.get(items.get(i).key) == i`、总字节精确守恒。
3. `testSameTickEnqueueAndForgetOrder`：分别测试 `enqueue→forget`（队列为空）与 `forget→enqueue`（新包保留）。
4. `testStaleGenerationRejected`：递增 `currentGeneration` 后，验证旧代际区块既无法新入队，也无法经 `peekBest()`/`pollBest()` 流出。

---

## 5. DRR 完整状态定义、逐 Tick 伪代码与数值模拟（V22-2）

> 完整形式化证明、反例测试与不可保证边界详见配套报告：[Teleport NetOpt v2.2 DRR Mathematical Audit.md](file:///C:/Users/Ricardo/.gemini/antigravity/brain/4a647311-4fee-4dca-add2-0ebb3aa3cdb6/Teleport%20NetOpt%20v2.2%20DRR%20Mathematical%20Audit.md)。

### 5.1 完整状态变量定义（13 个核心变量 × 7 项属性）

| 变量名 | 作用域 | 初始值 | 每 tick 何时更新 | 何时增加 | 何时扣减 | 允许为负? | 上限 | 玩家退出/断连清理 |
|---|---|---|---|---|---|---|---|---|
| `playerByteDeficit` | 每玩家 | `0` | Step 5（加净量子）与每次发送后 | Step 5 加 `q_B_net`（仅当 `playerByteDebt == 0`） | 发送包时扣 `min(def, s)`；队列空时清 0 | **否（`>= 0`）** | `playerDeficitCap = 2 * B_P_eff` | 随玩家状态移除清零 |
| `playerChunkDeficit` | 每玩家 | `0` | Step 5 与每次发送后 | Step 5 加 `playerChunkQuantum` | 每次发送扣 `1`（最小 0）；队列空清 0 | **否（`>= 0`）** | `maxChunkBudgetPerTick` | 随玩家状态移除清零 |
| `playerByteDebt` | 每玩家 | `0` | Step 3（偿还）与超大包发送后 | 发送超大包且 `s > playerByteDeficit` 时加 `s - fromDef` | Step 3 扣 `min(debt, playerQuantum)` | **否（`>= 0`）** | 有界：`<= s_max`（单包上界） | 随玩家状态移除清零（个人债不转嫁他人） |
| `globalByteDebt` | 全服 | `0` | Step 2（偿还）与 Tier-2 发送后 | 发送 Tier-2 超大包时加 `s - B_G` | Step 2 扣 `min(globalByteDebt, B_G)` | **否（`>= 0`）** | 有界：`<= max(0, s_max - B_G_min)` | **不随单玩家退出清零**（全服真实发出的字节债仍需由全服后续 tick 消化） |
| `playerQuantum` ($q_B$) | 本 tick 每玩家 | 临时计算 | Step 3 前（仅对活跃非 `NET_PAUSED` 玩家） | `NET_PAUSED` 玩家为 `0`；否则按健康权重 `2`、受限权重 `1` 分配 `B_G` | 临时值，tick 末丢弃 | **否（`>= 0`）** | 健康 `B_P_eff`；`NET_THROTTLED` 为 `floor(B_P_eff / 2)` | N/A |
| `playerChunkQuantum` ($q_C$) | 本 tick 每玩家 | 临时计算 | Step 4 前（仅对活跃非 `NET_PAUSED` 玩家） | 若 `n <= G_c` 取 `clamp(need, minC, maxC)` 经公平缩放；若 `n > G_c` 由轮转窗内得 `1`，窗外得 `0` | 临时值，tick 末丢弃 | **否（`>= 0`）** | `maxChunkBudgetPerTick` | N/A |
| `playerDeficitCap` | 本 tick 全服 | `2 * B_P_eff` | Step 1 随 `B_P_eff` 重算 | 随 `B_P_eff` 变化 | 随 `B_P_eff` 缩小（Step 5 夹紧既有 deficit） | **否** | `2 * maxChunkBytesPerTick` | N/A |
| `globalBytesLeft` | 本 tick 全服 | `B_G - debtRepaid` | Step 2 初始化，每次发送后扣减 | 不在 tick 内增加 | 正常/Tier-1 扣 `s`；Tier-2 直接置 `0` | **否（`>= 0`）** | `B_G` | N/A |
| `globalChunksLeft` | 本 tick 全服 | `G_c` | Step 1 初始化，每次发送后扣减 | 不在 tick 内增加 | 每次发送扣 `1` | **否（`>= 0`）** | `G_c` | N/A |
| `oversizedRrCursor` | 全服持久 | `0` | Step 8/9 每次发超大包后 | 成功发出 Tier-1/Tier-2 后置 `(idx + 1) % n` | 取模回绕 | **否（`>= 0`）** | `n - 1` | 活跃表缩容时 `cursor %= n` |
| `normalRrCursor` | 全服持久 | `0` | Step 7 每次轮询步进 | 每次检查一名玩家步进 `(cursor + 1) % n` | 取模回绕 | **否（`>= 0`）** | `n - 1` | 活跃表缩容时 `cursor %= n` |
| `debtRepaidThisTick` | 本 tick 全服 | `0` | Step 2 赋值为 `min(globalByteDebt, B_G)` | 仅 Step 2 赋值一次 | tick 末丢弃 | **否（`>= 0`）** | `B_G` | N/A |
| `oversizedSentThisTick` | 本 tick 全服 | `0` | Step 1 清 0，发超大包置 `1` | Tier-1 或 Tier-2 发出时置 `1` | 下 tick 清 0 | **否（`0` 或 `1`）** | `1`（全服每 tick 至多 1 个超大包） | N/A |

#### 关键核心不变量（Single-Ledger 互斥不变量）
对任意玩家 $i$，在 Step 5 结束及任意单包扣费之后，恒满足：
$$\text{playerByteDeficit}_i == 0 \;\lor\; \text{playerByteDebt}_i == 0$$
- **Tier-1 与 Tier-2 是否允许使用历史 `playerByteDeficit`？** **统一允许！** 所有发包（正常、Tier-1、Tier-2）共用唯一的扣费函数 `chargePlayer(p, s)`：
  ```java
  long fromDeficit = Math.min(p.byteDeficit, s);
  p.byteDeficit -= fromDeficit;
  long shortfall = s - fromDeficit;
  p.byteDebt += shortfall;
  p.chunkDeficit = Math.max(0, p.chunkDeficit - 1);
  ```
  - 正常包因为前提保证 `p.byteDeficit >= s`，`shortfall` 恒为 `0`，`p.byteDebt` 恒为 `0`；
  - Tier-1 / Tier-2 若 `p.byteDeficit >= s` 则直接消费历史赤字且 `p.byteDebt` 仍为 `0`；若 `p.byteDeficit < s` 则 `p.byteDeficit` 归零并将精确差额 `s - oldDeficit` 计入 `p.byteDebt`。**绝不同时存在正 `deficit` 与正 `debt`，绝无重复计账！**

---

### 5.2 逐 Tick 完整调度伪代码（明确执行顺序与竞争优先级）

**竞争与执行优先级总则**：
1. **Tier-2 超级超大包（$s > B_G$）**：受最严格门控（必须 `debtRepaidThisTick == 0 && globalByteDebt == 0 && globalBytesLeft == B_G && p.byteDebt == 0`），符合条件时在 tick 开头按 `P0 > P1 > P2` + `oversizedRrCursor` 至多放行 **1 个** 并占用整 tick；下 tick 必有 `debtRepaidThisTick > 0` 触发**正常流量保护门**（禁止连发 Tier-2），确保正常流与 Tier-1 立即获得服务。
2. **P0 → P1 → P2 三级双维优先级轮询**（当本 tick 未发 Tier-2 时）：
   - 在每个优先级 Pass 内，先检查是否有一名合格玩家可发 **1 个 Tier-1 超大包**（前提：`oversizedSentThisTick == 0 && p.byteDebt == 0 && B_P_eff < s <= min(tierByteCap, globalBytesLeft)`，避免多正常玩家耗尽 `globalBytesLeft` 饿死 Tier-1）；
   - 随后将剩余 `tierByteCap` / `tierChunkCap` 全部投入该优先级的 **Normal DRR 轮询**；
   - 三级 Pass 结束后若仍有预留配额未用完，执行 Work-Conserving 回收扫尾（`P0 → P1`），零浪费。

```java
void drainTick(List<PlayerState> allPlayers, TickConfig cfg, double cpuScale) {
    // ===== Step 1: 重置每 tick 全服有效预算 =====
    long B_G = Math.max(64L * 1024L, (long) Math.floor(cfg.globalMaxBytesPerTick * cpuScale));
    int  G_c = Math.max(1, (int) Math.floor(cfg.globalMaxChunksPerTick * cpuScale));
    long B_P_eff = Math.min(cfg.maxChunkBytesPerTick, B_G);
    long playerDeficitCap = 2L * B_P_eff;
    int  playerChunkCap = cfg.maxChunkBudgetPerTick;
    int  oversizedSentThisTick = 0;
    long tickSentBytes = 0;
    int  tickSentChunks = 0;

    // ===== Step 2: 处理全服债务偿还 =====
    long debtRepaidThisTick = Math.min(globalByteDebt, B_G);
    globalByteDebt -= debtRepaidThisTick;
    long globalBytesLeft = B_G - debtRepaidThisTick;
    int  globalChunksLeft = G_c;

    // 整理队列并筛出活跃非暂停玩家（NET_PAUSED 不累加 deficit、不参与本 tick）
    List<PlayerState> active = new ArrayList<>();
    for (PlayerState p : allPlayers) {
        if (p.isolated || p.paused) continue;
        p.queue.ensureOrdered(p.chunkX, p.chunkZ, cfg.p0Radius, cfg.p1Radius, cfg.sortByDistance, p.generation);
        if (p.queue.peekBest(p.generation) != null) {
            active.add(p);
        } else {
            p.byteDeficit = 0;
            p.chunkDeficit = 0;
        }
    }
    int n = active.size();
    if (n == 0) return;
    oversizedRrCursor %= n;
    normalRrCursor %= n;

    // ===== Step 3, 4, 5: 计算 Quantum -> 偿还玩家个人债务 -> 更新 Deficit =====
    // 权重分配：NET_HEALTHY 权重 2，NET_THROTTLED 权重 1（自动将受限玩家让出的字节分给健康玩家）
    int totalWeight = 0;
    for (PlayerState p : active) totalWeight += (p.throttled ? 1 : 2);
    for (int i = 0; i < n; i++) {
        PlayerState p = active.get(i);
        long qB = p.throttled
                ? Math.min(B_P_eff / 2, B_G / totalWeight)
                : Math.min(B_P_eff, (2L * B_G) / totalWeight);
        int qC = computeChunkQuantum(p, i, n, G_c, normalRrCursor, cfg);

        // Step 3: 先偿还个人债务
        long personalRepaid = Math.min(p.byteDebt, qB);
        p.byteDebt -= personalRepaid;
        long qBNet = qB - personalRepaid;

        // Step 4 & 5: 剩余净量子写入 deficit（当且仅当 byteDebt == 0 时 qBNet > 0）
        p.byteDeficit = Math.min(playerDeficitCap, p.byteDeficit + qBNet);
        p.chunkDeficit = Math.min(playerChunkCap, p.chunkDeficit + qC);
    }

    // ===== Step 9 Gate (Tick-Start): 处理 Tier-2 超级超大包 (s > B_G) =====
    // 严格门控：必须无债务偿还（正常流保护门）且全服无未偿债且尚未消耗本 tick 字节
    boolean tier2Dispatched = false;
    if (debtRepaidThisTick == 0 && globalByteDebt == 0 && globalBytesLeft == B_G && globalChunksLeft >= 1) {
        for (int prio = 0; prio <= 2 && !tier2Dispatched; prio++) {
            for (int off = 0; off < n; off++) {
                int idx = (oversizedRrCursor + off) % n;
                PlayerState p = active.get(idx);
                QueuedChunk<T> head = p.queue.peekBest(p.generation);
                if (head != null && priorityOf(p, head, cfg) == prio
                        && head.estimatedPayloadBytes > B_G && p.byteDebt == 0) {
                    if (dispatchAndCharge(p, head)) {
                        long s = head.estimatedPayloadBytes;
                        // Step 10: 更新全服债务
                        globalByteDebt += (s - B_G);
                        globalBytesLeft = 0;
                        globalChunksLeft -= 1;
                        oversizedSentThisTick = 1;
                        tickSentBytes += s;
                        tickSentChunks += 1;
                        // Step 11: 推进超大包游标
                        oversizedRrCursor = (idx + 1) % n;
                        tier2Dispatched = true;
                        break;
                    }
                }
            }
        }
    }

    // ===== Step 6, 7, 8: P0 -> P1 -> P2 双维度优先级调度（含 Tier-1 与正常包） =====
    if (!tier2Dispatched && globalBytesLeft > 0 && globalChunksLeft > 0) {
        long availB = globalBytesLeft;
        int  availC = globalChunksLeft;

        // Pass P0：仅当存在队首为 P1 或 P2 的玩家时启用 80% 上限，否则可用 100%
        boolean hasHeadP1OrP2 = hasHeadInPriority(active, cfg, 1) || hasHeadInPriority(active, cfg, 2);
        int  p0C = hasHeadP1OrP2 ? (availC * cfg.p0MaxSharePercent / 100) : availC;
        long p0B = hasHeadP1OrP2 ? (availB * cfg.p0MaxSharePercent / 100) : availB;
        runPriorityPass(0, p0C, p0B, active, B_G, B_P_eff, cfg);

        // Pass P1：继承 P0 未用完预算；仅当存在队首为 P2 的玩家时为 P2 保留 10% 底线
        boolean hasHeadP2 = hasHeadInPriority(active, cfg, 2);
        int  p2FloorC = hasHeadP2 ? (availC * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
        long p2FloorB = hasHeadP2 ? (availB * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
        runPriorityPass(1, Math.max(0, globalChunksLeft - p2FloorC),
                           Math.max(0, globalBytesLeft - p2FloorB), active, B_G, B_P_eff, cfg);

        // Pass P2：使用剩余全部预算
        runPriorityPass(2, globalChunksLeft, globalBytesLeft, active, B_G, B_P_eff, cfg);

        // Work-Conserving 回收扫尾：若 P1/P2 未用完预留配额，归还 P0 -> P1
        if (globalBytesLeft > 0 && globalChunksLeft > 0) {
            runPriorityPass(0, globalChunksLeft, globalBytesLeft, active, B_G, B_P_eff, cfg);
            runPriorityPass(1, globalChunksLeft, globalBytesLeft, active, B_G, B_P_eff, cfg);
        }
    }

    // ===== Step 12: 清理已空队列 deficit（保留未还清 debt）并记录统计 =====
    for (PlayerState p : active) {
        if (p.queue.isEmpty()) {
            p.byteDeficit = 0;
            p.chunkDeficit = 0;
        }
    }
    recordTickStats(tickSentBytes, tickSentChunks, globalBytesLeft, globalChunksLeft, globalByteDebt);
}
```

其中 `runPriorityPass(prio, tierCCap, tierBCap, ...)` 内部严格执行：
1. **Step 8（Tier-1 检查，$B_{P,\text{eff}} < s \le B_G$）**：若 `oversizedSentThisTick == 0 && tcLeft >= 1 && tbLeft > B_P_eff`，从 `oversizedRrCursor` 扫描找到首位满足 `head.prio == prio && B_P_eff < s <= min(B_G, tbLeft) && p.byteDebt == 0` 的玩家，发出 1 包，扣 `globalBytesLeft/tbLeft` 与 `globalChunksLeft/tcLeft`，通过 `chargePlayer` 更新 `p.byteDeficit`/`p.byteDebt`，置 `oversizedSentThisTick = 1` 并推进 `oversizedRrCursor = (idx + 1) % n`（**不产生 `globalByteDebt`**）。
2. **Step 7（Normal DRR 轮询，$s \le B_{P,\text{eff}}$）**：用 `idleStreak < n` 循环，每次取 `idx = normalRrCursor; normalRrCursor = (normalRrCursor + 1) % n`，若满足 `head.prio == prio && s <= B_P_eff && p.byteDebt == 0 && p.byteDeficit >= s && p.chunkDeficit >= 1 && s <= tbLeft`，则发出 1 包、扣减所有预算与 deficit、`idleStreak = 0`；否则 `idleStreak++`。

---

### 5.3 两组重新计算且严格复算的数值模拟（全部通过上述伪代码程序复算）

#### 模拟案例 A：4 名玩家（A、B、C 各 1 个 `600 KiB` Tier-1 + 40 个 `40 KiB` 普通包；D 60 个 `40 KiB` 普通包）
参数：$B_G = 1536\text{ KiB}$，$G_c = 96$，$B_P = B_{P,\text{eff}} = 384\text{ KiB}$，`playerDeficitCap` = `768 KiB`，每人 $q_B = 384\text{ KiB}$，同属 P2。

| Tick | `repaid` / 末`gDebt` | 本 tick 发送事件 | A 末态 `(def, debt)` | B 末态 `(def, debt)` | C 末态 `(def, debt)` | D 末态 `(def, debt)` | 实发字节(包) / `remB` | 末游标 `(ovRR, nmRR)` |
|---|---|---|---|---|---|---|---|---|
| **1** | `0` / `0` | `A:T1(600)`, `D:40×9` | `(0, 216)` | `(384, 0)` | `(384, 0)` | `(24, 0)` | `960 KiB` (10) / `576` | `(1, 0)` |
| **2** | `0` / `0` | `B:T1(600)`, `A:40×4`, `B:40×4`, `D:40×10` | `(8, 0)` | `(8, 0)` | `(768, 0)` | `(8, 0)` | `1320 KiB` (19) / `216` | `(2, 0)` |
| **3** | `0` / `0` | `C:T1(600)`, `A:40×7`, `B:40×6`, `C:40×4`, `D:40×6` | `(112, 0)` | `(152, 0)` | `(8, 0)` | `(152, 0)` | `1520 KiB` (24) / `16` | `(3, 1)` |
| **4** | `0` / `0` | `B:40×10`, `C:40×9`, `D:40×10`, `A:40×9` | `(136, 0)` | `(136, 0)` | `(32, 0)` | `(136, 0)` | `1520 KiB` (38) / `16` | `(3, 0)` |
| **5** | `0` / `0` | `A:40×10`, `B:40×10`, `C:40×9`, `D:40×9` | `(120, 0)` | `(120, 0)` | `(56, 0)` | `(160, 0)` | `1520 KiB` (38) / `16` | `(3, 2)` |

> **关键诚实修正（相对 v2.1）**：在 Tick 2 中，玩家 B 经过 Tick 1 (`384`) + Tick 2 (`+384`) 后累计 `def = 768 KiB`，发出 `600 KiB` Tier-1 后**精确剩余 `def = 168 KiB`、`debt = 0`**，因此在同 tick 的 Normal DRR 阶段用剩余 `168 KiB` 发出了 4 个 `40 KiB` 普通包（`B.def = 8`）。这与“统一使用历史 deficit”规则 100% 一致，**不存在任何双账本矛盾**。5 tick 累计实发 `6840 KiB <= 5 × 1536 = 7680 KiB`。

#### 模拟案例 B：3 名玩家（A、B 各 2 个连续 `1800 KiB` Tier-2 + 普通包；C 120 个 `40 KiB` 普通包）
参数：$B_G = 1536\text{ KiB}$，$G_c = 96$，$B_P = B_{P,\text{eff}} = 384\text{ KiB}$，`playerDeficitCap` = `768 KiB`，每人 $q_B = 384\text{ KiB}$。

| Tick | 初`gDebt` → `repaid` → 末`gDebt` | 本 tick 发送事件 | A 末态 `(def, debt)` | B 末态 `(def, debt)` | C 末态 `(def, debt)` | 实发字节(包) / `remB` | 末游标 `(ovRR, nmRR)` |
|---|---|---|---|---|---|---|---|
| **1** | `0 → 0 → 264` | `A:T2(1800)` | `(0, 1416)` | `(384, 0)` | `(384, 0)` | `1800 KiB` (1) / `0` | `(1, 0)` |
| **2** | `264 → 264 → 0` | `C:40×19`（正常流保护门生效） | `(0, 1032)` | `(768, 0)` | `(8, 0)` | `760 KiB` (19) / `512` | `(1, 0)` |
| **3** | `0 → 0 → 264` | `B:T2(1800)`（消费历史 `768`） | `(0, 648)` | `(0, 1032)` | `(392, 0)` | `1800 KiB` (1) / `0` | `(2, 0)` |
| **4** | `264 → 264 → 0` | `C:40×19`（`392+384` 封顶 `768`） | `(0, 264)` | `(0, 648)` | `(8, 0)` | `760 KiB` (19) / `512` | `(2, 0)` |
| **5** | `0 → 0 → 264` | `A:T2(1800)`（Step 3 还 `264` 剩 `def=120`） | `(0, 1680)` | `(0, 264)` | `(392, 0)` | `1800 KiB` (1) / `0` | `(1, 0)` |
| **6** | `264 → 264 → 0` | `C:40×19` | `(0, 1296)` | `(120, 0)` | `(8, 0)` | `760 KiB` (19) / `512` | `(1, 0)` |
| **7** | `0 → 0 → 264` | `B:T2(1800)`（Step 3 后 `def=504`） | `(0, 912)` | `(0, 1296)` | `(392, 0)` | `1800 KiB` (1) / `0` | `(2, 0)` |
| **8** | `264 → 264 → 0` | `C:40×19` | `(0, 528)` | `(0, 912)` | `(8, 0)` | `760 KiB` (19) / `512` | `(2, 0)` |

> **关键诚实修正（相对 v2.1）**：v2.1 曾遗漏 Tick 5 Step 3 对 A 的债务扣减（`264 - 384 -> debt=0, def=120`），导致错算 A 需等到 Tick 6。按严格伪代码复算，A 在 Tick 5 已清债并拥有 `def=120`，发出第 2 个 `1800 KiB` 后精确产生 `debt = 1800 - 120 = 1680 KiB`。8 tick 总实发 `10240 KiB <= 8 × 1536 + 0 = 12288 KiB`；正常玩家 C 在全部偶数 tick 稳定发出 `760 KiB`（累计 76 个区块 = `3040 KiB`），未被饿死。

---

## 6. P0/P1/P2 双维度预算算法与 12 人同时登录复算（V22-4）

### 6.1 双维度独立配额与零浪费回收
区块数量配额（`chunks`）与字节配额（`bytes`）**严格独立计算、发送时必须同时满足两者**（`tcLeft >= 1 && tbLeft >= s`）：
- **P0（切比雪夫半径 `<= p0RadiusChunks = 1`，即 3×3）**：
  - 若当前活跃玩家中存在队首为 P1 或 P2 的玩家：`p0C = floor(availC * p0MaxSharePercent / 100)`，`p0B = floor(availB * p0MaxSharePercent / 100)`；
  - 否则（如全员刚登录、所有队首都是 P0）：`p0C = availC`，`p0B = availB`（100% 投入 P0）。
- **P1（`1 < r <= p1RadiusChunks = 3`，补齐原 7×7）**：
  - 自动继承 P0 未用完的所有预算；
  - 若存在队首为 P2 的玩家，为 P2 保留 `p2FloorC = floor(availC * (100 - p0p1MaxSharePercent) / 100)` 与 `p2FloorB = floor(availB * (100 - p0p1MaxSharePercent) / 100)`；否则保留 0。
- **P2（`r > 3`，视距外圈）**：使用全部剩余 `globalChunksLeft` 与 `globalBytesLeft`。
- **Work-Conserving 回收**：若 P2 未用完其保留的 `10%`（或 P1/P2 未用完 `20%`），同 tick 立即回扫 `P0 → P1`，**绝不浪费剩余预算，绝不超发任一硬上限**。

### 6.2 12 名玩家同时登录（每区块 40 KiB）精确复算
基础参数：`G_c = 96 区块/tick`，`B_G = 1536 KiB/tick`，`B_P = 384 KiB/tick`，`p0MaxSharePercent = 80%`，`p0p1MaxSharePercent = 90%`。  
**瓶颈识别**：每区块 `40 KiB` 时，全服每 tick **字节上限最多支持 `floor(1536 / 40) = 38` 个区块**（远小于数量上限 `96`），**本场景为字节受限，不是 96 区块受限**。

#### 场景 6.2.1：纯 12 名玩家同时登录（每人 9 个 P0 + 40 个 P1 + 50 个 P2，均 `NET_HEALTHY`）
每人字节 quantum：`q_B = min(384, floor(1536 / 12)) = 128 KiB/tick`；区块 quantum：`q_C = floor(96 / 12) = 8`。因前 3 tick 所有队首皆为 P0，`hasHeadP1OrP2 == false`，P0 享受 100% 双维预算（`96 区块 / 1536 KiB`）：

| Tick | 实际 P0 发出 | 实际 P1 发出 | 实际 P2 发出 | 实发总区块 / 总字节 | 剩余区块 `remC` / 剩余字节 `remB` | 每人末 `byteDeficit` | 里程碑 |
|---|---|---|---|---|---|---|---|
| **1** | **36**（12 人 × 3 块） | 0 | 0 | `36 块 / 1440 KiB` | `60 块 / 96 KiB` | 全员 `8 KiB` | 全员 50 ms 内收到脚下 `(0,0)` + 2 邻块 |
| **2** | **36**（12 人 × 3 块） | 0 | 0 | `36 块 / 1440 KiB` | `60 块 / 96 KiB` | 全员 `16 KiB` | 全员累计 6/9 P0 区块 |
| **3** | **36**（12 人 × 3 块） | 0 | 0 | `36 块 / 1440 KiB` | `60 块 / 96 KiB` | 全员 `24 KiB` | **150 ms 内全员 100% 集齐 P0（3×3）** |
| **4** | 0 | **36**（12 人 × 3 块） | 0 | `36 块 / 1440 KiB` | `60 块 / 96 KiB` | 全员 `32 KiB` | 平滑进入 P1（7×7 余部） |
| **5** | 0 | **38**（L0~L1×4, L2~L11×3） | 0 | `38 块 / 1520 KiB` | `58 块 / 16 KiB` | L0~1=`0`, L2~11=`40` | 字节打满 99.0%，`nmRR` 移至 L2 下 tick 优先 |

#### 场景 6.2.2：12 名新登录玩家（L0~L11，队首 P0）+ 2 名老传送玩家（E0~E1，队首 P2）
共 14 名活跃玩家：`q_B = floor(1536 / 14) = 109 KiB/tick`，`q_C = floor(96 / 14) = 6`。因 `hasHeadP2 == true`，P0 初始双维上限为 `76 区块 / 1228 KiB`（最多 30 块 P0），P2 留出余量，未用完部分由 Work-Conserving 回收：

| Tick | P0 预算上限(实际发) | P1 实际发 | P2 实际发（E0, E1） | 实发总区块 / 总字节 | `remC` / `remB` | 说明 |
|---|---|---|---|---|---|---|
| **1** | `76块 / 1228KiB` (**24 块 = 960 KiB**) | 0 | **4 块**（E0×2, E1×2 = 160 KiB） | `28 块 / 1120 KiB` | `68 块 / 416 KiB` | 受单人 `def=109` 整除 `40` 限制，每人发 2 块剩 `29 KiB` 结转 |
| **2** | `76块 / 1228KiB` (**32 块 = 1280 KiB**，含回收 2 块) | 0 | **6 块**（E0×3, E1×3 = 240 KiB） | `38 块 / 1520 KiB` | `58 块 / 16 KiB` | Pass P0 发 30 块，P2 发 6 块后剩 `96 KiB` 回收给 L6/L7 发 2 块 P0 |
| **3** | `76块 / 1228KiB` (**32 块 = 1280 KiB**，含回收 2 块) | 0 | **6 块**（E0×3, E1×3 = 240 KiB） | `38 块 / 1520 KiB` | `58 块 / 16 KiB` | `nmRR` 从 L8 起步，L8~L11 与 L0~L3 发 3 块，L4~L7 发 2 块 |
| **4** | **20 块**（补齐全部剩余 P0） | **12 块**（全员×1） | **4 块**（E0×2, E1×2 = 160 KiB） | `36 块 / 1440 KiB` | `60 块 / 96 KiB` | **200 ms 内 12 人全部完成 P0 且开启 P1，E0/E1 零停顿共收 20 块 P2** |

---

## 7. CPU 缩放与单玩家预算边界（V22-5）

1. **`cpuScale` 取值范围**：硬钳位在 **`[0.50, 1.00]`**（绝不允许 `cpuScale <= 0`）：
   - `CPU_NORMAL` / `CPU_ELEVATED`：`cpuScale = 1.00`；
   - `CPU_CRITICAL`：`cpuScale = 0.75`（可配置最低不低于 `0.50`）。
2. **`B_G` 与 `G_c` 取整与硬下界**：
   - `B_G = Math.max(64L * 1024L, (long) Math.floor(globalMaxBytesPerTick * cpuScale))`（向下取整，且硬下界 **`64 KiB/tick`**）；
   - `G_c = Math.max(1, (int) Math.floor(globalMaxChunksPerTick * cpuScale))`（向下取整，且硬下界 **`1 区块/tick`**）。
3. **单玩家有效字节预算**：
   $$B_{P,\text{eff}} = \min(\text{maxChunkBytesPerTick},\; B_G)$$
   恒成立 $B_{P,\text{eff}} \le B_G$。当 `B_P_eff` 因 CPU 缩放变小时，Step 5 同步用新的 `playerDeficitCap = 2 * B_P_eff` 夹紧各玩家 `byteDeficit`。
4. **Tier-1 / Tier-2 动态重分类**：
   - 超大包分类**不写入 `QueuedChunk`**，而是在每 tick 调度时实时比对当 tick 的 `(B_P_eff, B_G)`：
     - $s \le B_{P,\text{eff}}$ → 正常包；
     - $B_{P,\text{eff}} < s \le B_G$ → Tier-1；
     - $s > B_G$ → Tier-2。
   - 因此即使某区块在 `cpuScale = 1.0` 时是 Tier-1（如 `1200 KiB`），在 `cpuScale = 0.75`（`B_G = 1152 KiB`）时会自然按当 tick 的 Tier-2 规则处理，不会出现跨档漏洞。
5. **CPU 状态变化生效时机与既有债务处理**：
   - `CpuPressureModel` 在 `ServerTickEvent.END` 先于 `drainTick()` 更新，缩放系数于**当 tick 立即生效**；
   - 已产生的 `globalByteDebt` 由每 tick 至少 `64 KiB` 的 `B_G` 持续偿还，至多 $\lceil D / 64\text{ KiB} \rceil$ tick 必然清零，**永不发生无法偿还的债务死锁**。

---

## 8. 压缩协议安全设计（V22-1）

### 8.1 Minecraft 1.20.1 压缩协商机制与三概念严格分离
- 登录阶段服务端依据 `server.properties` 的 `network-compression-threshold` 发送 `ClientboundLoginCompressionPacket(threshold)`，随后服务端挂载 `CompressionEncoder(threshold)`、客户端挂载 `CompressionDecoder(threshold)`。
- **协议安全底线**：服务端 `CompressionEncoder` 与客户端 `CompressionDecoder` **必须使用完全一致的协商阈值**。在没有经过完整协议与主流代理（Velocity/BungeeCord）验证的阈值重协商机制之前，**v2.2 彻底移除自定义 `network.compressionThreshold` 配置项**，完全使用原版协商值 `tnp$negotiatedThreshold`。

| 概念 | 含义 | 可否在线热修改 | 2.2 行为 |
|---|---|---|---|
| **协议阈值（`tnp$negotiatedThreshold`）** | 决定走 `dataLength=0` 透传还是 zlib 压缩的帧协议边界 | **否（全连接期不可变）** | 仅在 `CompressionEncoder#<init>(int threshold)` 捕获一次，绝不覆盖、绝不偏离 `server.properties` 协商值 |
| **压缩等级（`normalCompressionLevel` / `burstCompressionLevel`）** | RFC 1950 标准 zlib 流内部压缩搜索努力度（1~9），解压格式对客户端完全透明 | **是（实时对已在线与新连接生效）** | EventLoop 线程独占调用 `Deflater.setLevel(target)`，加 1 秒防抖（拥塞急救 `低→高` 立即切换） |
| **压缩接管状态（`compressionTakeover()`）** | 本模组是否接管 `CompressionEncoder#encode`（受 `general.enabled`、`network.enabled`、`normalCompressionLevel != -1` 及 Krypton 让出共同决定） | **是（`/tnp reload` 立即生效）** | 接管关闭时，若 `tnp$activeLevel != Deflater.DEFAULT_COMPRESSION`，先恢复 `tnp$deflater.setLevel(Deflater.DEFAULT_COMPRESSION)` 并重置 `tnp$activeLevel`，再 `return` 交还原版 `encode` |

### 8.2 `Deflater` 生命周期与异常安全
- 每个 TCP 连接独占一个 `CompressionEncoder` 实例，Netty 保证同一连接的 `encode()` 在单一 EventLoop 线程串行执行，无跨线程共享 `Deflater`。
- `deflate()` 循环外层固定 `try / finally { tnp$deflater.reset(); }`，保证单包异常不污染后续包。
- 不调用 `tnp$deflater.end()`（原版 `CompressionEncoder` 生命周期与 `handlerRemoved` 行为列为**待验证 V6**）。
- 始终保持 `nowrap = false`（标准 zlib 头 + Adler-32），内联 `writeVarInt(ByteBuf, int)` 消除每包 `FriendlyByteBuf` 分配。

---

## 9. `ThreadLocal` 输入缓冲区生命周期与内存上限（V22-6）

1. **缓冲语义**：`MAX_CACHED_INPUT = 256 KiB`（`262,144 B`）是**每个调用线程保留的最大复用缓存数组上限**，而非单次压缩允许的最大数据包容量。
2. **超限数据处理**：遇到 `size > 256 KiB` 的大包时，直接执行一次性堆分配 `new byte[size]` 完成该包压缩，**不回写进 `ThreadLocal`**，防止偶发超大包永久抬高线程常驻内存。
3. **与 G1GC Humongous 阈值的关系**：
   - G1GC 的 Region Size **不是固定 1 MiB**，而是由 JVM 根据堆大小自动选取（范围 `1 MiB ~ 32 MiB`，2 的幂）或由 `-XX:G1HeapRegionSize` 指定；Humongous 对象阈值为 **`regionSize / 2`**。
   - 在最小 Region（`1 MiB`）下，Humongous 阈值为 `512 KiB`；将缓存上限设为 **`256 KiB`** 可保证在**任何合法的 G1 Region Size（1 MiB～32 MiB）下均严格小于 Humongous 阈值**，绝不落入巨型对象分配路径。
4. **内存上界成立条件**：
   - `NetTuning.inputBuffer(size)` **严格仅由 `CompressionEncoderMixin#encode` 调用**（即 Netty EventLoop IO 线程集合，记其线程数为 $T_{\text{io}}$）。
   - 仅当调用方严格遵守上述线程限定时，总复用缓存上界才成立：$\le T_{\text{io}} \times 256\text{ KiB}$（若被第三方代码误在无限动态线程池上调用，该上界不成立）。
5. **生命周期与 `BUFFER_EPOCH` 诚实说明**：
   - `BufferSlot` 每 1,024 次调用检查一次空闲时间：若 `buf.length > 64 KiB` 且超过 `60 s` 未触碰 `> 64 KiB` 的包，自动缩容回 `64 KiB`。
   - `ServerStoppedEvent` 递增 `volatile int BUFFER_EPOCH`：**这只是惰性失效机制，并不是在关服瞬间主动遍历并清理所有线程的 `ThreadLocalMap`**。
   - **重启 / 线程退出 / 类加载器生命周期**：独立服务端进程退出时随 JVM 回收；集成服/单人切存档时，旧 Netty EventLoopGroup 销毁后其 IO 线程退出，线程对应的 `ThreadLocalMap` 随线程对象被 GC 回收；若测试或嵌入式宿主复用同一线程，下次进入时因 `slot.epoch != BUFFER_EPOCH` 惰性释放旧数组（并执行 `INPUT_BUFFER.remove()` 清理引用，避免类加载器泄漏）。

---

## 10. 连续传送生命周期与坐标单位规范（V22-7）

### 10.1 会话时间与位置字段定义

| 字段 | 类型与单位 | 含义 |
|---|---|---|
| `sessionStartedAt` | `long`（`System.currentTimeMillis()`，ms） | 当前 `TeleportSession` 首次创建时间戳（合并时不刷新） |
| `lastTeleportAt` | `long`（ms） | 该玩家最近一次触发传送/合并的时间戳 |
| `sessionDeadline` | `long`（ms） | 当前会话允许合并延长的绝对硬截止时间：`sessionStartedAt + maxSessionMergeMs`（默认 `maxSessionMergeMs = 4000 ms`） |
| `lastPosition` | `(double x, double y, double z)`（**Block 方块坐标**） | 上一 tick（或上次触发时）玩家精确方块位置 |
| `lastChunkPos` | `(int chunkX, int chunkZ)`（**Chunk 区块坐标**，`Math.floorDiv((int)Math.floor(x), 16)`） | 队列排序与 P0/P1/P2 切比雪夫分档专用坐标 |

### 10.2 合并、滚动与清理规则（禁止无限延长会话）
1. **合并窗口**：当同维度位移超过 `teleportDistanceThreshold`（单位：**Block 方块**）时，若 **`now - lastTeleportAt < minTeleportIntervalMs`** **且** **`now < sessionDeadline`**：
   - 执行**会话合并**：复用当前会话，更新 `lastTeleportAt = now`、`lastPosition`、`lastChunkPos`，**不刷新 `sessionStartedAt` 与 `sessionDeadline`**（防止高频连续传送无限延长同一会话导致快照永不落盘与计数漂移）；
   - 若本次合并位移大于 `teleportDistanceThreshold`，仍对队列执行一次 `pruneFarChunks(playerChunkX, playerChunkZ, keepRadiusChunks)`。
2. **结束旧会话并创建新会话（会话滚动）**：当同维度触发且满足 **`now - lastTeleportAt >= minTeleportIntervalMs`** **或** **`now >= sessionDeadline`** 时：
   - 执行 `pruneFarChunks` → 结算并异步落盘旧会话 → 开启新 `TRIGGER_TELEPORT` 会话（重置 `sessionStartedAt = now`、`sessionDeadline = now + maxSessionMergeMs`、`drainTicks = 0`）。
3. **跨维度传送（强制绕过 `minTeleportIntervalMs`）**：
   - 触发于 `PlayerChangedDimensionEvent` 与发包口/tick `dimChanged`（幂等）；
   - 立即 `queue.clear()` + `dimGen++` + 清零 `playerByteDeficit`（保留 `playerByteDebt` 不清零以防切维刷债）+ 结算旧会话 + 开启 `TRIGGER_DIMENSION` 会话。
4. **死亡重生（强制绕过 `minTeleportIntervalMs`）**：
   - 触发于 `PlayerRespawnEvent`；跨维度重生执行 `clear() + dimGen++`，同维度重生执行 `pruneFarChunks`；若 `throttleRespawnBurst = true` 开启 `TRIGGER_RESPAWN` 会话。
5. **`pruneFarChunks` 距离单位硬规定**：
   - **统一使用 Chunk 坐标（整数区块单位）**，严禁与 Block 坐标混用！
   - 保留半径：`int keepRadiusChunks = Math.max(2, serverViewDistanceChunks + 2);`
   - 裁剪条件：移除所有满足 `ChunkKey.chebyshevDist(e.cx, e.cz, playerChunkX, playerChunkZ) > keepRadiusChunks` 的队列条目（与原版方形视距跟踪区完全一致！）。

### 10.3 四大生命周期时序图（登录 / 同维度 / 跨维度 / 重生）

```mermaid
sequenceDiagram
    participant C as Client
    participant MC as Server/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant SCH as FairChunkScheduler

    Note over C,SCH: 场景1: 登录突发 (TRIGGER_LOGIN) — 全入队, P0/P1/P2 三级 DRR
    C->>MC: Login + LoginCompressionPacket(negotiatedThreshold)
    MC->>C: setupCompression(固定协商阈值, 永不热改)
    MC->>EV: PlayerLoggedInEvent -> installFlushHandler
    EV->>SCH: openSession(TRIGGER_LOGIN, dimGen++) [待验证 V2 首批包时序]
    MC->>MIX: LevelChunkWithLightPacket -> enqueue(全部入队, 无直通)
    loop ServerTickEvent.END
        EV->>SCH: DRR(P0 3x3 -> P1 7x7 -> P2 外圈) [受全服硬上限+背压约束]
        SCH->>C: Connection.send(chunk)
    end
```

```mermaid
sequenceDiagram
    participant MC as ServerPlayer/ChunkMap
    participant EV as TnpEvents
    participant MIX as SGP_Mixin
    participant MON as TeleportMonitor
    participant SCH as FairChunkScheduler

    Note over MC,SCH: 场景2/3/4: 同维度合并与滚动 / 跨维度 / 重生
    alt 跨维度 (dimChanged 或 PlayerChangedDimensionEvent)
        EV->>MON: 强制绕过 minTeleportIntervalMs
        MON->>SCH: queue.clear() + dimGen++ + finish(prev) + openSession(DIMENSION)
    else 死亡重生 (PlayerRespawnEvent)
        EV->>MON: 强制绕过 minTeleportIntervalMs
        MON->>SCH: 跨维 clear+dimGen++ / 同维 pruneFarChunks(Chunk单位) + openSession(RESPAWN)
    else 同维度跳变 (Block位移 > 32)
        MIX->>MON: ensureSessionForBurst
        alt dt < minTeleportIntervalMs 且 now < sessionDeadline
            MON->>SCH: 合并会话 + pruneFarChunks(Chunk单位)
        else 滚动新会话
            MON->>SCH: pruneFarChunks(Chunk单位) + finish(prev) + openSession(TELEPORT)
        end
    end
    MC->>MIX: ForgetLevelChunkPacket -> cancelByKey(O(1) Swap-Remove) + 放行原包
```

---

## 11. 四套预设完整参数表与 `STATIC_LOCKED` 边界（V22-8）

### 11.1 四套预设完整映射表

| 参数 | `AUTO`（默认） | `BALANCED` | `LOW_CPU` | `NARROWBAND` |
|---|---|---|---|---|
| `normalCompressionLevel` | `6` | `4` | `2` | `6` |
| `burstCompressionLevel` | `2` | `4`（不切换） | `2`（不切换） | `6`（不切换） |
| `globalMaxBytesPerTick`（未压缩估算） | `1536 KiB`（6 级约 `21.1 Mbps`） | `1536 KiB` | `2048 KiB`（2 级约 `34.6 Mbps`） | `512 KiB`（6 级约 `7.0 Mbps`） |
| `maxChunkBytesPerTick`（单玩家上限） | `384 KiB` | `384 KiB` | `512 KiB` | `192 KiB` |
| `globalMaxChunksPerTick` | `96` | `96` | `128` | `48` |
| `cpuScale` 策略 | 动态：`CRITICAL` 缩放 `0.75x`（下界 `0.50x`） | 固定 `1.00`（不随 MSPT 缩放） | 固定 `1.00` | 固定 `1.00` |
| 背压策略（4 档水位） | 启用（`128/192/256/512 KiB` + 公开 `isWritable`） | **始终启用**（同 `AUTO`） | **始终启用**（同 `AUTO`） | **始终启用**（收紧：`64/128/192/384 KiB`） |
| 是否允许动态压缩（运行期切等级） | **是**（CPU 吃紧且健康切 2 级，拥塞强制 6 级） | **否**（锁定 `4` 级） | **否**（锁定 `2` 级） | **否**（锁定 `6` 级） |
| 是否允许动态 CPU 缩放调度 | **是**（根据 `CpuPressureModel` 缩放 `B_G`/`G_c`） | **否** | **否** | **否** |

### 11.2 `STATIC_LOCKED` 的精确含义与永不关闭的安全护栏
- **`STATIC_LOCKED` 仅锁定两项自适应动作**：① 关闭基于 MSPT 的动态压缩等级切换（固定使用预设等级）；② 关闭基于 MSPT 的全服 `cpuScale` 缩放（固定 `1.00`）。
- **无论选择哪套预设（包括 `STATIC_LOCKED` 与 `DEGRADED_STATIC`），以下 5 项安全保护始终强制生效、绝不允许关闭**：
  1. 单连接 Netty 背压保护（`NET_THROTTLED` / `NET_PAUSED`）；
  2. 区块队列容量上限（`maxQueuedChunks`）与维度 `generation` 隔离；
  3. 全服硬预算（`globalMaxBytesPerTick`、`globalMaxChunksPerTick`）与两级超大包债务守恒；
  4. 主/非主线程断连保护（`DisconnectGuard` + `containsEntityLifecycle`）；
  5. 区块发送失败隔离（`FailureIsolation`：清队 + 标记隔离 + 断开坏连接）。

---

## 12. 配置默认值、交叉校验与字节统计口径（V22-9）

### 12.1 2.0.0 配置默认值清单（已移除自定义 `compressionThreshold`）

| Section | Key | 默认值 | 范围 | 说明 |
|---|---|---|---|---|
| `general` | `configVersion` / `enabled` / `preset` / `metricsEnabled` | `2` / `true` / `"auto"` / `true` | — | 旧 1.x 自动备份 `.v1.bak` |
| `triggers` | `teleportDistanceThreshold` / `minTeleportIntervalMs` / `maxSessionMergeMs` / `throttleLoginBurst` / `throttleRespawnBurst` | `32.0` / `500` / `4000` / `true` / `true` | `8~512` / `0~10000` / `500~15000` / bool / bool | 跨维度与重生强制绕过防抖 |
| `chunk_scheduler` | `minChunkBudgetPerTick` / `drainTargetTicks` / `maxChunkBudgetPerTick` | `2` / `40` / `48` | `0~64` / `0~200` / `1~256` | `min=0` 关闭区块节流 |
| `chunk_scheduler` | `maxChunkBytesPerTick` / `globalMaxChunksPerTick` / `globalMaxBytesPerTick` | `393216` / `96` / `1572864` | `32768~4194304` / `8~1024` / `65536~16777216` | `B_G` 运行期硬下界 `65536 B` |
| `chunk_scheduler` | `p0RadiusChunks` / `p1RadiusChunks` / `p0MaxSharePercent` / `p0p1MaxSharePercent` | `1` / `3` / `80` / `90` | `0~4` / `1~8` / `50~95` / `60~98` | 切比雪夫区块半径；取消直通绕过 |
| `chunk_scheduler` | `teleportWindowTicks` / `maxQueuedChunks` / `sortByDistance` / `maxBackpressurePauseTicks` | `40` / `1024` / `true` / `200` | `0~200` / `64~8192` / bool / `40~1200` | — |
| `adaptive` | `cpuLowMspt` / `cpuHighMspt` / `cpuCriticalMspt` / `cpuCriticalScale` | `25.0` / `35.0` / `45.0` / `0.75` | `5~80` / `10~95` / `15~120` / `0.50~1.00` | `cpuScale` 硬下界 `0.50` |
| `adaptive` | `backpressureWarnResumeBytes` / `WarnBytes` / `ResumeBytes` / `PauseBytes` | `131072` / `196608` / `262144` / `524288` | 严格递增四档 | `128 / 192 / 256 / 512 KiB` |
| `network` | `enabled` / `normalCompressionLevel` / `burstCompressionLevel` / `flushConsolidate` / `flushConsolidateAfter` / `forceCompressionOverride` | `true` / `6` / `2` / `true` / `16` / `false` | bool / `-1,1~9` / `1~9` / bool / `2~256` / bool | **无 `compressionThreshold` 键**，完全沿用 `server.properties` 协商值 |
| `diagnostics` | `snapshotBeforeSeconds` / `After` / `autoSnapshot` / `snapshotAsync` / `maxSnapshotBytes` / `keepSnapshotFiles` / `snapshotQueueCapacity` | `5` / `5` / `true` / `true` / `1048576` / `50` / `128` | 同 1.2.5-p4 | 主线程永不写盘 |

**强制交叉校验（`Settings.reload()`）**：`minC <= maxC <= globalC`；`B_P <= globalB`；`p0R <= p1R`；`p0MaxShare <= p0p1MaxShare`；`cpuLow < cpuHigh < cpuCritical`；`warnResume < warn < pauseResume < pause`；`burstLevel <= normalLevel`（当 `normalLevel > 0`）；`maxSessionMergeMs >= minTeleportIntervalMs`。任何违反自动钳位并打 `WARN`。

### 12.2 网络字节统计口径精细拆分（V22-9）

| 口径名称 | 采集位置与方式 | 含 TCP/IP 头? | 含加密开销? | 含其他连接/系统流量? | 适用场景 |
|---|---|---|---|---|---|
| **`estimatedPayloadBytes`** | 服务端主线程入队时读取区块未压缩负载估算 | 否 | 否 | 否（仅排队区块） | DRR 配额、队列内存与在途估算 |
| **`compressedBytes`** | `CompressionEncoderMixin`（EventLoop）纯 zlib 输出长度 | 否 | 否 | 否（仅压缩分支包） | `/tnp net` 压缩比与档位效率 |
| **`protocolFrameBytes`** | `CompressionEncoderMixin` 出口：`varIntSize(bodyLen) + bodyLen` | 否 | 否（加密层在其后） | 否（仅当前服务端 MC 连接；接管关闭时不计） | `/tnp net` 实时协议吞吐（仅同接管态内自比） |
| **`clientReceivedProtocolBytes`** | `tnp-bench` v2 客户端 `socket.on('data')` 累计所有测试机器人接收字节总和 | 否（TCP payload） | 若 `online-mode=true` 含流加密密文（基准统一 `online-mode=false`） | **否**（仅精确统计被测 MC 机器人连接） | **S8 `+2.0%` 流量对比唯一主验收口径**（A/B/C 三组完全一致，不依赖 TNP 压缩接管！） |
| **`interfaceTxBytes`** | OS `/proc/net/dev` 对应网卡（`lo`）TX 字节差分 | **是**（含 TCP/IP 头及重传） | 同上 | **可能**（含 RCON、SSH、本机其他回环进程） | 辅助交叉核对（检测 TCP 重传异常与 `tc netem` 生效情况） |

> **S8 `+2.0%` 验收口径修正**：A（原版，无 TNP）、B（TNP `auto`）、C（TNP `narrowband`）三组在统一 `online-mode=false` 环境下，**严格以 `clientReceivedProtocolBytes`（全部 4 个机器人 TCP socket 接收字节总和）作为主比较指标**，确保三组口径 100% 对齐，并以 `interfaceTxBytes` 作重传辅助校验。

---

## 13. 测试与基准验证矩阵

- **L1（纯 Java JUnit，`./gradlew test`）**：
  - `PlayerChunkQueueTest`（第 4.4 节全部 4 项）；
  - `FairChunkSchedulerTest`（精确断言案例 A 5 ticks、案例 B 8 ticks、12 人纯登录与混合登录、CPU 缩放 `1.0 → 0.5` 债务偿还、$|A| > G_c$ 轮转、`NET_PAUSED` 不累加 deficit）；
  - `AdaptiveControllerTest`（`DEGRADED_STATIC` 下 `/tnp reload` 分别切 `narrowband`/`enabled=false`/`auto` 均精确落入 `resolveTargetMode`）；
  - `DeflaterDynamicLevelTest`（单 `Deflater` 1,000 次 `6↔2↔4↔1` 动态切换 + `Inflater` 100% 字节还原）。
- **L2（构建与字节码）**：Java 17 `./gradlew clean test build reobfJar` + `verifyRefmap`（major 61、0 未解析 Mixin 目标）。
- **L3（实机协议与回归）**：混合 `BundlePacket` 不崩、传送中反复切换压缩等级与关闭接管恢复 6 级（0 解码断线）、500 ms 内同维→跨维 0 旧维度包残留、1.x `.v1.bak` 迁移、1.2.5-p4 断连 9 形态回归。
- **L4（`tnp-bench` v2，S1~S10 + Soak）**：
  - **S7（12 机器人 200 ms 内冷登录）**：客户端 100 ms `clientReceivedProtocolBytes/s` 聚合峰值相对 A 压降 ≥ 60%；P0(3×3) P95 ≤ 300 ms；P0+P1(7×7) P95 ≤ 800 ms；12 机器人 P0+P1 耗时 `Max/Min <= 1.5x`；0 次突破全服硬上限。
  - **S8（20 Mbps / 25 ms WAN）**：B/C 组 `clientReceivedProtocolBytes` 总和相对 A 组增幅 **≤ +2.0%**；地形到位 P50 劣化 ≤ +10%；拥塞窗内 ≥ 95% 压缩包为 6 级。
  - **S9（1 机器人 1 Mbps 慢客户端 + 3 健康机器人）**：慢客户端触发 `NET_PAUSED` > 0；健康机器人到位 P50 劣化 ≤ 10%；GC 后堆与 `VmRSS` 增量 ≤ +50 MiB。
  - **S10（2 核受限容器）**：高载触发 `CPU_ELEVATED` 且 2 级压缩包 > 0；回落 20 tick 后恢复 6 级；如实记录 `maxTickMs` P95 与 `/forge tps` P95 差值。

---

## 14. 14 项额外审查结论与架构边界

| # | 审查问题 | 涉及章节 | 结论与处理方案 | 级别 |
|---|---|---|---|---|
| 1 | DRR deficit 是否无限累积？ | 第 5.1 节 | **否**：`playerByteDeficit <= 2 * B_P_eff`，`playerChunkDeficit <= maxChunkBudgetPerTick`，队列空时清零 | 已闭环 |
| 2 | 玩家数 $|A| > G_c$ 时如何处理？ | 第 5.2 节 | 轮转窗口内连续 `G_c` 名玩家各得 `qC=1`，`normalRrCursor` 跨 tick 推进，最坏 $\lceil |A|/G_c \rceil$ tick 轮到一次 | 已闭环 |
| 3 | `NET_PAUSED` 玩家是否累积 deficit？ | 第 5.2 节 | **否**：`paused` 玩家跳过 Step 3~5，绝不在暂停期囤积赤字造成解冻泄洪 | 已闭环 |
| 4 | 玩家退出时债务是否清理？ | 第 5.1 节 | 个人 `playerByteDebt` 随退出清零；**全服 `globalByteDebt` 不清零**（物理发出字节已占用链路） | 已闭环 |
| 5 | `Forget` 抵消是否误删已发送区块？ | 第 4.3 节 | **否**：已发区块在 `pollBest()` 时已移出队列；`Forget` 原包始终放行客户端 | 已闭环 |
| 6 | 旧 generation 区块能否在清理后重新入队？ | 第 4.2、10.2 节 | **已知边界**：`ClientboundLevelChunkWithLightPacket` 不含维度字段（待验证）；若第三方模组在切维**之后**仍手动发旧维包，无法凭包体辨别。`generation` 可 100% 杜绝已入队旧维包残留 | **P2 已知边界** |
| 7 | Tier-2 债务会否因 CPU 缩放无法偿还？ | 第 7 节 | **否**：`cpuScale >= 0.50` 且 `B_G >= 64 KiB` 硬下界保证有限债务必在有限 tick 还清 | 已闭环 |
| 8 | P0 长期占用是否导致 P2 饥饿？ | 第 6.1 节 | `p0MaxSharePercent = 80%`、`p0p1MaxSharePercent = 90%` 为 P2 留出 10% 底线；但极端高频登录风暴下 P2 排空时间仍会拉长（物理带宽权衡） | **P2 已知边界** |
| 9 | 单一大包是否阻塞同玩家后续正常包？ | 第 4.2、5.2 节 | **存在有限队首阻塞**：玩家队首为 Tier-1 时需等 `oversizedRrCursor` 轮到（最多 $K$ tick）且该优先级剩余字节 `>= s` 才放出；这是为保距离/优先级顺序的有意取舍 | **P2 已知边界** |
| 10 | 单包最大长度是否真有协议上界？ | 第 15 节 V8 | MC 1.20.1 `CompressionDecoder` 有硬上限常量（`8 MiB` 或 `2 MiB`），具体数值列为**待验证 V8** | **P1 待验证** |
| 11 | `CompressionEncoder` 的 `reset`/`setLevel`/`handlerRemoved` 是否冲突？ | 第 8.2、15 节 V6 | `encode` 单 EventLoop 串行无并发冲突；原版 `handlerRemoved` 是否 `end()` 列为**待验证 V6** | **P1 待验证** |
| 12 | 动态压缩等级在 Forge 47.4.29 原版编码器中能否安全实现？ | 第 8.1、15 节 V10 | 1.2.5-p4 已验证 `@Redirect new Deflater()` 与 `@Inject encode` refmap 有效；运行期 `reset() -> setLevel() -> setInput()` 需经 L1 + L3 实机验证 | **P1 待验证** |
| 13 | `FlushConsolidationHandler` 是否延迟关键控制包？ | 第 2.1、8 节 | 1.2.5-p4 已启用 `consolidateWhenNoReadInProgress=true`，非读阶段按 EventLoop 单轮调度异步 flush（亚毫秒级）；极端高包频下可能合并最多 `16` 次写，列为可关开关 `network.flushConsolidate` | **P2 已知权衡** |
| 14 | 统计指标是否因采样窗口不一致出错？ | 第 12.2、13 节 | v2.2 统一规定 S8 三组均使用 `clientReceivedProtocolBytes`，`NetStats` 采样差值仅作同配置自观测，且 L4 剔除预热轮取 3 次稳态 | 已闭环 |

---

## 15. Forge 47.4.29 待验证清单与未解决问题

| 编号 | 待验证项 / 未决项 | 验证方式 | 不符预期时的备选方案 |
|---|---|---|---|
| **V1** | `ClientboundLevelChunkWithLightPacket#getChunkData().getReadBuffer()` 签名、只读性及是否产生拷贝/改变 `readerIndex` | `javap -c` 核对 `ClientboundLevelChunkPacketData` | 改用只读长度估算或安全反射/回退固定 `8192 B` |
| **V2** | `PlayerLoggedInEvent` 与 `ChunkMap#updatePlayerStatus` 首批区块发送的先后顺序 | Forge 47.4.29 实机日志 | 若首批区块早于事件，在 Mixin 首见新玩家 `CHUNK` 包时即时开 `TRIGGER_LOGIN` 窗 |
| **V3** | `PlayerRespawnEvent` / `PlayerChangedDimensionEvent` 相对 `ClientboundRespawnPacket` 与新维度区块发送的时序 | Forge 47.4.29 实机日志 | 保持事件与发包口 `dimChanged` 幂等双保险 |
| **V4** | `PacketSendListener#onSuccess()` 在 1.20.1 `Connection#doSendPacket` 中是否为 Netty `ChannelFuture` 写完成回调 | `javap -c` 核对 `net.minecraft.network.Connection` | 若非写完成回调，放弃 `PacketSendListener` 扣减，仅以公开 Netty `isWritable`/`bytesBeforeUnwritable` 或登录后大包专用出站回调替代 |
| **V5** | Forge 47.4.29 `ServerConnectionListener` 默认 `WriteBufferWaterMark` 高低水位数值 | 实机打印 `channel.config()` 水位 | 按实测水位校准 `NET_THROTTLED` 的 `headroom` 比例阈值 |
| **V6** | 原版 `CompressionEncoder` 在 `handlerRemoved` 时是否调用 `deflater.end()` | `javap -c` 核对 `CompressionEncoder` | 原版已调则绝不重复调；未调则评估安全释放 |
| **V7** | `online-mode=true` 时 `CipherEncoder` 是否严格保持帧长不变 | `javap -c` 核对 `CipherEncoder` | 在 `/tnp net` 注明 `protocolFrameBytes` 为加密前协议帧字节 |
| **V8** | MC 1.20.1 `CompressionDecoder` 单包未压缩最大长度常量（`2 MiB` / `8 MiB`） | `javap -c` 核对 `CompressionDecoder` | 用实测常量作为数学审查报告中的 $s_{\max}$ |
| **V10** | JDK 17 `Deflater` 在 `CompressionEncoderMixin` 热路径反复 `reset() -> setLevel() -> finish()` 的实机稳定性与 JNI 开销 | L1 单测 + L3/S10 实机压测 | 若某 JVM 上 `setLevel` 开销异常，改为连接内按需复用 2 个轻量 `Deflater`（6 级/2 级）或退回仅静态预设 |
| **Q1** | `/tnp preset <name>` 是否仅内存临时生效，还是同步写回 TOML？（待人工拍板） | 人工确认 | 确认后落入 `TnpCommand` |
