package com.teleportnetopt.mixin;

import com.teleportnetopt.compat.CompatCheck;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.diag.MeterRegistry;
import com.teleportnetopt.diag.PacketKind;
import com.teleportnetopt.diag.TeleportMonitor;
import com.teleportnetopt.diag.TeleportSession;
import com.teleportnetopt.opt.DeferredPackets;
import com.teleportnetopt.opt.TeleportAck;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerPlayerConnection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 唯一的注入点：玩家连接的发包出口。
 *
 * <p>为什么选这里而不是 Netty 的 {@code Channel}：
 * 这一层是"发给某个玩家"的语义边界，能直接拿到 {@link ServerPlayer}，
 * 也能干净地取消发包；再往下就是 Krypton 之类模组的地盘，动那里等于和它们抢方向盘。
 * 不碰 {@code Connection} 的 pipeline，也不新增 handler，所以安装/卸载都不影响协议。
 *
 * <p>两个注意点：
 * <ul>
 *   <li>只挂 {@code send(Packet, PacketSendListener)}。单参版本在字节码里就是
 *       委托给这个重载的，挂一个就覆盖全部调用，不必挂两次。</li>
 *   <li>被本模组取消的包由 {@link DeferredPackets} 用 {@code connection.send} 直发，
 *       会绕过这里 —— 那边手动补记了统计，否则快照会少算自己发出去的包。</li>
 * </ul>
 */
@Mixin(ServerGamePacketListenerImpl.class)
public class ServerGamePacketListenerImplMixin {

    /**
     * 记录"刚给这个玩家下发过位置包"，供 {@link TeleportAck} 判断是否已经超过 1 秒。
     *
     * <p>必须挂在 HEAD 且不受 {@code enabled} 开关影响：它是纯粹的时间戳记录，
     * 不做任何拦截，关掉它也只会让确认容错失效，没有别的副作用。
     */
    @Inject(
            method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
            at = @At("HEAD")
    )
    private void tnp$watchPositionPacket(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        if (!(packet instanceof ClientboundPlayerPositionPacket)) {
            return;
        }
        try {
            ServerPlayer player = ((ServerPlayerConnection) (Object) this).getPlayer();
            if (player != null) {
                TeleportAck.markSent(player);
            }
        } catch (Throwable t) {
            // 握手阶段 player 还没挂上；这里只是记录时间戳，失败不影响任何行为
        }
    }

    /**
     * 位置确认观测入口。放在 {@code HEAD}：原版一进方法就按
     * {@code awaitingPositionFromClient} 决定"丢弃移动包"还是"拽回玩家"，
     * 只有在它之前才能看到"待确认目标点是否仍非空"。
     *
     * <p>1.2.0 起这里**只读不写**：不改 {@code awaitingPositionFromClient}，
     * 原版的丢弃 / 重发 / 回滚完全不变。理由见 {@link TeleportAck} 的类注释。
     */
    @Inject(method = "handleMovePlayer", at = @At("HEAD"))
    private void tnp$observeTeleportAck(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        try {
            TeleportAck.observe((ServerGamePacketListenerImpl) (Object) this, packet);
        } catch (Throwable t) {
            // 观测异常绝不能影响移动包处理，否则玩家直接动不了
        }
    }

