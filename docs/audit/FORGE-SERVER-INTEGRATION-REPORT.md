# Teleport NetOpt — Forge 47.4.29 Real Dedicated Server Integration Report

> **执行时间**：2026-12-29 21:38–21:41 (+08:00)  
> **服务端环境**：Minecraft `1.20.1` · Forge `47.4.29` · Eclipse Temurin OpenJDK `17.0.21.1+2` LTS · Gradle `8.1.1` (`runServer -PtnpDevHeap=2G --nogui`)  
> **加载 Mod 版本**：根工程 `teleport_netopt` `1.2.5-p4+1.20.1`（按本轮边界严格验证运行兼容性，**未编写 2.0.0 生产 Mixin，未改变原版区块发送行为**）  
> **环境限制诚实声明**：本宿主机为无图形化 Minecraft 1.20.1 客户端的构建验证环境，因此**需要真实客户端 TCP 接入的 6 项交互测试**（玩家登录/退出、多人在线、切世界、跨维度、玩家重生、异常断连）如实标记为 **`NOT RUN / BLOCKED (no MC 1.20.1 client)`**，绝不以假数据或模拟测试冒充真实客户端测试。

---

## 1. 服务端集成验证矩阵（10 项全量状态）

| # | 测试项 | 实测状态 | 实证摘要与依据 |
|---:|---|---|---|
| **1** | 服务端启动与优雅停止（冷启动） | **PASS** | `boot1-cold`: `Done (10.118s)!`，主世界/下界/末地全部生成与加载完成；执行 `stop` 后正常 `Saving players -> Saving worlds -> Saving chunks`，进程退出码 **`0`**。 |
| **2** | Mod 加载与自检（`CompatCheck` / `TeleportAck` / `NetTuning`） | **PASS** | 日志确认 `[TNP] 兼容性自检：未发现已知的区块发送类模组，区块预算功能启用`、`[TNP] 已加载：区块排空目标 40 tick（2.0 秒）`、`[TNP] 位置确认字段已确认：awaitingPositionFromClient`、`[TNP] 网络层：压缩等级 2`，**0 `[ERROR]`、0 Mixin 异常**。 |
| **3** | 配置文件生成、加载与 `/tnp reload` 热重载 | **PASS** | 首次冷启动自动生成 `run/config/teleport_netopt-common.toml`（`10,335 bytes`）；控制台执行 `tnp status`、`tnp reload`、`tnp dump` 全部成功响应（`[TNP] 配置已重新读取`）。 |
| **4** | 玩家登录和退出 | **NOT RUN / BLOCKED** | 本机无真实 Minecraft 1.20.1 客户端接入；服务端 `list` 确认 `There are 0 of a max of 20 players online`。 |
| **5** | 多玩家同时在线 | **NOT RUN / BLOCKED** | 需多台/多实例真实 Minecraft 1.20.1 客户端接入，本机环境未覆盖。 |
| **6** | 世界切换（多维注册核验 vs 玩家切换） | **PARTIAL / NOT RUN** | 服务端成功加载并每 Tick 调度全部 3 个维度（`minecraft:overworld`, `minecraft:the_nether`, `minecraft:the_end`，均 `20.000 TPS`）；无真实玩家执行世界切换，故交互项标记 `NOT RUN`。 |
| **7** | 维度切换 | **NOT RUN / BLOCKED** | 需真实客户端玩家触发 `ServerPlayer.changeDimension()`；静态字节码边界已在 [FORGE-47.4.29-BYTECODE-AUDIT.md](FORGE-47.4.29-BYTECODE-AUDIT.md) 验证。 |
| **8** | 玩家重生 | **NOT RUN / BLOCKED** | 需真实客户端玩家死亡/重生触发 `PlayerList.respawn()`；静态字节码边界已在 [FORGE-47.4.29-BYTECODE-AUDIT.md](FORGE-47.4.29-BYTECODE-AUDIT.md) 验证。 |
| **9** | 异常断连 | **NOT RUN / BLOCKED** | 需真实 TCP 客户端强制断连触发 `Connection.channelInactive()`；Netty 侧等价行为已在 `NETTY-03 / NETTY-12` 验证，但不能代替真实 Forge 服务端断连测试。 |
| **10** | 重复启动和停止（热重启） | **PASS** | `boot2-warm-restart` 复用既有存档与 `teleport_netopt-common.toml`：`Done (2.534s)!`，`tnp status` 与 `forge tps` 正常响应（`Overall: Mean tick time: 0.420 ms, Mean TPS: 20.000`），`stop` 后退出码 **`0`**，无静态表残留或关服卡死。 |

