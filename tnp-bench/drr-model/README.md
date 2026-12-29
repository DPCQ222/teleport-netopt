# Teleport NetOpt 2.0.0 — DRR Standalone Reference Model (`tnp-bench/drr-model`)

> **定位**：独立于生产源码的纯 Java 17 参考调度器与数学不变量验证资产（无 Minecraft / Forge / Netty 依赖）。  
> **严格一致性**：类名、变量名、步骤顺序、公式与参数均与《Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.1》及《Teleport NetOpt v2.2.1 DRR Mathematical Audit》保持 1-to-1 对齐。

## 文件结构

- `TickBudgetLedger.java`：全服单 tick 共享预算账本（P0 / P1 / P2 / Work-Conserving / Tier-2 共享同一实例，强制 `bytesLeft >= 0`、`chunksLeft >= 0`）。
- `InvariantChecker.java`：逐包及逐 tick 校验全部 10 条数学不变量（I1～I10）。
- `ReferenceScheduler.java`：严格实现 v2.2.1 调度伪代码与 4 阶段提交管线（`peekBest -> prepareDispatch -> dispatch -> commitDispatch` + `handleDispatchFailure`）。
- `CaseA.java`：4 玩家 Tier-1（600 KiB）+ 正常流（40 KiB）逐 tick 复算。
- `CaseB.java`：3 玩家连续 Tier-2（1800 KiB）+ 正常流（40 KiB）逐 tick 复算。
- `AdversarialCases.java`：7 组边界与对抗测试（12 人纯登录、12+2 混合登录共享账本、CPU 缩放 0.5x 债务偿还、`NET_PAUSED` 冻结/恢复/抖动、5 类发包失败原子性、120 人 > 96 区块高并发轮转、`PlayerChunkQueue` 比较器与 Swap-Remove 索引完整性）。

## 编译与运行方式（JDK 17+）

```powershell
mkdir out -Force
javac --release 17 -d out *.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.AdversarialCases
```
