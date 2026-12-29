package com.teleportnetopt.diag;

import com.teleportnetopt.config.Settings;

import java.util.UUID;

/**
 * 一次传送的活跃窗口。
 *
 * <p>三个计时器互相独立：区块预算按 {@code teleportWindowTicks} 走，实体抑制按
 * {@code entityTrackSuppressTicks} 走，快照按 {@code snapshotAfterSeconds} 走。
 * 谁先归零谁先停，整个会话在最后一个归零时结束 —— 这样把"优化"和"观测"
 * 的时长解耦，调其中一个不会顺带改掉另一个。
 */
public final class TeleportSession {

    public final UUID playerId;
    public final String playerName;
    public final long startedAt;

    public final String fromDim;
    public final String toDim;
    public final double fromX;
    public final double fromY;
    public final double fromZ;
    public final double toX;
    public final double toY;
    public final double toZ;

    public final long[] before;
    /** 会话开始时的累计总量，结束时相减得到窗口内的真实分布。 */
    final long[] totalAtStart;

    public int budgetTicksLeft;
    public int suppressTicksLeft;
    /**
     * 抑制窗口是否还在"等区块铺完"。
     *
     * <p>1.2.2 及以前抑制从传送那一 tick 就开始倒计时，而区块排空要 2~3 秒、
     * 实体追踪要等区块真正发完才建立，于是 Add 包总在窗口关闭之后才发出 ——
     * 实测 705 个实体判定、0 个生成包，功能从未命中。
     *
     * <p>现在改为：区块队列排空（或等到 {@link #armDeadline}）之后才开始倒计时，
     * 让"抑制"对着玩家真正开始看到实体的那段时间。
     */
    boolean suppressArmed = true;
    /** 强制解除等待的 tick 上限（相对 {@link #drainTicks}），防止连续传送把窗口无限挂起。 */
    int armDeadline;
    int afterTicksLeft;
    /** 预算窗口到期后，为了排空积压而继续节流的 tick 数。 */
    int drainExtensionTicks;

    public int peakPerTick;
    public int peakKind = -1;

    /** 逐类型的 tick 峰值。判断"区块是不是一瞬间糊下来"只看总包数是不够的。 */
    public final int[] peakByKind = new int[PacketKind.count()];
    /** 采样用的复用数组，避免每 tick 分配。 */
    final int[] sampleScratch = new int[PacketKind.count()];

    public int queuedChunks;
    public int deferredEntities;
    /**
     * 本次会话结束时因"连续传送"而清理掉的旧区块包数。
     *
     * <p>跨维度时是整批丢弃（客户端会清空所有区块，旧包发过去只会变成视距外的幽灵区块）；
     * 同维度时只裁掉新视距之外的部分。分开记是因为两者的含义完全不同 ——
     * 前者是协议上必须丢，后者是省预算，排查时不能混为一谈。
     */
    public int droppedChunks;
    /** 连续传送时被清理掉的旧实体包数（同维度是立即放出，跨维度才丢弃）。 */
    public int droppedEntities;
    /**
     * 直通半径内立即发送的区块包数。
     *
     * <p>这一项不是"漏过"—— 脚下 7x7 必须立刻到，否则客户端按空气算物理。
     * 单列出来是为了让"区块峰值 96 &gt; 预算 10"这种情况有据可查：
     * 直通量本来就允许超过预算，真正要盯的是 {@link #overflowChunks}。
     */
    public int instantChunks;
    /** 队列已满而被迫立即发送的区块包数。非 0 说明队列被打爆，尖峰回来了。 */
    public int overflowChunks;
    /** 窗口内进入实体延迟判定的包数（含未被拦截的）。0 说明判定根本没被调用。 */
    public int entityPacketsSeen;
    /**
     * 其中属于"生成"（Add）的包数。
     *
     * <p>单独计数是因为它决定了"拦不到"的性质：生成包为 0 说明这些包根本没走到拦截点
     * （原版在别的时机/别的路径就发出去了），生成包 &gt; 0 而拦截为 0 才说明是我们的判定写错了。
     * 没有这个数就只能靠猜。
     */
    public int entitySpawnSeen;
    /** 其中真正入队（被取消发送）的包数。 */
    public int entityPacketsBlocked;
    /** 判定走到但抑制窗口已到期而直发的包数（seen - blocked 的一部分）。 */
    public int entitySuppressClosed;
    /** 抑制窗口有效、但队列拒绝收纳而直发的包数。>0 说明是队列策略在放行，不是窗口没开。 */
    public int entityQueueRejected;
    /**
     * 实体队列达到强制上限后，本窗口是否已降级为直发。
     *
     * <p>置位后该玩家的实体包不再入队 —— 因为队列在降级时已被按序整体释放，
     * 此时"直发"就是原版行为，顺序天然正确。这是"降级后必然安全"的根据。
     */
    public boolean entityDeferralYielded;
    /** 因达到上限而降级的次数（一个窗口通常只会有一次）。 */
    public int entityQueueYielded;
    /** 因连接已关闭而放弃排队的包数。 */
    public int entityQueueClosed;
    /**
     * 因提交失败进入保守处理（清队 + 断开连接）的包数。
     *
     * <p>与 {@link #entityQueueClosed} 分开：那个是"对端先断了"，这个是"我们发不出去"。
     * 混在一起就永远分不清是网络掉了还是我们自己的状态管理出了问题。
     */
    public int entitySendFailed;
    /**
     * 因"发送失败隔离"而取消的实体生命周期包数。
     *
     * <p>与 {@link #entityQueueRejected}（正常溢出降级后的直发）分开：
     * 这个计数只能来自失败隔离，出现即说明连接已被判定不可信，原包没有交给原版。
     */
    public int entityIsolationBlocked;
    /** 因 {@code ENT_CLOSED}（对端已断）而取消的原包数。与发送失败分开计。 */
    public int entityClosedBlocked;
    /**
     * 因普通断连（hasDisconnected / 通道已关）在 Mixin 出口被取消的实体包数。
     *
     * <p>既不是溢出降级，也不是发送失败：对端已经走了，我们什么都没发。
     * 三者混在一起就永远说不清"这一窗口到底是我们处理错了还是玩家自己走了"。
     */
    public int entityDisconnectBlocked;
    /** 本窗口内该玩家实体队列的峰值条目数。 */
    public int entityPeakQueued;
    /** 已经用于排空队列的 tick 数。速率按"剩余队列 / 剩余时间"算，靠它倒计时。 */
    int drainTicks;
    /** 队列第一次非空 / 最后一次非空时的 drainTicks，两者之差才是"地形多久全部到位"。 */
    int firstChunkAt = -1;
    int lastChunkAt;
    /** 本窗口实际用过的最大每 tick 放行量，用来核对自适应有没有失控。 */
    int peakDrainPerTick;

