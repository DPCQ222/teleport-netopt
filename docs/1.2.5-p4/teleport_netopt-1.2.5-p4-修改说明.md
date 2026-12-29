# TNP 1.2.5-p4 修改说明

版本：`1.2.5-p4`（`mods.toml` 与 JAR 文件名一致；未覆盖 1.2.5-p3）
环境：Minecraft 1.20.1 / Forge 47.4.29 / Temurin 17.0.20.1 / 纯服务端
性质：最小范围定点修复，**只改三处**：Bundle 生命周期判定、非主线程判定表达、总开关语义

---

## 1. 改了什么

| # | 问题 | 结论 | 改动 |
|---|---|---|---|
| 一 | `isEntityLifecycle(PacketKind.classify(packet))` 会把混合 Bundle 判成 `CHUNK`/`OTHER`，断连保护漏判 | **缺陷成立**，实机复现两种漏判形态 | 新增 `PacketKind.containsEntityLifecycle(Packet, int)`，逐个子包递归判定；三个调用点改用它 |
| 二 | `hasDisconnected()` 跨线程可见性 | **无法证明**：字段是普通 `private boolean`，写点在 Netty 线程，无 volatile/锁/原子 | 行为不变（本来就是"只收紧不放宽"），重写文档与结构，把"权威信号"与"补充信号"分开 |
| 三 | 总开关关闭时主线程放行、非主线程仍拦截 | **语义分裂** | 非主线程分支先判 `Settings.get().enabled`，统一为"关闭 = 全线程透明" |

完整论证见 `TNP-1.2.5-p4-Bundle与跨线程审查.md`（含反编译字节码依据）。

### 1.1 `PacketKind`（`diag/PacketKind.java`）

| 行 | 内容 |
|---|---|
| :112 | `MAX_BUNDLE_SCAN = 64` —— 单次调用的节点总预算（不是每层 16，防 `16^4` 扇出） |
| :122-141 | `containsEntityLifecycle(Packet<?>, int)`：Bundle 递归，命中 Spawn/Data/Move/Remove 即返回 |
| :145-167 | `scanEntityLifecycle`：深度 > `MAX_BUNDLE_DEPTH`（4）或预算耗尽 → **返回 true（保守命中）** |
| :169-181 | `isLifecycleLeaf`：九种实体生命周期包的 `instanceof` 链 |

**未改 `classify` 一个字符**，统计口径完全保持原样。

越界为什么选"命中"而不是"不命中"：该函数只在连接已判定不可用时被调用，误判 true 只是取消一个发不出去的包，误判 false 则让包进入 `Connection` 内部队列永不发出且无痕迹。

### 1.2 Mixin（`mixin/ServerGamePacketListenerImplMixin.java`）

| 行 | 改动 |
|---|---|
| :103 | 非主线程分支先判 `!Settings.get().enabled` → 直接放行（与主线程一致） |
| :139-140 | 主线程断连分支：`isEntityLifecycle(kind)` → `PacketKind.containsEntityLifecycle(packet, 0)` |
| :174-180 | 隔离分支同样改判定，并调整为**先查隔离表再展开 Bundle**（正常玩家一次 HashMap 查询即短路） |
| :300-373 | `cancelOffThreadIfClosed`：先读 `isConnected()`（权威，volatile 链），再读 `hasDisconnected()`（补充，只允许收紧）；文档改为字节码证据 |

### 1.3 配置与状态页

- `config/TnpConfig.java:24-30`：总开关说明补"对主线程与非主线程一视同仁""关闭时仍保留一行非主线程计数"。
- `command/TnpCommand.java:776-777`：总开关为关时状态页追加"（关闭后主线程与非主线程都不拦截、不取消任何包）"。

### 1.4 测试专用命令（仅在 `-Dtnp.fault.test=true` 时注册）

`/tnp test bundlecase <target> <case> <mode>`（`command/TnpCommand.java:134, 557, 627`）
case：`spawn` / `data` / `remove` / `mixed` / `chunkfirst` / `late` / `nested` / `deep` / `plain`；mode：`live` / `flag` / `channel`。
输出同时给出 `classify`、`contains`、三条取消计数、`Connection` 内部队列长度，便于直接看出"老口径会不会漏"。

