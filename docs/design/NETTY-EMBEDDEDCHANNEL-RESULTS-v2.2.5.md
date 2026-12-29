# Teleport NetOpt v2.2.5 — Real Netty EmbeddedChannel Integration Results (P4)

> **Netty 版本**：`io.netty:netty-transport:4.1.82.Final`（含 `netty-buffer`, `netty-common`, `netty-codec`, `netty-handler`, `netty-resolver` — 与 Minecraft 1.20.1 / Forge 搭载的 Netty 版本一致）  
> **架构隔离核验**：所有 `io.netty.*` 引用严格隔离在独立模块 [netty-adapter/](../../netty-adapter/)，Pure Java Core [core/](../../core/) 仍保持 **0 条 `io.netty` 引用**（`verifyZeroForbiddenDependencies` 11/11 文件 0 违规）。  
> **使用 API 范围**：仅使用公开 Netty API（`EmbeddedChannel`, `Channel`, `ChannelFuture`, `ChannelFutureListener`, `ChannelPromise`, `WriteBufferWaterMark`, `Channel.isOpen()`, `isActive()`, `isWritable()`, `bytesBeforeUnwritable()`, `ByteBuf`），**零访问任何 Netty 私有字段或 `channel.unsafe().outboundBuffer()`**。

---

## 1. 测试执行汇总（6/6 PASS，0 FAIL）

| 用例编号 | 验证场景 | 真实 Netty 机制 | 实测结果 |
|---|---|---|---|
| **NETTY-01** | 正常写入（同步立即写 + 异步延迟 `ChannelPromise`） | `EmbeddedChannel.writeAndFlush(ByteBuf)`、`readOutbound()`、`ChannelPromise.setSuccess()`、`ChannelFutureListener` | **PASS**（40 KiB 同步与 64 KiB 延迟均精确迁移至 `FUTURE_SUCCEEDED`，0 重复提交） |
| **NETTY-02** | 写入失败（`ChannelFuture` 异步失败） | `ChannelPromise.setFailure(IOException)` -> 真实 `ChannelFutureListener` 投递至 Core 收件箱 | **PASS**（`IN_FLIGHT -> FUTURE_FAILED`，在途字节归零，0 重入队，0 重复释放/提交） |
| **NETTY-03** | Channel 关闭与会话清理 | `EmbeddedChannel.close()` 触发 3 个挂起 `ChannelPromise` 以 `ClosedChannelException` 失败 | **PASS**（3 个挂起 Future 全部落 `FUTURE_FAILED`，拒绝继续向已关 Channel 写入，剩余 2 个排队区块清理，会话归零） |
| **NETTY-04** | 不可写水位背压与恢复 | 真实 `WriteBufferWaterMark(32 KiB, 64 KiB)` + `Channel.write()` 填充真实 `ChannelOutboundBuffer` 触发 `Channel.isWritable() == false`，`ch.flush()` 后恢复 `true` | **PASS**（第 2 次 40 KiB 写入后 Netty 自身翻转为 `isWritable=false`，Core 自动暂停并冻结，Flush 恢复可写后全量排空 6 块） |
| **NETTY-05** | 重复/冲突/过期 Session/已取消 Token 回调 | 真实 `ChannelPromise` 完成 + 重复/冲突回调 + 跨 `EmbeddedChannel` 同 UUID 重连（`epoch 1 -> 2`）+ Forget 取消后晚到回调 | **PASS**（无状态回退、无重复扣减、旧 Channel 延迟回调 0 污染新连接） |
| **NETTY-06** | 停服交错（50 轮多线程压力） | 多线程并发执行 `ChannelPromise.trySuccess()` / `tryFailure()` / `ch.close()` 与主线程 `FairChunkScheduler.onServerStop()` 交错 | **PASS**（50 轮均 `pendingInboxSize == 0`, `inFlightCount == 0`, `inFlightChunkBytes == 0`, `lateDropped = 1000`） |

---

## 2. 实际执行命令与完整实机输出

```powershell
powershell -ExecutionPolicy Bypass -File netty-adapter\scripts\run-netty-tests.ps1
```

```text
=== Compiling netty-adapter main (Netty 4.1.82.Final, --release 17 -Xlint:all -Werror) ===
=== Compiling netty-adapter tests (--release 17 -Xlint:all -Werror) ===
=== Running NettyEmbeddedChannelIntegrationTest ===
=== Teleport NetOpt v2.2.5 P4 Real Netty EmbeddedChannel Integration Suite ===
Netty EmbeddedChannel class: io.netty.channel.embedded.EmbeddedChannel (Package version: 4.1.82.Final)
NOTE: Real Netty EmbeddedChannel test (NOT full Minecraft/Forge dedicated server test).
[PASS] NETTY-01: Normal write (immediate ByteBuf & deferred ChannelPromise) completed via real ChannelFutureListener
[PASS] NETTY-02: Real ChannelFuture failure delivered to Core inbox -> FUTURE_FAILED, 0 re-enqueue, 0 double release
[PASS] NETTY-03: Real EmbeddedChannel close failed 3 pending futures, blocked new writes, and cleaned session
[PASS] NETTY-04: Real WriteBufferWaterMark (32/64KiB) triggered isWritable=false after 2 writes, paused Core, then recovered & drained all 6 chunks on flush
[PASS] NETTY-05: Duplicate/conflicting/cancelled/stale-session real ChannelFuture callbacks stayed 100% isolated
[PASS] NETTY-06: 50 rounds of concurrent real ChannelPromise success/fail + Channel.close() vs onServerStop passed (inbox=0, lateDropped=1000)
ALL 6 NETTY EMBEDDEDCHANNEL INTEGRATION TESTS PASSED.
```

---

## 3. 重要边界声明

- **`EmbeddedChannel` 测试 $\neq$ 真实 Minecraft / Forge 服务端网络测试**：
  - `EmbeddedChannel` 运行在单线程嵌入式事件循环上（本测试在 `NETTY-06` 中额外使用独立线程池并发触发 `ChannelPromise` 与 `close()` 来模拟多线程 EventLoop 竞争），不包含真实 OS TCP Socket 缓冲、内核拥塞控制、真实 `NioEventLoopGroup` / `EpollEventLoopGroup`、Minecraft 原版 `PacketEncoder` / `CompressionEncoder` / `Varint21FrameEncoder` 编码管线或 Forge 47.4.29 服务端主循环。
  - 上述真实服务端验证属于后续 Gate 4 范围，当前保持 `NOT RUN`。
