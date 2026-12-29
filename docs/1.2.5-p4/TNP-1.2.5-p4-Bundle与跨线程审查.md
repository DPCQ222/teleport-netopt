# TNP 1.2.5-p4 专项审查：Bundle 生命周期检测与跨线程可见性

审查对象：`teleport_netopt 1.2.5-p3` 源码与生产 JAR
环境：Minecraft 1.20.1 / Forge 47.4.29 / Java 17（`/opt/jdk17`）/ 纯服务端
结论版本：`1.2.5-p4`（版本号递增，未覆盖 p3）

---

## 0. 结论摘要

| 项 | 结论 | 是否需要改代码 |
|---|---|---|
| 一、Bundle 生命周期检测 | **缺陷成立**。`PacketKind.classify` 是统计口径，按"最重子包"归类且只看前 16 项，混合 Bundle 会被判成 `CHUNK`/`OTHER`，断连保护漏判。实机已复现 `classify=CHUNK` 与 `classify=OTHER` 两种漏判形态 | 是，新增 `containsEntityLifecycle` |
| 二、`hasDisconnected()` 跨线程可见性 | **无法证明**。字段是普通 `private boolean`，无 volatile / 锁 / 原子变量，写点在 Netty 线程。**不能**作为放行依据；但现有代码结构恰好是"只收紧不放宽"，判定行为本身不需要改，需要改的是错误论证与表达方式 | 否（只改注释与结构表达） |
| 三、总开关语义 | p3 存在**语义分裂**：主线程受开关控制、非主线程不受。已统一为"关闭 = 全线程透明" | 是，一行判定前移 |
| 四、既有实现 | 容量策略、区块调度、`TeleportAck`、`SnapshotStore`、Bundle 原子性、主线程保护、溢出降级均未改动 | — |

---

## 一、问题一：Bundle 实体生命周期检测

### 1.1 现状为什么会漏

`PacketKind.classifyBundle` 的职责是"给统计归类"，它的选择规则是 **取 `avgBytes` 最大的子包**，且只看**前 16 个子包**，深度超过 `MAX_BUNDLE_DEPTH` 直接返回 `OTHER`：

```java
for (Packet<?> sub : bundle.subPackets()) {
    PacketKind k = ...;
    if (k == ENTITY_SPAWN) return ENTITY_SPAWN;     // 只对生成包有提前返回
    if (best == null || k.avgBytes() > best.avgBytes()) best = k;
    if (++n >= 16) break;                            // 只看前 16 项
}
```

把它当"是否含实体生命周期"用，会在这三种形状上漏判：

| 形状 | `classify` 结果 | 漏判原因 |
|---|---|---|
| `[区块包, RemoveEntities]` | `CHUNK` | 区块包 8000 B > 移除包 40 B，Remove 被"最重"规则盖掉 |
| `[16×其他包, RemoveEntities]` | `OTHER` | Remove 在第 17 项，越过 16 项上限 |
| 嵌套 > 4 层且内含实体包 | `OTHER` | 深度越界直接归 `OTHER` |

实机日志（本次测试，`tnp test bundlecase` 自报的 `classify` 与 `contains` 两列）：

```text
bundlecase chunkfirst ... classify=CHUNK  contains=true
bundlecase late       ... classify=OTHER  contains=true
bundlecase deep       ... classify=OTHER  contains=true
```

`classify` 为 `CHUNK`/`OTHER` 时，旧代码 `isEntityLifecycle(kind)` 为 `false` → 包被放行 → 进入已关闭 `Connection` 的内部队列，永不发出。**客户端因此收不到 Remove，服务端却认为发过了**，正是要消灭的那类幽灵实体来源。

### 1.2 修复：专用判定而非复用统计分类

新增 `PacketKind.containsEntityLifecycle(Packet<?> packet, int depth)`（`diag/PacketKind.java:141`），实现为 `scanEntityLifecycle`（:145）+ 叶子判定 `isLifecycleLeaf`（:169）。

