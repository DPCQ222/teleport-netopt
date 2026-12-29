# Teleport NetOpt 2.0.0 — DRR Standalone Reference Model (`tnp-bench/drr-model`)

> **定位**：独立于生产源码的纯 Java 17 参考调度器、异步生命周期状态机、公平性实验与数学不变量验证资产（零 Minecraft / Forge / Netty 依赖）。  
> **严格一致性**：类名、变量名、步骤顺序、公式与参数均与 `docs/design/Teleport NetOpt 2.0.0 Engineering Design Specification v2.2.2.md` 及 `docs/design/Teleport NetOpt v2.2.2 DRR Mathematical Audit.md` 保持 1-to-1 对齐。

## 文件结构

- `TickBudgetLedger.java`：全服单 tick 唯一共享预算账本（支持 `canConsumeTier2` 预检、禁止负值与重复扣减）。
- `AsyncDispatchTracker.java`：基于唯一 `dispatchToken` 的任务生命周期状态机（`QUEUED -> IN_FLIGHT -> FUTURE_SUCCEEDED / FUTURE_FAILED / SETTLED_ON_DISCONNECT`），彻底修复 Forget 坐标毒化（P0-01）、I7 唯一性（P0-02）与异步回调/断连/Forget 竞争（P0-03）。
- `InvariantChecker.java`：逐包及逐 tick 断言全部 10 条数学不变量（I1～I10，含 `I10a/I10b/I10c` 与 `I8/I9` Tier-2 可执行断言）。
- `TickStateComparator.java`：P1-07 差分测试契约（`TickSnapshot` + `assertTickEquals`），用于后续 Core 正式实现与参考模型的逐 tick 对拍。
- `ReferenceScheduler.java`：v2.2.2 参考调度器（稳定玩家 ID 轮转环、validate-before-mutate 事务提交、`qB >= 1` 下界与 `maxActivePlayersPerTick`）。
- `CaseA.java` / `CaseB.java`：Tier-1 与连续 Tier-2 逐 tick 复算。
- `FixVerificationSuite.java`：Gate 1 & Gate 3 强制验证套件（`FIX-01` ～ `FIX-08`）。
- `FairnessSuite.java`：Gate 2 强制公平性套件（`FAIR-01` ～ `FAIR-05`，含 Jain 公平指数、最大等待 tick、饥饿判定与权重比报表）。
- `AdversarialCases.java`：9 组对抗与边界套件（`ADV-1` ～ `ADV-9`）。

## 编译与运行方式（JDK 17+）

```powershell
New-Item -ItemType Directory -Force -Path out | Out-Null
javac --release 17 -encoding UTF-8 -d out *.java
java -cp out drrmodel.CaseA
java -cp out drrmodel.CaseB
java -cp out drrmodel.FixVerificationSuite
java -cp out drrmodel.FairnessSuite
java -cp out drrmodel.AdversarialCases
```
