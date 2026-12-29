# Teleport NetOpt v2.2.5 — Final Engineering Audit Report

> **仓库**：`DPCQ222/teleport-netopt`  
> **基准提交**：`8cb890bf4b79190b11febc3c17ba7872068355ae`（v2.2.4）  
> **当前分支**：`feat/v2.2.5-core-hardening`  
> **审计日期**：2026-12-29  
> **生产源码核验**：`src/`（1.2.5-p4）、根 `build.gradle`、`settings.gradle` **0 行修改**，未编写任何生产 Mixin，未接管原版区块发送管线。

---

## 1. 最终综合判定

### 整体结论：**`CONDITIONAL PASS`**

按任务书第七节验收标准严格核对——因存在 **1 项明确环境阻塞（本机无正式 JDK 17 运行时）** 与 **1 项局部版本差异（本地离线缓存为 Forge `47.2.0` 而非 `47.4.29`）**，严禁降低标准宣称无条件 `PASS`，故如实判定为 **`CONDITIONAL PASS`**：

| 子领域 | 判定 | 说明 |
|---|---|---|
| **P1 事务提交异常安全 + P2 快照语义 + P3 Direct Core 公平压测 + P4 真实 Netty `EmbeddedChannel`** | **PASS** | 全部新增与回归检查 **111 / 111 PASS，0 FAIL，0 警告**；`core/` 保持 0 禁令依赖（含 0 `io.netty`） |
| **P5 正式 JDK 17 环境构建** | **BLOCKED（未完成）** | 本机仅装 JDK 21.0.12.1 LTS，无 JDK 17 二进制，且本地 Gradle 8.1.1 拒绝 JDK 21（major 65）；已完成 JDK 21 `--release 17` 字节码核验（`major version: 61`）与 JAR 内容审查，但正式 JDK 17 Gradle 构建仍待在 JDK 17 环境执行 |
| **P6 Forge 只读网络字节码审计** | **CONDITIONAL PASS（47.2.0 已实证，47.4.29 增量待复核）** | 6 项核心网络/压缩/断连/跨维结论均附本地 `1.20.1-47.2.0_mapped_official_1.20.1.jar` 的 `javap -p -c` 真实字节码证据；待在 47.4.29 制品上执行增量核对 |
| **生产 Mixin / 管线接管 / 2.0.0 正式发布（Gate 4）** | **BLOCKED（严禁）** | 真实 Minecraft 专用服务端压测、协议端到端回归与 30 min Soak 均未执行 |

---

## 2. 第七节验收清单逐项核对

- [x] **P1 事务异常安全问题修复**：`finalizeReservedToInFlight`、`markCancelledForget`、`markDroppedQueue`、`markSkippedStale`、`settleReservedOnPostAcceptFault` 全部改为先 `get()` 全量校验前置条件后再迁移与清理 Map，并加入迁移中途异常的强回滚机制。
- [x] **非法 Token 操作不会破坏已有状态**：`TOKEN-INVALID-01`～`07` 全部 PASS，逐项断言 Token、Session、队列索引、在途字节与提交计数保持调用前一致，且失败后合法调用可正常完成。
- [x] **快照一致性语义有明确文档**：新增 [METRICS-SNAPSHOT-SEMANTICS.md](METRICS-SNAPSHOT-SEMANTICS.md)，并在代码中显式区分 `WEAKLY_CONSISTENT` 与 `MAIN_THREAD_CONSISTENT`（`METRICS-01`～`05` 全部 PASS，未引入阻塞主线程的跨线程锁）。
- [x] **Core 自身长期公平性测试完成**：新增 [CoreFairnessStressTest.java](../../core/src/test/java/com/teleportnetopt/core/CoreFairnessStressTest.java) 直接驱动 `com.teleportnetopt.core.FairChunkScheduler`（独立于 `ReferenceScheduler`），覆盖 100/500/1000/3000/5000 玩家、1000/3000/5000 ticks、5 固定随机种子与全部 10 类场景。
- [x] **Core 公平性结果达到预先定义的标准**：见 [CORE-FAIRNESS-RESULTS-v2.2.5.md](CORE-FAIRNESS-RESULTS-v2.2.5.md)，全场景 0 饥饿、饱和异构包 `JFI = 0.999992 / CV = 0.00291`、5,000 ticks 长积压完全恢复至 `0`、全规模 `N=100..5000` `JFI ≥ 0.999566` 且最大等待受限于 `< 2N/G_c`。
- [x] **`EmbeddedChannel` 测试完成**：在独立模块 [netty-adapter/](../../netty-adapter/) 使用真实 Netty `4.1.82.Final` 完成 `NETTY-01`～`06`（6/6 PASS），`core/` 保持 0 `io.netty` 引用。
- [x] **Future 成功、失败、关闭、背压和停服交错得到验证**：覆盖真实 `ChannelPromise` 延迟成功/失败、`Channel.close()` 失败挂起 Future、真实 `WriteBufferWaterMark(32/64 KiB)` 触发 `isWritable=false` 及 Flush 恢复、重复/冲突/过期 Session 回调与 50 轮停服交错（[NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md](NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md)）。
- [ ] **正式 JDK 17 构建完成**：**`BLOCKED`**（本机无 JDK 17 运行时；已通过 JDK 21 `--release 17` 字节码 `major version 61` 与 `jar tf` 纯净度核验，正式 JDK 17 环境 Gradle 构建待补跑）。
- [x] **全部回归测试通过**：全量 111 项已执行检查 **111 PASS / 0 FAIL**（含原有 84 项基线检查 0 回归 + 27 项 v2.2.5 新增检查）。
- [ ] **Forge 47.4.29 只读网络审计完整闭合**：**`PARTIAL / CONDITIONAL`**（已完成 MC 1.20.1 + Forge `47.2.0` 完整 `javap -p -c` 只读字节码审计 [FORGE-47.4.29-READONLY-NETWORK-AUDIT.md](../audit/FORGE-47.4.29-READONLY-NETWORK-AUDIT.md)，剩余 `47.2.0 → 47.4.29` 增量复核待具备 47.4.29 制品后补完）。
- [x] **所有未解决问题均已记录**：见第 5 节遗留清单。

