package com.teleportnetopt.config;

import com.electronwill.nightconfig.core.file.FileConfig;
import com.teleportnetopt.TeleportNetOpt;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 运行时配置快照。
 *
 * <p>为什么不让业务代码直接读 {@link TnpConfig} 里的 {@code ConfigValue}：
 * Forge 的配置值是在 {@code ModConfigEvent} 时绑定的，玩家手改 toml 之后它不会变，
 * {@code /tnp reload} 就没有任何实际效果。这里每次 reload 都重新解析文件，
 * 生成一个不可变快照整体替换 —— 既保证热重载真的生效，也不会出现"改到一半被读到"的半状态。
 */
public final class Settings {

    private static final String FILE_NAME = TeleportNetOpt.MODID + "-common.toml";

    private static volatile Snapshot snapshot = Snapshot.DEFAULTS;

    private Settings() {
    }

    public static Snapshot get() {
        return snapshot;
    }

    public static Path configFile() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /**
     * 重新读取 toml。文件不存在或解析失败时退回默认值，并且只在日志里说一次 ——
     * 配置坏了不能让服务器起不来。
     */
    public static void reload() {
        Path path = configFile();
        if (!Files.exists(path)) {
            snapshot = Snapshot.DEFAULTS;
            return;
        }
        try (FileConfig cfg = FileConfig.of(path)) {
            cfg.load();
            snapshot = new Snapshot(
                    boolOf(cfg, "general.enabled", true),
                    boolOf(cfg, "general.metricsEnabled", true),
                    intOf(cfg, "chunk_budget.chunkBudgetPerTick", 10),
                    intOf(cfg, "chunk_budget.drainTargetTicks", 40),
                    intOf(cfg, "chunk_budget.maxChunkBudgetPerTick", 64),
                    intOf(cfg, "chunk_budget.instantRadiusChunks", 3),
                    intOf(cfg, "chunk_budget.teleportWindowTicks", 40),
                    intOf(cfg, "chunk_budget.maxQueuedChunks", 1024),
                    boolOf(cfg, "chunk_budget.sortByDistance", true),
                    intOf(cfg, "entity_track.entityTrackSuppressTicks", 20),
                    boolOf(cfg, "entity_track.suppressEntitySpawn", false),
                    intOf(cfg, "diagnostics.snapshotBeforeSeconds", 5),
                    intOf(cfg, "diagnostics.snapshotAfterSeconds", 5),
                    boolOf(cfg, "diagnostics.autoSnapshot", true),
                    intOf(cfg, "diagnostics.maxSnapshotBytes", 1_048_576),
                    intOf(cfg, "diagnostics.keepSnapshotFiles", 50),
                    boolOf(cfg, "diagnostics.snapshotAsync", true),
                    intOf(cfg, "diagnostics.snapshotQueueCapacity", 128),
                    dblOf(cfg, "detection.teleportDistanceThreshold", 32.0D),
                    intOf(cfg, "detection.minTeleportIntervalMs", 500),
                    boolOf(cfg, "detection.ackObserve", true),
                    intOf(cfg, "detection.ackObserveRadius", 32),
                    EntityQueueCfg.of(cfg),
                    NetworkCfg.of(cfg));
            noteLegacyKeys(cfg);
        } catch (Exception e) {
            TeleportNetOpt.LOGGER.error("[TNP] 配置读取失败，本次使用默认值：{}", path, e);
            snapshot = Snapshot.DEFAULTS;
        }
    }

    private static boolean boolOf(FileConfig cfg, String key, boolean def) {
        Object o = cfg.get(key);
        return o instanceof Boolean b ? b : def;
    }    private static int intOf(FileConfig cfg, String key, int def) {
        Object o = cfg.get(key);
        return o instanceof Number n ? n.intValue() : def;
    }

    private static double dblOf(FileConfig cfg, String key, double def) {
        Object o = cfg.get(key);
        return o instanceof Number n ? n.doubleValue() : def;
    }

