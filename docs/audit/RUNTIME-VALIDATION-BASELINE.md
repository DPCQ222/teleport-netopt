# Teleport NetOpt — Runtime Validation Baseline Audit

> **审计时间**：2026-12-29 21:22 (+08:00)  
> **仓库**：`https://github.com/DPCQ222/teleport-netopt`  
> **基准 Commit**：`b64d9d201e875506d5e05d771aa1b3d3ac711365`（来自 `feat/v2.2.5-core-hardening`）  
> **独立工作分支**：`audit/v2.2.5-runtime-validation`（新建，未覆盖 `feat/v2.2.5-core-hardening` 与 `main`）  
> **目标环境**：Minecraft `1.20.1` · Forge `47.4.29` · Java `17` · 纯服务端 Mod（客户端零安装、不修改客户端协议）

---

## 1. Git 基线与工作区状态

- **HEAD**：`b64d9d201e875506d5e05d771aa1b3d3ac711365`（`fix(core): enforce FIFO ordering when sortByDistance=false and add terminal accounting`）
- **切出分支前工作区**：Clean（0 modified / 0 untracked）
- **既有分支清单**：`main`、`fix/drr-model-gates-1-3`、`fix/v2.2.3-engineering-audit`、`fix/v2.2.4-shutdown-diff-audit`、`feat/v2.2.5-core-hardening`、新增 `audit/v2.2.5-runtime-validation`。

---

## 2. Gradle Wrapper 与项目模块结构

| 路径 | 角色 | Gradle 接入状态 | 实际状态与基线发现 |
|---|---|---|---|
| `/`（根工程） | `teleport_netopt`（1.2.5-p4 Forge Mod） | `build.gradle` + `settings.gradle` + `gradle.properties` + `gradle/wrapper/gradle-wrapper.properties`（Gradle `8.1.1`） | **发现 1**：仅存在 POSIX `gradlew`（8,618 bytes），**缺失 Windows `gradlew.bat`**；在 Windows 上需直接以 `java -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain` 调用或补齐 `gradlew.bat`。<br>**发现 2**：`gradle.properties` 配置为 `minecraft_version=1.20.1`、`forge_version=47.4.29`、`mapping_channel=official`、`mod_version=1.2.5-p4`。`settings.gradle` 启用 `foojay-resolver-convention 0.5.0`。 |
| `src/` | 1.2.5-p4 生产 Forge Mod 源码（19 个 Java 文件） | 根工程 `sourceSets.main` | 包含 1.2.5-p4 原有逻辑及 Mixin（`CompressionEncoderMixin`, `ServerGamePacketListenerImplMixin`）。**当前不存在独立 2.0.0 Forge Adapter 模块**（按前序 Gate 约束尚未进入 2.0.0 生产 Mixin 集成）。 |
| `core/` | 2.0.0 纯 Java 17 Core 原型 | 独立 `core/build.gradle` + `core/settings.gradle`（`rootProject.name = 'teleport-netopt-core'`） | 6 个生产类 + 6 个测试类；`dependencies {}` 严格为空；内置 `verifyZeroForbiddenDependencies`（禁止 `net.minecraft`, `net.minecraftforge`, `io.netty`, `fastutil`, `org.spongepowered`, `java.lang.reflect`）和 `coreTest` 任务。未并入根 `settings.gradle` 以保持构建隔离。 |
| `netty-adapter/` | 2.0.0 Netty 适配层原型 | `netty-adapter/build.gradle`（声明 Netty `4.1.82.Final` 5 个组件） | **发现 3**：`netty-adapter/` **缺失独立 `settings.gradle` 且未在 `build.gradle` 中声明对 `core` 的 Gradle 依赖与 `test` 运行任务**（此前仅靠 `netty-adapter/scripts/run-netty-tests.ps1` 手动将 `coreJar` 与本地缓存 Netty JAR 拼接到 `javac`/`java` classpath）。同时缺少 `netty-resolver:4.1.82.Final` 显式声明（Gradle 会经由 `netty-transport` 传递解析）。 |
| `tnp-bench/drr-model/` | 独立 DRR 数学参考模型与差分对拍资产 | 纯脚本/命令行编译（无 Gradle） | 18 个 Java 文件（11 套参考套件 + `CoreReferenceDifferentialTest`），用于与 `core/` 逐 Tick 差分对拍。 |

---

## 3. 模块依赖边界矩阵

