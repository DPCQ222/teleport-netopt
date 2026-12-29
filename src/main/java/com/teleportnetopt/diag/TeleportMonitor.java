package com.teleportnetopt.diag;

import com.teleportnetopt.TeleportNetOpt;
import com.teleportnetopt.compat.CompatCheck;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.opt.DeferredPackets;
import net.minecraft.network.Connection;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 传送检测与窗口调度。
 *
 * <p>没有去 Mixin {@code ServerPlayer#teleportTo}，而是每 tick 比对一次上一 tick 的位置。
 * 原因有两条：
 * <ol>
 *   <li>传送来源太杂 —— {@code /tp}、传送门、末影珍珠、死亡重生、模组直接改坐标、
 *       以及各种"看起来不是传送"的实现，逐个挂钩必然漏；位置突变是它们的共同表征。</li>
 *   <li>不碰原版方法就没有注入失败的风险，Forge 换版本也不会因此炸。</li>
 * </ol>
 * 代价是发现延迟一个 tick（50ms），而窗口本身是 40 tick，可以忽略。
 *
 * <p>防误判靠阈值：32 格的单 tick 位移，鞘翅俯冲和载具加速都达不到。
 */
public final class TeleportMonitor {

    private static final Map<UUID, State> STATES = new HashMap<>();
    private static final Map<UUID, TeleportSession> SESSIONS = new HashMap<>();
    private static final Map<UUID, TeleportSnapshot> LAST = new LinkedHashMap<>();

    /**
     * 发送失败隔离。**不属于任何一次传送窗口**，因此新窗口开始不会解除它。
     *
     * <p>为什么不能复用 {@code TeleportSession#entityDeferralYielded}：那个字段是
     * "正常溢出后本窗口降级为直发"的许可，置位后实体包本来就该交给原版。
     * 发送失败的含义相反 —— 连接已不可信，原包不能再走原版。两者共用一个标志，
     * 就会出现"刚因失败断开连接，后续实体包反而被放行"的漏洞。
     *
     * <p>状态保留到：玩家退出（{@link #onQuit}）、关服（{@link #clearAll}），
     * 或检测到<b>另一个 Connection 实例</b>（重连）。最后一条是自愈保险：
     * 即使退出事件因异常没跑到，新连接也不会继承旧连接的失败标志。
     */
    private static final Map<UUID, Isolation> ISOLATED = new HashMap<>();

    private static final class Isolation {
        /** 进入隔离时的连接实例，用于识别"同一会话"。null 表示当时拿不到，按保守处理。 */
        final Connection connection;

        Isolation(Connection connection) {
            this.connection = connection;
        }
    }

    private static final int MAX_LAST = 128;
    /** 实体队列收尾时每 tick 最多放这么多个，避免二次尖峰。 */
    private static final int ENTITY_FLUSH_PER_TICK = 16;
    /** 预算窗口到期后，最多再节流这么多 tick 用来排空积压（200 tick = 10 秒）。 */
    private static final int MAX_DRAIN_EXTENSION = 200;

    private static final class State {
        boolean initialized;
        double x;
        double y;
        double z;
        ResourceKey<Level> dim;
        long lastTeleportAt;
        /** 传送刚发生后、窗口还没开起来时直发的区块包数（正常应为 0）。 */
        int unthrottledChunks;
    }

    private TeleportMonitor() {
    }

    public static void tick(MinecraftServer server, Settings.Snapshot cfg) {
        long now = System.currentTimeMillis();
        int viewDistance = server.getPlayerList().getViewDistance();

        // 1. 检测位移突变，开新窗口
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            State st = STATES.get(player.getUUID());
            if (st == null) {
                st = new State();
                STATES.put(player.getUUID(), st);
            }
            detect(player, st, cfg, now, viewDistance);

            st.x = player.getX();
            st.y = player.getY();
            st.z = player.getZ();
            st.dim = player.level().dimension();
            st.initialized = true;
        }

        // 2. 推进已有窗口：先干活，再倒计时
        Iterator<Map.Entry<UUID, TeleportSession>> it = SESSIONS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, TeleportSession> entry = it.next();
            TeleportSession session = entry.getValue();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                // 窗口还没走完就下线了，队列留着没意义；失败隔离也随会话结束清除
                DeferredPackets.clear(entry.getKey());
                ISOLATED.remove(entry.getKey());
                it.remove();
                continue;
            }

            // 排空节奏：按"剩余队列 / 剩余时间"算，而不是固定速率。
            // 固定速率下队列一长铺完时间就漂到 8 秒，那 8 秒里玩家周围一直没有地形，
            // 客户端按空气算物理、服务端按实地判定，moved wrongly 会反复把人拉回原地。
            int queued = DeferredPackets.queuedChunks(entry.getKey());
            boolean inWindow = session.budgetTicksLeft > 0;
            if (queued > 0) {
                if (session.firstChunkAt < 0) {
                    session.firstChunkAt = session.drainTicks;
                }
                session.lastChunkAt = session.drainTicks;
            }
            if (queued > 0 && (inWindow || session.drainExtensionTicks < MAX_DRAIN_EXTENSION)) {
                int budget = cfg.budgetFor(queued, session.drainTicks);
                int sent = DeferredPackets.drainChunks(player, budget, cfg.sortByDistance);
                session.queuedChunks += sent;
                if (budget > session.peakDrainPerTick) {
                    session.peakDrainPerTick = budget;
                }
                if (!inWindow) {
                    session.drainExtensionTicks++;
                }
            }
            if (inWindow) {
                session.budgetTicksLeft--;
            }
            // 时间流逝按 tick 计，与本 tick 有没有货无关 —— 否则前几 tick 空转会
            // 让"剩余时间"虚高，速率被算小，最后又排不完。
            session.drainTicks++;

            // 实体抑制必须等区块铺完再开始：实体追踪建立在"客户端已收到区块"之后，
            // 提前开窗只会在空地上倒计时，Add 包全落在窗口外（1.2.2 的实测就是这个现象）。
            session.armSuppressIfReady(DeferredPackets.queuedChunks(entry.getKey()) == 0);

            // 峰值要在本 tick 的排空之前读：入队发生在实体追踪阶段（END 事件之前）
            int queuedEntities = DeferredPackets.queuedEntities(entry.getKey());
            if (queuedEntities > session.entityPeakQueued) {
                session.entityPeakQueued = queuedEntities;
            }

            // 等待期也不能放行实体包，否则它们会在抑制开始前抢先发出去
            if (!session.suppressActive() && !session.suppressWaiting()) {
                int sent = DeferredPackets.drainEntities(player, ENTITY_FLUSH_PER_TICK);
                session.deferredEntities += sent;
            }

            PacketMeter meter = MeterRegistry.find(entry.getKey());
            if (meter != null) {
                int cur = meter.currentTickTotal();
                if (cur > session.peakPerTick) {
                    session.peakPerTick = cur;
                    session.peakKind = meter.currentDominantKind();
                }
                meter.copyCurrentInto(session.sampleScratch);
                for (int k = 0; k < session.sampleScratch.length; k++) {
                    if (session.sampleScratch[k] > session.peakByKind[k]) {
                        session.peakByKind[k] = session.sampleScratch[k];
                    }
                }
            }

            if (!session.suppressWaiting() && session.suppressTicksLeft > 0) {
                session.suppressTicksLeft--;
                if (session.suppressTicksLeft == 0) {
                    // 窗口结束，实体包开始分批放出
                    TeleportNetOpt.LOGGER.debug("[TNP] {} 实体追踪抑制结束，剩余 {} 个待放",
                            session.playerName, DeferredPackets.queuedEntities(entry.getKey()));
                }
            }

            if (session.afterTicksLeft > 0) {
                session.afterTicksLeft--;
                if (session.afterTicksLeft == 0 && meter != null) {
                    // 观测窗刚好走满，在这里定格；后续排空积压不再计入
                    session.freezeAfter(meter.totals());
                }
            }

            boolean queuesEmpty = DeferredPackets.queuedChunks(entry.getKey()) == 0
                    && DeferredPackets.queuedEntities(entry.getKey()) == 0;
            if (session.finished() && queuesEmpty) {
                it.remove();
                finish(player, session, cfg);
            } else if (session.finished() && session.drainExtensionTicks >= MAX_DRAIN_EXTENSION) {
                // 排空超时（连续传送、队列爆量）。再拖下去玩家会缺地形，只能全放。
                TeleportNetOpt.LOGGER.warn("[TNP] {} 的延迟队列排空超时，强制释放剩余 {} 个区块包",
                        session.playerName, DeferredPackets.queuedChunks(entry.getKey()));
                session.queuedChunks += DeferredPackets.flushChunks(player);
                session.deferredEntities += DeferredPackets.flushEntities(player);
                it.remove();
                finish(player, session, cfg);
            }
        }

        if (server.getTickCount() % 200 == 0) {
            pruneStates(server);
            // 每 10 秒对一次账：任何漏扣/多扣都会在这里被拉回真实值，状态页不会长期漂移
            DeferredPackets.reconcile();
        }
    }

    private static void detect(ServerPlayer player, State st, Settings.Snapshot cfg, long now,
                              int viewDistanceChunks) {
        if (!st.initialized) {
            return;
        }
        boolean dimChanged = st.dim != null && !st.dim.equals(player.level().dimension());
        double dx = player.getX() - st.x;
        double dy = player.getY() - st.y;
        double dz = player.getZ() - st.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        double threshold = cfg.teleportDistanceThreshold;

        if (!dimChanged && distSq <= threshold * threshold) {
            return;
        }
        if (now - st.lastTeleportAt < cfg.minTeleportIntervalMs) {
            return;
        }
        st.lastTeleportAt = now;
        begin(player, st, cfg, now, dimChanged, viewDistanceChunks);
    }

    /**
     * 开一个新窗口。
     *
     * <p><b>连续传送是这里唯一需要小心的地方。</b>1.1.2 是直接把旧队列 {@code clear()} 掉，
     * 而那些包在 {@code ChunkMap} 里已经被标记成"已发给该玩家"（{@code seenBy.add} 先于
     * {@code send} 执行，我们在 send 里才取消的）。清掉等于服务端永远不再重发 ——
     * 玩家看到的就是"传送后那块地形刷不出来"。1.2.0 按传送类型分开处理：
     *
     * <ul>
     *   <li><b>跨维度</b>：客户端收到 {@code ClientboundRespawnPacket} 会清空全部区块与实体，
     *       旧包发过去只会变成视距外的幽灵区块。整批丢弃是协议上正确的选择。</li>
     *   <li><b>同维度</b>：不能丢。只裁掉"新视距之外"的部分（那批区块已离开玩家的跟踪范围，
     *       原版会对它们发 Forget，走回来会重新下发），视距内的原样保留。
     *       同时把实体队列立即按原顺序放出，避免旧实体包和新窗口的抑制窗口互相干扰。</li>
     * </ul>
     */
    private static void begin(ServerPlayer player, State st, Settings.Snapshot cfg, long now,
                              boolean dimChanged, int viewDistanceChunks) {
        UUID id = player.getUUID();
        // 上一次传送后如果有包在窗口外直发，说明开窗晚了一步，先报出来
        if (st.unthrottledChunks > 0) {
            TeleportNetOpt.LOGGER.info("[TNP] {} 上一次传送后有 {} 个区块包在窗口外直发（开窗晚了一步）",
                    player.getGameProfile().getName(), st.unthrottledChunks);
            st.unthrottledChunks = 0;
        }
        // 窗口内又跳了一次：先结掉上一次的观测数据，再决定旧队列怎么处理
        TeleportSession prev = SESSIONS.remove(id);
        if (prev != null) {
            if (dimChanged) {
                int droppedChunks = DeferredPackets.dropChunks(id);
                int droppedEntities = DeferredPackets.dropEntities(id);
                prev.droppedChunks = droppedChunks;
                prev.droppedEntities = droppedEntities;
                TeleportNetOpt.LOGGER.info("[TNP] {} 跨维度连续传送，丢弃旧维度的 {} 个区块包、{} 个实体包",
                        prev.playerName, droppedChunks, droppedEntities);
            } else {
                double keep = Math.max(2, viewDistanceChunks + 2) * 16.0D;
                int pruned = DeferredPackets.pruneFarChunks(player, keep);
                int flushed = DeferredPackets.flushEntities(player);
                prev.droppedChunks = pruned;
                prev.droppedEntities = 0;
                if (pruned > 0 || flushed > 0) {
                    TeleportNetOpt.LOGGER.debug("[TNP] {} 同维度连续传送，裁掉 {} 个超出视距的旧区块包，"
                                    + "放出 {} 个旧实体包，保留 {} 个视距内区块继续排队",
                            prev.playerName, pruned, flushed, DeferredPackets.queuedChunks(id));
                }
            }
            finish(player, prev, cfg);
        }

        PacketMeter meter = MeterRegistry.of(player);
        long[] before = meter.recent(Math.max(1, cfg.snapshotBeforeSeconds * 20));

        String fromDim = st.dim == null ? "unknown" : st.dim.location().toString();
        TeleportSession session = new TeleportSession(
                id, player.getGameProfile().getName(), now,
                fromDim, player.level().dimension().location().toString(),
                st.x, st.y, st.z,
                player.getX(), player.getY(), player.getZ(),
                before, meter.totals(), cfg);
        session.heldRemovalsAtStart = DeferredPackets.heldRemovals();
        session.deliveredRemovalsAtStart = DeferredPackets.deliveredRemovals();
        session.cancelledSpawnsAtStart = DeferredPackets.cancelledSpawns();
        SESSIONS.put(id, session);
    }

    private static void finish(ServerPlayer player, TeleportSession session, Settings.Snapshot cfg) {
        long[] after;
        if (session.frozenAfter != null) {
            after = session.frozenAfter;
        } else {
            PacketMeter meter = MeterRegistry.find(session.playerId);
            after = meter == null ? new long[PacketKind.count()] : session.afterFrom(meter.totals());
        }

        TeleportSnapshot snapshot = new TeleportSnapshot(
                session.playerName, session.playerId, session.startedAt,
                session.fromDim, session.toDim,
                session.fromX, session.fromY, session.fromZ,
                session.toX, session.toY, session.toZ,
                cfg.snapshotBeforeSeconds, cfg.snapshotAfterSeconds,
                session.before, after,
                session.peakPerTick, session.peakKind, session.peakByKind.clone(),
                session.queuedChunks, session.deferredEntities,
                session.droppedChunks, session.droppedEntities,
                Math.max(session.peakDrainPerTick, cfg.effectiveChunkBudget()),
                CompatCheck.chunkControlYielded());

        LAST.put(session.playerId, snapshot);
        if (LAST.size() > MAX_LAST) {
            Iterator<UUID> oldest = LAST.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }

        int drainSpan = session.firstChunkAt < 0 ? 0
                : session.lastChunkAt - session.firstChunkAt + 1;
        TeleportNetOpt.LOGGER.info("[TNP] 传送窗口结束：{} {} -> {}，队列区块 {}（清理 {}），峰值 {} 包/tick"
                        + "（其中区块 {}/tick，直通 {}，溢出 {}），地形到位 {} tick（{} 秒），"
                        + "延迟实体 {}（丢弃 {}），实体判定 {}（其中生成 {}）→拦截 {}（窗口已关 {}，队列放过 {}），"
                        + "移除包 扣留{}/发送{}，生成取消{}，队列余{}，实体峰值{}，溢出降级{}，"
                        + "断连丢弃{}，发送失败断开{}，隔离取消{}，关闭取消{}，断连取消{}",
                session.playerName, session.fromDim, session.toDim,
                session.queuedChunks, session.droppedChunks,
                session.peakPerTick, session.peakDrainPerTick,
                session.instantChunks, session.overflowChunks, drainSpan,
                String.format(java.util.Locale.ROOT, "%.1f", drainSpan / 20.0),
                session.deferredEntities, session.droppedEntities,
                session.entityPacketsSeen, session.entitySpawnSeen, session.entityPacketsBlocked,
                session.entitySuppressClosed, session.entityQueueRejected,
                DeferredPackets.heldRemovals() - session.heldRemovalsAtStart,
                DeferredPackets.deliveredRemovals() - session.deliveredRemovalsAtStart,
                DeferredPackets.cancelledSpawns() - session.cancelledSpawnsAtStart,
                DeferredPackets.pendingEntityLifecycle(),
                session.entityPeakQueued, session.entityQueueYielded, session.entityQueueClosed,
                session.entitySendFailed,
                session.entityIsolationBlocked, session.entityClosedBlocked,
                session.entityDisconnectBlocked);

        if (cfg.autoSnapshot) {
            // 1.2.0：落盘改为后台线程。快照只有几 KB，但在多人同时传送时，主线程上
            // 连续的 createDirectories + writeString + 目录扫描会串成 3~10ms 的卡顿。
            SnapshotStore.writeAsync(snapshot, cfg);
        }
    }

    private static void pruneStates(MinecraftServer server) {
        Iterator<UUID> it = STATES.keySet().iterator();
        while (it.hasNext()) {
            UUID id = it.next();
            if (server.getPlayerList().getPlayer(id) == null && !SESSIONS.containsKey(id)) {
                it.remove();
            }
        }
        Iterator<UUID> last = LAST.keySet().iterator();
        while (LAST.size() > MAX_LAST && last.hasNext()) {
            last.next();
            last.remove();
        }
    }

    /**
     * 发给热路径用的"立即开窗"。
     *
     * <p>为什么需要它：传送发生在 tick 中间，{@code ChunkMap} 会在传送的**同一个 tick** 里
     * 把目标位置的区块包直接推下去，而我们正常的检测跑在 tick 末尾 —— 等到那时候，
     * 201 个区块包早就发完了，预算一个都没拦住。
     *
     * <p>实测就是这么暴露的：开着 budget=4，区块峰值仍然是 205 个/tick。
     * 所以发包口在遇到区块包时先问一句"这人是不是刚传送"，是就当场开窗。
     * tick 末尾的检测仍是主路径，这里只是抢那半秒。
     */
    public static TeleportSession ensureSessionForBurst(ServerPlayer player, Settings.Snapshot cfg) {
        UUID id = player.getUUID();
        State st = STATES.get(id);
        if (st == null || !st.initialized) {
            // 还没有基线位置就无从判断"是不是刚传送"，沿用已有窗口（通常是 null）
            return SESSIONS.get(id);
        }

        boolean dimChanged = st.dim != null && !st.dim.equals(player.level().dimension());
        double dx = player.getX() - st.x;
        double dy = player.getY() - st.y;
        double dz = player.getZ() - st.z;
        double threshold = cfg.teleportDistanceThreshold;
        boolean jumped = dimChanged || dx * dx + dy * dy + dz * dz > threshold * threshold;
        if (!jumped) {
            return SESSIONS.get(id);
        }

        long now = System.currentTimeMillis();
        if (now - st.lastTeleportAt < cfg.minTeleportIntervalMs) {
            // 同一 tick 里的后续区块包：本次传送的窗口已经开过了
            return SESSIONS.get(id);
        }
        st.lastTeleportAt = now;
        int viewDistance = player.server.getPlayerList().getViewDistance();
        TeleportNetOpt.LOGGER.debug("[TNP] 发包口检测到位移突变，立即开窗：{} （{} 格，维度变化 {}）",
                player.getGameProfile().getName(), String.format(java.util.Locale.ROOT, "%.1f", Math.sqrt(dx * dx + dy * dy + dz * dz)), dimChanged);
        begin(player, st, cfg, now, dimChanged, viewDistance);
        return SESSIONS.get(id);
    }

    public static TeleportSession session(UUID id) {
        return SESSIONS.get(id);
    }

    /**
     * 实体队列达到强制上限后，标记该玩家"本窗口降级为直发"。
     *
     * <p>由 {@link DeferredPackets} 在按序整体释放之后调用。取不到会话也没关系：
     * 没有窗口时本来就不会走实体延迟分支。
     */
    public static void markEntityDeferralYielded(UUID id) {
        TeleportSession session = SESSIONS.get(id);
        if (session != null) {
            session.entityDeferralYielded = true;
            session.entityQueueYielded++;
        }
    }

    /**
     * 进入发送失败隔离：该玩家当前连接上的实体生命周期包一律取消，直到会话结束/重连。
     *
     * <p>只维护隔离状态，不动窗口统计。区块失败也走这里 —— 连接层已经不可信，
     * 实体流没有理由继续尝试。
     */
    public static void markEntityIsolation(ServerPlayer player) {
        if (player == null) {
            return;
        }
        Connection conn = null;
        try {
            conn = player.connection.connection;
        } catch (RuntimeException ignored) {
            // 已断开的玩家可能拿不到连接，null 表示保守隔离到退出
        }
        ISOLATED.put(player.getUUID(), new Isolation(conn));
    }

    /**
     * 实体包提交失败：进入隔离 + 本窗口计一次失败。
     *
     * <p>只置隔离标志，<b>不</b>置 {@code entityDeferralYielded}、<b>不</b>计"溢出降级"。
     */
    public static void noteEntitySendFailed(ServerPlayer player) {
        if (player == null) {
            return;
        }
        markEntityIsolation(player);
        TeleportSession session = SESSIONS.get(player.getUUID());
        if (session != null) {
            session.entitySendFailed++;
        }
        String name = "?";
        try {
            name = player.getGameProfile().getName();
        } catch (RuntimeException ignored) {
            // 已断开的玩家可能拿不到 profile
        }
        TeleportNetOpt.LOGGER.warn("[TNP] 实体发送失败，进入隔离：{} —— 本会话后续实体生命周期包全部取消，"
                + "直到退出或重连", name);
    }

    /**
     * 该玩家是否处于发送失败隔离。
     *
     * <p>若当前连接与隔离时记录的不是同一个实例，说明玩家已重连：清掉旧状态并返回
     * false。这样重连后的新会话拿到的永远是干净状态，不会继承旧连接的失败标志。
     */
    public static boolean entityIsolationActive(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        UUID id = player.getUUID();
        Isolation iso = ISOLATED.get(id);
        if (iso == null) {
            return false;
        }
        Connection current = null;
        try {
            current = player.connection.connection;
        } catch (RuntimeException ignored) {
            // 连接对象取不到：保持隔离（宁可少发，不可把坏连接当好的）
        }
        if (iso.connection != null && current != iso.connection) {
            ISOLATED.remove(id);
            return false;
        }
        return true;
    }

    /** 当前处于发送失败隔离的玩家数（状态页用）。 */
    public static int isolationCount() {
        return ISOLATED.size();
    }

    /** 明确重置某玩家的隔离状态。仅供退出/测试命令使用。 */
    public static void clearEntityIsolation(UUID id) {
        ISOLATED.remove(id);
    }

    /**
     * 记录"区块包在窗口外直发"。
     *
     * <p>正常情况下这条路径不该出现 —— 传送那一 tick 的第一个区块包就会开窗。
     * 如果这个数在传送后变大，说明开窗晚了一步（例如原版先推区块、后更新坐标），
     * 那批包完全没受预算约束，是排查"优化没生效"的第一手证据。
     * 只在传送后 2 秒内计数，避免把平时正常加载的区块算进来。
     */
    public static void noteUnthrottledChunk(UUID id) {
        State st = STATES.get(id);
        if (st == null || st.lastTeleportAt == 0L) {
            return;
        }
        if (System.currentTimeMillis() - st.lastTeleportAt > 2000L) {
            return;
        }
        st.unthrottledChunks++;
    }

    /** 传送后 2 秒内窗口外直发的区块包数（全服）。供 /tnp status 显示。 */
    public static int unthrottledChunks(UUID id) {
        State st = STATES.get(id);
        return st == null ? 0 : st.unthrottledChunks;
    }

    public static boolean hasSession(UUID id) {
        return SESSIONS.containsKey(id);
    }

    public static TeleportSnapshot lastSnapshot(UUID id) {
        return LAST.get(id);
    }

    /** 按名字找最近一次快照。离线玩家也能查，管理员不必等他上线。 */
    public static TeleportSnapshot findByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        for (TeleportSnapshot snapshot : LAST.values()) {
            if (snapshot.playerName.equalsIgnoreCase(name)) {
                return snapshot;
            }
        }
        return null;
    }

    public static int activeSessions() {
        return SESSIONS.size();
    }

    /** 玩家退出时清干净，别让离线玩家的队列挂着。 */
    public static void onQuit(UUID id) {
        SESSIONS.remove(id);
        STATES.remove(id);
        ISOLATED.remove(id);
        DeferredPackets.clear(id);
    }

    /** 关服时整体清空。静态状态不清会跨存档残留。 */
    public static void clearAll() {
        // 1.1.2 这里遍历的是 LAST（已完成快照的玩家），正在排队的队列根本没被清 ——
        // 单人切存档时上一局的区块包会跟着进新世界。现在只按队列本身清。
        DeferredPackets.clearAll();
        SESSIONS.clear();
        STATES.clear();
        LAST.clear();
        ISOLATED.clear();
    }

    /** 供 /tnp status 显示：当前在窗口内的玩家名。 */
    public static java.util.List<String> activePlayerNames() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (TeleportSession s : SESSIONS.values()) {
            out.add(s.playerName);
        }
        return out;
    }
}
