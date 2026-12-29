# Teleport NetOpt v2.2.3 Engineering Audit Report

> **审查基线**：`ccb269c57e3ee48f9c6b248880cf528f77e07dd6`（前序基线 `927a1e1fb72d881033fb6caf34a201acb4c0ce0c`）  
> **目标版本**：v2.2.3  
> **审计日期**：2026-12-29  
> **审计性质**：P0/P1 定点修复核验、DRR 数学不变量审计、并发所有权审计、独立 Core 构建审计与 Gate 准入评估

---

## 1. 审计总评与准入结论

| 阶段 / Gate | 判定结论 | 依据与边界说明 |
|---|---|---|
| **Gate 1（Forget / dispatchToken / 参考模型守恒）** | **PASS** | `CaseA`, `CaseB`, `FIX-01..03`, `ADV-1..9` 全部实机通过，0 编译警告 |
| **Gate 2（跨账本守恒 / 长周期公平性 / 5,000 人准入）** | **PASS** | `FAIR-01..10` + `ADMIT-5000`（10,000 ticks, `Adm-JFI=1.000000`, `Disp-JFI=0.999983`）全部实机通过 |
| **Gate 3（纯 Java 并发所有权 / 两阶段事务 / 1M 有界内存）** | **PASS（限纯 Java 模拟范围）** | `FIX-04..08`, `CONC-01..10`, `TX-01..11`, `SOAK-1M`（1,000,004 生命周期）全部实机通过；**明确声明：`CONC-01..10` 为 Java `ExecutorService` 模拟并发，不等同于真实 Netty `EventLoop`/`ChannelFuture` 验证** |
| **Phase 1 Core 原型构建与差分对拍** | **PASS（Pure JDK 17 离线构建） / Gradle 8.1.1 受本机 JDK 21 限制** | `core/` 通过零禁令依赖扫描、`javac --release 17 -Xlint:all -Werror`、JAR 打包、`CORE-01..04` 及 `DIFF-01..04`（Core 与 Reference 逐 tick 100% 一致）；本机缓存 Gradle 8.1.1 不支持 JDK 21（major version 65），`gradle -p core build` 需在 JDK 17 运行时或 Gradle 8.5+ 环境复验 |
| **Gate 4（Forge 47.4.29 / 真实 Netty 生产集成）** | **NOT RUN（严禁直接生产发布）** | 本轮严格未修改 `src/`，未编写 Mixin，未进行真实 Netty 管线与 Forge 服务端压测 |

### 综合工程准入结论
- **纯 Java Core 继续演进（扩展 AdaptiveController / CompressionPolicy / 微基准 MB-1..6）**：**PASS**
- **进入受控的 Forge 47.4.29 适配层字节码只读核验（V1～V8, V10）**：**CONDITIONAL PASS**（前提：仅允许只读源码/字节码验证与独立实验分支，**仍禁止直接替换生产调度器或发布生产版本**；需补跑 JDK 17/Gradle 8.5+ 下的 `gradlew -p core build` 与真实 Netty EmbeddedChannel 集成测试）
- **Forge 生产发布**：**FAIL / BLOCKED（Gate 4 未执行）**

---

## 2. P0 问题审计核验

### 2.1 P0-01：`AsyncDispatchTracker` 并发状态所有权审计
- **根因回顾**：v2.2.2 中 `records` / `inFlight` 使用普通 `HashMap` 且无跨线程收件箱隔离，仅用单线程顺序调用模拟回调，无法抵抗 Netty EventLoop 与主线程并发写竞争。
- **v2.2.3 修复核验**：
  1. **无锁 MPSC 边界**：EventLoop 线程仅通过 `postFutureSuccess` / `postFutureFailure` 向 `ConcurrentLinkedQueue<AsyncEvent>` 投递不可变事件；
  2. **主线程独占写**：`activeSessions`、`queuedRecords`、`inFlightRecords`、`inFlightBytesBySession`、`historyRing`、`historyLookup` 及 `player.inFlightChunkBytes` 仅由服务端主线程修改；
  3. **显式线程卫士**：所有可变方法入口调用 `assertMainThread()`，`CONC-10` 证实工作线程直接调用 `drainAsyncEvents()` 会被立即拦截（`IllegalStateException`）；
  4. **真实多线程竞争验证**：`CONC-01`～`CONC-09` 使用 4 线程 `ExecutorService` + `CountDownLatch` 并发门栓测试多 Future 同时成功/失败、成功后再失败、失败后再成功、30 轮 Disconnect 交错竞争、Forget 交错、Dimension Switch 交错、同 UUID 重连晚到回调及 `onServerStop()` 停服清算，全部 0 数据竞争、0 下溢、0 泄漏。
