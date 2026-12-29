# Teleport NetOpt v2.2.4 Engineering Audit Report

> **工作基线 Commit**：`34fe1143eb542d646059735921a85a00d2849225`（v2.2.3）  
> **审计版本**：v2.2.4  
> **审计日期**：2026-12-29  
> **生产源码核验**：`git diff --stat 34fe114 -- src/ build.gradle settings.gradle` 为空（0 修改）。

---

## 1. 最终工程准入结论

| 评审维度 | 结论 | 说明 |
|---|---|---|
| **v2.2.4 纯 Java Core 修复阶段（P1-01 / P1-02 / P1-03 / P2）** | **PASS** | 停服竞态可线性化修复、读取线程边界封堵、`DIFF-01`～`DIFF-10` 全量逐 tick 对拍、`FAIR-11`～`FAIR-14` 及独立 Core 构建全部通过（**84/84 已执行检查 PASS，0 FAIL，0 回归**） |
| **受控 Forge 47.4.29 适配层实验准备（只读字节码核对 V1～V8, V10 + 独立 EmbeddedChannel Netty 测试）** | **CONDITIONAL PASS** | 条件：(1) 在 JDK 17 或 Gradle 8.5+ 环境复验 `gradlew -p core clean build`；(2) 先完成真实 Netty `EmbeddedChannel` / `EventLoop` 集成测试与 Forge 字节码只读核对，严禁直接修改 1.2.5-p4 生产调度器 |
| **Forge 47.4.29 生产集成与发布（Gate 4）** | **FAIL（未准入）** | 真实 Netty I/O、Forge Mixin 字节码签名、协议回归与 30 min 实机 Soak 全部 `NOT RUN` |

---

## 2. 逐项修复审计

### 2.1 P1-01：停服与异步事件投递竞态（已修复并实测）
- **原问题**：v2.2.3 中 `if (serverStopped) return false; eventInbox.offer(ev);` 存在 TOCTOU 竞态窗口，若生产者在判断后暂停、主线程完成 `onServerStop()` 后生产者再执行 `offer()`，停服后收件箱残留未处理事件。
- **v2.2.4 修复审计**：
  - 使用单字 `AtomicLong lifecycleState`（Bit 63 = `STOP_BIT`，Bits 0..62 = `activeProducerCount`），在 Core 与 Reference 两端同步实施。
  - `SHUTDOWN-RACE-01` 通过确定性测试钩子将生产者冻结在 CAS 门禁通过之后、`eventInbox.offer()` 之前，并在主线程置位 `STOP_BIT` 进入静默栅栏后才放行：实测主线程等待生产者完成 `offer()` 后排空队列，`tok1` 结算为 `FUTURE_SUCCEEDED`（零丢失）、`tok2` 结算为 `SETTLED_ON_SHUTDOWN`、`pendingInboxSize == 0`。
  - `SHUTDOWN-RACE-02`～`05`（含 Core 200 轮 × 8 线程压力 + Reference 100 轮 × 8 线程压力 + 20,000 次停服后高频晚到投递）全部零泄漏、零下溢、零重复结算、零停服后接受、`pendingInboxSize == 0` 恒成立。

### 2.2 P1-02：Core 与 Reference 逐 Tick 差分测试（10/10 PASS）
- 除原有 `DIFF-01`～`04` 外，新增固定随机种子的 `DIFF-05`～`DIFF-10`，覆盖 500 tick 随机到达/尺寸、5,000 玩家公平准入（每 tick 全量 5,000+ 玩家快照比对）、Tier-2/普通混合、Forget/重入队/跨维交错、`NET_PAUSED` 与连续 CPU 缩放抖动、以及异步成功/失败/重复回调与同 UUID 重连交错。
- 全部 10 项测试在 **1,235 个完整对照 tick** 上达到 100% 字段级一致；`DIFF-04` 确认人为注入差异时准确输出 6 项完整诊断上下文。