---

## 2. 没有改什么

实体队列容量策略、全服字节上限、区块预算与调度、`TeleportAck`、`SnapshotStore`、Bundle 原包原子性、主线程保护、溢出降级、`releaseAll` 状态模型、`drainChunks`/`flushChunks` 失败处理 —— 全部未动。未新增 `synchronized`、未新增异步队列或重试、未改任何默认配置值。

---

## 3. 测试结果

环境：独立 Forge 47.4.29 服务端（安装器安装、`mods/` 放 JAR）+ mineflayer 真实客户端。每次测试冷启动服务端。日志见 `teleport_netopt-1.2.5-p4-测试日志.zip`。

### 3.1 问题一：Bundle 形状（`T1-3`）

判据一列为 `classify`（老口径），判据二为 `contains`（新口径），判据三为取消计数与 `Connection.queue`。

| 形状 | `classify` | `contains` | 结果 |
|---|---|---|---|
| 只含 Spawn | ENTITY_SPAWN | true | 取消 +1，队列 0→0 |
| 只含 Data | ENTITY_DATA | true | 取消 +1，队列 0→0 |
| 只含 Remove | ENTITY_REMOVE | true | 取消 +1，队列 0→0 |
| 实体 + 区块混合 | ENTITY_SPAWN | true | 取消 +1，队列 0→0 |
| **区块在前、Remove 在后** | **CHUNK** | true | 取消 +1，队列 0→0（老口径会漏） |
| **Remove 位于第 17 项** | **OTHER** | true | 取消 +1，队列 0→0（老口径会漏） |
| 嵌套 1 层 | ENTITY_REMOVE | true | 取消 +1，队列 0→0 |
| **嵌套超 4 层** | **OTHER** | true | 取消 +1，队列 0→0（走保守命中） |
| 裸 Remove（非 Bundle） | ENTITY_REMOVE | true | 取消 +1，队列 0→0 |
| 通道关闭 + 区块在前 | CHUNK | true | 取消 +1，队列 0→0 |
| 通道关闭 + 第 17 项 | OTHER | true | 取消 +1，队列 0→0 |
| 正常连接 + Spawn | ENTITY_SPAWN | true | **取消 0**，队列 0→0，玩家在线 |
| 正常连接 + 区块在前 | CHUNK | true | **取消 0**，队列 0→0，玩家在线 |

### 3.2 问题一附带发现：嵌套 Bundle 无法序列化（`T12`）

`bundlecase nested live` 使连接被服务端编码器断开：

```text
TNP30 lost connection: Internal Exception:
io.netty.handler.codec.EncoderException: java.io.IOException: Can't serialize unregistered packet
```

字节码依据：`ConnectionProtocol` 常量池里 `ClientboundBundlePacket` 只作为 `BundlerInfo` 工厂出现，**不在包注册表**；`BundlePacket#write` 是空实现。因此嵌套 Bundle 只可能存在于"只入队、不编码"的断连路径 —— 深度/预算保护的意义也正在于此。**这是原版编码器的限制，不是 TNP 的缺陷**；`live` 模式不测 `nested`/`deep` 就是这个原因。

### 3.3 问题二：跨线程（`T1-3` D/E 段、`T4`、`回归-p3主测`）

| 场景 | 结果 |
|---|---|
| 非主线程 + 正常连接（spawn / data / remove / bundle 四类） | 断连取消 **0→0**，TNP 队列与字节不变，`Connection.queue` 0→0，包正常直发 |
| 非主线程 + 通道关闭 | 断连取消 +1，`Connection.queue` 0→0（没有进内部队列） |
| 非主线程 + 逻辑断连（`hasDisconnected=true`、`isConnected=true`） | 断连取消 +1 —— 补充信号确实在"通道仍开"的窗口里生效 |
| 非主线程 + 非空实体队列 | 队列 40→40 条 / 5520→5520 字节不变，客户端立收 +1（未触碰任何 TNP 集合） |
| 主线程 + 普通断连三连发 | 断连 0→1→2→3，队列 0→0 |
| 普通断连是否误记 SEND_FAILED | **否**：全程 `发送失败 0→0` |