- **诚实局限声明**：Java `ExecutorService` 验证的是 `AsyncDispatchTracker` 自身的内存可见性与单线程状态机正确性，**尚未验证真实 Netty `ChannelFuture.addListener()` 异常传播、EventLoop 停机回调顺序及 Forge `MinecraftServer.execute()` 调度延迟**。

### 2.2 P0-02：两阶段预留事务状态机审计
- **根因回顾**：v2.2.2 中 `commitDispatch()` 在 `sink.dispatch()` 返回 `ACCEPTED` 后仍执行业务校验，若抛出异常会造成“Netty 已发包、队列未出队、账本未扣费、下 tick 重发”。
- **v2.2.3 修复核验**：
  1. **校验全部前置**：`prepareDispatch()`（连接/generation/QUEUED/可写）与 `validateBeforeReserve()`（队列尾 token 匹配/个人零欠债/`tracker.canReserve`/I7/Ledger 容量）全部位于 `sink.dispatch()` 之前；
  2. **显式可逆预留**：`reserveForDispatch()` 同步锁定 `TickBudgetLedger.BudgetReservation` 并将 token 标记为 `TaskState.RESERVED`；若任一预留步骤失败则立即释放已锁资源；
  3. **同步失败完整回滚**：`CHANNEL_UNWRITABLE`、`CHANNEL_CLOSED`、返回 `SYNC_WRITE_EXCEPTION` 或 `sink.dispatch()` 抛出未受检 `RuntimeException` 均立即执行 `releaseReservation()`（预算归还、token 恢复 `QUEUED`），再执行 `handlePreReserveFailure()`；
  4. **Post-Accept 终结与 fail-stop 安全网**：`CHANNEL_ACCEPTED` 后仅执行确定性纯内存终结；即便在故障注入测试 `TX-07` 中人为触发 `InternalError`，`enterFailStopIsolation()` 仍保证：(a) 已接受 chunk 从队尾立即移除（次 tick 零重发），(b) `BudgetReservation` 终结保持 I8 账本守恒，(c) 剩余队列清空且该玩家进入 `isolated = true`。
  5. **全 8 维断言核验**：`TX-01`～`TX-11` 全部显式校验队列长度、个人 deficit、个人 debt、全服 debt、Ledger 剩余字节/区块、Tracker token 状态、`inFlightChunkBytes` 与零重复提交，11/11 全部 PASS。

---

## 3. P1 工程项审计核验

| P1 项 | 审计核验结果 | 实测关键证据 |
|---|---|---|
| **玩家会话身份 `PlayerSessionKey`** | **PASS** | `CONC-08` 与 `CORE-01` 验证同一 UUID 断开（`epoch=1`）重连（`epoch=2`）后，旧连接晚到回调与跨 epoch 伪造回调均被忽略，新连接 160 KiB 在途字节与 0 失败计数完全不受影响 |
| **有界内存与 100 万次压力** | **PASS** | `SOAK-1M` 运行 `1,000,004` 次完整生命周期耗时 `805 ms`；`historyRing` 稳定封顶 `16,384/16,384`，`I7` 窗口稳定封顶 `65,536/65,536`，淘汰 `983,622` 条终态记录；4 个常驻 `IN_FLIGHT` token 全程零误淘；已淘汰旧 token 的 3 次晚到重复回调全部幂等忽略；堆占用在 `53～240 MiB` 锯齿回收无单调泄漏 |
| **5,000 玩家公平准入（10,000 Ticks）** | **PASS** | `ADMIT-5000` 在 100% 过载（`10,000/10,000` ticks）且伴随 +500 加入、-500 退出、100 玩家周期性暂停/恢复下，4,400 名稳态玩家达到 **Admission JFI = 1.000000**（`min=976, avg=976.7, max=977`, `maxUnadmittedTicks=10`）、**Dispatch JFI = 0.999983**（`maxWaitStreak=9`），新加入与暂停恢复玩家均零饥饿 |
| **扩展长期公平性 `FAIR-06..10`** | **PASS** | 详见 [FAIRNESS-RESULTS.md](FAIRNESS-RESULTS.md)：10,000 tick 双 Tier-2 `JFI=1.000000` 且间隔锁定 `min=4, p50=5, p95=5, max=5`；随机尺寸 5 档全部覆盖零饥饿；随机增删稳态 `JFI=1.000000`；混合 P0/P1/P2/Tier-2 P0 4 tick 排空且 P2/T2 零饥饿；500 tick 长暂停精确冻结并按 `216->24->0 KiB` 扣债恢复 |
| **独立 `core/` 构建隔离** | **PASS（JDK 17）/ Gradle 8.1.1 宿主受限** | `verifyZeroForbiddenDependencies` 扫描 7 个源文件 0 违规；`javac --release 17 -Xlint:all -Werror` 零警告生成 `42,217 B` 独立 JAR；`CoreSelfTest` 4/4 PASS；`src/` 生产代码 `git diff` 为空 |
| **Core vs Reference 逐 Tick 差分** | **PASS** | `DIFF-01`（Case A 5 ticks）、`DIFF-02`（Case B 10 ticks）、`DIFF-03`（10 ticks 混合 CPU 缩放/Pause/Forget/DimSwitch/Join/Leave/AsyncFail）全部字段逐 tick 100% 一致；`DIFF-04` 验证注入单 tick 偏差时准确输出全部 6 项诊断上下文 |