```text
[Root Forge Module (src/, 1.2.5-p4)] ---> Minecraft 1.20.1 + Forge 47.4.29 + Sponge Mixin 0.8.5
                                          (尚未接入 2.0.0 Core，严禁本阶段接管原版区块管线)

[netty-adapter/]                     ---> core/ (Pure Java 17 API)
                                     ---> io.netty:netty-{transport,buffer,common,codec,handler}:4.1.82.Final
                                          (仅公开 Channel API；零 net.minecraft / net.minecraftforge)

[core/]                              ---> ZERO external dependencies (Pure Java 17 stdlib ONLY)
```

---

## 4. 现有测试入口与构建脚本盘点

| 脚本 / 入口 | 覆盖范围 | 当前状态 |
|---|---|---|
| `core/scripts/build-core.ps1`（及 `.sh`） | 禁令依赖扫描 → `--release 17 -Xlint:all -Werror` 编译 → Core JAR 打包 → `CoreSelfTest`（30 项含 `FIFO-01..07`）→ `CoreReferenceDifferentialTest`（`DIFF-01..10`） | 此前仅在 `JDK 21.0.12.1 --release 17` 下执行 |
| `CoreFairnessStressTest` | 直接驱动 `FairChunkScheduler` 的 10 组长周期公平/压测/终态对账场景（`CF-S1..S11`, `CF-SCALE`） | 需手动编译运行，未纳入 `coreTest` |
| `netty-adapter/scripts/run-netty-tests.ps1` | 使用本地 `.gradle` 缓存的 Netty `4.1.82.Final` 编译并运行 `NettyEmbeddedChannelIntegrationTest`（`NETTY-01..06`） | 仅覆盖 `NETTY-01..06`，需扩展至 `NETTY-07..16` |
| `gradlew` / `core/build.gradle` / `netty-adapter/build.gradle` | 正式 Gradle 8.1.1 构建 | 此前因本机仅有 JDK 21（Gradle 8.1.1 报 major version 65）而 `BLOCKED` |

---

## 5. 前序 v2.2.5 审计结论与本轮待解除阻塞项

根据 [FINAL-AUDIT-v2.2.5.md](../design/FINAL-AUDIT-v2.2.5.md)、[CORE-FAIRNESS-RESULTS-v2.2.5.md](../design/CORE-FAIRNESS-RESULTS-v2.2.5.md) 与 [FORGE-47.4.29-READONLY-NETWORK-AUDIT.md](FORGE-47.4.29-READONLY-NETWORK-AUDIT.md)：

1. **已完成（纯 Java 层面 118/118 PASS）**：Core 事务异常安全（`TOKEN-INVALID-01..07`）、快照一致性语义（`METRICS-01..05`）、`PlayerChunkQueue` FIFO 修复（`FIFO-01..07` + `CF-SCALE` `OldestPending` 从 `1000/1000` 降至 `3/23/47/143/239`）、Token 六类终态对账（`CF-S11`）、10 项 Core-vs-Reference 逐 Tick 差分（`DIFF-01..10`）、真实 Netty `4.1.82.Final` `NETTY-01..06`。
2. **本轮启动前本地宿主机环境缺口（实测确认）**：
   - **JDK 17 缺失**：全盘扫描 `Program Files`、`LOCALAPPDATA`、`APPDATA`、`USERPROFILE` 仅发现 `C:\Program Files\Java\jdk-21.0.12.1`（`java version "21.0.12.1" 2026-08-18 LTS`），无 JDK 17 二进制。
   - **Forge `47.4.29` 离线缓存缺失**：`.gradle/caches` 中仅有 `forge-1.20.1-47.2.0`，尚无 `47.4.29` 制品。
   - **Netty 离线缓存**：`.gradle/caches/modules-2/files-2.1/io.netty/` 现有版本为 `4.1.82.Final`，需与 Forge `47.4.29` 实际解析版本核对。
3. **本轮执行计划**：尝试获取正式便携版 Eclipse Temurin JDK 17（用户态目录，不污染系统安装），若成功则执行正式 JDK 17 Gradle 构建、Forge `47.4.29` 真实依赖解析与只读 `javap` 字节码审计、真实 Forge `47.4.29` 服务端启动验证与 30 分钟稳定性测试；若受环境或网络限制无法获取，则严格按规则如实标记 `BLOCKED`，绝不伪造结果。