    /** 只提示一次：旧键还留在文件里，但已经不再参与任何判断。 */
    private static final java.util.concurrent.atomic.AtomicBoolean LEGACY_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 1.2.2 起 {@code detection.ackSoftenRadius} 被 {@code detection.ackObserveRadius} 取代。
     *
     * <p>旧键留在文件里不会报错（Forge 只读取自己声明的键），但管理员会以为它还在生效，
     * 所以明确告警一次：**它现在什么都不控制**，尤其不再控制是否观测。
     */
    private static void noteLegacyKeys(FileConfig cfg) {
        if (cfg.get("detection.ackSoftenRadius") == null) {
            return;
        }
        if (LEGACY_WARNED.compareAndSet(false, true)) {
            TeleportNetOpt.LOGGER.warn("[TNP] detection.ackSoftenRadius 已废弃，本模组不再读取它"
                    + "（既不控制观测开关，也不控制诊断半径）。判定半径请改用 detection.ackObserveRadius；"
                    + "是否观测只看 detection.ackObserve。旧键可以安全删除。");
        }
    }

    /** 不可变快照。整体替换，读侧不加锁、不撕裂。 */
    public static final class Snapshot {

        static final Snapshot DEFAULTS = new Snapshot(
                true, true,
                10, 40, 64, 3, 40, 1024, true,
                20, false,
                5, 5, true, 1_048_576, 50, true, 128,
                32.0D, 500, true, 32,
                EntityQueueCfg.DEFAULTS, NetworkCfg.DEFAULTS);
        public final boolean enabled;
        public final boolean metricsEnabled;
        /** 每 tick 的最低放行速率。真实速率见 {@link #budgetFor(int, int)}。 */
        public final int chunkBudgetPerTick;
        /** 把传送后的区块队列排空的目标 tick 数。0 = 关闭自适应，退回固定速率。 */
        public final int drainTargetTicks;
        /** 自适应速率上限，防止队列爆量时把尖峰做回来。 */
        public final int maxChunkBudgetPerTick;
        /** 玩家周围这么大范围内的区块立即发送、不参与排队（单位：区块）。 */
        public final int instantRadiusChunks;
        public final int teleportWindowTicks;
        public final int maxQueuedChunks;
        public final boolean sortByDistance;
        public final int entityTrackSuppressTicks;
        public final boolean suppressEntitySpawn;
        public final int snapshotBeforeSeconds;
        public final int snapshotAfterSeconds;
        public final boolean autoSnapshot;
        public final int maxSnapshotBytes;
        public final int keepSnapshotFiles;
        /** 快照是否交给后台线程写盘。关闭 = 跳过自动落盘（主线程永不写文件）。 */
        public final boolean snapshotAsync;
        /** 异步写队列上限，超出即丢弃并计数，防止磁盘慢时快照在内存里堆积。 */
        public final int snapshotQueueCapacity;
        public final double teleportDistanceThreshold;
        public final int minTeleportIntervalMs;
        /** 是否观测位置确认流程。纯诊断开关，与 {@link #ackObserveRadius} 独立。 */
        public final boolean ackObserve;
        /**
         * 位置确认观测的**距离分档线**（方块）。只影响统计口径，不参与任何行为判断。
         *
         * <p>1.2.2 起它从 {@code ackSoftenRadius} 独立出来。旧字段同时承担了
         * "是否观测"和"判定半径"两个职责，结果是半径填 0 会把观测一起关掉 —— 一个诊断距离
         * 不该有权决定要不要观测。
         *
         * <p>语义：移动包到达时若待确认目标点仍非空，把客户端上报位置与目标点的距离
         * 与该值比较，分档计入 {@code softenedCount}（半径内）/ {@code leftAloneCount}（半径外）。
         * 0 表示**不分档**，只统计 `observedCount` 与 `pendingCount`，两项分档计数保持为 0。
         *
         * <p><b>无论取什么值，本模组都不会写 {@code awaitingPositionFromClient}。</b>
         */
        public final int ackObserveRadius;
        /** 实体队列的强制容量限制。不可关闭，见 {@link EntityQueueCfg}。 */
        public final EntityQueueCfg entityQueue;
        /** 网络栈调优参数，单独一组，避免主构造器再长四个参数。 */
        public final NetworkCfg network;

