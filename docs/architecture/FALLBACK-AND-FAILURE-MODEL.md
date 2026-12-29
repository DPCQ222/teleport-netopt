# Stage D (Part 2) — Fallback & Failure Model

> **核心红线**：**任何无法从状态机证明“零重复发送 + 零永久区块空洞 + 零错线程操作”的自动回退路径，一律标记为 `BLOCKED`，严禁伪装成“安全自动降级”！**  
> **设计原则**：区分**捕前安全直通（Safe Pre-Capture Bypass）**、**排队态安全排空直通（Safe Queued-Only Drain Bypass）**、**单连接断连重置（Fail-Stop Session Disconnect）** 与 **`BLOCKED` 禁止自动回退** 四类策略。

---

## 1. `ForgeFallbackController` 状态机

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : Bootstrap OK (Core + DeliveryPort ready)
    [*] --> DISABLED_PASSTHROUGH : Core Init Failure (zero captured state -> 100% safe)
    ACTIVE --> DEGRADED_BYPASS_NEW : Netty Adapter Unavailable / Non-fatal Overload
    ACTIVE --> DISABLED_PASSTHROUGH : Fatal Scheduler Fault (after draining queued or disconnecting affected)
    DEGRADED_BYPASS_NEW --> ACTIVE : Explicit Admin Reset (ONLY when pending == 0 && inFlight == 0)
    DISABLED_PASSTHROUGH --> [*] : Server Stop (no blind auto-reenable after fatal fault)