    /** 窗口开始时的全局实体计数，结束时相减得到窗口内的真实值。 */
    long heldRemovalsAtStart;
    long deliveredRemovalsAtStart;
    long cancelledSpawnsAtStart;

    /**
     * 观测窗口（后 N 秒）走完那一刻冻结的分布。
     *
     * <p>不冻结的话，排空积压可能再拖十几秒，那些包会算进"后 5 秒"，
     * 让快照显示的数字比实际窗口大三倍 —— 管理员会以为优化没生效。
     */
    long[] frozenAfter;

    TeleportSession(UUID playerId, String playerName, long startedAt,
                    String fromDim, String toDim,
                    double fromX, double fromY, double fromZ,
                    double toX, double toY, double toZ,
                    long[] before, long[] totalAtStart,
                    Settings.Snapshot cfg) {
        this.playerId = playerId;
        this.playerName = playerName;
        this.startedAt = startedAt;
        this.fromDim = fromDim;
        this.toDim = toDim;
        this.fromX = fromX;
        this.fromY = fromY;
        this.fromZ = fromZ;
        this.toX = toX;
        this.toY = toY;
        this.toZ = toZ;
        this.before = before;
        this.totalAtStart = totalAtStart;
        this.budgetTicksLeft = cfg.windowTicks();
        this.suppressTicksLeft = Math.max(0, cfg.entityTrackSuppressTicks);
        // 一直等不到区块排空时（连续传送 / 队列溢出）也要有个上限，否则窗口永不开始。
        this.armDeadline = cfg.windowTicks() + 60;
        // 没有实体抑制需求时直接置为已解除，避免 suppressActive 永远返回 false 却还挂着状态
        this.suppressArmed = this.suppressTicksLeft > 0;
        this.afterTicksLeft = Math.max(1, cfg.snapshotAfterSeconds * 20);
    }

    public boolean budgetActive() {
        return budgetTicksLeft > 0;
    }

    /** 是否正在抑制实体追踪：必须"已经解除等待"且"还有剩余 tick"。 */
    public boolean suppressActive() {
        return !suppressArmed && suppressTicksLeft > 0;
    }

    /**
     * 由 tick 循环每 tick 调一次：区块排空或超时后解除等待。
     *
     * @param chunksDrained 当前区块队列是否已空
     */
    void armSuppressIfReady(boolean chunksDrained) {
        if (suppressArmed && suppressTicksLeft > 0 && (chunksDrained || drainTicks >= armDeadline)) {
            suppressArmed = false;
        }
    }

    /** 是否还在等区块排空（诊断用）。 */
    public boolean suppressWaiting() {
        return suppressArmed && suppressTicksLeft > 0;
    }

    boolean finished() {
        return budgetTicksLeft <= 0 && suppressTicksLeft <= 0 && afterTicksLeft <= 0;
    }

    long[] afterFrom(long[] totalNow) {
        long[] out = new long[totalNow.length];
        for (int i = 0; i < totalNow.length; i++) {
            out[i] = Math.max(0, totalNow[i] - totalAtStart[i]);
        }
        return out;
    }

    void freezeAfter(long[] totalNow) {
        this.frozenAfter = afterFrom(totalNow);
    }
}