        Snapshot(boolean enabled, boolean metricsEnabled,
                 int chunkBudgetPerTick, int drainTargetTicks, int maxChunkBudgetPerTick,
                 int instantRadiusChunks,
                 int teleportWindowTicks, int maxQueuedChunks, boolean sortByDistance,
                 int entityTrackSuppressTicks, boolean suppressEntitySpawn,
                 int snapshotBeforeSeconds, int snapshotAfterSeconds, boolean autoSnapshot,
                 int maxSnapshotBytes, int keepSnapshotFiles,
                 boolean snapshotAsync, int snapshotQueueCapacity,
                 double teleportDistanceThreshold, int minTeleportIntervalMs,
                 boolean ackObserve, int ackObserveRadius,
                 EntityQueueCfg entityQueue,
                 NetworkCfg network) {
            this.enabled = enabled;
            this.metricsEnabled = metricsEnabled;
            this.chunkBudgetPerTick = chunkBudgetPerTick;
            this.drainTargetTicks = drainTargetTicks;
            this.maxChunkBudgetPerTick = maxChunkBudgetPerTick;
            this.instantRadiusChunks = instantRadiusChunks;
            this.teleportWindowTicks = teleportWindowTicks;
            this.maxQueuedChunks = maxQueuedChunks;
            this.sortByDistance = sortByDistance;
            this.entityTrackSuppressTicks = entityTrackSuppressTicks;
            this.suppressEntitySpawn = suppressEntitySpawn;
            this.snapshotBeforeSeconds = snapshotBeforeSeconds;
            this.snapshotAfterSeconds = snapshotAfterSeconds;
            this.autoSnapshot = autoSnapshot;
            this.maxSnapshotBytes = maxSnapshotBytes;
            this.keepSnapshotFiles = keepSnapshotFiles;
            this.snapshotAsync = snapshotAsync;
            this.snapshotQueueCapacity = Math.max(8, Math.min(256, snapshotQueueCapacity));
            this.teleportDistanceThreshold = teleportDistanceThreshold;
            this.minTeleportIntervalMs = minTeleportIntervalMs;
            this.ackObserve = ackObserve;
            this.ackObserveRadius = Math.max(0, Math.min(256, ackObserveRadius));
            this.entityQueue = entityQueue;
            this.network = network;
        }

        public int effectiveChunkBudget() {
            return chunkBudgetPerTick <= 0 ? 0 : chunkBudgetPerTick;
        }

        /**
         * 本 tick 实际应该放出多少个区块包。
         *
         * <p>固定速率有个致命缺陷：队列长度随场景浮动（视距 8 约 200 个，跨维度或视距 12
         * 能到 650 个），速率固定时铺完时间就从 2 秒漂到 8 秒。而那段时间客户端没有周围地形，
         * 它按空气做物理预测，服务端按实地判定，于是 `moved wrongly` 不断把玩家拉回原地。
         *
         * <p>所以改成按"剩余队列 / 剩余时间"反推速率：无论队列多长，都在
         * {@link #drainTargetTicks} 内排空。这就是玩家感知的"地形多久到位"，
         * 它恒定，体验才稳定。
         *
         * @param queued      当前队列里还有多少个区块包
         * @param spentTicks  本窗口已经排空了多少 tick
         */
        public int budgetFor(int queued, int spentTicks) {
            if (chunkBudgetPerTick <= 0) {
                return 0;
            }
            if (queued <= 0 || drainTargetTicks <= 0) {
                return chunkBudgetPerTick;
            }
            // 至少留 8 tick：队列在排空途中被新传送追加时，不能退化成一次性倒出去
            int left = Math.max(8, drainTargetTicks - spentTicks);
            int need = (queued + left - 1) / left;
            int budget = Math.max(chunkBudgetPerTick, Math.min(maxChunkBudgetPerTick, need));
            return Math.min(budget, queued);
        }

        public int windowTicks() {
            return Math.max(0, teleportWindowTicks);
        }

        /** 立即发送半径对应的方块距离。 */
        public double instantRadiusBlocks() {
            return Math.max(0, instantRadiusChunks) * 16.0D;
        }
    }