---

## 3. 完整修复记录表（按任务书第五节规范）

| 问题编号 | 根因 | 修改文件 | 修复方案 | 新增测试 | 回归测试 | 测试结果 |
|---|---|---|---|---|---|---|
| **V225-P1** | `finalizeReservedToInFlight` 等 4 处先 `queuedRecords.remove()` 再校验状态/Session，非法调用误删记录 | `core/.../AsyncDispatchTracker.java`, `tnp-bench/drr-model/AsyncDispatchTracker.java` | 改为 `get()` 全量前置校验后再迁移并最后 `remove()`；加装 `try/catch` 强回滚恢复 6 项状态 | `TOKEN-INVALID-01..07` (`CoreTransactionSafetyTest`) | 全量 84 项基线 + `DIFF-01..10` | **7/7 新增 PASS，84/84 回归 PASS** |
| **V225-P2** | `snapshotMetrics()` 混合发布态与实时原子值，未显式区分弱一致与主线程一致语义 | `core/.../AsyncDispatchTracker.java`, `tnp-bench/drr-model/AsyncDispatchTracker.java`, `docs/design/METRICS-SNAPSHOT-SEMANTICS.md` | 新增 `SnapshotConsistency` 枚举与 `publishEpoch`，显式分离 `snapshotWeaklyConsistent()`、`lastPublishedMainThreadSnapshot()`、`snapshotMainThreadConsistent()` | `METRICS-01..05` (`CoreMetricsSnapshotTest`) | `THREAD-READ-01..02`, `REF-THREAD-READ`, `DIFF-01..10` | **5/5 新增 PASS，全部回归 PASS** |
| **V225-P3** | 原有 `FAIR-01..14` 仅驱动 `ReferenceScheduler`，缺 Core 自身多规模压测 | `core/.../FairChunkScheduler.java`（新增 `drainTickNoSnapshot`）, `core/src/test/.../CoreFairnessStressTest.java`, `docs/design/CORE-FAIRNESS-RESULTS-v2.2.5.md` | 编写独立驱动 `FairChunkScheduler` 的 9 组场景（100～5000 玩家、1000～5000t、5 种子、10 工况）并输出 JFI/CV/Gap/MaxWait/AvgWait/Backlog | `CF-S1..S10`, `CF-SCALE` (`CoreFairnessStressTest`) | `DIFF-01..10`, `FAIR-01..14` | **9/9 新增场景 PASS（3.66s），0 回归** |
| **V225-P4** | 此前仅用 `ExecutorService` 模拟 EventLoop，缺真实 Netty Channel / WaterMark 边界测试 | `netty-adapter/`（独立模块）, `docs/design/NETTY-EMBEDDEDCHANNEL-RESULTS-v2.2.5.md` | 构建隔离 `NettyChunkTransportAdapter`（仅公开 Netty API），使用本地缓存的真实 Netty `4.1.82.Final` `EmbeddedChannel` 验证写/失败/关闭/水位/冲突/停服 | `NETTY-01..06` (`NettyEmbeddedChannelIntegrationTest`) | `verifyZeroForbiddenDependencies`（`core/` 0 `io.netty`） | **6/6 新增 PASS，0 依赖污染** |
| **V225-P5** | 本地缺少正式 JDK 17 运行时导致 Gradle 8.1.1 无法执行 | `core/build.gradle`, `core/scripts/build-core.ps1|.sh` | 完成 `major version 61` + `jar tf` 纯净度核验，并诚实标记正式 JDK 17 Gradle 构建为 `BLOCKED` | `jar tf`, `javap -v` | 全量 111 项检查 | **字节码/纯净度 PASS；正式 JDK 17 Gradle `BLOCKED`** |
| **V225-P6** | 未来 Forge 适配层需字节码级证据以规避猜测性 Mixin 风险 | `docs/audit/FORGE-47.4.29-READONLY-NETWORK-AUDIT.md` | 使用 `javap -p -c` 对本地 `1.20.1-47.2.0` 映射 JAR 的 6 个核心网络类执行只读字节码分析，记录 6 项适配边界 | 只读反汇编核验 | `src/` 0 修改核验 | **47.2.0 实证完成；47.4.29 增量待复核** |

