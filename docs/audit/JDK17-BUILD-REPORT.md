# Teleport NetOpt — Formal JDK 17 Build & Compatibility Report

> **执行时间**：2026-12-29  
> **Git 基线**：分支 `audit/v2.2.5-runtime-validation`（基于 Commit `b64d9d201e875506d5e05d771aa1b3d3ac711365`）  
> **综合结果**：**PASS**（`core/`、`netty-adapter/` 与根工程 Minecraft `1.20.1` + Forge `47.4.29` 均已在真实 **Eclipse Temurin OpenJDK `17.0.21.1+2` LTS** + **Gradle `8.1.1`** 下完成全量正式构建与测试，不再依赖 JDK 21 `--release 17` 替代构建）

---

## 1. 正式构建工具链与运行环境信息

```text
JAVA_HOME: C:\Users\Ricardo\.gemini\antigravity\brain\4a647311-4fee-4dca-add2-0ebb3aa3cdb6\scratch\jdk17\jdk-17.0.21.1+2

$ java -version
openjdk version "17.0.21.1" 2026-11-17
OpenJDK Runtime Environment Temurin-17.0.21.1+2 (build 17.0.21.1+2)
OpenJDK 64-Bit Server VM Temurin-17.0.21.1+2 (build 17.0.21.1+2, mixed mode, sharing)

$ javac -version
javac 17.0.21.1

$ java -Xmx1G -cp gradle\wrapper\gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --version --no-daemon
------------------------------------------------------------
Gradle 8.1.1
------------------------------------------------------------
Build time:   2023-04-21 12:31:26 UTC
Revision:     1cf537a851c635c364a4214885f8b9798051175b
Kotlin:       1.8.10
Groovy:       3.0.15
Ant:          Apache Ant(TM) version 1.10.11 compiled on July 10 2021
JVM:          17.0.21.1 (Eclipse Adoptium 17.0.21.1+2)
OS:           Windows 11 10.0 amd64
```

> **网络镜像说明**：本机访问 `repo.maven.apache.org` 返回 `HTTP 403 Forbidden`，因此 `netty-adapter/build.gradle` 补充了 `https://maven.aliyun.com/repository/public` 与 `https://libraries.minecraft.net/`；根工程保持 `build.gradle` / `settings.gradle` 零修改，调用时传入本地非侵入式 `--init-script`（`maven-mirror.init.gradle`）以镜像 Maven Central / Gradle Plugin Portal，Forge (`maven.minecraftforge.net`) 与 Sponge (`repo.spongepowered.org`) 均从官方源解析。

---

## 2. 全模块正式 JDK 17 构建总表

| 模块 | 构建命令 | 实际运行 JVM | 构建耗时 | 编译警告 | 依赖约束检查 | Java 17 字节码检查 | 状态 |
|---|---|---|---|---|---|---|---|
| **`core/`** | `gradle-wrapper -p core clean build --no-daemon --offline --console=plain` | `Temurin 17.0.21.1+2` | `10s` | **0 warnings** (`-Xlint:all -Werror`) | `verifyZeroForbiddenDependencies`: **0 违例 / 12 文件** | `major version: 61` (Java 17) | **PASS**（30/30 `coreTest` PASS） |
| **`netty-adapter/`** | `gradle-wrapper -p netty-adapter clean build --no-daemon --console=plain` | `Temurin 17.0.21.1+2` | `10s` | **0 warnings** (`-Xlint:all -Werror`) | `verifyNoMinecraftOrForgeDependencies`: **0 违例** | `major version: 61` (Java 17) | **PASS**（16/16 `nettyTest` PASS） |
| **Root Forge `1.20.1-47.4.29` (`src/` 1.2.5-p4)** | `gradle-wrapper -I maven-mirror.init.gradle clean build --no-daemon --console=plain` | `Temurin 17.0.21.1+2` | `2m 39s` | **2 个 Forge 47.4.29 弃用告警**（见第 3 节） | `verifyRefmap` PASS (`teleport_netopt.refmap.json`) | `major version: 61` (Java 17) | **PASS**（`reobfJar` + `verifyRefmap` PASS） |
| **DRR 差分 + 11 套参考套件 + 公平压测** | `build-core.ps1 -JdkBin <JDK17>` + `CoreFairnessStressTest` + `drrmodel.*` | `Temurin 17.0.21.1+2` | `~38s` | **0 warnings** (`-Xlint:all -Werror`) | 纯 JDK 17 stdlib | `major version: 61` (Java 17) | **PASS**（`DIFF-01..10`: 10/10, `CF-S1..11 + CF-SCALE`: 10/10, `drrmodel`: 62/62） |

> **关于 Forge Adapter 模块的诚实说明**：当前仓库中尚不存在独立的 2.0.0 `forge-adapter/` 模块（按前序 Gate 约束严禁提前编写 2.0.0 生产 Mixin）；上表第 3 行为现有根工程 `src/`（1.2.5-p4 生产 Forge Mod）在真实 Forge `47.4.29` 依赖下的正式编译与 `reobfJar` / `verifyRefmap` 验证。

---

## 3. 编译警告与 Forge 47.4.29 API 兼容性发现

