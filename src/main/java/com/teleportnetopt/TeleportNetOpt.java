package com.teleportnetopt;

import com.mojang.logging.LogUtils;
import com.teleportnetopt.command.TnpCommand;
import com.teleportnetopt.compat.CompatCheck;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.config.TnpConfig;
import com.teleportnetopt.diag.MeterRegistry;
import com.teleportnetopt.diag.TeleportMonitor;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;

/**
 * Teleport NetOpt —— 服务端优先的传送网络优化与诊断。
 *
 * <p>客户端零安装：所有逻辑都在服务端，不下发任何自定义包，也不改协议。
 * 未安装本模组的客户端连上来就是普通客户端，它甚至不知道这个模组存在。
 */
@Mod(TeleportNetOpt.MODID)
public class TeleportNetOpt {

    public static final String MODID = "teleport_netopt";
    public static final Logger LOGGER = LogUtils.getLogger();

    public TeleportNetOpt() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, TnpConfig.SPEC);

        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onPlayerLoggedOut);
        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onPlayerLoggedIn);
        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onConfigReload);
        MinecraftForge.EVENT_BUS.addListener(TnpEvents::onLevelUnload);

        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::commonSetup);
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            Settings.reload();
            CompatCheck.run();
            Settings.Snapshot cfg = Settings.get();
            LOGGER.info("[TNP] 已加载：区块排空目标 {} tick（{} 秒），速率 {}/tick 起、上限 {}/tick，直通 {} 圈，实体抑制 {} tick",
                    cfg.drainTargetTicks,
                    String.format(java.util.Locale.ROOT, "%.1f", cfg.drainTargetTicks / 20.0),
                    cfg.effectiveChunkBudget(), cfg.maxChunkBudgetPerTick,
                    cfg.instantRadiusChunks, cfg.entityTrackSuppressTicks);
            LOGGER.info("[TNP] 诊断：快照 {}s/{}s，目录 {}，异步写 {}（队列上限 {}，主线程不写盘）",
                    cfg.snapshotBeforeSeconds, cfg.snapshotAfterSeconds, "logs/" + MODID,
                    cfg.snapshotAsync ? "开启" : "关闭（跳过落盘）", cfg.snapshotQueueCapacity);
            if (cfg.suppressEntitySpawn && cfg.entityTrackSuppressTicks > 0) {
                LOGGER.warn("[TNP] 实体生命周期延迟已开启（非默认）：窗口 {} tick 内 add/data/attribute/remove "
                        + "会按原顺序排队。若出现实体状态异常，把 suppressEntitySpawn 改为 false。",
                        cfg.entityTrackSuppressTicks);
            } else {
                LOGGER.info("[TNP] 实体生命周期延迟：关闭（默认，待实测证明收益后再开启）");
            }
            if (cfg.ackObserve && com.teleportnetopt.opt.TeleportAck.available()) {
                LOGGER.info("[TNP] 位置确认观测：开启（{}，只记录不干预，原版移动校验不变）",
                        cfg.ackObserveRadius > 0
                                ? "距离分档线 " + cfg.ackObserveRadius + " 格"
                                : "不分档（只统计观测数/待确认数）");
                LOGGER.info("[TNP] 位置确认字段身份：{}", com.teleportnetopt.opt.TeleportAck.identity());
            } else {
                LOGGER.info("[TNP] 位置确认观测：关闭（ackObserve={}，字段={}）",
                        cfg.ackObserve, com.teleportnetopt.opt.TeleportAck.identity());
            }
            LOGGER.info("[TNP] 实体队列上限（强制，无开关）：{} 条/玩家、{} 条/全服、{} KB 估算；"
                            + "占用告警 {}（{}%），达到上限时按序整体释放并降级为直发",
                    cfg.entityQueue.maxPerPlayer, cfg.entityQueue.maxGlobal,
                    cfg.entityQueue.maxBytes / 1024,
                    cfg.entityQueue.warnEnabled ? "开启" : "关闭", cfg.entityQueue.warnAtPercent);
            if (com.teleportnetopt.opt.FaultInject.active()) {
                LOGGER.warn("[TNP][FAULT] 故障注入已启用：{} —— 仅测试用，生产环境不应出现这行",
                        com.teleportnetopt.opt.FaultInject.describe());
            }
            warnStaleConfig(cfg);
            com.teleportnetopt.net.NetTuning.logSummary();
        });
    }

    /**
     * 旧配置文件的残留值检查。
     *
     * <p>Forge 不会覆盖已存在的配置文件，所以从 1.0.x 升上来的服会带着当年的
     * {@code maxQueuedChunks = 384} 和 {@code chunkBudgetPerTick = 4} 继续跑。
     * 前者会让跨维度传送的队列溢出（650 个里 266 个绕过限速直接推），
     * 后者虽然被自适应兜住了，但仍值得让管理员知道自己在用旧值。
     */
    private static void warnStaleConfig(Settings.Snapshot cfg) {
        if (cfg.maxQueuedChunks < 512) {
            LOGGER.warn("[TNP] maxQueuedChunks = {} 偏小（旧版默认 384）。"
                            + "跨维度传送队列会到 600~700，超出的包会绕过限速直接推下去，尖峰就回来了。"
                            + "建议在 config/teleport_netopt-common.toml 里改成 1024。", cfg.maxQueuedChunks);
        }
        if (cfg.drainTargetTicks == 0) {
            LOGGER.warn("[TNP] drainTargetTicks = 0，已退回固定速率模式。"
                    + "队列长时铺完时间会漂到好几秒，玩家会在这期间反复被 moved wrongly 拉回原地。");
        }
        if (cfg.windowTicks() < 10 && cfg.drainTargetTicks > 0) {
            LOGGER.warn("[TNP] teleportWindowTicks = {} 太小，拦截窗口结束后新到的区块包不再排队。"
                    + "建议不小于 20。", cfg.windowTicks());
        }
        // 1.2.0 把实体延迟的默认值改成 false，但 Forge 不会覆盖已存在的配置文件，
        // 从 1.1.x 升上来的服会保留 suppressEntitySpawn = true。那是尚未经过实测验证的
        // 功能，不能让它在用户不知情的情况下继续生效。
        if (cfg.suppressEntitySpawn && cfg.entityTrackSuppressTicks > 0) {
            LOGGER.warn("[TNP] suppressEntitySpawn = true 是 1.1.x 的旧默认值。1.2.0 已把默认改为 false，"
                    + "因为在实测中它几乎拦不到包，却承担实体状态不同步的风险。"
                    + "如无特别需要，请在 config/teleport_netopt-common.toml 里改成 false。");
        }
    }

    /** 事件集中放这里，避免主类被十几个 @SubscribeEvent 撑满。 */
    public static final class TnpEvents {

        private TnpEvents() {
        }

        @SubscribeEvent
        public static void onRegisterCommands(RegisterCommandsEvent event) {
            TnpCommand.register(event.getDispatcher());
        }

        @SubscribeEvent
        public static void onServerTick(TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            Settings.Snapshot cfg = Settings.get();
            if (!cfg.enabled) {
                return;
            }
            MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
            if (server == null) {
                return;
            }

            // 顺序有讲究：先做窗口内的调度（含采样峰值），再压表。
            // 反过来的话 peak 读到的永远是上一 tick 的残留值。
            TeleportMonitor.tick(server, cfg);
            MeterRegistry.advanceAll();

            if (server.getTickCount() % 600 == 0) {
                MeterRegistry.prune(server);
            }
        }

        /**
         * 玩家真正进入世界之后，才在它的连接上装 flush 合并。
         *
         * <p>不能更早。登录阶段原版用 flush 完成回调来触发压缩协商
         * （{@code send(LoginCompressionPacket, thenRun(setupCompression))}），
         * 那时候延迟 flush 会让登录成功包抢在压缩处理器挂载之前写出，
         * 客户端会把明文当 zlib 流解，直接断线。放到这里，登录链路已经走完，
         * 剩下的发包没有回调依赖，合并才是安全的。
         */
        @SubscribeEvent
        public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
            if (!(event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)) {
                return;
            }
            try {
                com.teleportnetopt.net.NetTuning.installFlushHandler(
                        player.connection.connection.channel().pipeline());
            } catch (Throwable t) {
                LOGGER.debug("[TNP] flush 合并安装失败，该玩家连接保持原版行为：{}", t.toString());
            }
        }

        @SubscribeEvent
        public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.getEntity() instanceof net.minecraft.server.level.ServerPlayer player) {
                TeleportMonitor.onQuit(player.getUUID());
                MeterRegistry.forget(player.getUUID());
            }
        }

        @SubscribeEvent
        public static void onConfigReload(ModConfigEvent.Reloading event) {
            if (MODID.equals(event.getConfig().getModId())) {
                Settings.reload();
                LOGGER.info("[TNP] 配置已重新加载");
            }
        }

        @SubscribeEvent
        public static void onLevelUnload(net.minecraftforge.event.server.ServerStoppedEvent event) {
            // 关服时把内存里的跟踪表清掉。状态都是静态的，不清会跟着 JDK 进程活到下一次启动
            // （单人存档切世界时尤其明显）。
            for (net.minecraft.server.level.ServerPlayer player : event.getServer().getPlayerList().getPlayers()) {
                TeleportMonitor.onQuit(player.getUUID());
            }
            TeleportMonitor.clearAll();
            MeterRegistry.clearAll();
            // 关服前把后台线程里挂着的快照写完，最多等 2 秒；daemon 线程也不会拖住 JVM
            com.teleportnetopt.diag.SnapshotStore.shutdown();
        }
    }
}