```java
public static boolean containsEntityLifecycle(Packet<?> packet, int depth) {
    return scanEntityLifecycle(packet, depth, new int[]{MAX_BUNDLE_SCAN});
}
```

覆盖面：`AddEntity` / `AddPlayer` / `AddExperienceOrb`（生成）、`SetEntityData` / `SetEntityMotion` / `UpdateAttributes`（数据）、`MoveEntity` / `MoveVehicle`（移动）、`RemoveEntities`（移除），与 Mixin 的 `isEntityLifecycle` 口径一致。

**没有改 `classify` 一个字符**：统计口径与安全判定是两件事。前者要"这个包主要是什么"，后者要"里面有没有危险子包"，混用必然二选一地出错。

### 1.3 越界策略：保守命中

| 情况 | 返回 | 理由 |
|---|---|---|
| 深度 > `MAX_BUNDLE_DEPTH`（4） | `true` | 与 `classifyBundle` 共用同一常量与判定式，避免两处"最大深度"口径漂移 |
| 访问节点数 > `MAX_BUNDLE_SCAN`（64） | `true` | 总预算而非"每层数量"，防止 `16^4` 型扇出爆炸 |

选择"保守命中"而不是"保守放行"，依据是**调用位置**：这个函数只在连接已被判定不可用时被调用。

- 误判 `true` 的代价：取消一个本来就发不出去的包（零成本）；
- 误判 `false` 的代价：包进入 `Connection` 的内部 `ConcurrentLinkedQueue`，永不发出且无痕迹（正是本次要修的问题）。

`MAX_BUNDLE_SCAN = 64` 的依据：原版 `ServerEntity#addPairing` 最多 4~8 项，第三方模组实测极少超过 20，64 是 3 倍余量。

### 1.4 性能影响

- 主线程断连分支：只在 `hasDisconnected() || !isConnected()` 之后调用，正常玩家一次都不会走到。
- 失败隔离分支：写成 `entityIsolationActive(player) && containsEntityLifecycle(...)`，**顺序有意为之**——先做一次 `HashMap` 查表（绝大多数玩家为 `false` 直接短路），再展开 Bundle。反过来会让每个正常玩家的每个包都多走一次 Bundle 扫描。
- 唯一的分配是每次调用一个 `int[1]`（预算槽），只在上述两个分支发生；正常发包路径零分配、零改动。

### 1.5 一个必须如实记录的发现：嵌套 Bundle 在 1.20.1 无法序列化

实测 `bundlecase nested live`（Bundle 套 Bundle，深度 2）会让玩家连接被服务端编码器断掉：

```text
TNP30 lost connection: Internal Exception: io.netty.handler.codec.EncoderException:
java.io.IOException: Can't serialize unregistered packet
```

字节码依据：`ConnectionProtocol` 的常量池里 `ClientboundBundlePacket` **只出现在 `withBundlePacket`（`BundlerInfo` 工厂）里，不在包注册表中**；`BundlePacket#write` 是空实现（`return`），真正的打包由通道级 `BundlerInfo` 完成，它把每个子包当普通包编码 —— 嵌套的 Bundle 于是找不到包 id。

推论（重要，影响测试设计）：

1. 嵌套 Bundle 只可能出现在"连接已死、包只入队不编码"的路径上，以及"模组构造了注定炸编码器的包"的场景；
2. 所以深度/预算保护**只在断连路径上有实际意义**，这一点在测试里也得到印证（`deep` 在 `flag` 模式被正确取消，在 `live` 模式直接触发编码异常，与 TNP 无关）；
3. 因此**没有**把 `nested`/`deep` 放进"正常连接"测试——那测的是原版编码器的限制，不是 TNP 的行为。

---

## 二、问题二：`hasDisconnected()` 的跨线程可见性