---

## 2. 执行命令与实测关键指标

- **测试启动命令**：
  ```powershell
  java -Xmx2G -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain -I maven-mirror.init.gradle runServer -PtnpDevHeap=2G --no-daemon --console=plain
  ```
- **实测启动/关闭与 Tick 指标**：

| 轮次 | 服务器就绪耗时 (`Done (...)`) | 总进程周期 | Overworld Mean Tick | Nether Mean Tick | End Mean Tick | Overall Mean Tick / TPS | 异常日志 (`[ERROR]`) | 退出码 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **`boot1-cold`** | `10.118 s` | `102.2 s`（含首次资源下载） | `0.466 ms` | `0.004 ms` | `0.003 ms` | `0.571 ms` / `20.000` | **0** | **`0`** |
| **`boot2-warm-restart`** | `2.534 s` | `71.8 s` | `0.340 ms` | `0.004 ms` | `0.005 ms` | `0.420 ms` / `20.000` | **0** | **`0`** |

> **日志中唯一出现的 2 行 `Exception` 说明**：两轮启动均仅在 DEBUG 级别出现 Netty `4.1.82.Final` 在 JDK 17 JPMS 下的标准探测日志 `PlatformDependent0$7 cannot access jdk.internal.misc.Unsafe`，为 Netty 在 Java 17 无 `--add-opens` 时的常规内部探测行为，非错误亦非本模组异常。

---

## 3. 关键服务端实机日志摘录（Verbatim）

```text
=== boot1-cold ===
[21:38:50] [main/DEBUG] [ne.mi.fm.co.ConfigFileTypeHandler/CONFIG]: Built TOML config for ...\run\config\teleport_netopt-common.toml
[21:38:50] [main/INFO] [co.te.TeleportNetOpt/]: [TNP] 兼容性自检：未发现已知的区块发送类模组，区块预算功能启用
[21:38:50] [main/INFO] [co.te.TeleportNetOpt/]: [TNP] 已加载：区块排空目标 40 tick（2.0 秒），速率 10/tick 起、上限 64/tick，直通 3 圈，实体抑制 20 tick
[21:38:50] [main/INFO] [co.te.TeleportNetOpt/]: [TNP] 位置确认字段已确认：awaitingPositionFromClient（来源 Mojang，类型 Vec3，静态 false，同类非静态 Vec3 字段共 1）
[21:39:03] [Server thread/INFO] [minecraft/DedicatedServer]: Done (10.118s)! For help, type "help"
[21:39:41] [Server thread/INFO] [minecraft/MinecraftServer]: ===== Teleport NetOpt 状态 =====
[21:39:42] [Server thread/INFO] [minecraft/MinecraftServer]: [TNP] 配置已重新读取：排空目标 40 tick，速率 10~64/tick，实体抑制 20 tick
[21:39:45] [Server thread/INFO] [minecraft/MinecraftServer]: Overall: Mean tick time: 0.571 ms. Mean TPS: 20.000
[21:39:47] [Server thread/INFO] [minecraft/MinecraftServer]: There are 0 of a max of 20 players online:
[21:39:48] [Server thread/INFO] [minecraft/MinecraftServer]: Stopping server -> EXIT CODE 0

=== boot2-warm-restart ===
[21:40:16] [Server thread/INFO] [minecraft/DedicatedServer]: Done (2.534s)! For help, type "help"
[21:40:57] [Server thread/INFO] [minecraft/MinecraftServer]: ===== Teleport NetOpt 状态 =====
[21:40:58] [Server thread/INFO] [minecraft/MinecraftServer]: Overall: Mean tick time: 0.420 ms. Mean TPS: 20.000
[21:41:00] [Server thread/INFO] [minecraft/MinecraftServer]: Stopping server -> EXIT CODE 0
```