    @Inject(
            method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void tnp$intercept(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        // 队列只允许服务端主线程访问。服务端未就绪或非主线程一律不读不写任何
        // HashMap/ArrayList/HashSet —— 第三方模组异步发包时不能让它们把队列写坏。
        //
        // 但"不碰队列"不等于"闭着眼睛放行"：原版 Connection.send 在没有连接时
        // 会把包塞进内部 ConcurrentLinkedQueue 永不发出。非主线程这条路径同样要
        // 拦住实体生命周期包，否则 p2 修好的断连边界会被从侧面绕开。
        // 这里只做无锁只读判定（见 cancelOffThreadIfClosed），不查会话、不清队列。
        if (!DeferredPackets.onServerThread()) {
            DeferredPackets.noteOffThreadSend();
            // 总开关关闭 = 本模组完全不介入（与主线程分支的语义保持一致）。
            // 这条判定必须放在取消逻辑之前，否则会出现"关了开关，非主线程仍被 TNP 取消"
            // 的分裂语义：主线程放行、非主线程拦截，用户完全无法预期。
            if (!Settings.get().enabled) {
                return;
            }
            if (cancelOffThreadIfClosed((ServerGamePacketListenerImpl) (Object) this, packet)) {
                DeferredPackets.noteOffThreadClosedCancelled();
                ci.cancel();
            }
            return;
        }
        Settings.Snapshot cfg = Settings.get();
        if (!cfg.enabled) {
            return;
        }

        ServerPlayer player;
        try {
            player = ((ServerPlayerConnection) (Object) this).getPlayer();
        } catch (Throwable t) {
            // 握手阶段 player 还没挂上，或连接已释放；这里静默放行
            return;
        }
        if (player == null) {
            // 握手阶段还没绑定玩家：保持原样放行，不能在这里判连接状态，
            // 否则登录流程的第一步就会被取消。
            return;
        }

        PacketKind kind = PacketKind.classify(packet);

        // 连接已经不可用（逻辑断连 或 通道已关）：实体生命周期包必须取消。
        // 原版 Connection.send 在未连接状态下不会抛异常，而是把包塞进内部队列永不发出，
        // 交给原版等于制造"服务端以为发了、客户端根本没收到"的假象。
        //
        // 这里与 TNP 的发送失败隔离是两件不同的事，必须分开计数：
        //   - 普通断连：对端走了，我们没有发出任何东西，不能记成 SEND_FAILED；
        //   - 失败隔离：我们发不出去，poison 已经清队并断开，计数由 DeferredPackets 负责。
        if (player.hasDisconnected() || !connectionOpen(player)) {
            if (PacketKind.containsEntityLifecycle(packet, 0)) {
                if (TeleportMonitor.entityIsolationActive(player)) {
                    TeleportSession isolated = TeleportMonitor.session(player.getUUID());
                    if (isolated != null) {
                        isolated.entityIsolationBlocked++;
                    }
                    DeferredPackets.noteIsolationCancelled();
                } else {
                    TeleportSession closed = TeleportMonitor.session(player.getUUID());
                    if (closed != null) {
                        closed.entityDisconnectBlocked++;
                    }
                    // 连接已经没了，队列留着只会一直涨；这里顺手清掉（重复调用无副作用）。
                    DeferredPackets.clear(player.getUUID());
                    DeferredPackets.noteDisconnectCancelled();
                }
                ci.cancel();
            }
            return;
        }

        // 三个口径互相校验：按类名（裸 AddEntity）、按分类（已展开 Bundle）、Bundle 总数。
        // 1.2.2 之前只有前两个，都基于"生成包是独立包"的错误前提，所以同时为 0 也看不出问题。
        DeferredPackets.noteIntercept(
                packet.getClass().getName().contains("AddEntity"),
                packet instanceof net.minecraft.network.protocol.BundlePacket<?>);
        if (kind == PacketKind.ENTITY_SPAWN) {
            DeferredPackets.noteSpawnSeen();
        }

        // 发送失败隔离优先级最高：连接已被判定不可信，实体生命周期包一律取消。
        // 放在区块分支之前、且不受 suppress 开关影响 —— 正常溢出降级由
        // entityDeferralYielded 单独表示（它允许直发），两者绝不能共用状态。
        //
        // 这里同样用 containsEntityLifecycle 而不是 kind：混合 Bundle 会被 classify
        // 判成 CHUNK，若不逐个看就会漏掉里面的 Remove，把它当区块包塞进区块队列。
        // 顺序很重要：先问"这个玩家是否在隔离中"（一次 HashMap 查表，绝大多数玩家
        // 直接为 false），再展开 Bundle。反过来会让每个正常玩家的每个包都多走一次
        // Bundle 扫描 —— 那是实打实的热路径开销。
        if (TeleportMonitor.entityIsolationActive(player)
                && PacketKind.containsEntityLifecycle(packet, 0)) {
            TeleportSession isolated = TeleportMonitor.session(player.getUUID());
            if (isolated != null) {
                isolated.entityPacketsSeen++;
                if (kind == PacketKind.ENTITY_SPAWN) {
                    isolated.entitySpawnSeen++;
                }
                isolated.entityIsolationBlocked++;
            }
            DeferredPackets.noteIsolationCancelled();
            ci.cancel();
            return;
        }

        // 计数必须在"确定这包真的发出去"之后做。
        // 早期版本先计数后拦截，导致被拦下的 201 个区块包也被算进发送量，
        // 快照的"区块峰值"永远是 205 而不是 4 —— 优化明明生效了，数据却像没生效。
        if (kind == PacketKind.CHUNK) {
            if (cfg.effectiveChunkBudget() > 0 && !CompatCheck.chunkControlYielded()) {
                // 先问一句"是不是刚传送"：区块包可能在传送的同一 tick 就涌进来，
                // 等 tick 末尾再开窗就晚了，那一批会整包逃过预算。
                TeleportSession session = TeleportMonitor.ensureSessionForBurst(player, cfg);
                if (session != null && session.budgetActive()) {
                    int code = DeferredPackets.enqueueChunk(player,
                            (ClientboundLevelChunkWithLightPacket) packet,
                            cfg.maxQueuedChunks, cfg.instantRadiusBlocks());
                    if (code == DeferredPackets.ENQ_QUEUED) {
                        ci.cancel();
                        return;
                    }
                    // 直通和溢出必须分开记：前者是设计，后者说明队列被打爆了
                    if (code == DeferredPackets.ENQ_INSTANT) {
                        session.instantChunks++;
                    } else {
                        session.overflowChunks++;
                    }
                } else {
                    TeleportMonitor.noteUnthrottledChunk(player.getUUID());
                }
            }
            if (cfg.metricsEnabled) {
                MeterRegistry.record(player, kind);
            }
            return;
        }

        // 实体生命周期：生成 / 数据 / 移动 / 移除必须一起延迟，否则客户端会收到
        // 未知实体的更新，或出现"add 还没放、remove 先到"导致的幽灵实体。
        // 1.2.0 起按原始顺序进同一个队列，释放时顺序不变。
        if (cfg.suppressEntitySpawn
                && cfg.entityTrackSuppressTicks > 0
                && isEntityLifecycle(kind)) {
            TeleportSession session = TeleportMonitor.session(player.getUUID());
            if (session != null) {
                // 计数放在最外层：拦不到时至少能证明"判定被调用过"，否则无从区分
                // "没包可拦" 和 "根本没走到这里"
                session.entityPacketsSeen++;
                if (kind == PacketKind.ENTITY_SPAWN) {
                    session.entitySpawnSeen++;
                }
                if (session.suppressActive()) {
                    if (session.entityDeferralYielded) {
                        // 已达过强制上限并降级：本窗口不再入队，直发即原版行为
                        session.entityQueueRejected++;
                    } else {
                        int code = DeferredPackets.enqueueEntityPacket(player, packet, cfg);
                        switch (code) {
                            case DeferredPackets.ENT_QUEUED -> {
                                session.entityPacketsBlocked++;
                                ci.cancel();
                                return;
                            }
                            case DeferredPackets.ENT_YIELDED -> {
                                // 已按序整体释放并降级，本包直发；降级事件由队列侧计数
                            }
                            case DeferredPackets.ENT_CLOSED -> {
                                // 对端已断：DeferredPackets.send 已确认连接关闭并清空队列。
                                // 原版 Connection.send 在未连接时会把包塞进内部队列永不发出，
                                // 所以这里必须取消，不能"交给原版处理"。
                                session.entityQueueClosed++;
                                session.entityClosedBlocked++;
                                DeferredPackets.noteClosedCancelled();
                                ci.cancel();
                                return;
                            }
                            case DeferredPackets.ENT_FAILED -> {
                                // 释放途中提交失败：队列已被清理、连接已被断开，
                                // 失败隔离已由 DeferredPackets#poison 置位。
                                // 必须取消原包 —— 让原版在坏连接上再发一次，异常会抛进 tick 循环。
                                DeferredPackets.noteFailedCancelled();
                                ci.cancel();
                                return;
                            }
                            default -> {
                                // 不该延迟（移动包但没有待发生成包 / 不可安全展开的 Bundle）
                                session.entityQueueRejected++;
                            }
                        }
                    }
                } else {
                    session.entitySuppressClosed++;
                }
            }
        }

        if (cfg.metricsEnabled) {
            MeterRegistry.record(player, kind);
        }
    }

    /**
     * 非主线程的只读断连判定。
     *
     * <p><b>为什么可以直接读连接状态：</b>原版 {@code Connection#send} 本身就是
     * "任意线程可调用"的方法 —— 它先读 {@code isConnected()}，连通则
     * {@code writeAndFlush}（Netty 线程安全），不连通则把包塞进
     * {@code ConcurrentLinkedQueue}（构造器里就是并发队列）。也就是说，走到这一步的包
     * 无论我们拦不拦，原版都会做同样的读取；我们只是把"连接已关"这一种情况提前判定，
     * 没有引入任何新的访问模式。
     *
     * <p><b>两个信号的可见性并不对等，不能混为一谈：</b>
     * <ul>
     *   <li><b>通道状态是权威信号，有跨线程保证。</b>
     *       {@code Connection#isConnected()} 字节码为 {@code channel != null && channel.isOpen()}；
     *       {@code channel} 全类只在 {@code channelActive} 写一次（构造器不写，也从不置空）；
     *       {@code isOpen()} 一路落到 JDK {@code java.nio.channels.spi.AbstractInterruptibleChannel
     *       #isOpen()}，读的是 {@code private volatile boolean closed}，由同类的
     *       {@code close()} 写入 —— volatile 写读构成 happens-before，
     *       任何线程都能看到"通道已关"。</li>
     *   <li><b>逻辑断连标志是补充信号，<u>没有</u>跨线程保证。</b>
     *       {@code ServerPlayer#hasDisconnected()} 字节码是
     *       {@code getfield disconnected:Z}，该字段声明为普通
     *       {@code private boolean}（非 volatile），全类仅在 {@code disconnect()} 里
     *       {@code putfield}；而 {@code disconnect()} 由
     *       {@code ServerGamePacketListenerImpl#onDisconnect} 在 Netty 事件循环线程调用。
     *       没有锁、没有 Atomic、没有任何 happens-before 边，因此非主线程可能读到
     *       过期的 {@code false}。</li>
     * </ul>
     *
     * <p>结论：<b>只允许"读到 true 就取消"，绝不允许"读到 false 就放行"</b>。
     * 代码结构即按此写：{@code open && !disconnected} 才走快路径。逻辑断连标志只能
     * 额外增加取消，不能成为放行的依据；放行的唯一依据是通道仍然可写。
     *
     * <p><b>已知保护边界（如实记录）：</b>当"逻辑已断连、通道尚未关闭"（例如
     * {@code onDisconnect} 已跑完但 Channel 还没完成 close，或对端半关闭）时，
     * 非主线程可能读到过期的 {@code false} 而放行。此时包会走
     * {@code writeAndFlush} 到一条正在关闭的通道 —— Netty 会丢弃它，
     * 既不进 {@code queue}（因此不会无界增长），也不会造成服务端状态错乱。
     * 这类包本就没有交付可能，代价是"没有显式计数"，不是"制造幽灵实体"。
     * 要彻底消除这个窗口，只能把非主线程发包转交给主线程队列 —— 那属于架构级改动，
     * 已超出本次最小修复范围，且会把异步发包的延迟变成 tick 级抖动。
     *
     * <p><b>刻意不做的事：</b>不查 {@link TeleportMonitor} 的会话/隔离表（{@code HashMap}，
     * 只归主线程）、不清队列、不记 SEND_FAILED。取消动作本身只是回调上的一个标志位，
     * 不共享状态，因此不需要也不允许引入 {@code synchronized}。
     *
     * @return true 表示应取消原包（连接确已不可用，且包含有实体生命周期子包）
     */
    private static boolean cancelOffThreadIfClosed(ServerGamePacketListenerImpl self, Packet<?> packet) {
        ServerPlayer player;
        try {
            player = self.getPlayer();
        } catch (RuntimeException e) {
            return false;
        }
        if (player == null) {
            // 登录/握手阶段玩家还没绑定：保持原样放行，绝不能在这里取消
            return false;
        }

        // 1) 权威信号：通道是否可写（volatile 链，跨线程可见）
        boolean open;
        try {
            Connection conn = player.connection.connection;
            open = conn != null && conn.isConnected();
        } catch (RuntimeException e) {
            // 读不到就当作"不确定"，交给原版；真出异常会被上层转成 CrashReport
            return false;
        }

        // 2) 补充信号：逻辑断连标志（非 volatile，可能过期；只能用来收紧，不能用来放宽）
        boolean disconnected;
        try {
            disconnected = player.hasDisconnected();
        } catch (RuntimeException e) {
            disconnected = false;
        }

        if (open && !disconnected) {
            // 快路径：连接正常，连分类都不做，本包照常直发
            return false;
        }
        // 混合 Bundle 会被 classify 判成 CHUNK，断连保护必须逐个子包看，否则漏掉 Remove
        return PacketKind.containsEntityLifecycle(packet, 0);
    }

    /**
     * 参与实体生命周期延迟的包类型。
     *
     * <p>{@link PacketKind#ENTITY_MOVE} 也在这里，但 {@link DeferredPackets#enqueueEntityPacket}
     * 只在"该实体还有未发的生成包"时才吞它 —— 否则客户端本来就认识这个实体，
     * 延迟移动包只会让画面更卡。吞掉的那些会在出队时用一条绝对位置包校正，
     * 所以既不会位置漂移，队列也不会随移动包膨胀。
     */
    private static boolean isEntityLifecycle(PacketKind kind) {
        return kind == PacketKind.ENTITY_SPAWN
                || kind == PacketKind.ENTITY_DATA
                || kind == PacketKind.ENTITY_MOVE
                || kind == PacketKind.ENTITY_REMOVE;
    }

    /**
     * 通道是否仍然可写。
     *
     * <p>只判 {@code player.hasDisconnected()} 不够：客户端进程被 kill、Krypton 之类
     * 直接关 Channel 的情况下，逻辑标志可能还来不及置位，但通道已经关了。
     * 这时往 {@link Connection#send} 里塞包只会进内部队列，永远不会发出去。
     */
    private static boolean connectionOpen(ServerPlayer player) {
        Connection conn;
        try {
            conn = player.connection.connection;
        } catch (RuntimeException e) {
            return false;
        }
        if (conn == null) {
            return false;
        }
        try {
            return conn.isConnected();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