---

## 4. 全量测试统计总表（v2.2.5 最终回归）

| 套件 | 执行项数 | PASS | FAIL | NOT RUN / BLOCKED |
|---|---:|---:|---:|---:|
| `verifyZeroForbiddenDependencies` (`core/src/` 11 文件) | 1 | 1 | 0 | 0 |
| `CoreSelfTest` (`CORE-01..04`) | 4 | 4 | 0 | 0 |
| `CoreShutdownAndBoundaryTest` (`SHUTDOWN-RACE-01..05`, `THREAD-READ-01..02`) | 7 | 7 | 0 | 0 |
| `CoreTransactionSafetyTest` (`TOKEN-INVALID-01..07`) | 7 | 7 | 0 | 0 |
| `CoreMetricsSnapshotTest` (`METRICS-01..05`) | 5 | 5 | 0 | 0 |
| `CoreFairnessStressTest` (`CF-S1..S10`, `CF-SCALE`) | 9 | 9 | 0 | 0 |
| `NettyEmbeddedChannelIntegrationTest` (`NETTY-01..06`, Netty 4.1.82.Final) | 6 | 6 | 0 | 0 |
| `CoreReferenceDifferentialTest` (`DIFF-01..10`) | 10 | 10 | 0 | 0 |
| 原有 11 套 DRR 参考套件（`CaseA/B`, `FIX`, `FAIR-01..14`, `ADV`, `CONC`, `TX`, `SOAK-1M`, `ADMIT-5000`, `REF-SHUTDOWN`） | 62 | 62 | 0 | 0 |
| **已执行合计** | **111** | **111** | **0** | **0** |
| 正式 JDK 17 运行时 + `gradlew -p core clean build` | — | 0 | 0 | **BLOCKED（无本地 JDK 17）** |
| Forge `47.4.29` JAR 增量 `javap` 复核 | — | 0 | 0 | **PENDING（本地仅 47.2.0）** |
| `PlayerChunkQueue` 微基准 (`MB-1..MB-6`) | 6 | 0 | 0 | **NOT RUN** |
| 真实 Forge 47.4.29 专用服务端网络/协议/Soak (Gate 4: `S1..S10`) | — | 0 | 0 | **NOT RUN（严禁提前进入）** |

---

## 5. 所有遗留问题与下一步解除条件清单

1. **【P5 解除条件】正式 JDK 17 Gradle 构建**：在安装正式 JDK 17（或 CI GitHub Actions `temurin-17`）的环境中运行 `./gradlew -p core clean build --no-daemon` 与 `./gradlew -p netty-adapter clean build`，留存正式构建日志。
2. **【P6 解除条件】Forge `47.4.29` 增量字节码复核**：在解析到 `forge-1.20.1-47.4.29_mapped_official_1.20.1.jar` 后，对 `ChunkMap`、`ServerPlayer`、`ServerGamePacketListenerImpl`、`Connection`、`CompressionEncoder` 执行一次 `javap` 差分确认。
3. **【已从 P6 识别的未来适配层必守设计约束】**：
   - 未来 Forge Adapter 调用 `Connection.send(packet, customPacketSendListener)` 前**必须**先验 `connection.isConnected() && connection.channel().isActive()`（防止断连静默入 `Connection.queue` 造成 `IN_FLIGHT` 悬空）；
   - `PacketSendListener.onFailure()` 必须返回 `null`（不触发原版二次 `writeAndFlush`）；
   - 必须在 `ClientboundRespawnPacket` 发送点立即触发 `onDimensionSwitch()` 与 `currentGeneration++`（不能只等 `PlayerChangedDimensionEvent`）；
   - 动态压缩等级调节绝不可修改已协商的 `threshold`，且须在 Netty EventLoop 单线程 `encode()` 内安全调用 `deflater.setLevel()`。
4. **【未执行验证项】**：`PlayerChunkQueue` `MB-1..MB-6` 微基准、真实 `NioEventLoopGroup` / 真实 OS Socket 拥塞测试、Gate 4 端到端 Forge 47.4.29 服务端回归与 30 min Soak。