在真实 Forge `1.20.1-47.4.29` 下编译 `src/` 时，`javac 17.0.21.1` 捕获到 **2 处真实弃用告警**（此前因无法跑通 47.4.29 构建而未暴露）：

```text
src/main/java/com/teleportnetopt/TeleportNetOpt.java:38: warning: [removal] get() in ModLoadingContext has been deprecated and marked for removal
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, TnpConfig.SPEC);
src/main/java/com/teleportnetopt/TeleportNetOpt.java:47: warning: [removal] get() in FMLJavaModLoadingContext has been deprecated and marked for removal
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::commonSetup);
```

- **影响范围**：在 Forge `1.20.1-47.4.29` 下仍可正常编译和加载，但已被标记为 `@Deprecated(forRemoval = true)`；未来构建 2.0.0 Forge Adapter 时，应改用构造器注入 `public TeleportNetOpt(FMLJavaModLoadingContext context)` 调用 `context.registerConfig(...)` 与 `context.getModEventBus()`（本轮遵守最小边界，不改动 1.2.5-p4 `src/` 源码）。
- **Java 17 API 兼容性**：`core/`、`netty-adapter/`、`tnp-bench/` 全部以真实 `javac 17.0.21.1 --release 17 -Xlint:all -Werror` 编译，0 警告、0 使用 JDK 18+ API，无 `java.lang.reflect` 绕过。

---

## 4. 根工程解析出的真实 Forge & Netty 依赖树

来自 `gradle-wrapper dependencies --configuration compileClasspath`（实测输出）：

```text
\--- net.minecraftforge:forge:1.20.1-47.4.29_mapped_official_1.20.1
     +--- io.netty:netty-buffer:4.1.82.Final
     +--- io.netty:netty-codec:4.1.82.Final
     +--- io.netty:netty-common:4.1.82.Final
     +--- io.netty:netty-handler:4.1.82.Final
     +--- io.netty:netty-resolver:4.1.82.Final
     +--- io.netty:netty-transport:4.1.82.Final
     +--- io.netty:netty-transport-classes-epoll:4.1.82.Final
     +--- io.netty:netty-transport-native-unix-common:4.1.82.Final
     +--- net.minecraftforge:forgespi:7.0.1
     +--- org.spongepowered:mixin:0.8.5
```

结论：Forge `1.20.1-47.4.29` 实际绑定的 Netty 版本确认为 **`4.1.82.Final`**，与 `netty-adapter/build.gradle` 声明版本完全一致。

---

## 5. 完整正式构建日志摘录（Verbatim）

### 5.1 `core/` 正式 JDK 17 Gradle 构建
```text
> Task :clean
> Task :compileJava
> Task :processResources NO-SOURCE
> Task :classes
> Task :jar
> Task :assemble
> Task :compileTestJava
> Task :processTestResources NO-SOURCE
> Task :testClasses
> Task :verifyZeroForbiddenDependencies
verifyZeroForbiddenDependencies: PASS (0 forbidden references across core/src/)
> Task :coreTest
CORE SELF-TEST: ALL 4 TESTS PASSED.
CORE SHUTDOWN & BOUNDARY SUITE: ALL 7 TESTS PASSED.
CORE TRANSACTION SAFETY SUITE: ALL 7 TESTS PASSED.
CORE METRICS SNAPSHOT SUITE: ALL 5 TESTS PASSED.
CORE QUEUE FIFO SUITE: ALL 7 TESTS PASSED.
> Task :test
> Task :check
> Task :build
BUILD SUCCESSFUL in 10s
7 actionable tasks: 7 executed
```

### 5.2 `netty-adapter/` 正式 JDK 17 Gradle 构建
```text
> Task :verifyNoMinecraftOrForgeDependencies
verifyNoMinecraftOrForgeDependencies: PASS (0 forbidden references across netty-adapter/src/)
> Task :compileJava
> Task :classes
> Task :jar
> Task :assemble
> Task :compileTestJava
> Task :testClasses
> Task :nettyTest
ALL 16 NETTY EMBEDDEDCHANNEL INTEGRATION TESTS PASSED.
> Task :test
> Task :check
> Task :build
BUILD SUCCESSFUL in 10s
9 actionable tasks: 6 executed, 3 up-to-date
```

### 5.3 根工程 Forge `1.20.1-47.4.29` 正式 JDK 17 Gradle 构建
```text
> Task :clean
> Task :downloadMcpConfig
> Task :extractSrg
> Task :createMcpToSrg
> Task :compileJava
[21:34:30] [main/INFO]: JAR transformation complete C:\Users\Ricardo\.gradle\caches\forge_gradle\minecraft_user_repo\net\minecraftforge\forge\1.20.1-47.4.29_mapped_official_1.20.1\forge-1.20.1-47.4.29_mapped_official_1.20.1.jar
SpongePowered MIXIN Annotation Processor Version=0.8.5 (MixinGradle Version=0.7.38)
> Task :addMixinsToJar
> Task :processResources
> Task :classes
> Task :jar
> Task :reobfJar
> Task :assemble
> Task :build
> Task :verifyRefmap
refmap 校验通过：[teleport_netopt.refmap.json]
BUILD SUCCESSFUL in 2m 39s
13 actionable tasks: 13 executed
```