### 2.1 字段事实（反编译 `forge-1.20.1-47.4.29_mapped` 官方 jar）

| 项 | 事实 |
|---|---|
| 字段 | `ServerPlayer.disconnected` |
| 声明 | `private boolean disconnected;` —— **普通字段，非 volatile** |
| 读取 | `hasDisconnected()` 字节码仅 `aload_0; getfield disconnected:Z; ireturn` |
| 写入 | 全类**只有一处** `putfield disconnected:Z`，在 `ServerPlayer.disconnect()` |
| `disconnect()` 内容 | `disconnected = true; ejectPassengers(); if (isSleeping()) stopSleepInBed(true,false);` |
| 调用方 | `ServerGamePacketListenerImpl.onDisconnect(Component)`（`javap` 搜 `.disconnect` 引用确认） |
| 执行线程 | Netty 事件循环（`onDisconnect` 由 `Connection#handleDisconnection` 调用） |
| 同步设施 | 无锁、无 `Atomic`、无 volatile 读/写 → **不存在 happens-before 边** |

所以：**不能**因为"对象引用读取是原子的、对象经过安全发布"就推断字段读取安全。对象发布只保证"看到这个 `ServerPlayer` 时它的构造期写入可见"，不保证"之后另一个线程对字段的写入可见"。这一点 p3 的注释写错了，本次已改正。

### 2.2 权威信号：通道状态是有 volatile 链的

`Connection.isConnected()` 的字节码：

```text
getfield channel; ifnull -> false
getfield channel; invokeinterface Channel.isOpen(); ifeq -> false
```

链路逐层核对：

| 层 | 事实 |
|---|---|
| `Connection.channel` | `private Channel channel;`，全类 `putfield` **仅 1 处**（`channelActive`），构造器不写、**从不置空** |
| `AbstractNioChannel.isOpen()` | `return ch.isOpen();`，`ch` 是 `private final SelectableChannel` |
| `AbstractInterruptibleChannel.isOpen()` | `return !closed;`，`closed` 声明为 **`private volatile boolean closed`**，仅由同类 `close()` 写入 |

volatile 写（`close()`）与 volatile 读（`isOpen()`）构成 happens-before，**任何线程都能看到"通道已关"**。这是唯一可以依赖的门。

### 2.3 代码结构：只收紧，不放宽

```java
if (open && !disconnected) {
    return false;                  // 放行的唯一依据是 open
}
return PacketKind.containsEntityLifecycle(packet, 0);
```

- `open == false` → 必然取消（权威）；
- `disconnected == true` → 取消（补充信号，允许过期 `true` 造成多余取消，不会造成漏放）；
- `disconnected == false` → **不作为放行依据**，仍要 `open == true` 才放行。

即：逻辑标志只参与"收紧"，不参与"放宽"。这正是 p3 的行为，p4 只把它写清楚。

### 2.4 已知保护边界（如实记录）

**逻辑已断连、通道尚未关闭**的窗口内，非主线程可能读到过期的 `false` 而放行。此时包走 `Connection.send` 的 `writeAndFlush` 分支，落到一条正在关闭的通道上：

- Netty 丢弃它（`ChannelFuture` 失败），**不会进入内部 `queue`**，因此不存在"队列无界增长"；
- 服务端状态不受影响（TNP 不记账，原版也不记账）；
- 代价只是"没有显式计数"，不是"制造幽灵实体"。

实机可以看到这个窗口确实存在：`flag` 模式下 `hasDisconnected=true` 而 `isConnected=true`（见测试 T1-3 的 `spawn flag` 行），说明"逻辑断连 / 通道打开"是真实可观测的组合；此时是补充信号把它拦下的。

要彻底消除该窗口，只能把非主线程发包转交主线程队列 —— 属于架构级改动（`send` 变成异步投递，延迟从纳秒级变成 tick 级），不符合本次"最小范围"约束，**未实施，也不声称解决**。

---