    /**
     * 实体队列的容量限制。
     *
     * <p><b>三个上限都是强制安全限制，没有开关。</b>1.2.3 的实体队列只有"数据包满则直发"，
     * 生成包与移除条目完全不受约束 —— 一次跨维度传送里几十个实体、每个实体一条 Add
     * 加数条 Data，队列可以随实体数量无限增长。达到上限时本模组会**按序整体释放该玩家队列
     * 并在本窗口内降级为直发**（见 DeferredPackets#overflow），既不丢包也不重排。
     *
     * <p>不提供 {@code releaseOnOverflow} 这类开关：能关掉的容量保护等于没有保护，
     * 而管理员误关一次就可能在高峰时把堆吃满。告警是独立开关，只影响日志。
     *
     * <p>{@code maxEstimatedBytes} 是**估算值**：按包类型均值 + 每条固定开销累加，
     * 不含 Netty 堆外缓冲，也不等于 JVM 实际占用。它的用途是发现数量级异常。
     */
    public static final class EntityQueueCfg {

        static final EntityQueueCfg DEFAULTS = new EntityQueueCfg(1024, 8192, 64L * 1024 * 1024, 70, true);

        public final int maxPerPlayer;
        public final int maxGlobal;
        public final long maxBytes;
        /** 占用告警阈值（百分比）。只影响日志。 */
        public final int warnAtPercent;
        /** 是否打印占用告警。关掉不影响上面前三个强制上限。 */
        public final boolean warnEnabled;

        EntityQueueCfg(int maxPerPlayer, int maxGlobal, long maxBytes, int warnAtPercent, boolean warnEnabled) {
            this.maxPerPlayer = Math.max(16, Math.min(8192, maxPerPlayer));
            this.maxGlobal = Math.max(64, Math.min(65_536, maxGlobal));
            this.maxBytes = Math.max(1L << 20, Math.min(512L << 20, maxBytes));
            this.warnAtPercent = Math.max(50, Math.min(95, warnAtPercent));
            this.warnEnabled = warnEnabled;
        }

        static EntityQueueCfg of(FileConfig cfg) {
            return new EntityQueueCfg(
                    intOf(cfg, "entity_queue.maxQueuedPerPlayer", 1024),
                    intOf(cfg, "entity_queue.maxQueuedGlobal", 8192),
                    (long) intOf(cfg, "entity_queue.maxEstimatedBytes", 67_108_864),
                    intOf(cfg, "entity_queue.warnAtPercent", 70),
                    boolOf(cfg, "entity_queue.warnEnabled", true));
        }
    }

    /**
     * 网络栈调优参数。
     *
     * <p>{@code compressionLevel} 用 -1 表示"不改，保持原版 6 级"，而不是 0。
     * 0 在 zlib 里是"完全不压缩但仍走压缩流"，它会把每个包都塞进 deflate 包装里，
     * 体积反而比透传更大 —— 这是一个很容易填错的坑，所以显式留了 -1 这一档。
     */
    public static final class NetworkCfg {

        static final NetworkCfg DEFAULTS = new NetworkCfg(true, 2, 256, true, 16, false);

        public final boolean enabled;
        public final int compressionLevel;
        public final int compressionThreshold;
        public final boolean flushConsolidate;
        public final int flushConsolidateAfter;
        public final boolean forceCompressionOverride;

        NetworkCfg(boolean enabled, int compressionLevel, int compressionThreshold,
                   boolean flushConsolidate, int flushConsolidateAfter,
                   boolean forceCompressionOverride) {
            this.enabled = enabled;
            this.compressionLevel = compressionLevel;
            this.compressionThreshold = compressionThreshold;
            this.flushConsolidate = flushConsolidate;
            this.flushConsolidateAfter = flushConsolidateAfter;
            this.forceCompressionOverride = forceCompressionOverride;
        }

        static NetworkCfg of(FileConfig cfg) {
            return new NetworkCfg(
                    boolOf(cfg, "network.enabled", true),
                    clampLevel(intOf(cfg, "network.compressionLevel", 2)),
                    clampThreshold(intOf(cfg, "network.compressionThreshold", 256)),
                    boolOf(cfg, "network.flushConsolidate", true),
                    Math.max(2, Math.min(256, intOf(cfg, "network.flushConsolidateAfter", 16))),
                    boolOf(cfg, "network.forceCompressionOverride", false));
        }

        /** 允许 -1 和 1~9；0 与超出范围的写法都归一到 -1，宁可不动也不能瞎调。 */
        private static int clampLevel(int v) {
            return v >= 1 && v <= 9 ? v : -1;
        }

        private static int clampThreshold(int v) {
            return Math.max(64, Math.min(65_536, v));
        }
    }
}