```

| 控制器模式 | 对新区块请求的行为 | 对已有排队任务的行为 | 对已有 `IN_FLIGHT` 任务的行为 |
|---|---|---|---|
| **`ACTIVE`** | 正常进入 Core DRR 队列调度 | 正常 DRR 调度提交 | 等待 Promise 回调结算 |
| **`DEGRADED_BYPASS_NEW`** | 新请求直接走原版直通（不入 Core），前提：同坐标无排队旧任务（若有则先取消旧排队任务再直通，防乱序/重复） | 继续排空或经安全直通排空 | 仅结算回调，绝不重复发送 |
| **`DISABLED_PASSTHROUGH`** | 全部新请求 100% 透传原版 | 仅在进入本模式瞬间一次性清理（见表 2） | 仅结算回调，不再发起新提交 |

---

## 2. 九类异常场景的严格失败与回退决策矩阵

| # | 异常场景 | 触发线程 | 可否安全自动回退？ | 唯一合法处置策略 | 严禁行为与依据 | 状态标注 |
|---:|---|---|---|---|---|---|
| **1** | **Core 初始化失败**（启动期配置/对象构造抛异常） | Server Thread | **可以（`SAFE`）** | 立即将 `ForgeFallbackController` 置为 `DISABLED_PASSTHROUGH`，记录 `[ERROR]` 告警；后续所有区块/Forget 请求完全不经过 Core，保持 100% 原版行为。 | 无任何已捕获状态，零空洞、零重复。 | `VERIFIED` (`FORGE-FALLBACK-01`) |
| **2** | **Core 调度异常**（`drainTick` 抛出未预期 `RuntimeException`） | Server Thread | **部分可回退 / 损坏态 `BLOCKED`** | 1. 立即切至 `DISABLED_PASSTHROUGH` 阻断后续捕获；<br>2. 若某玩家 `QUEUED` 列表仍完整可读且从未提交网络，逐条取消 Token 并经 `VanillaStateBridge.passThroughVanillaChunk` 在 Server Thread 补发（**绝不补发任何已 `IN_FLIGHT` Token**）；<br>3. 若队列数据结构本身疑似损坏或补发失败，**禁止静默继续**，立即对该受影响玩家执行 **`DISCONNECT_SESSION`**（重连恢复）。 | **已提交但中途抛异常的无缝原地恢复标记 `BLOCKED`**（无法证明是否重复发送）。 | `VERIFIED` (`FORGE-FALLBACK-02`) / 部分 `BLOCKED` |
| **3** | **Netty Adapter 不可用**（`Channel` 未绑定或 `DeliveryPort` 初始化/查询不可用） | Server Thread | **入队前可直通；在途态 `BLOCKED`** | 1. 新请求切 `DEGRADED_BYPASS_NEW`，在入队捕获前直接放行原版；<br>2. 若玩家在已有 `QUEUED` 任务时丢失 Adapter 绑定：若原版连接仍开则清空排队并经原版补发；若连接已关则按断连清理。 | 禁止在无可用 `DeliveryPort` 时反复尝试提交并静默吞掉失败。 | `VERIFIED` (`FORGE-FALLBACK-03`) |
| **4** | **Channel 关闭**（`!isOpen() || !isActive()` 或 `ClosedChannelException`） | EventLoop 触发 / Server Thread 处理 | **安全清理（无需回退原版）** | 立即拒绝新写入返回 `CHANNEL_CLOSED` → 触发 `onPlayerDisconnect` 清空队列、结算所有 `IN_FLIGHT`、注销 Session 与 Registry。 | 绝不向已关闭连接调用 `Connection.send`（避开阶段 A 发现的静默入 `Connection.queue` 陷阱）。 | `VERIFIED` (`FORGE-FALLBACK-04`, `NETTY-03/12`) |
| **5** | **Promise 异步失败**（`IOException` / `TimeoutException` / 编码器异常） | Netty EventLoop 回调 → Server Thread 结算 | **自动重发 `BLOCKED`！** | EventLoop 投递 `postFutureFailure` → Server Thread 结算 `FUTURE_FAILED`、释放 `inFlightChunkBytes`、清理 Registry。<br>**若连接未随之自动断开且连续异步失败达到阈值（如 ≥3 次）**：升级为单玩家 `DISCONNECT_SESSION`（由原版安全重连修复潜在缺块）。 | **自动重入队重发明确标记 `BLOCKED`**：可能破坏与后续 Forget/Respawn/方块包的相对顺序，或造成重复交付。 | `VERIFIED` (`FORGE-FALLBACK-05`) / 重发 `BLOCKED` |
| **6** | **玩家断连**（主动退出 / 踢出 / 网络超时） | Server Thread（`onDisconnect`） | **安全清理** | 立即调用 `onPlayerDisconnect`：清空队列（`ABORTED_DISCONNECT`）、清零 deficit/debt、结算该 `(UUID, epoch)` 在途字节、移除 Session 与 Registry；旧连接晚到回调按 `connectionEpoch` 幂等忽略。 | 禁止用玩家名做清理键；禁止清理同 UUID 新连接状态。 | `VERIFIED` (`FORGE-FALLBACK-06`, `CORE-01`) |
| **7** | **维度切换 / 重生** | Server Thread（`ClientboundRespawnPacket` 同步点） | **安全重置** | 立即清空旧维度全部排队任务（`EXPIRED_GENERATION`）、递增 `currentGeneration++`、重置 deficit、同步新 `dimensionId`；新维度区块以新 `generation` 正常调度。 | 禁止等到 `PlayerChangedDimensionEvent` 才清理（阶段 A 证明 `RespawnPacket` 更早发出）。 | `VERIFIED` (`FORGE-FALLBACK-07`) |
| **8** | **服务端停止** | Server Thread（`ServerStoppingEvent` / `ServerStoppedEvent`） | **线性化停服清理** | 关闭 `ForgeThreadExecutor` 新投递 → `FairChunkScheduler.onServerStop()` 触发关闭门闩（拒绝新异步事件、等待在途生产者静默、最终 drain 收件箱、结算所有 `IN_FLIGHT`）→ 清空全部 Session、Registry、VanillaStateBridge。 | 禁止残留未清算 `IN_FLIGHT`、禁止后台线程阻塞关服。 | `VERIFIED` (`FORGE-FALLBACK-08`, `SHUTDOWN-RACE-01..05`) |
| **9** | **Token 状态不一致**（`POST_ACCEPT_COMMIT_FAULT`、Tracker 与 Registry 失步、非主线程违例） | Server Thread（或违例线程） | **自动静默修复 `BLOCKED`！** | **Fail-Stop 单玩家隔离并断连（`FAIL_STOP_DISCONNECT`）**：记录高优先级错误诊断快照 → 终止该玩家所有排队任务 → 调用原版断开该玩家连接（仅影响故障单连接，不波及全服）→ 若全局不一致则切 `DISABLED_PASSTHROUGH`。 | **明确标记 `BLOCKED`**：状态机已破坏时任何“猜测性自动修复”都可能触发双发或死循环，必须 fail-stop 断连重建。 | `VERIFIED` (`FORGE-FALLBACK-08`, `TOKEN-INVALID-01..07`) / 静默修复 `BLOCKED` |

---

## 3. 明确标记为 `BLOCKED`（严禁实现自动回退）的路径汇总

为确保审查绝对透明，以下 **3 条路径** 经形式化状态分析无法证明安全，本架构**显式禁止自动回退**，统一标记为 **`BLOCKED`**：

1. **`BLOCKED-FB-01` — 异步 `ChannelPromise` 失败后的自动重入队重发**：无法排除 TCP 半交付、也无法保证重发包不倒置在后续已发 `Forget`/`Respawn` 之后。
2. **`BLOCKED-FB-02` — `Netty ACCEPTED` 之后发生内部提交异常时的自动重试**：网络层已接管写出，任何重试均会直接违反“不变量 C2（零重复发送）”；唯一安全出路是单玩家 `DISCONNECT_SESSION`。
3. **`BLOCKED-FB-03` — 队列满且同坐标已存在 `IN_FLIGHT` 包时的无保护直通**：队列满时直通原版仅允许对**未曾入队的新坐标**同步执行，若同坐标已有排队旧任务必须先取消旧任务再直通，防止先直通后弹出旧排队任务导致乱序覆盖。
