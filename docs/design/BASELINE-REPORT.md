# Teleport NetOpt v2.2.5 — Baseline & Read-Only Audit Report (Stage 1)

> **生成时间**：2026-12-29  
> **仓库**：`DPCQ222/teleport-netopt`  
> **基准提交**：`8cb890bf4b79190b11febc3c17ba7872068355ae`（v2.2.4）  
> **专用分支**：`feat/v2.2.5-core-hardening`（基于 `8cb890b` 创建，当前生产源码与 Core 源码 **0 行修改**）  
> **配套基线实测日志**：[BASELINE-TEST-RESULTS.md](BASELINE-TEST-RESULTS.md)

---

## 1. Git 与工作区状态核验

| 检查项 | 结果 |
|---|---|
| 基准 Commit SHA | `8cb890bf4b79190b11febc3c17ba7872068355ae` |
| v2.2.5 专用分支 | `feat/v2.2.5-core-hardening` |
| `src/`（1.2.5-p4 生产源码） | 完全未修改 |
| 根 `build.gradle` / `settings.gradle` | 完全未修改 |
| 工作区历史遗留编译产物 | 已清理（`core/build` 与 `tnp-bench/drr-model/out` 不入库） |

---

## 2. Core 构建方式与本机工具链现状审计（提前识别风险）

| 能力项 | 本机真实环境现状 | 对 v2.2.5 各阶段的直接影响 |
|---|---|---|
| **JDK 运行时** | 仅安装 `JDK 21.0.12.1 LTS`（`C:\Program Files\Java\jdk-21.0.12.1`）；**本机未安装 JDK 17** | `javac --release 17 -encoding UTF-8 -Xlint:all -Werror` 可执行字节码兼容检查，但 **P5 正式 JDK 17 环境构建在本机将处于 `BLOCKED` 状态**（除非环境中提供 JDK 17），绝不会把 JDK 21 `--release 17` 冒充为正式 JDK 17 构建 |
| **Gradle 缓存** | 本地仅缓存 `gradle-8.1.1-bin`（最高支持 Java 20，无法在 JDK 21 上执行 Groovy 脚本，报 `Unsupported class file major version 65`） | `core/scripts/build-core.ps1` 离线构建与全部纯 Java 测试可正常执行；正式 Gradle 构建需 JDK 17 或 Gradle 8.5+ |
| **Netty 4.1.82.Final 本地缓存** | **完整可用！**本地 `.gradle/caches/modules-2/files-2.1/io.netty/` 已缓存 MC 1.20.1 同版本 `netty-transport`、`netty-buffer`、`netty-common`、`netty-codec`、`netty-handler`、`netty-resolver`（均为 `4.1.82.Final`） | **P4 真实 Netty `EmbeddedChannel` 集成测试完全可在独立测试适配层（不污染 `core/`）离线编译与运行！** |
| **Forge 1.20.1 本地缓存** | 本地 `.gradle/caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/` 仅缓存了 **`1.20.1-47.2.0_mapped_official_1.20.1.jar`**，**未缓存 `47.4.29` JAR** | **P6 只读字节码审计**可使用 `javap -c -p` 提取真实的 Minecraft 1.20.1 + Forge 47.2.0 字节码证据，但对于 `47.2.0 → 47.4.29` 之间可能存在的 Forge 补丁差异必须如实标注为 **待在 47.4.29 产物上二次核验**，严禁猜测 |

---

## 3. 代码只读审计确认的问题清单

### 3.1 P1：事务提交异常安全问题（已源码确认）
- **定位文件**：
  - `core/src/main/java/com/teleportnetopt/core/AsyncDispatchTracker.java`
  - `tnp-bench/drr-model/AsyncDispatchTracker.java`
- **确认缺陷（共 4 处同类问题）**：
  1. `finalizeReservedToInFlight()`（L344–L355）：先执行 `queuedRecords.remove(dispatchToken)`，随后才校验 `rec == null || rec.state != TaskState.RESERVED || !rec.sessionKey.equals(player.sessionKey)`。若调用方传入错误 Session 或在 `QUEUED` 状态下误调，原合法记录已被从 `queuedRecords` 永久删除且抛异常，破坏队列-追踪器一致性。
  2. `markCancelledForget()`（L363–L367）：先 `remove` 再验 `rec.state != QUEUED`（若对 `RESERVED` token 误调会误删记录）。
  3. `markDroppedQueue()`（L369–L375）：先 `remove` 再验状态。
  4. `markSkippedStale()`（L377–L381）：先 `remove` 再验 `rec.state != QUEUED`。
- **修复计划（第二阶段）**：上述 4 处全部改为 **get → 校验存在 / 状态 / Session / 非 `inFlight` 重复 → 全部通过后再迁移并执行 Map 删除与指标更新**；同时校验 `player != null`，并在状态迁移异常路径保证零半提交状态破坏；配套 `TOKEN-INVALID-01`～`07`。

### 3.2 P2：监控快照一致性语义（已源码确认）
- **定位位置**：`AsyncDispatchTracker.snapshotMetrics()`（L205–L225）。
- **确认现象**：该方法将主线程上次发布的 `publishedSnapshot`（`queuedRecordCount`、`inFlightCount`、`historySize` 等）与实时读取的 `isServerStopped()`、`acceptedEventsBeforeStop.get()`、`droppedEventsAfterStop.get()`、`eventInbox.size()` 拼装成同一个 `TrackerMetricsSnapshot`。
- **问题本质**：跨线程读取无锁且安全，但不同字段来自略有差异的观察时刻，属于 **Weakly Consistent Snapshot**；若调用方误以为其具备跨字段原子一致性（如期望 `inFlightCount + asyncSuccessCount == totalCommittedInFlight` 与 `pendingInboxSize` 同时精确对齐），可能得出错误诊断。
- **修复计划（第三阶段）**：在代码 API 与 `docs/design/METRICS-SNAPSHOT-SEMANTICS.md` 中显式区分 **Weakly Consistent Snapshot**（跨线程监控）与 **Main-thread Consistent Snapshot**（主线程状态边界精确快照），不引入阻塞主线程的跨线程锁，配套 `METRICS-01`～`05`。

### 3.3 P3：Core 自身公平性压力测试缺口（已确认）
- 当前 `FAIR-01`～`14` 均驱动 `drrmodel.ReferenceScheduler`，而 `core/` 的 `FairChunkScheduler` 目前仅通过了 `CORE-01`～`04` 与 `DIFF-01`～`10` 差分对拍，尚缺独立驱动 `FairChunkScheduler` 本身的长期公平性压力套件（100～5000 玩家、1000～5000 tick、5 固定随机种子、10 类场景与完整变异系数/等待时间/积压趋势统计）。将在第四阶段新增 `CoreFairnessStressTest` 独立验证。

---

## 4. 基线测试统计摘要（`8cb890b` 实机复跑）

- **编译结果**：`javac --release 17 -encoding UTF-8 -Xlint:all -Werror` **0 warnings, 0 errors**，打包独立 JAR `45,453 bytes`。
- **基线实测总数**：**84 项检查，84 PASS / 0 FAIL**（耗时 `29s`），完整日志见 [BASELINE-TEST-RESULTS.md](BASELINE-TEST-RESULTS.md)。
- **架构隔离扫描**：`verifyZeroForbiddenDependencies` 扫描 `core/src/` 8 个 Java 文件，**0 违规**。

---

## 5. 第一阶段结论

第一阶段（只读审计与基线建立）已全部完成，未修改任何源码。等待确认后进入**第二阶段：Core 事务异常安全修复（P1 + `TOKEN-INVALID-01`～`07` + 全量回归）**。