## 三、总开关语义（本次明确决策）

### 3.1 p3 的问题

```java
if (!DeferredPackets.onServerThread()) {
    DeferredPackets.noteOffThreadSend();
    if (cancelOffThreadIfClosed(...)) { ... cancel ... }
    return;                       // ← 此时还没读 enabled
}
Settings.Snapshot cfg = Settings.get();
if (!cfg.enabled) return;         // ← 主线程在这里才判
```

结果：**关闭总开关后，主线程全部放行、非主线程仍然拦截**。同一份配置，行为随调用线程变化，用户无法预期，也无法验证。

### 3.2 决策：关闭 = 全线程透明

非主线程分支在取消判定之前加一行 `if (!Settings.get().enabled) return;`（`ServerGamePacketListenerImplMixin.java:103`）。

理由：

1. 配置项原文就是"关闭后本模组什么都不做"。一个关闭的模组去取消别人的包，与"没装"不等价，会造成"关了反而更怪"的排障陷阱。
2. 主线程已经这么实现了（`cfg.enabled` 为 false 时立刻 return，不做任何延迟/取消）。统一到"透明"是改动最小、语义最一致的方向；反过来让主线程在关闭时仍拦截，属于**扩大**关闭状态的副作用。
3. 关闭时 TNP 不持有任何队列（不入队就无队列），"死连接上包堆积"完全等于原版行为，不是本模组引入的回归。

代价（明确记录）：关闭总开关后，非主线程向已关闭连接发的实体包会原样进入 `Connection` 内部队列。这是原版语义，与本模组无关；要这个保护就必须打开总开关。

配置说明已同步（`config/TnpConfig.java:24`），状态页在总开关为关时追加提示"（关闭后主线程与非主线程都不拦截、不取消任何包）"。

### 3.3 仍然保留的一件事

关闭时**保留** `noteOffThreadSend()` 这一行只读计数（`AtomicLong`，不改行为、不碰队列）。它是判断"有没有第三方模组在异步发包"的唯一线索，也是排查本次这类问题的入口。配置注释已写明这个例外。

---

## 四、改动清单

| 文件 | 位置 | 改动 |
|---|---|---|
| `diag/PacketKind.java` | :112 | 新增 `MAX_BUNDLE_SCAN = 64` |
| | :122-141 | 新增 `containsEntityLifecycle(Packet, int)` 及文档（含越界策略论证） |
| | :145-167 | 新增 `scanEntityLifecycle`（递归 + 深度/预算双限） |
| | :169-181 | 新增 `isLifecycleLeaf` |
| `mixin/ServerGamePacketListenerImplMixin.java` | :103 | 非主线程分支先判总开关 |
| | :139-140 | 断连分支改用 `containsEntityLifecycle` |
| | :174-180 | 隔离分支改用 `containsEntityLifecycle`，并调整为"先查隔离表再展开" |
| | :300-373 | `cancelOffThreadIfClosed` 重写文档（字段证据、边界）与结构（权威/补充信号分离） |
| `config/TnpConfig.java` | :24-30 | 总开关语义说明 |
| `command/TnpCommand.java` | :134 | 新增 `/tnp test bundlecase`（仅故障注入开启时注册） |
| | :557-624 | `testBundleCase`（构造 → 断连 → 发包 → 三项判据输出） |
| | :627-674 | `bundleCasePacket`（9 种 Bundle 形状） |
| | :677 / :684 | `spawnPacket` / `chunkPacket` |
| | :776-777 | 状态页总开关为关时追加提示 |
| `gradle.properties` | — | `mod_version=1.2.5-p4` |

未改动：实体队列容量策略、区块调度与预算、`TeleportAck`、`SnapshotStore`、`Bundle` 原包原子性、主线程保护、溢出降级、`releaseAll` 状态模型、`drainChunks`/`flushChunks` 失败处理。未新增任何 `synchronized`，未新增异步队列或重试。