---

## 4. DRR 数学不变量与速率边界复核

所有 60 项实测中，`InvariantChecker` 全程零违例：
- **I1～I6**：$\forall i, t$，`byteDeficit >= 0`, `chunkDeficit >= 0`, `byteDebt >= 0`, `byteDeficit == 0 || byteDebt == 0`, `globalByteDebt >= 0`, `ledger.bytesLeft >= 0`, `ledger.chunksLeft >= 0`, `!ledger.hasActiveReservation()`。
- **I7**：单调递增 `dispatchToken` + 滑动窗口（65,536）+ `AsyncDispatchTracker` 单次消费状态机，确保同一任务实例最多提交一次，同坐标卸载重载生成新 token 正常提交。
- **I8（势能守恒与长期出口估算速率）**：每 tick 满足 $Y_t - D_t + D_{t-1} \le B_G(t)$，累加得 $\sum_{k=1}^{T} Y_k \le \sum_{k=1}^{T} B_G(k) + D_T$。
  - **边界重申**：该上界针对调度层 `estimatedPayloadBytes`；真实网络字节（`protocolFrameBytes` / `interfaceTxBytes`）受压缩比与 TCP/IP 开销影响，需在 Gate 4 实机验证。
- **I9（Tier-2 独占与正常流保护）**：Tier-2 仅在 $D_{t-1}=0 \land R_t=0 \land \text{bytesConsumed}=0$ 时执行，且每 tick 最多 1 个；其超额债务 $D_t = s - B_G$ 强制次 tick 禁止 Tier-2，保证正常流至少获得偿债后的残余预算窗口。
- **I10a / I10b / I10c**：净信用扣减精确等于 $-s$，状态机严格单调，`player.inFlightChunkBytes` 恒等于 `tracker.expectedInFlightBytesFor(sessionKey)`。

### 仍不能声称已数学证明或已实机验证的边界
1. **极端高频异步失败风暴**：若某恶意或故障连接持续通过 L2 写入但全部在 L3 异步失败，目前异步失败仅递增 `asyncWriteFailures` 并未自动触发熔断隔离（建议在 Phase 2 适配层增加连续异步失败阈值熔断）。
2. **超大单包持续超过 $2 B_G$ 时正常流吞吐占比**：若出现远超 $1800\text{ KiB}$ 的极端畸形区块（如 4 MiB），偿债需持续 2～3 tick，正常流仅在最后一个偿债 tick 恢复发送；虽不构成永久饥饿，但会拉长瞬时延迟。
3. **非均匀随机到达下的跨玩家绝对字节均等**：如 `FAIR-07` 所示，当玩家到达率本身分别为 `0.9 / 0.7 / 0.5 / 0.3` 时，轻负载玩家不会凭空产生多余字节，因此跨全员原始字节 JFI 为 `0.8689`（非调度不公，而是需求不对称；所有尺寸档位均 100% 获服务且零饥饿）。
4. **本地 Gradle 8.1.1 与 JDK 21 兼容性**：本机仅预装 JDK 21.0.12.1 与缓存 Gradle 8.1.1（支持最高 JDK 20），因此 `core/build.gradle` 在本机未能通过 Gradle 8.1.1 进程运行（报错 `Unsupported class file major version 65`），改由 `core/scripts/build-core.ps1` 直接调用 JDK `--release 17` 完整执行编译、依赖禁令检查、打包、自测与差分测试。CI 或开发机使用 JDK 17 或 Gradle 8.5+ 时可直接运行 `gradlew -p core clean build`。
5. **真实 Forge 47.4.29 / Netty 运行时**：V1～V8、V10、MB-1～6、S1～S10 全部尚未执行（`NOT RUN`）。