### 2.3 P1-03：Tracker 读取线程边界（已封堵并实测）
- 全面审计 Core 与 Reference 全部公开 getter：
  - Core 全部 14 个非原子可变 getter 与 Reference 全部 16 个非原子可变 getter 均已加装 `assertMainThread()`，`THREAD-READ-01` 与 `REF-THREAD-READ` 证实任意非主线程读取均 100% 抛出 `IllegalStateException`。
  - 跨线程监控统一经由不可变 `TrackerMetricsSnapshot`（`snapshotMetrics()`），由主线程在每 tick 结束、事件排空、断连清算和停服后通过 `volatile` 发布，`THREAD-READ-02` 验证监控线程池安全读取且绝不接触 `HashMap` / `PlayerState`。

### 2.4 P2：多随机种子、异构包尺寸、积压趋势与多规模准入（4/4 PASS）
- **`FAIR-11`（5 种子 × 500 ticks）**：`JFI = 0.9848～0.9925`，`maxWait = 7～10 ticks`，零饥饿。
- **`FAIR-12`（等到达率 1 chunk/tick、8～1800 KiB 异构尺寸，1,000 ticks）**：轻量流（8K/40K/160K）100% 排空且 `maxWait = 1`；饱和带宽档（320K Normal / 500K Tier-1 / 1800K Tier-2）分别发出 `255,680 / 256,000 / 257,400 KiB`，饱和字节公平指数 **`JFI = 1.0000`**。
- **`FAIR-13`（3,000 tick 四阶段队列积压趋势）**：峰值积压 `2,522`（T500），稳态与恢复期均完全排空至 `0`（T1000/1500/2000/3000），`JFI = 1.000000`, `maxWait = 0`。
- **`FAIR-14`（`N = 100, 500, 1000, 2500, 5000` 准入扫描）**：全档 `Adm-JFI = 1.000000`，`Disp-JFI = 0.999566～1.000000`，`maxUnadmitted` 严格随 `ceil(N/500) - 1` 线性受控（0/0/1/4/9），零饥饿。

---

## 3. 纯 Java 测试与真实 Netty / Forge 测试边界声明

必须严格区分本阶段已验证与未验证边界：

1. **已验证范围（纯 Java 17 内存模型与并发状态机）**：
   - DRR 数学不变量（I1～I10）、两阶段预留事务、有界内存（100 万次生命周期）、5,000 人公平准入、Core 与 Reference 逐 tick 差分一致性。
   - 使用 Java 多线程 `ExecutorService` 模拟多生产者并发回调与停服竞态的线性化正确性与读取线程边界。
   - 独立纯 Java 17 `core/` 构建（零 MC/Forge/Netty/fastutil/Mixin/Reflection 依赖）。
2. **明确未验证范围（`NOT RUN` / `BLOCKED`，严禁宣称已通过）**：
   - **真实 Netty `EventLoop` / `ChannelFuture` 管线**：`CONC-01..10` 与 `SHUTDOWN-RACE-01..05` 均为 Java `ExecutorService` 模拟并发，未运行真实 Netty `EmbeddedChannel` 或 `NioEventLoopGroup`、`Channel.isWritable()` 水位波动与 `FlushConsolidationHandler` 行为。
   - **本机 Gradle 8.1.1 进程执行**：本机仅预装 JDK 21（major version 65）且仅缓存 Gradle 8.1.1（最高支持 Java 20），`gradle -p core clean build` 仍需在 JDK 17 或 Gradle 8.5+ 环境中复验；本机已通过 `core/scripts/build-core.ps1` 完成等价的纯 JDK `--release 17 -Xlint:all -Werror` 编译、禁令扫描、打包与自测。
   - **`PlayerChunkQueue` 微基准（`MB-1`～`MB-6`）**：`NOT RUN`。
   - **Forge 47.4.29 字节码核对（`V1`～`V8`, `V10`）与 Gate 4 实机压测（`S1`～`S10` + 30 min Soak）**：`NOT RUN`。
