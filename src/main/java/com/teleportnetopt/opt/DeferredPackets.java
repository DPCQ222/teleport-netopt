package com.teleportnetopt.opt;

import com.teleportnetopt.TeleportNetOpt;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.diag.MeterRegistry;
import com.teleportnetopt.diag.PacketKind;
import com.teleportnetopt.diag.TeleportMonitor;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAddExperienceOrbPacket;
import net.minecraft.network.protocol.game.ClientboundAddPlayerPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 传送窗口内的延迟队列。两条车道共用一套结构，但释放节奏不同：
 * 区块受每 tick 预算约束，实体生命周期包押后到窗口结束再分批放。
 *
 * <p>释放时直接走 {@code player.connection.connection.send(...)}，绕过
 * {@code ServerGamePacketListenerImpl#send} —— 否则会被自己的拦截器再拦一次，
 * 队列永远排不空。绕过的代价是统计漏掉这些包，所以释放前手动补记一次。
 *
 * <h2>1.2.4 的四条硬约束</h2>
 *
 * <p><b>1. 线程。</b>所有队列（{@code HashMap}/{@code ArrayList}/{@code HashSet}）只允许服务端主线程
 * 访问。判定不靠缓存线程对象，而是每次都问当前 {@link MinecraftServer#isSameThread()}：
 * 服务端未就绪时 {@code getCurrentServer() == null}，直接按"非主线程"处理。非主线程调用一律
 * 不触碰任何集合，只做计数后让原版直发。不加 {@code synchronized} —— 加锁会让 600 包/tick 的
 * 排空路径和注入热路径互相争锁，而"非主线程不参与"本身就能保证一致性。
 *
 * <p><b>2. 容量。</b>单玩家、全服、估算内存三条上限是强制限制，没有开关。达到上限时
 * 不丢任何 Add/Data/Remove，而是 {@link #releaseAll} 把该玩家队列按 FIFO 整体放出，
 * 再让本窗口降级为直发（{@code TeleportSession#entityDeferralYielded}）。降级后队列必然为空，
 * 直发即原版行为，顺序天然正确。
 *
 * <p><b>3. 发送状态。</b>1.2.3 的 {@code send()} 是 void，异常只打 DEBUG，调用方仍以为发成功。
 * 更糟的是原版 {@code Connection.send} 在未连接时<b>不报错</b>，而是把包塞进内部 queue 永不发出。
 * 现在先显式 {@code isConnected()}，返回四态：{@code SEND_OK / SEND_CLOSED / SEND_FAILED /
 * SEND_SKIPPED}。只有 {@code SEND_OK} 才更新"已投递"集合。异步写失败（Netty future）单独计数，
 * <b>不</b>回滚已投递记录，也不表述为"客户端已收到"。
 *
 * <p><b>4. 顺序。</b>移除条目攒批发送，但遇到生成条目时必须先把批刷出去 ——
 * 否则同一批里 {@code Remove(A) -> Spawn(A)} 会变成先 Spawn 后 Remove，刚生成的实体被抹掉。
 */
public final class DeferredPackets {

    // ------------------------------------------------------------------ 结果码

    /** 区块入队结果。 */
    public static final int ENQ_QUEUED = 0;
    /** 落在直通半径内，按设计立即发送。 */
    public static final int ENQ_INSTANT = 1;
    /** 队列已满，只能立即发送（真正的"漏过"）。 */
    public static final int ENQ_OVERFLOW = 2;

    /** 实体包已入队，调用方应取消原包。 */
    public static final int ENT_QUEUED = 0;
    /** 不该延迟（无待发生成包的移动/数据、不可安全展开的 Bundle），原包直发。 */
    public static final int ENT_PASS = 1;
    /** 队列达到强制上限：已按序整体释放并降级，原包直发。 */
    public static final int ENT_YIELDED = 2;
    /** 连接已关闭：队列已清空，原包交给原版（不会再真正发出）。 */
    public static final int ENT_CLOSED = 3;
    /**
     * 释放途中提交失败：队列已按失败规则清理、连接已被主动断开。
     *
     * <p>与 {@link #ENT_CLOSED} 的区别：那是"对端先断了"，这是"我们发不出去"。
     * 调用方必须<b>取消原包</b> —— 连接已判定为坏，让原版再发一次只会在 tick 线程里
     * 抛出同样的异常。
     */
    public static final int ENT_FAILED = 4;

    /** 本地提交成功（不代表客户端收到）。 */
    public static final int SEND_OK = 0;
    /** 连接已关闭，包未提交。 */
    public static final int SEND_CLOSED = 1;
    /** 提交时抛异常。 */
    public static final int SEND_FAILED = 2;
    /** 业务性跳过（实体已死 / 超视距），与发送结果无关。 */
    public static final int SEND_SKIPPED = 3;

    /** 释放结果：没有队列。 */
    public static final int REL_EMPTY = 0;
    /** 队列已按 FIFO 处理完（逐条结果见计数，<b>不代表全部提交成功</b>）。 */
    public static final int REL_DONE = 1;
    /** 中途连接关闭，剩余条目已按统一规则丢弃并计数。 */
    public static final int REL_CLOSED = 2;
    /**
     * 中途出现提交失败：剩余条目已按失败规则清理，连接已被主动断开。
     *
     * <p>与 {@link #REL_DONE} 严格互斥。只要本次释放出现过一次 {@code SEND_FAILED}，
     * 就不可能返回 {@code REL_DONE} —— 这正是 1.2.4 把失败当成功放行当前包的漏洞。
     */
    public static final int REL_FAILED = 3;

    // ------------------------------------------------------------------ 状态

    private static final Map<UUID, List<Entry>> CHUNKS = new HashMap<>();
    private static final Map<UUID, Lane> ENTITIES = new HashMap<>();
    /**
     * 本次窗口内已经真正提交到 channel 的实体 id。
     *
     * <p>只回答一个问题：这条移除事件对应的实体，客户端见没见过？
     * 只有 {@code SEND_OK} 才写入；窗口结束 / 跨维度 / 下线时清空。
     */
    private static final Map<UUID, Set<Integer>> DELIVERED = new HashMap<>();

    /** 条目类型。 */
    private static final int T_SPAWN = 0;
    private static final int T_DATA = 1;
    private static final int T_REMOVE = 2;

    /** Bundle 最大展开深度，与 {@link PacketKind#MAX_BUNDLE_DEPTH} 共用同一个值。 */
    private static final int MAX_BUNDLE_DEPTH = PacketKind.MAX_BUNDLE_DEPTH;
    /** 单个 Bundle 的估算上限，防止异常数据把字节计数撑爆。 */
    private static final int MAX_BUNDLE_BYTES = 65_536;
    /** 每条 Entry 的固定开销估算（对象头 + 引用 + 三 double + 五 int）。 */
    private static final int ENTRY_OVERHEAD = 48;

    /** 故障注入类别。0 表示不注入，仅测试用。 */
    private static final int FAULT_NONE = 0;
    private static final int FAULT_SPAWN = 1;
    private static final int FAULT_FIXUP = 2;
    private static final int FAULT_REMOVE = 3;
    private static final int FAULT_DATA = 4;
    private static final int FAULT_CHUNK = 5;

    /** 实体队列条目（全服）。与各 Lane 的 list.size() 之和成对维护。 */
    private static int totalEntries;
    /** 实体队列估算字节（全服）。是估算值，不是 JVM 实际占用。 */
    private static long totalBytes;
    private static int peakEntries;
    private static int peakPerPlayer;

    private static long overflowEvents;
    private static long overflowReleased;
    /** 溢出释放中真正 SEND_OK 的条数。与 {@link #overflowReleased} 分开，避免把"出队"说成"发出"。 */
    private static long overflowCommitted;
    private static long yieldEvents;
    private static long sendFailures;
    private static long closedDrops;
    private static long chunkClosedDrops;
    /** 区块包提交失败次数（一次排空最多计一次，不重试）。 */
    private static long chunkSendFailures;
    /** 区块失败时统一清理掉的剩余包数（含失败那一条）。 */
    private static long chunkFailedDrops;
    /** 区块失败导致主动断开连接的次数。 */
    private static long chunkPoisonWindows;
    /** 因发送失败隔离被 Mixin 取消的实体包数。只由 Mixin 调用自增。 */
    private static long isolationCancelled;
    /** 因 ENT_CLOSED 取消的原包数。只由 Mixin 调用自增。 */
    private static long closedCancelled;
    /**
     * 因普通断连（hasDisconnected / 通道已关）取消的实体包数。只由 Mixin 调用自增。
     *
     * <p>与 {@link #closedCancelled} 分开：那个是"队列发现连接已关"，
     * 这个是"Mixin 在发包出口就发现连接不可用"。两者都不属于发送失败。
     */
    private static long disconnectCancelled;
    /** 因 ENT_FAILED（提交失败）取消的原包数。只由 Mixin 调用自增。 */
    private static long failedCancelled;
    private static long removeSendFailed;
    private static long removeSendClosed;
    /** 移除批次（整包）提交失败次数。与按 id 计的 {@link #removeSendFailed} 不同维度。 */
    private static long removeBatchFailures;
    /** 生成包本体本地提交成功数。位置校正成败不影响它。 */
    private static long spawnCommitted;
    /** 位置校正提交失败数（生成包本身已提交，客户端只是位置略旧）。 */
    private static long spawnFixupFailed;
    /** 释放途中 SEND_OK 的条目数（不含移除批次内的 id）。 */
    private static long committedEntries;
    /** 释放途中业务跳过的条目数（实体已死 / 无投递记录的 Data/Remove）。 */
    private static long skippedEntries;
    /** 释放途中提交失败的条目数。 */
    private static long failedEntries;
    /** 因提交失败而统一清理掉的剩余条目数。 */
    private static long failedDrops;
    /** 因提交失败进入保守处理（清队 + 断开连接）的次数。 */
    private static long poisonWindows;
    private static long lastWarnAt;
    /** 溢出告警独立限流：和占用告警共用时间戳会让真正的溢出被 50% 提醒吞掉。 */
    private static long lastOverflowWarnAt;

    /** 最近一次 drain 的结果码。仅主线程读写。 */
    private static int lastDrainCode = REL_EMPTY;
    /** 最近一次 drain 实际提交成功的条数（不含移除批次内的 id）。仅主线程读写。 */
    private static int lastDrainSent;

    /**
     * 上一次 {@link #sendEntityEntry} 的补充状态。
     *
     * <p>为什么用静态字段而不是返回对象：这是每个实体包都会走的热路径，
     * 不想为了一次状态回传每条包新建一个对象。两个字段都只在主线程读写。
     */
    private static boolean lastSpawnCommitted;
    /** 上一次位置校正的结果：{@code SEND_OK} 表示不需要或成功。 */
    private static int lastFixupCode = SEND_OK;

    /**
     * 非主线程进入注入点的次数。可能是任意线程调用，所以必须是原子类型 ——
     * 这是本类唯一允许跨线程写的计数。
     */
    private static final AtomicLong OFF_THREAD_SENDS = new AtomicLong();
    /**
     * 非主线程、连接已不可用时被取消的实体生命周期包。
     *
     * <p>同样允许任意线程自增，所以用原子类型 —— 这是本类第二个允许跨线程写的计数。
     * 它<b>不</b>计入 {@code sendFailures}：对端已经走了，我们连发送都没尝试，
     * 这既不是发送失败，也不是 TNP 的失败隔离。
     */
    private static final AtomicLong OFF_THREAD_CLOSED_CANCELS = new AtomicLong();
    private static final AtomicLong ASYNC_FAILURES = new AtomicLong();

    private static final AtomicLong ABSORBED_MOVES = new AtomicLong();
    private static final AtomicLong DEAD_ENTITY_DROPS = new AtomicLong();
    private static final AtomicLong POSITION_FIXUPS = new AtomicLong();
    private static final AtomicLong HELD_REMOVALS = new AtomicLong();
    private static final AtomicLong DELIVERED_REMOVALS = new AtomicLong();
    private static final AtomicLong CANCELLED_SPAWNS = new AtomicLong();
    private static final AtomicLong CULLED_FAR = new AtomicLong();

    private static final AtomicLong SPAWN_SEEN = new AtomicLong();
    private static final AtomicLong INTERCEPT_TOTAL = new AtomicLong();
    private static final AtomicLong SPAWN_BY_CLASS = new AtomicLong();
    private static final AtomicLong BUNDLE_SEEN = new AtomicLong();

    /**
     * 异步写失败计数。回调在 Netty 线程，所以是 {@link AtomicLong}。
     * 不返回替换包（返回 null），原版的失败处理不变。
     */
    private static final PacketSendListener FAILURE_LISTENER = new PacketSendListener() {
        @Override
        public Packet<?> onFailure() {
            ASYNC_FAILURES.incrementAndGet();
            return null;
        }
    };

    /** 单玩家的实体车道。{@code bytes} 与 {@code list} 的内容严格同步。 */
    private static final class Lane {
        final ArrayList<Entry> list = new ArrayList<>(32);
        long bytes;
    }

    private static final class Entry {
        final Packet<?> packet;
        final int chunkX;
        final int chunkZ;
        final int entityId;
        final int type;
        final double sx;
        final double sy;
        final double sz;
        /** 入队时算一次，此后只读。出队/替换/清理按它扣减。 */
        final int estBytes;

        Entry(Packet<?> packet, int chunkX, int chunkZ) {
            this(packet, chunkX, chunkZ, -1, T_DATA, 0, 0, 0, 0);
        }

        Entry(Packet<?> packet, int entityId, int type, double sx, double sy, double sz, int estBytes) {
            this(packet, 0, 0, entityId, type, sx, sy, sz, estBytes);
        }

        /** 移除条目：只带 id，不持有原包（出队时合并成一条新的移除包）。 */
        static Entry removal(int entityId) {
            return new Entry(null, 0, 0, entityId, T_REMOVE, 0, 0, 0, 16 + ENTRY_OVERHEAD);
        }

        Entry(Packet<?> packet, int chunkX, int chunkZ, int entityId, int type,
              double sx, double sy, double sz, int estBytes) {
            this.packet = packet;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.entityId = entityId;
            this.type = type;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.estBytes = estBytes;
        }
    }

    private DeferredPackets() {
    }

    // ------------------------------------------------------------------ 线程守卫

    /**
     * 是否在服务端主线程。
     *
     * <p>不用"首次 tick 缓存线程对象"：那种写法在服务器重启、单人切存档、
     * 或初始化尚未完成时会给出错误答案，而且缓存一旦写死就无法自愈。
     * 直接问当前 server 实例 —— Forge 在启动/停止时维护它：
     * 未就绪 → {@code null} → 返回 false（保守）；换存档 → 新实例 → 新线程。
     *
     * <p>实现依据（反编译 1.20.1）：{@code MinecraftServer} 持有构造时传入的
     * {@code serverThread}，{@code BlockableEventLoop.isSameThread()} 即
     * {@code Thread.currentThread() == getRunningThread()}。
     */
    public static boolean onServerThread() {
        MinecraftServer server;
        try {
            server = ServerLifecycleHooks.getCurrentServer();
        } catch (RuntimeException e) {
            return false;
        }
        return server != null && server.isSameThread();
    }

    /** 非主线程进入注入点/入队口时的兜底计数。 */
    public static void noteOffThreadSend() {
        OFF_THREAD_SENDS.incrementAndGet();
    }

    /**
     * 非主线程判定连接已关闭、取消了实体生命周期包。只由 Mixin 调用。
     *
     * <p>这里刻意不碰 {@link TeleportMonitor} 的会话字段：会话表是 {@code HashMap}，
     * 只归主线程。跨线程只允许写这个原子计数。
     */
    public static void noteOffThreadClosedCancelled() {
        OFF_THREAD_CLOSED_CANCELS.incrementAndGet();
    }

    // ------------------------------------------------------------------ 区块车道

    /**
     * 尝试把区块包入队，返回 {@link #ENQ_QUEUED} 表示调用方应取消本次发送。
     *
     * <p>直通（{@link #ENQ_INSTANT}）与溢出（{@link #ENQ_OVERFLOW}）必须分开：
     * 前者是设计（脚下几圈缺了玩家站不住），后者说明队列被打爆、尖峰要回来了。
     */
    public static int enqueueChunk(ServerPlayer player, ClientboundLevelChunkWithLightPacket packet,
                                  int maxQueued, double instantRadius) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return ENQ_INSTANT;
        }
        double cx = packet.getX() * 16.0 + 8.0;
        double cz = packet.getZ() * 16.0 + 8.0;
        double dx = cx - player.getX();
        double dz = cz - player.getZ();
        double distSq = dx * dx + dz * dz;

        if (instantRadius > 0 && distSq <= instantRadius * instantRadius) {
            return ENQ_INSTANT;
        }

        List<Entry> list = CHUNKS.computeIfAbsent(player.getUUID(), k -> new ArrayList<>(64));
        if (list.size() >= maxQueued) {
            return ENQ_OVERFLOW;
        }
        list.add(new Entry(packet, packet.getX(), packet.getZ()));
        return ENQ_QUEUED;
    }

    // ------------------------------------------------------------------ 实体车道

    /**
     * 实体包入队。返回 {@link #ENT_QUEUED} 表示调用方应取消本次发送。
     *
     * <p>容量判定放在<b>任何队列修改之前</b>：要么整包入队，要么整体释放后直发，
     * 不出现"移除包一半进队一半直发"这种无法回滚的中间态。
     */
    public static int enqueueEntityPacket(ServerPlayer player, Packet<?> packet, Settings.Snapshot cfg) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return ENT_PASS;
        }
        UUID uid = player.getUUID();
        Lane lane = ENTITIES.get(uid);

        // 连接已关闭：不再入队任何生命周期包。原版 Connection.send 在未连接时会把包
        // 塞进内部队列永不发出，所以调用方必须取消原包（ENT_CLOSED），队列一并清理。
        if (connectionClosed(player)) {
            clear(uid);
            return ENT_CLOSED;
        }

        if (packet instanceof ClientboundRemoveEntitiesPacket remove) {
            return holdRemove(player, uid, lane, remove, cfg);
        }

        SpawnInfo spawn = spawnInfoOf(packet, 0);
        if (spawn == UNSAFE) {
            // 嵌套过深 / 循环引用 / 一个 Bundle 里多个不同实体 —— 延迟会破坏顺序，直发最安全
            return ENT_PASS;
        }
        if (spawn != null) {
            int bytes = estimateBytes(packet, 0) + ENTRY_OVERHEAD;
            // 同 id 替换必须按"替换后预计值"判容量：旧实现整段跳过判定，
            // 反复生成同一实体就能把估算字节顶过上限。判定放在删除旧条目之前，
            // 失败时队列仍是原状，overflow() 可以安全地按序释放。
            boolean replacing = lane != null && laneHasEntity(lane, spawn.id);
            if (wouldOverflowReplacing(lane, spawn.id, bytes, cfg.entityQueue)) {
                return overflow(player, uid, lane, cfg, replacing ? "生成替换" : "生成");
            }
            Lane l = lane != null ? lane : laneFor(uid);
            if (replacing) {
                laneRemoveEntity(l, spawn.id);
            }
            laneAdd(l, new Entry(packet, spawn.id, T_SPAWN, spawn.x, spawn.y, spawn.z, bytes));
            warnIfLoaded(cfg);
            return ENT_QUEUED;
        }

        int id = entityIdOf(packet);
        if (id < 0) {
            return ENT_PASS;
        }
        // 客户端还不认识这个实体时，数据包才有延迟的意义；已认识的实体延迟只会更卡
        if (lane == null || !hasPendingSpawn(lane.list, id)) {
            return ENT_PASS;
        }
        if (packet instanceof ClientboundMoveEntityPacket || packet instanceof ClientboundTeleportEntityPacket) {
            // 位移不值得排队：出队时生成包会补一条绝对位置校正
            ABSORBED_MOVES.incrementAndGet();
            return ENT_QUEUED;
        }
        int bytes = estimateBytes(packet, 0) + ENTRY_OVERHEAD;
        if (wouldOverflow(lane, 1, bytes, cfg.entityQueue)) {
            return overflow(player, uid, lane, cfg, "数据");
        }
        laneAdd(lane, new Entry(packet, id, T_DATA, 0, 0, 0, bytes));
        warnIfLoaded(cfg);
        return ENT_QUEUED;
    }

    /**
     * 处理移除包。
     *
     * <p>三步走，不在遍历中发送：① 先数出"实体还没生成"的 id；② 用这个数量做容量判定
     * （超限就整体释放后把原包交给原版，绝不半发半留）；③ 才真正入队与发送剩余部分。
     */
    private static int holdRemove(ServerPlayer player, UUID uid, Lane lane,
                                  ClientboundRemoveEntitiesPacket remove, Settings.Snapshot cfg) {
        int[] ids = remove.getEntityIds().toIntArray();
        if (ids.length == 0) {
            return ENT_PASS;
        }
        int heldCount = 0;
        for (int id : ids) {
            if (lane != null && hasPendingSpawn(lane.list, id)) {
                heldCount++;
            }
        }
        if (heldCount == 0) {
            // 没有实体被扣，原包直发，与原版一致
            return ENT_PASS;
        }

        // 容量判定必须按"最坏情况"做，而且必须在任何 laneAdd/发送之前：
        // immediate 部分一旦提交失败，这批 id 也要降级成延迟移除条目；
        // 若先加 held 再判，可能已经突破单玩家/全服/字节三条硬上限中的任意一条。
        // 这里把 held + immediate（即 packet 里的全部 id）都算作预计新增。
        int worstEntries = ids.length;
        int worstBytes = worstEntries * (16 + ENTRY_OVERHEAD);
        if (wouldOverflow(lane, worstEntries, worstBytes, cfg.entityQueue)) {
            // 无法在硬上限内安全保存当前 Remove：按序释放旧队列后让原包直发（ENT_YIELDED），
            // 或按失败规则清理并断开（ENT_CLOSED / ENT_FAILED）。三条路都不会突破上限。
            return overflow(player, uid, lane, cfg, "移除");
        }

        List<Integer> immediate = null;
        for (int id : ids) {
            if (lane != null && hasPendingSpawn(lane.list, id)) {
                laneAdd(lane, Entry.removal(id));
                HELD_REMOVALS.incrementAndGet();
            } else {
                if (immediate == null) {
                    immediate = new ArrayList<>(ids.length);
                }
                immediate.add(id);
            }
        }
        if (immediate != null) {
            int r = send(player, new ClientboundRemoveEntitiesPacket(toIntArray(immediate)), FAULT_REMOVE);
            if (r == SEND_CLOSED) {
                // 对端已断：与入队入口同一套处理 —— 清队、让调用方取消原包。
                // 这批 id 一条都没发出去，只记断连，不记失败。
                removeSendClosed += immediate.size();
                clear(uid);
                return ENT_CLOSED;
            }
            if (r == SEND_FAILED) {
                // 统一失败策略：不重试、不假装成功、不把原包交回原版。
                // 1.2.5 早期版本把 immediate id 补记 DELIVERED 后重新入队并返回 ENT_QUEUED，
                // 语义与 drain 里的失败处理不一致：队列里已经有 held 条目、连接此时已不可信，
                // 再"延迟重试"既没有次数上限，也没有触发时机，等于把失败藏起来。
                // 这里与 enqueue/drain 的失败路径保持同一出口：清队 + 断开 + ENT_FAILED。
                removeSendFailed += immediate.size();
                removeBatchFailures++;
                poison(player, "移除");
                return ENT_FAILED;
            }
        }
        warnIfLoaded(cfg);
        return ENT_QUEUED;
    }

    /**
     * 达到强制上限：按序整体释放 + 本窗口降级。
     *
     * <p>顺序保证：{@link #releaseAll} 返回 {@link #REL_DONE} 之前不会返回，
     * 之后原包才由原版发出，因此"旧队列包 → 当前包"的先后关系始终成立。
     * 若返回 {@link #REL_CLOSED}，队列已被清空，当前包发给已断连接不产生任何顺序问题。
     */
    private static int overflow(ServerPlayer player, UUID uid, Lane lane, Settings.Snapshot cfg, String why) {
        int pending = lane == null ? 0 : lane.list.size();
        overflowEvents++;
        int code = releaseAll(player);
        if (code == REL_CLOSED) {
            logOverflow(player, why, pending, cfg, "连接已断，清理 " + pending + " 条");
            clear(uid);
            return ENT_CLOSED;
        }
        if (code == REL_FAILED) {
            // 旧队列没能按序放出去：既不能报告"已释放"，更不能放行当前包 ——
            // 那会让当前包越过还没提交成功的生命周期事件。
            // 清理与断连已在 drainInternal 里完成，这里只需让调用方取消原包。
            logOverflow(player, why, pending, cfg, "释放途中提交失败，已清理并断开连接");
            return ENT_FAILED;
        }
        overflowReleased += pending;
        overflowCommitted += lastDrainSent;
        yieldEvents++;
        logOverflow(player, why, pending, cfg,
                "已按序释放 " + pending + " 条（本地提交成功 " + lastDrainSent + " 条）并降级为直发");
        releaseOthersIfOver(player, cfg);
        // 本窗口后续实体包不再入队：队列空 → 直发就是原版行为
        TeleportMonitor.markEntityDeferralYielded(uid);
        return ENT_YIELDED;
    }

    private static void logOverflow(ServerPlayer player, String why, int pending, Settings.Snapshot cfg,
                                    String outcome) {
        long now = System.currentTimeMillis();
        if (now - lastOverflowWarnAt < 10_000L) {
            return;
        }
        lastOverflowWarnAt = now;
        Settings.EntityQueueCfg c = cfg.entityQueue;
        TeleportNetOpt.LOGGER.warn("[TNP] 实体队列达到强制上限（触发：{}），{}："
                        + "{}（在队 {}，全服 {} 条 / 估算 {} KB，上限 {}/{} 条 / {} KB）",
                why, outcome, player.getGameProfile().getName(), pending,
                totalEntries, totalBytes / 1024, c.maxPerPlayer, c.maxGlobal, c.maxBytes / 1024);
    }

    private static void releaseOthersIfOver(ServerPlayer except, Settings.Snapshot cfg) {
        Settings.EntityQueueCfg c = cfg.entityQueue;
        if (totalEntries <= c.maxGlobal && totalBytes <= c.maxBytes) {
            return;
        }
        for (int n = 0; n < 8; n++) {
            if (totalEntries <= c.maxGlobal * 9L / 10L && totalBytes <= c.maxBytes * 9L / 10L) {
                return;
            }
            UUID victim = null;
            int size = 0;
            for (Map.Entry<UUID, Lane> en : ENTITIES.entrySet()) {
                if (en.getKey().equals(except.getUUID())) {
                    continue;
                }
                int s = en.getValue().list.size();
                if (s > size) {
                    size = s;
                    victim = en.getKey();
                }
            }
            if (victim == null) {
                return;
            }
            ServerPlayer other = playerOf(except, victim);
            if (other == null) {
                clear(victim);
                continue;
            }
            TeleportMonitor.markEntityDeferralYielded(victim);
            int rc = releaseAll(other);
            if (rc == REL_CLOSED || rc == REL_FAILED) {
                clear(victim);
                if (rc == REL_FAILED) {
                    // 提交失败通常不是单个玩家的问题，继续对别人猛发没有意义
                    return;
                }
            }
        }
    }

    private static ServerPlayer playerOf(ServerPlayer any, UUID id) {
        try {
            return any.server.getPlayerList().getPlayer(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 生成包识别

    private static final SpawnInfo UNSAFE = new SpawnInfo(-1, 0, 0, 0);

    /**
     * 生成包的 id 与入队坐标；不含生成包返回 {@code null}；无法安全延迟返回 {@link #UNSAFE}。
     *
     * <p>三种形态：裸 {@code AddEntity}、{@code AddPlayer}、以及原版
     * {@code ServerEntity#addPairing} 打出的 {@code BundlePacket}。
     * 展开有深度上限：自引用 Bundle 会在第 5 层被截断，不会栈溢出。
     */
    private static SpawnInfo spawnInfoOf(Packet<?> p, int depth) {
        if (depth > MAX_BUNDLE_DEPTH) {
            return UNSAFE;
        }
        if (p instanceof BundlePacket<?> bundle) {
            SpawnInfo found = null;
            for (Packet<?> sub : bundle.subPackets()) {
                if (sub == null) {
                    continue;
                }
                SpawnInfo s = spawnInfoOf(sub, depth + 1);
                if (s == UNSAFE) {
                    return UNSAFE;
                }
                if (s != null) {
                    if (found != null && found.id != s.id) {
                        // 一个 Bundle 里两个不同实体的生成包：整体延迟会打乱它们各自的时序
                        return UNSAFE;
                    }
                    found = s;
                }
            }
            return found;
        }
        if (p instanceof ClientboundAddEntityPacket a) {
            return new SpawnInfo(a.getId(), a.getX(), a.getY(), a.getZ());
        }
        if (p instanceof ClientboundAddPlayerPacket a) {
            return new SpawnInfo(a.getEntityId(), a.getX(), a.getY(), a.getZ());
        }
        if (p instanceof ClientboundAddExperienceOrbPacket a) {
            return new SpawnInfo(a.getId(), a.getX(), a.getY(), a.getZ());
        }
        return null;
    }

    private record SpawnInfo(int id, double x, double y, double z) {
    }

    /** 估算字节：叶子按包类型均值，Bundle 递归累加（深度封顶）。明确是估算值。 */
    private static int estimateBytes(Packet<?> p, int depth) {
        if (depth > MAX_BUNDLE_DEPTH) {
            return 512;
        }
        if (p instanceof BundlePacket<?> bundle) {
            int sum = 0;
            for (Packet<?> sub : bundle.subPackets()) {
                if (sub == null) {
                    continue;
                }
                sum += estimateBytes(sub, depth + 1);
                if (sum >= MAX_BUNDLE_BYTES) {
                    return MAX_BUNDLE_BYTES;
                }
            }
            return sum;
        }
        return PacketKind.classify(p).avgBytes();
    }

    private static int[] toIntArray(List<Integer> src) {
        int[] out = new int[src.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = src.get(i);
        }
        return out;
    }

    private static boolean hasPendingSpawn(List<Entry> list, int entityId) {
        for (int i = 0, n = list.size(); i < n; i++) {
            Entry e = list.get(i);
            if (e.type == T_SPAWN && e.entityId == entityId) {
                return true;
            }
        }
        return false;
    }

    private static boolean laneHasEntity(Lane lane, int entityId) {
        List<Entry> list = lane.list;
        for (int i = 0, n = list.size(); i < n; i++) {
            if (list.get(i).entityId == entityId) {
                return true;
            }
        }
        return false;
    }

    /** 队列里是否已经有一条针对该 id 的移除条目（避免 holdRemove 失败降级时重复入队）。 */
    private static boolean hasPendingRemoval(List<Entry> list, int entityId) {
        for (int i = 0, n = list.size(); i < n; i++) {
            Entry e = list.get(i);
            if (e.type == T_REMOVE && e.entityId == entityId) {
                return true;
            }
        }
        return false;
    }

    private static int entityIdOf(Packet<?> p) {
        if (p instanceof ClientboundAddEntityPacket a) {
            return a.getId();
        }
        if (p instanceof ClientboundAddPlayerPacket a) {
            return a.getEntityId();
        }
        if (p instanceof ClientboundAddExperienceOrbPacket a) {
            return a.getId();
        }
        if (p instanceof ClientboundSetEntityDataPacket d) {
            return d.id();
        }
        if (p instanceof ClientboundSetEntityMotionPacket m) {
            return m.getId();
        }
        if (p instanceof ClientboundSetEquipmentPacket e) {
            return e.getEntity();
        }
        if (p instanceof ClientboundUpdateAttributesPacket u) {
            return u.getEntityId();
        }
        // RemoveEntities 带的是 id 集合，不在这里拆；由 holdRemove 单独处理
        return -1;
    }

    // ------------------------------------------------------------------ 容量记账

    private static Lane laneFor(UUID uid) {
        Lane lane = ENTITIES.get(uid);
        if (lane == null) {
            lane = new Lane();
            ENTITIES.put(uid, lane);
        }
        return lane;
    }

    /** 唯一 + 入口。 */
    private static void laneAdd(Lane lane, Entry e) {
        lane.list.add(e);
        lane.bytes += e.estBytes;
        totalEntries++;
        totalBytes += e.estBytes;
        if (totalEntries > peakEntries) {
            peakEntries = totalEntries;
        }
        if (lane.list.size() > peakPerPlayer) {
            peakPerPlayer = lane.list.size();
        }
    }

    /** 按索引 - 一条（用于生成包替换同 id 旧条目）。 */
    private static void laneRemoveAt(Lane lane, int index) {
        Entry e = lane.list.remove(index);
        lane.bytes -= e.estBytes;
        totalEntries--;
        totalBytes -= e.estBytes;
        clampCounters();
    }

    /** 扣掉某实体的全部旧条目（新生成包意味着全新实例）。 */
    private static void laneRemoveEntity(Lane lane, int entityId) {
        for (int i = lane.list.size() - 1; i >= 0; i--) {
            if (lane.list.get(i).entityId == entityId) {
                laneRemoveAt(lane, i);
            }
        }
    }

    /** 唯一整队清空入口：按队列自身内容扣减，不依赖历史累加值。 */
    private static void laneClear(Lane lane) {
        totalEntries -= lane.list.size();
        totalBytes -= lane.bytes;
        lane.list.clear();
        lane.bytes = 0;
        clampCounters();
    }

    /** 计数器下界保护：任何路径都不允许出现负值。 */
    private static void clampCounters() {
        if (totalEntries < 0) {
            totalEntries = 0;
        }
        if (totalBytes < 0) {
            totalBytes = 0;
        }
    }

    /**
     * 对账：每 200 tick 由 tick 循环调用一次。
     *
     * <p>以队列内容重算为准。若与增量值不一致，说明某条路径漏扣/多扣，
     * 这里修正并打一条 WARN —— 宁可暴露一次账面错误，也不让状态页长期漂移。
     */
    public static void reconcile() {
        if (!onServerThread()) {
            return;
        }
        int entries = 0;
        long bytes = 0;
        for (Lane lane : ENTITIES.values()) {
            long laneBytes = 0;
            for (Entry e : lane.list) {
                laneBytes += e.estBytes;
            }
            if (laneBytes != lane.bytes) {
                lane.bytes = laneBytes;
            }
            entries += lane.list.size();
            bytes += laneBytes;
        }
        if (entries != totalEntries || bytes != totalBytes) {
            TeleportNetOpt.LOGGER.warn("[TNP] 实体队列计数对账修正：条目 {} -> {}，估算字节 {} -> {}",
                    totalEntries, entries, totalBytes, bytes);
            totalEntries = entries;
            totalBytes = bytes;
        }
        clampCounters();
    }

    private static void warnIfLoaded(Settings.Snapshot cfg) {
        Settings.EntityQueueCfg c = cfg.entityQueue;
        if (!c.warnEnabled) {
            return;
        }
        if (totalEntries * 100L < (long) c.maxGlobal * c.warnAtPercent) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < 10_000L) {
            return;
        }
        lastWarnAt = now;
        TeleportNetOpt.LOGGER.warn("[TNP] 实体队列占用 {}%（{} / {} 条，估算 {} / {} KB）—— 接近强制上限，"
                        + "达到后该玩家会被整体释放并降级为直发",
                totalEntries * 100L / Math.max(1, c.maxGlobal), totalEntries, c.maxGlobal,
                totalBytes / 1024, c.maxBytes / 1024);
    }

    private static boolean wouldOverflow(Lane lane, int addCount, int addBytes, Settings.EntityQueueCfg c) {
        if ((lane == null ? 0 : lane.list.size()) + addCount > c.maxPerPlayer) {
            return true;
        }
        if (totalEntries + addCount > c.maxGlobal) {
            return true;
        }
        return totalBytes + addBytes > c.maxBytes;
    }

    /**
     * 生成包（可能是同 id 替换）入队前的容量判定。
     *
     * <p>替换场景必须用"替换后预计值"：1.2.4 直接跳过判定，同 id 反复生成就能把
     * {@code totalBytes} 顶过 {@code maxEstimatedBytes}。这里先数旧条目，
     * <b>判定通过后才允许调用方删除旧条目</b> —— 失败时队列仍是原状，可安全走 overflow。
     */
    private static boolean wouldOverflowReplacing(Lane lane, int entityId, int newBytes,
                                                  Settings.EntityQueueCfg c) {
        int oldCount = 0;
        long oldBytes = 0L;
        if (lane != null) {
            List<Entry> list = lane.list;
            for (int i = 0, n = list.size(); i < n; i++) {
                Entry e = list.get(i);
                if (e.entityId == entityId) {
                    oldCount++;
                    oldBytes += e.estBytes;
                }
            }
        }
        int perPlayer = (lane == null ? 0 : lane.list.size()) - oldCount + 1;
        int global = totalEntries - oldCount + 1;
        long bytes = totalBytes - oldBytes + newBytes;
        return perPlayer > c.maxPerPlayer || global > c.maxGlobal || bytes > c.maxBytes;
    }

    // ------------------------------------------------------------------ 区块释放

    /**
     * 放出至多 {@code budget} 个区块包，按到玩家<b>当前位置</b>的距离由近到远。
     *
     * <p>连接在发送途中关闭时立即停止，并把剩余条目按统一规则丢弃计数 ——
     * 对已断连接逐条尝试只是白烧 CPU。
     */
    public static int drainChunks(ServerPlayer player, int budget, boolean sortByDistance) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return 0;
        }
        UUID uid = player.getUUID();
        List<Entry> list = CHUNKS.get(uid);
        if (list == null || list.isEmpty() || budget <= 0) {
            return 0;
        }
        if (sortByDistance) {
            final double px = player.getX();
            final double pz = player.getZ();
            list.sort(Comparator.comparingDouble(e -> distSq(e, px, pz)));
        }
        int n = Math.min(budget, list.size());
        int sent = 0;
        for (int i = 0; i < n; i++) {
            int r = send(player, list.get(i).packet, FAULT_CHUNK);
            if (r == SEND_CLOSED) {
                chunkClosedDrops += list.size() - i;
                CHUNKS.remove(uid);
                return sent;
            }
            if (r == SEND_FAILED) {
                // 提交失败：本条与之后的条目都发不出去。不重试（坏连接重试只会再抛），
                // 全部计入"失败清理"，连接主动断开，由客户端重连后重建地形。
                failChunks(player, uid, "区块排空", list.size() - i);
                return sent;
            }
            sent++;
        }
        if (n == list.size()) {
            CHUNKS.remove(uid);
        } else {
            list.subList(0, n).clear();
        }
        return sent;
    }

    /**
     * 裁掉"新视距之外"的旧区块包，返回裁掉的数量。
     *
     * <p>只用于同维度连续传送：旧落点那批包已经离开玩家的区块跟踪范围，
     * 原版会对它们发 Forget，走回来还会重新下发。视距内的一个都不动。
     */
    public static int pruneFarChunks(ServerPlayer player, double keepRadiusBlocks) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return 0;
        }
        List<Entry> list = CHUNKS.get(player.getUUID());
        if (list == null || list.isEmpty()) {
            return 0;
        }
        double px = player.getX();
        double pz = player.getZ();
        double keepSq = keepRadiusBlocks * keepRadiusBlocks;
        int before = list.size();
        list.removeIf(e -> distSq(e, px, pz) > keepSq);
        int removed = before - list.size();
        if (list.isEmpty()) {
            CHUNKS.remove(player.getUUID());
        }
        return removed;
    }

    /** 窗口结束时把剩下的全放掉，不能让玩家永远缺一块地形。 */
    public static int flushChunks(ServerPlayer player) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return 0;
        }
        UUID uid = player.getUUID();
        List<Entry> list = CHUNKS.remove(uid);
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (Entry e : list) {
            int r = send(player, e.packet, FAULT_CHUNK);
            if (r == SEND_CLOSED) {
                chunkClosedDrops += list.size() - n;
                return n;
            }
            if (r == SEND_FAILED) {
                // 队列已从 CHUNKS 摘除，失败路径必须把本条及之后全部计入清理数，
                // 不能静默消失、更不能把失败当成已发送。
                failChunks(player, uid, "区块收尾", list.size() - n);
                return n;
            }
            n++;
        }
        return n;
    }

    /**
     * 区块包提交失败后的统一处理：停止本次排空、明确计数、主动断开连接。
     *
     * <p>策略是"清理并断开"，不是"留队重试"：{@code Connection.send} 抛
     * {@link RuntimeException} 说明连接已不可信，留在队列里只会在下个 tick 再撞一次，
     * 形成无限重试且玩家永远缺地形。断开后客户端整份世界重载，地形自然会重建。
     *
     * @param remaining 本条失败包及其之后尚未提交的包数，全部计入 {@link #chunkFailedDrops()}
     */
    private static void failChunks(ServerPlayer player, UUID uid, String where, int remaining) {
        chunkSendFailures++;
        chunkFailedDrops += remaining;
        chunkPoisonWindows++;
        CHUNKS.remove(uid);
        // 连接层已坏：实体流也一并隔离，避免后续实体包继续走原版
        TeleportMonitor.markEntityIsolation(player);
        String name = "?";
        try {
            name = player.getGameProfile().getName();
        } catch (RuntimeException ignored) {
            // 已断开的玩家可能拿不到 profile
        }
        TeleportNetOpt.LOGGER.error("[TNP] 区块包提交失败（{}），已停止排空并清理 {} 条，断开连接：{}；"
                        + "累计：区块失败 {} 次，失败清理 {} 条，断连 {} 次",
                where, remaining, name, chunkSendFailures, chunkFailedDrops, chunkPoisonWindows);
        try {
            Connection conn = player.connection.connection;
            if (conn != null) {
                conn.disconnect(Component.literal("TNP: chunk stream desync (" + where + ")"));
            }
        } catch (RuntimeException e) {
            TeleportNetOpt.LOGGER.warn("[TNP] 区块失败后断开连接时又出错（已忽略）：{}", e.toString());
        }
    }

    private static double distSq(Entry e, double px, double pz) {
        double cx = e.chunkX * 16.0 + 8.0;
        double cz = e.chunkZ * 16.0 + 8.0;
        double dx = cx - px;
        double dz = cz - pz;
        return dx * dx + dz * dz;
    }

    // ------------------------------------------------------------------ 实体释放

    /** 立即按原顺序放出实体队列。**不清 DELIVERED**：放出去就代表客户端可能见过。 */
    public static int flushEntities(ServerPlayer player) {
        return drainEntities(player, Integer.MAX_VALUE);
    }

    /**
     * 分批放出实体生命周期包。抑制窗口结束后一次全倒会在同一 tick 砸下几十个包，
     * 等于把刚避开的尖峰平移了一秒。
     *
     * <p>严格 FIFO。三类规则：
     * <ul>
     *   <li><b>生成</b>：实体还在且未超视距就发；否则取消并计数；</li>
     *   <li><b>数据</b>：只有该实体已提交过才发，否则丢弃（客户端不认识它）；</li>
     *   <li><b>移除</b>：只有已提交过才需要发，发完从投递集合摘掉，因此同一实体的
     *       第二条移除会自动跳过 —— 不重复、也不丢。</li>
     * </ul>
     * 同批移除合并成一条包，但<b>遇生成条目先刷批</b>，保证 Remove 不会晚于同 id 的后续 Spawn。
     */
    public static int drainEntities(ServerPlayer player, int limit) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return 0;
        }
        return drainInternal(player, limit);
    }

    private static int drainInternal(ServerPlayer player, int limit) {
        UUID uid = player.getUUID();
        Lane lane = ENTITIES.get(uid);
        lastDrainCode = REL_EMPTY;
        lastDrainSent = 0;
        if (lane == null || lane.list.isEmpty() || limit <= 0) {
            return 0;
        }
        List<Entry> list = lane.list;
        Set<Integer> delivered = DELIVERED.computeIfAbsent(uid, k -> new HashSet<>());
        // 待发移除 id。建批时**不**从 delivered 摘除，只有 SEND_OK 才摘 ——
        // 否则批次提交失败时服务端已经忘了这个实体投递过，客户端却还留着它。
        List<Integer> removeBatch = null;
        int index = 0;
        int sent = 0;
        long freedBytes = 0;
        int code = REL_DONE;

        while (index < list.size() && index < limit) {
            Entry e = list.get(index);

            // 保序：移除必须早于同 id 的后续生成
            if (e.type == T_SPAWN && removeBatch != null && !removeBatch.isEmpty()) {
                int r = flushRemoveBatch(player, removeBatch, delivered);
                if (r == SEND_CLOSED) {
                    code = REL_CLOSED;
                    break;
                }
                if (r == SEND_FAILED) {
                    code = REL_FAILED;
                    break;
                }
                sent += removeBatch.size();
                removeBatch.clear();
            }

            if (e.type == T_REMOVE) {
                if (delivered.contains(e.entityId)) {
                    if (removeBatch == null) {
                        removeBatch = new ArrayList<>(4);
                    }
                    removeBatch.add(e.entityId);
                } else {
                    // 该实体从未提交过：客户端不认识它，这条移除没有意义
                    skippedEntries++;
                }
                freedBytes += e.estBytes;
                index++;
                continue;
            }
            if (e.type == T_DATA && !delivered.contains(e.entityId)) {
                // 生成包没提交出去，这条数据打给客户端不认识的实体，必然被丢弃
                DEAD_ENTITY_DROPS.incrementAndGet();
                skippedEntries++;
                freedBytes += e.estBytes;
                index++;
                continue;
            }

            int r = sendEntityEntry(player, e);
            // 生成包只要本体提交成功就必须记住 —— 即使位置校正随后失败、甚至连接随后关闭。
            // 这是 1.2.4 的 P0：把校正失败当成整条失败，DELIVERED 就漏了这个 id。
            if (lastSpawnCommitted) {
                delivered.add(e.entityId);
            }
            if (r == SEND_CLOSED) {
                code = REL_CLOSED;
                break;
            }
            if (r == SEND_FAILED) {
                // 这条没提交成功，后面的 Data/Spawn/Remove 一律不许越过它
                code = REL_FAILED;
                break;
            }
            if (r == SEND_SKIPPED) {
                if (e.type == T_SPAWN) {
                    // 实体已死 / 已远离视距：生成被取消，对应的移除条目会在出队时自动跳过
                    CANCELLED_SPAWNS.incrementAndGet();
                }
                skippedEntries++;
            } else {
                sent++;
                committedEntries++;
            }
            freedBytes += e.estBytes;
            index++;
        }

        if (code == REL_DONE && removeBatch != null && !removeBatch.isEmpty()) {
            int r = flushRemoveBatch(player, removeBatch, delivered);
            if (r == SEND_CLOSED) {
                code = REL_CLOSED;
            } else if (r == SEND_FAILED) {
                code = REL_FAILED;
            } else {
                sent += removeBatch.size();
                removeBatch.clear();
            }
        }

        if (code == REL_CLOSED) {
            // 连接已断：剩余条目按统一规则丢弃并计数，不再逐条尝试
            closedDrops += list.size() - index;
            DELIVERED.remove(uid);
            laneClear(lane);
            ENTITIES.remove(uid);
            lastDrainCode = REL_CLOSED;
            lastDrainSent = sent;
            return sent;
        }

        if (code == REL_FAILED) {
            // 失败点及其之后都放不出去：先按已处理部分扣账，再统一清理并断连。
            int remaining = list.size() - index;
            if (remaining > 0) {
                // failedDrops 由 poison() 按实际清空的条目数累加，这里只记"失败的那一条"，
                // 两处都加会把同一批条目算两遍。
                failedEntries++;
            }
            lastDrainCode = REL_FAILED;
            lastDrainSent = sent;
            list.subList(0, index).clear();
            lane.bytes -= freedBytes;
            totalBytes -= freedBytes;
            totalEntries -= index;
            clampCounters();
            poison(player, "实体包提交失败");
            return sent;
        }

        list.subList(0, index).clear();
        lane.bytes -= freedBytes;
        totalBytes -= freedBytes;
        totalEntries -= index;
        clampCounters();
        if (list.isEmpty()) {
            ENTITIES.remove(uid);
        }
        lastDrainCode = REL_DONE;
        lastDrainSent = sent;
        return sent;
    }

    /**
     * 发一批移除 id。返回发送结果码，并维护"已发移除"计数。
     *
     * <p>状态管理是<b>延迟扣账</b>：建批时不摘 {@code delivered}，只有 {@code SEND_OK}
     * 才逐 id 摘除。批次是整体成败，不存在"部分 id 已扣除、部分未扣除"的中间态。
     */
    private static int flushRemoveBatch(ServerPlayer player, List<Integer> batch, Set<Integer> delivered) {
        int r = send(player, new ClientboundRemoveEntitiesPacket(toIntArray(batch)), FAULT_REMOVE);
        if (r == SEND_OK) {
            for (int id : batch) {
                delivered.remove(id);
            }
            DELIVERED_REMOVALS.addAndGet(batch.size());
        } else if (r == SEND_CLOSED) {
            removeSendClosed += batch.size();
        } else if (r == SEND_FAILED) {
            removeSendFailed += batch.size();
            removeBatchFailures++;
        }
        return r;
    }

    /**
     * 整体释放某玩家的实体队列（溢出降级、窗口切换、排空超时用）。
     *
     * @return {@link #REL_EMPTY} / {@link #REL_DONE} / {@link #REL_CLOSED} / {@link #REL_FAILED}。
     *         {@code REL_DONE} 只表示"队列已处理完"，逐条是否提交成功见
     *         {@link #sendFailures()} 与 {@link #asyncFailures()}；只要出现过一次
     *         {@code SEND_FAILED}，返回的一定是 {@code REL_FAILED}。
     */
    public static int releaseAll(ServerPlayer player) {
        if (!onServerThread()) {
            noteOffThreadSend();
            return REL_EMPTY;
        }
        drainInternal(player, Integer.MAX_VALUE);
        return lastDrainCode;
    }

    /**
     * 发送失败后的保守处理：清空该玩家实体队列并主动断开连接。
     *
     * <p>为什么断开而不是重试：提交抛 {@code RuntimeException} 说明这条连接已经不可信，
     * 重试既可能再次抛在 tick 线程里，也可能与前序事件乱序。客户端断线后整份世界重载，
     * 幽灵实体随之消失 —— 这是唯一能保证"最终状态正确"的兜底。
     *
     * <p>只调 {@code Connection.disconnect(Component)}（仅关 channel），<b>不</b>调
     * {@code ServerGamePacketListenerImpl.disconnect} —— 后者会先发一个 Disconnect 包，
     * 在坏连接上等于再抛一次。
     */
    private static void poison(ServerPlayer player, String reason) {
        poisonWindows++;
        UUID uid = player.getUUID();
        Lane lane = ENTITIES.get(uid);
        int dropped = lane == null ? 0 : lane.list.size();
        failedDrops += dropped;
        DELIVERED.remove(uid);
        if (lane != null) {
            laneClear(lane);
            ENTITIES.remove(uid);
        }
        TeleportMonitor.noteEntitySendFailed(player);
        String name = "?";
        try {
            name = player.getGameProfile().getName();
        } catch (RuntimeException ignored) {
            // 已断开的玩家可能拿不到 profile，日志用 ? 代替
        }
        TeleportNetOpt.LOGGER.error("[TNP] 实体包提交失败（{}），已清空 {} 的实体队列（丢弃 {} 条）并断开连接；"
                        + "累计：失败条目 {}，失败丢弃 {}，保守处理 {} 次",
                reason, name, dropped, failedEntries, failedDrops, poisonWindows);
        try {
            Connection conn = player.connection.connection;
            if (conn != null) {
                conn.disconnect(Component.literal("TNP: entity stream desync (" + reason + ")"));
            }
        } catch (RuntimeException e) {
            TeleportNetOpt.LOGGER.warn("[TNP] 断开该玩家连接时又出错（已忽略）：{}", e.toString());
        }
    }

    /**
     * 发一条实体包，并按存活状态与距离做最后校验。
     *
     * @return {@link #SEND_OK} / {@link #SEND_SKIPPED} / {@link #SEND_CLOSED} / {@link #SEND_FAILED}
     */
    private static int sendEntityEntry(ServerPlayer player, Entry e) {
        lastSpawnCommitted = false;
        lastFixupCode = SEND_OK;
        if (e.packet == null) {
            return SEND_SKIPPED;
        }
        if (e.entityId < 0) {
            return send(player, e.packet);
        }
        Entity ent;
        try {
            ent = player.level().getEntity(e.entityId);
        } catch (RuntimeException ex) {
            ent = null;
        }
        if (ent == null) {
            // 延迟期间实体已被移除：生成包会造出幽灵，数据包会打给不存在的实体
            DEAD_ENTITY_DROPS.incrementAndGet();
            return SEND_SKIPPED;
        }
        if (ent.distanceToSqr(player) > maxVisibleDistanceSq(player)) {
            // 实体还活着但已不在视距内：发出去只会让客户端多一个看不见却存在的实体
            CULLED_FAR.incrementAndGet();
            return SEND_SKIPPED;
        }
        boolean spawn = e.type == T_SPAWN;
        int r = send(player, e.packet, spawn ? FAULT_SPAWN
                : (e.type == T_DATA ? FAULT_DATA : FAULT_NONE));
        if (r != SEND_OK) {
            return r;
        }
        if (!spawn) {
            return SEND_OK;
        }
        // 生成包本体已提交：这是一个独立状态，后面无论发生什么都不能撤销。
        // 撤销它会让调用方漏记 DELIVERED，后续 Data 被当成"客户端不认识"丢掉、
        // Remove 被当成"没投递过"跳过 —— 客户端就永久留下这个实体。
        lastSpawnCommitted = true;
        spawnCommitted++;

        // 生成包里的坐标是入队那一刻的，实体可能已经走开；补一条绝对位置校正。
        double dx = ent.getX() - e.sx;
        double dy = ent.getY() - e.sy;
        double dz = ent.getZ() - e.sz;
        if (dx * dx + dy * dy + dz * dz > 1.0E-4D) {
            int fr = send(player, new ClientboundTeleportEntityPacket(ent), FAULT_FIXUP);
            lastFixupCode = fr;
            if (fr == SEND_OK) {
                POSITION_FIXUPS.incrementAndGet();
            } else if (fr == SEND_CLOSED) {
                // 连接在这一步断了：仍按"生成已提交"向上汇报，由调用方走断连清理
                return SEND_CLOSED;
            } else {
                // 校正失败只是位置略旧，实体本身存在，移除事件完全不受影响
                spawnFixupFailed++;
                TeleportNetOpt.LOGGER.warn("[TNP] 生成包已提交但位置校正提交失败（实体 {}）："
                                + "客户端会保留该实体，位置可能略旧；移除不受影响", e.entityId);
            }
        }
        return SEND_OK;
    }

    /** 实体在这个玩家眼里"还可能看得见"的距离平方。比视距宽松 2 个区块，避免边界误杀。 */
    private static double maxVisibleDistanceSq(ServerPlayer player) {
        int vd = 10;
        try {
            vd = player.server.getPlayerList().getViewDistance();
        } catch (RuntimeException ignored) {
            // 单人 / 测试环境拿不到就按 10 算，宁可宽松也别误丢
        }
        double r = (vd + 2) * 16.0D;
        return r * r;
    }

    // ------------------------------------------------------------------ 发送

    /**
     * 提交一条包，返回明确结果。
     *
     * <p>先查 {@code isConnected()}：反编译确认 {@code Connection.send} 在未连接时
     * <b>不抛异常</b>，而是把包塞进内部 queue 永不发出。不查就会把"入队"当成"发出"，
     * 进而把 DELIVERED 写脏。
     *
     * <p>只 catch {@link RuntimeException}，不吞 Throwable。
     */
    private static int send(ServerPlayer player, Packet<?> packet) {
        return send(player, packet, FAULT_NONE);
    }

    /**
     * 提交一条包，返回明确结果。
     *
     * <p>先查 {@code isConnected()}：反编译确认 {@code Connection.send} 在未连接时
     * <b>不抛异常</b>，而是把包塞进内部 queue 永不发出。不查就会把"入队"当成"发出"，
     * 进而把 DELIVERED 写脏。
     *
     * <p>只 catch {@link RuntimeException}，不吞 Throwable。
     *
     * @param fault 故障注入类别（{@link #FAULT_NONE} 表示不注入）。注入点在真正提交之前，
     *              与真实提交失败走同一条 {@code SEND_FAILED} 返回路径。
     */
    private static int send(ServerPlayer player, Packet<?> packet, int fault) {
        if (packet == null) {
            return SEND_FAILED;
        }
        Connection conn;
        try {
            conn = player.connection.connection;
        } catch (RuntimeException e) {
            return SEND_CLOSED;
        }
        if (conn == null || player.hasDisconnected()) {
            return SEND_CLOSED;
        }
        boolean connected;
        try {
            connected = conn.isConnected();
        } catch (RuntimeException e) {
            connected = false;
        }
        if (!connected) {
            return SEND_CLOSED;
        }
        if (fault == FAULT_REMOVE && FaultInject.failClosedRemove()) {
            // 测试注入：检查时还连着、提交时已断开。真实环境同样存在这个微秒级窗口，
            // 返回值必须与"真关闭"完全一致，调用方才能走同一条清理路径。
            return SEND_CLOSED;
        }
        if (fault != FAULT_NONE && faultHit(fault)) {
            sendFailures++;
            logSendFailure(FaultInject.injected("提交点"));
            return SEND_FAILED;
        }
        try {
            conn.send(packet, FAILURE_LISTENER);
        } catch (RuntimeException e) {
            sendFailures++;
            logSendFailure(e);
            return SEND_FAILED;
        }
        // 绕过 ServerGamePacketListenerImpl.send 意味着统计也得自己补
        MeterRegistry.record(player, PacketKind.classify(packet));
        return SEND_OK;
    }

    /**
     * 连接是否已经不可用。与 {@link #send} 的判定保持一致：
     * {@code Connection.send} 未连接时不会抛异常，只会静默入队，所以必须显式判断。
     */
    private static boolean connectionClosed(ServerPlayer player) {
        try {
            Connection conn = player.connection.connection;
            return conn == null || player.hasDisconnected() || !conn.isConnected();
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static void logSendFailure(RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt > 10_000L) {
            lastWarnAt = now;
            TeleportNetOpt.LOGGER.warn("[TNP] 延迟包提交失败（已计数，不重试）：{}，累计 {} 次",
                    e.toString(), sendFailures);
        }
    }

    private static boolean faultHit(int kind) {
        return switch (kind) {
            case FAULT_SPAWN -> FaultInject.failSpawn();
            case FAULT_FIXUP -> FaultInject.failFixup();
            case FAULT_REMOVE -> FaultInject.failRemove();
            case FAULT_DATA -> FaultInject.failData();
            case FAULT_CHUNK -> FaultInject.failChunk();
            default -> false;
        };
    }

    // ------------------------------------------------------------------ 查询与清理

    public static int queuedChunks(UUID id) {
        List<Entry> list = CHUNKS.get(id);
        return list == null ? 0 : list.size();
    }

    public static int queuedEntities(UUID id) {
        Lane lane = ENTITIES.get(id);
        return lane == null ? 0 : lane.list.size();
    }

    /** 全服实体条目总数（O(1)，增量维护）。 */
    public static int queuedEntitiesTotal() {
        return totalEntries;
    }

    /** 全服实体队列估算字节。是估算值，不是 JVM 实际占用。 */
    public static long entityBytes() {
        return totalBytes;
    }

    public static int peakEntityEntries() {
        return peakEntries;
    }

    public static int peakEntityPerPlayer() {
        return peakPerPlayer;
    }

    public static long overflowEvents() {
        return overflowEvents;
    }

    public static long overflowReleased() {
        return overflowReleased;
    }

    public static long yieldEvents() {
        return yieldEvents;
    }

    public static long offThreadSends() {
        return OFF_THREAD_SENDS.get();
    }

    /** 非主线程因连接已关闭而取消的实体包数。 */
    public static long offThreadClosedCancelled() {
        return OFF_THREAD_CLOSED_CANCELS.get();
    }

    public static long sendFailures() {
        return sendFailures;
    }

    public static long asyncFailures() {
        return ASYNC_FAILURES.get();
    }

    public static long closedDrops() {
        return closedDrops;
    }

    public static long chunkClosedDrops() {
        return chunkClosedDrops;
    }

    public static long chunkSendFailures() {
        return chunkSendFailures;
    }

    public static long chunkFailedDrops() {
        return chunkFailedDrops;
    }

    public static long chunkPoisonWindows() {
        return chunkPoisonWindows;
    }

    public static long isolationCancelled() {
        return isolationCancelled;
    }

    public static long closedCancelled() {
        return closedCancelled;
    }

    /** Mixin 因发送失败隔离取消了一个实体包。 */
    public static void noteIsolationCancelled() {
        isolationCancelled++;
    }

    /** Mixin 因 ENT_CLOSED 取消了一个原包。 */
    public static void noteClosedCancelled() {
        closedCancelled++;
    }

    /** Mixin 因普通断连（对端已走）取消了一个实体生命周期包。不算发送失败。 */
    public static void noteDisconnectCancelled() {
        disconnectCancelled++;
    }

    public static long disconnectCancelled() {
        return disconnectCancelled;
    }

    /** Mixin 因 ENT_FAILED 取消了一个原包（失败包绝不能重新交给原版发送）。 */
    public static void noteFailedCancelled() {
        failedCancelled++;
    }

    public static long failedCancelled() {
        return failedCancelled;
    }

    /** 全服"已投递过生成包"的 id 记录总数。断连/失败清理后必须归零。 */
    public static int deliveredRecords() {
        int total = 0;
        for (Set<Integer> ids : DELIVERED.values()) {
            total += ids.size();
        }
        return total;
    }

    public static int deliveredCount(UUID uid) {
        Set<Integer> ids = DELIVERED.get(uid);
        return ids == null ? 0 : ids.size();
    }

    public static long removeSendFailed() {
        return removeSendFailed;
    }

    public static long removeSendClosed() {
        return removeSendClosed;
    }

    public static long removeBatchFailures() {
        return removeBatchFailures;
    }

    public static long spawnCommitted() {
        return spawnCommitted;
    }

    public static long spawnFixupFailed() {
        return spawnFixupFailed;
    }

    public static long committedEntries() {
        return committedEntries;
    }

    public static long skippedEntries() {
        return skippedEntries;
    }

    public static long failedEntries() {
        return failedEntries;
    }

    public static long failedDrops() {
        return failedDrops;
    }

    public static long poisonWindows() {
        return poisonWindows;
    }

    public static long overflowCommitted() {
        return overflowCommitted;
    }

    /** 被吞掉的移动包累计数。这些包若不吞，客户端也会因"未知实体"丢弃。 */
    public static long absorbedMoves() {
        return ABSORBED_MOVES.get();
    }

    public static long deadEntityDrops() {
        return DEAD_ENTITY_DROPS.get();
    }

    public static long positionFixups() {
        return POSITION_FIXUPS.get();
    }

    public static long heldRemovals() {
        return HELD_REMOVALS.get();
    }

    public static long deliveredRemovals() {
        return DELIVERED_REMOVALS.get();
    }

    public static long cancelledSpawns() {
        return CANCELLED_SPAWNS.get();
    }

    public static long culledFar() {
        return CULLED_FAR.get();
    }

    public static long spawnSeenTotal() {
        return SPAWN_SEEN.get();
    }

    public static long interceptTotal() {
        return INTERCEPT_TOTAL.get();
    }

    public static long spawnByClassTotal() {
        return SPAWN_BY_CLASS.get();
    }

    public static long bundleSeenTotal() {
        return BUNDLE_SEEN.get();
    }

    public static int pendingEntityLifecycle() {
        return totalEntries;
    }

    public static void noteSpawnSeen() {
        SPAWN_SEEN.incrementAndGet();
    }

    public static void noteIntercept(boolean spawnByClass, boolean bundle) {
        INTERCEPT_TOTAL.incrementAndGet();
        if (spawnByClass) {
            SPAWN_BY_CLASS.incrementAndGet();
        }
        if (bundle) {
            BUNDLE_SEEN.incrementAndGet();
        }
    }

    /** 跨维度时丢弃旧维度队列（客户端会因 Respawn 清空全部区块与实体）。 */
    public static int dropChunks(UUID id) {
        List<Entry> list = CHUNKS.remove(id);
        return list == null ? 0 : list.size();
    }

    public static int dropEntities(UUID id) {
        Lane lane = ENTITIES.remove(id);
        DELIVERED.remove(id);
        if (lane == null) {
            return 0;
        }
        int n = lane.list.size();
        laneClear(lane);
        return n;
    }

    /**
     * 清空某玩家的全部队列。只用于"连接已断 / 玩家已下线"这一类场景，
     * 因此这里丢掉的实体条目要计入 {@link #closedDrops()} —— 否则下线清理
     * 会在统计里变成凭空消失，和"发送失败"分不清。
     */
    public static void clear(UUID id) {
        CHUNKS.remove(id);
        Lane lane = ENTITIES.remove(id);
        if (lane != null) {
            closedDrops += lane.list.size();
            laneClear(lane);
        }
        DELIVERED.remove(id);
    }

    /** 关服 / 切存档时整体清空。静态 map 不清会跨存档残留。 */
    public static void clearAll() {
        CHUNKS.clear();
        ENTITIES.clear();
        DELIVERED.clear();
        totalEntries = 0;
        totalBytes = 0;
        lastDrainCode = REL_EMPTY;
        lastDrainSent = 0;
        lastSpawnCommitted = false;
        lastFixupCode = SEND_OK;
    }
}