即：`hasDisconnected()` 不承担放行职责，只是"读到 true 就多取消一次"；放行唯一依据是 `Connection.isConnected()`。

### 3.4 问题三：总开关（`T11`）

| 总开关 | 主线程发包 | 非主线程发包 | `Connection` 内部队列 |
|---|---|---|---|
| 关闭 | 取消 0→0，队列 **0→1** | 非主线程 +1，取消 0→0，队列 **0→1** | 包进入原版队列（原版语义） |
| 开启 | 取消 0→1，队列 0→0 | 取消 0→1，队列 0→0 | 不进入 |

两行数据同时证明"语义一致"和"关闭的真实代价"，也说明为什么默认必须保持开启。

### 3.5 回归（`回归-*`）

| 用例 | 结果 |
|---|---|
| p3 主测 T1–T6（主线程三类包 / 主线程断连 / 非主线程 live、flag、channel） | 全部保持原结果：客户端 0→1、`断连取消 0→1→2`、flag 后玩家仍在线、channel 后掉线 |
| p3 T5b（非空队列下的非主线程发送） | 队列 40→40 / 5520→5520 字节不变，客户端 +1 |
| ENT_YIELDED 溢出降级 | 溢出 1 次、出队 16 条全部提交成功、降级 1 次，客户端 20 / 服务端 20 |
| SEND_FAILED 隔离 | 隔离中 Spawn/Data/Remove 客户端均为 0，隔离取消 +8，服务端实体归零 |
| 生产模式冷启动（无注入） | `Done (2.199s)`，客户端正常加入，状态页"故障注入 关闭"，`help tnp` 无 `test` |

全部服务端日志 `对账修正` 出现 **0** 次；除 `T12`（故意触发的原版编码异常）外，`ERROR/Exception` 0 条。

---

## 4. 验证等级

| 项 | 状态 |
|---|---|
| 源码审查 | 通过（含反编译字节码核对：字段声明、写点、`isOpen()` volatile 链、Bundle 未注册） |
| 编译 | 通过（`compileJava` / `build` / `reobfJar`，仅 2 条 Forge 弃用警告） |
| JAR 字节码 | 通过：`mods.toml version=1.2.5-p4`，含 `containsEntityLifecycle`/`MAX_BUNDLE_SCAN`，SRG `f_9766_`/`f_9740_` 保留，refmap 生成 |
| Forge 实机启动 | 通过（每次测试冷启动，生产模式 `Done (2.199s)`） |
| 实际游戏场景 | 通过（真实客户端连接、真实区块包、真实断连） |
| 压力测试 | **NOT TESTED**（沿用历史结论，本次未复跑） |

## 5. NOT TESTED / 局限

1. **24 小时长跑、Krypton 共存、真实整合包**：未测。
2. **Netty 异步写失败的实机触发**：未测（`writeAndFlush` 失败需要真实网络栈异常）。
3. **非主线程由测试命令主动起线程复现**，不是第三方模组自然触发；线程内只做一次 `send`，计数由主线程 join 后读取。
4. **逻辑断连但通道未关的窗口**：非主线程仍可能读到过期 `false` 而放行；此时包被 Netty 丢弃、不入队。彻底消除需要把异步发包转交主线程队列（架构级改动），本次未做，也未声称已解决。
5. **连接正常时的非主线程 Remove 仍可能先于队列中的 Spawn 到达**（p3 已知取舍，本次未改）。
6. `T5b` 结束时客户端 11 / 服务端 10 的差值来自测试注入的假实体 id（`9_400_001`），服务端没有对应实体，属既有测试手法，与本次改动无关。

## 6. 校验值

见 `SHA256SUMS.txt`（JAR / 源码 ZIP / 测试日志 ZIP / 本文件 / 审查报告）。
