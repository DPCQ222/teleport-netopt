package com.teleportnetopt.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.teleportnetopt.compat.CompatCheck;
import com.teleportnetopt.config.Settings;
import com.teleportnetopt.diag.MeterRegistry;
import com.teleportnetopt.diag.PacketKind;
import com.teleportnetopt.diag.SnapshotStore;
import com.teleportnetopt.diag.TeleportMonitor;
import com.teleportnetopt.diag.TeleportSnapshot;
import com.teleportnetopt.opt.DeferredPackets;
import com.teleportnetopt.opt.FaultInject;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

/**
 * {@code /tnp} —— 运维用的三条命令。默认要求权限等级 2（OP），
 * 普通玩家看不到也打不出，避免有人拿它探测别人的传送行为。
 */
public final class TnpCommand {

    private static final int MAX_CHAT_LINES = 40;

    private TnpCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("tnp")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("status")
                        .executes(ctx -> status(ctx.getSource())))
                .then(Commands.literal("reload")
                        .executes(ctx -> reload(ctx.getSource())))
                .then(Commands.literal("net")
                        .executes(ctx -> net(ctx.getSource())))
                .then(Commands.literal("dump")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> dump(ctx.getSource(),
                                        StringArgumentType.getString(ctx, "player")))))
                // 仅当故障注入开启时注册：生产环境这些命令根本不存在
                .then(Commands.literal("test")
                        .requires(src -> FaultInject.active())
                        .then(Commands.literal("remove")
                                .then(Commands.argument("targets", EntityArgument.entities())
                                        .executes(ctx -> testRemove(ctx.getSource(),
                                                EntityArgument.getEntities(ctx, "targets")))))
                        .then(Commands.literal("isolate")
                                .then(Commands.literal("on").executes(ctx -> testIsolate(ctx.getSource(), true)))
                                .then(Commands.literal("off").executes(ctx -> testIsolate(ctx.getSource(), false))))
                        .then(Commands.literal("bundle")
                                .then(Commands.argument("id", IntegerArgumentType.integer(0))
                                        .then(Commands.argument("subs", IntegerArgumentType.integer(0, 5000))
                                                .executes(ctx -> testBundle(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "id"),
                                                        IntegerArgumentType.getInteger(ctx, "subs"))))))
                        .then(Commands.literal("chunks")
                                .then(Commands.argument("count", IntegerArgumentType.integer(1, 64))
                                        .executes(ctx -> testChunks(ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "count")))))
                        .then(Commands.literal("holdremove")
                                .then(Commands.argument("held", IntegerArgumentType.integer(1, 256))
                                        .then(Commands.argument("immediate", IntegerArgumentType.integer(1, 64))
                                                .executes(ctx -> testHoldRemove(ctx.getSource(),
                                                        IntegerArgumentType.getInteger(ctx, "held"),
                                                        IntegerArgumentType.getInteger(ctx, "immediate"),
                                                        false)))
                                        .then(Commands.literal("packet")
                                                .then(Commands.argument("immediate", IntegerArgumentType.integer(1, 64))
                                                        .executes(ctx -> testHoldRemove(ctx.getSource(),
                                                                IntegerArgumentType.getInteger(ctx, "held"),
                                                                IntegerArgumentType.getInteger(ctx, "immediate"),
                                                                true))))))
                        .then(Commands.literal("drainchunks")
                                .executes(ctx -> testDrainChunks(ctx.getSource())))
                        .then(Commands.literal("flushchunks")
                                .executes(ctx -> testFlushChunks(ctx.getSource())))
                        .then(Commands.literal("closed")
                                .executes(ctx -> testClosed(ctx.getSource())))
                        .then(Commands.literal("raw")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("kind", StringArgumentType.word())
                                                .executes(ctx -> testRaw(ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "target"),
                                                        StringArgumentType.getString(ctx, "kind"))))))
                        .then(Commands.literal("disconnect")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                .executes(ctx -> testDisconnect(ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "target"),
                                                        StringArgumentType.getString(ctx, "mode"))))))
                        .then(Commands.literal("normalclose")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                .executes(ctx -> testNormalClose(ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "target"),
                                                        StringArgumentType.getString(ctx, "mode"))))))
                        .then(Commands.literal("offthread")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("kind", StringArgumentType.word())
                                                .then(Commands.argument("mode", StringArgumentType.word())
                                                        .executes(ctx -> testOffThread(ctx.getSource(),
                                                                EntityArgument.getPlayer(ctx, "target"),
                                                                StringArgumentType.getString(ctx, "kind"),
                                                                StringArgumentType.getString(ctx, "mode")))))))
                        .then(Commands.literal("bundlecase")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("case", StringArgumentType.word())
                                                .then(Commands.argument("mode", StringArgumentType.word())
                                                        .executes(ctx -> testBundleCase(ctx.getSource(),
                                                                EntityArgument.getPlayer(ctx, "target"),
                                                                StringArgumentType.getString(ctx, "case"),
                                                                StringArgumentType.getString(ctx, "mode")))))))));
    }

    /**
     * 测试专用：把多个实体 id 打进<b>一个</b> Remove 包发出去。
     *
     * <p>为什么需要它：反编译确认 1.20.1 的 {@code ServerEntity#removePairing} 永远只发
     * 单 id 包，所以"多 id 混合 Remove"这条分支在纯原版场景下根本构造不出来，
     * 而它正是 {@code holdRemove} 即时批失败路径的唯一入口。命令只在
     * {@link FaultInject#active()} 为真时注册，不会进入生产。
     */
    private static int testRemove(CommandSourceStack src, Collection<? extends Entity> targets) {
        ServerPlayer player = src.getPlayer();
        if (player == null || targets.isEmpty()) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行，且至少选中一个实体"));
            return 0;
        }
        int[] ids = targets.stream().mapToInt(Entity::getId).toArray();
        player.connection.send(new ClientboundRemoveEntitiesPacket(ids));
        src.sendSuccess(() -> Component.literal("[TNP][TEST] 已发送单包多 id 移除：" + ids.length + " 个"), false);
        return 1;
    }

    /** 测试专用：手工打开/关闭发送失败隔离（与 SEND_FAILED 走同一状态）。 */
    private static int testIsolate(CommandSourceStack src, boolean on) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        if (on) {
            TeleportMonitor.markEntityIsolation(player);
        } else {
            TeleportMonitor.clearEntityIsolation(player.getUUID());
        }
        src.sendSuccess(() -> Component.literal("[TNP][TEST] 发送失败隔离 " + (on ? "开启" : "关闭")
                + "（当前隔离玩家 " + TeleportMonitor.isolationCount() + "）"), false);
        return 1;
    }

    /**
     * 测试专用：构造一个只含同 id 子包的大 Bundle，走真实的
     * {@link DeferredPackets#enqueueEntityPacket} 容量判定路径。
     *
     * <p>{@code subs} 个移动包用于把估算字节推到 Bundle 上限（65536），
     * 实体本身不需要真实存在 —— 出队时 {@code getEntity} 返回 null 会按"已消失"跳过，
     * 不会真的往客户端发几十 KB。id 使用高位假 id，避免撞上真实实体。
     */
    private static int testBundle(CommandSourceStack src, int id, int subs) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        List<Packet<ClientGamePacketListener>> parts = new ArrayList<>(subs + 1);
        parts.add(new ClientboundAddEntityPacket(id, UUID.randomUUID(),
                player.getX(), player.getY(), player.getZ(), 0.0F, 0.0F,
                EntityType.ARMOR_STAND, 0, Vec3.ZERO, 0.0D));
        for (int i = 0; i < subs; i++) {
            parts.add(new ClientboundSetEntityMotionPacket(id, Vec3.ZERO));
        }
        ClientboundBundlePacket bundle = new ClientboundBundlePacket(parts);
        int beforeEntries = DeferredPackets.queuedEntitiesTotal();
        long beforeBytes = DeferredPackets.entityBytes();
        int code = DeferredPackets.enqueueEntityPacket(player, bundle, Settings.get());
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] bundle id=%d subs=%d → %s；在队 %d→%d，估算字节 %d→%d（上限 %d）",
                id, subs, resultName(code), beforeEntries, DeferredPackets.queuedEntitiesTotal(),
                beforeBytes, DeferredPackets.entityBytes(), Settings.get().entityQueue.maxBytes)), false);
        return 1;
    }

    /**
     * 测试专用：先放 {@code held} 个待发生成（假 id），再构造一个包含它们
     * （held）+ {@code immediate} 个无待发生成 id 的单包移除，直接走
     * {@link DeferredPackets#enqueueEntityPacket} 的 holdRemove 路径。
     *
     * <p>用于验证容量判定发生在任何 laneAdd/发送之前：预计值 = held + immediate。
     */
    private static int testHoldRemove(CommandSourceStack src, int held, int immediate, boolean viaPacket) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        for (int i = 0; i < held; i++) {
            int id = 9_100_000 + i;
            List<Packet<ClientGamePacketListener>> parts = new ArrayList<>(1);
            parts.add(new ClientboundAddEntityPacket(id, UUID.randomUUID(),
                    player.getX(), player.getY(), player.getZ(), 0.0F, 0.0F,
                    EntityType.ARMOR_STAND, 0, Vec3.ZERO, 0.0D));
            int c = DeferredPackets.enqueueEntityPacket(player, new ClientboundBundlePacket(parts), Settings.get());
            if (c != DeferredPackets.ENT_QUEUED) {
                src.sendFailure(Component.literal("[TNP][TEST] 预置第 " + i + " 条失败：" + resultName(c)));
                return 0;
            }
        }
        int[] ids = new int[held + immediate];
        for (int i = 0; i < held; i++) {
            ids[i] = 9_100_000 + i;
        }
        for (int i = 0; i < immediate; i++) {
            ids[held + i] = 9_200_000 + i;
        }
        int beforeOverflow = (int) DeferredPackets.overflowEvents();
        int beforeRemoveFail = (int) DeferredPackets.removeSendFailed();
        int beforeDelivered = DeferredPackets.deliveredCount(player.getUUID());
        int beforeClosedCancel = (int) DeferredPackets.closedCancelled();
        int code;
        if (viaPacket) {
            // 走完整链路：Mixin → enqueueEntityPacket → holdRemove → 取消原包。
            // 返回值不可见，用"关闭取消/隔离取消"以及队列变化判断结果。
            player.connection.send(new ClientboundRemoveEntitiesPacket(ids));
            code = Integer.MIN_VALUE;
        } else {
            code = DeferredPackets.enqueueEntityPacket(
                    player, new ClientboundRemoveEntitiesPacket(ids), Settings.get());
        }
        int afterOverflow = (int) DeferredPackets.overflowEvents();
        int afterRemoveFail = (int) DeferredPackets.removeSendFailed();
        final int resultCode = code;
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] holdRemove(%s) held=%d immediate=%d → %s；溢出 %d→%d，移除失败 %d→%d；"
                        + "已投递记录 %d→%d；关闭取消 %d→%d；在队 %d，估算字节 %d",
                viaPacket ? "packet" : "direct", held, immediate,
                viaPacket ? "经 Mixin" : resultName(resultCode),
                beforeOverflow, afterOverflow,
                beforeRemoveFail, afterRemoveFail,
                beforeDelivered, DeferredPackets.deliveredCount(player.getUUID()),
                beforeClosedCancel, (int) DeferredPackets.closedCancelled(),
                DeferredPackets.queuedEntities(player.getUUID()), DeferredPackets.entityBytes())), false);
        return 1;
    }

    /** 测试专用：把当前区块的真实区块包直接塞进队列（不依赖传送窗口）。 */
    private static int testChunks(CommandSourceStack src, int count) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        ServerLevel level = (ServerLevel) player.level();
        LevelChunk chunk = level.getChunk(player.chunkPosition().x, player.chunkPosition().z);
        ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(
                chunk, level.getLightEngine(), null, null);
        int queued = 0;
        for (int i = 0; i < count; i++) {
            if (DeferredPackets.enqueueChunk(player, packet, 4096, 0.0D) == DeferredPackets.ENQ_QUEUED) {
                queued++;
            }
        }
        final int queuedCount = queued;
        src.sendSuccess(() -> Component.literal("[TNP][TEST] 已入队区块包 " + queuedCount + " 个，当前在队 "
                + DeferredPackets.queuedChunks(player.getUUID())), false);
        return 1;
    }

    private static int testDrainChunks(CommandSourceStack src) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        int before = DeferredPackets.queuedChunks(player.getUUID());
        int sent = DeferredPackets.drainChunks(player, 4096, false);
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] drainChunks 返回 %d；在队 %d→%d，失败 %d 次/清理 %d 条",
                sent, before, DeferredPackets.queuedChunks(player.getUUID()),
                DeferredPackets.chunkSendFailures(), DeferredPackets.chunkFailedDrops())), false);
        return 1;
    }

    private static int testFlushChunks(CommandSourceStack src) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        int before = DeferredPackets.queuedChunks(player.getUUID());
        int sent = DeferredPackets.flushChunks(player);
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] flushChunks 返回 %d；在队 %d→%d，失败 %d 次/清理 %d 条",
                sent, before, DeferredPackets.queuedChunks(player.getUUID()),
                DeferredPackets.chunkSendFailures(), DeferredPackets.chunkFailedDrops())), false);
        return 1;
    }

    /**
     * 测试专用：模拟 {@code ENT_CLOSED}。
     *
     * <p>先入队一个待发生成（idA），断开连接，再发一个同时包含 idA（held）与 idB
     * （immediate）的移除包。holdRemove 必须识别连接关闭、清队并返回 ENT_CLOSED，
     * Mixin 必须取消原包。同时读出 {@code Connection} 内部队列长度，证明没有落入原版队列。
     */
    private static int testClosed(CommandSourceStack src) {
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要以玩家身份执行"));
            return 0;
        }
        if (TeleportMonitor.session(player.getUUID()) == null) {
            src.sendFailure(Component.literal("[TNP][TEST] 需要先传送一次以建立窗口"));
            return 0;
        }
        int idA = 9_000_001;
        int idB = 9_000_002;
        List<Packet<ClientGamePacketListener>> parts = new ArrayList<>(2);
        parts.add(new ClientboundAddEntityPacket(idA, UUID.randomUUID(),
                player.getX(), player.getY(), player.getZ(), 0.0F, 0.0F,
                EntityType.ARMOR_STAND, 0, Vec3.ZERO, 0.0D));
        DeferredPackets.enqueueEntityPacket(player, new ClientboundBundlePacket(parts), Settings.get());

        int blockedBefore = (int) DeferredPackets.closedCancelled();
        int queueBefore = connQueueSize(player);
        Connection conn = player.connection.connection;
        if (conn != null) {
            conn.disconnect(Component.literal("TNP test: closed path"));
        }
        try {
            player.connection.send(new ClientboundRemoveEntitiesPacket(idA, idB));
        } catch (RuntimeException e) {
            src.sendFailure(Component.literal("[TNP][TEST] 发送时抛异常（不应发生）：" + e));
            return 0;
        }
        int blockedAfter = (int) DeferredPackets.closedCancelled();
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] ENT_CLOSED：原包取消 %d→%d（应 +1），Connection 内部队列 %d→%d，剩余实体 %d",
                blockedBefore, blockedAfter, queueBefore, connQueueSize(player),
                DeferredPackets.queuedEntities(player.getUUID()))), false);
        return 1;
    }

    /**
     * 测试专用：把一个真实的实体生命周期包直接打到目标玩家的发包出口。
     *
     * <p>用来验证"普通断连必须取消"：判定是否取消不看日志，而看
     * {@link Connection} 内部队列有没有增长 —— 原版在未连接状态下会静默入队，
     * 队列 +1 就说明包被放行进了那个黑洞。
     */
    private static int testRaw(CommandSourceStack src, ServerPlayer target, String kind) {
        int id = 9_300_001;
        Packet<?> packet;
        try {
            packet = entityPacket(kind, id, target);
        } catch (IllegalArgumentException e) {
            src.sendFailure(Component.literal("[TNP][TEST] kind 只能是 spawn / data / remove"));
            return 0;
        }
        int beforeClosed = (int) DeferredPackets.closedCancelled();
        int beforeDisc = (int) DeferredPackets.disconnectCancelled();
        int beforeIso = (int) DeferredPackets.isolationCancelled();
        int queueBefore = connQueueSize(target);
        boolean hasDisc = target.hasDisconnected();
        Connection conn = target.connection.connection;
        boolean open = conn != null && conn.isConnected();
        String error = "无";
        try {
            target.connection.send(packet);
        } catch (RuntimeException e) {
            error = e.toString();
        }
        final String err = error;
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] raw %s → %s：hasDisconnected=%s isConnected=%s；取消 隔离 %d→%d / "
                        + "关闭 %d→%d / 断连 %d→%d；Connection 内部队列 %d→%d；异常 %s",
                kind, target.getGameProfile().getName(), hasDisc, open,
                beforeIso, (int) DeferredPackets.isolationCancelled(),
                beforeClosed, (int) DeferredPackets.closedCancelled(),
                beforeDisc, (int) DeferredPackets.disconnectCancelled(),
                queueBefore, connQueueSize(target), err)), false);
        return 1;
    }

    /**
     * 测试专用：制造普通断连后，<b>同一 tick 内</b>依次打出 spawn / data / remove。
     *
     * <p>为什么要放在一条命令里：置位断连标志后，服务端可能在一两 tick 内把玩家移除，
     * 分三条命令执行会变成"测的是玩家已经不在的情况"。一条命令内三连发是唯一可控的时序。
     */
    private static int testNormalClose(CommandSourceStack src, ServerPlayer target, String mode) {
        Connection conn = target.connection.connection;
        switch (mode) {
            case "flag" -> target.disconnect();
            case "channel" -> {
                if (conn == null) {
                    src.sendFailure(Component.literal("[TNP][TEST] 该玩家没有 Connection"));
                    return 0;
                }
                conn.disconnect(Component.literal("TNP test: normal disconnect"));
            }
            default -> {
                src.sendFailure(Component.literal("[TNP][TEST] mode 只能是 flag / channel"));
                return 0;
            }
        }
        String name = target.getGameProfile().getName();
        boolean hasDisc = target.hasDisconnected();
        boolean open = conn != null && conn.isConnected();
        StringBuilder sb = new StringBuilder(String.format(
                "[TNP][TEST] 普通断连(%s) hasDisconnected=%s isConnected=%s | ", mode, hasDisc, open));
        int id = 9_300_001;
        for (String kind : new String[]{"spawn", "data", "remove"}) {
            int queueBefore = connQueueSize(target);
            int closedBefore = (int) DeferredPackets.closedCancelled();
            int discBefore = (int) DeferredPackets.disconnectCancelled();
            int isoBefore = (int) DeferredPackets.isolationCancelled();
            String err = "无";
            try {
                target.connection.send(entityPacket(kind, id, target));
            } catch (RuntimeException e) {
                err = e.toString();
            }
            sb.append(String.format("%s[队列 %d→%d 断连 %d→%d 关闭 %d→%d 隔离 %d→%d 异常 %s] ",
                    kind, queueBefore, connQueueSize(target),
                    discBefore, (int) DeferredPackets.disconnectCancelled(),
                    closedBefore, (int) DeferredPackets.closedCancelled(),
                    isoBefore, (int) DeferredPackets.isolationCancelled(), err));
        }
        final String out = sb.toString();
        src.sendSuccess(() -> Component.literal(out), false);
        return 1;
    }

    /**
     * 测试专用：从<b>真实非主线程</b>调用 {@code ServerGamePacketListenerImpl#send}。
     *
     * <p>线程是命令自己起的一条普通线程，不是服务端主线程 —— 这正是
     * {@code onServerThread()} 判为 false 的那条路径。线程体内只做一次 send，
     * 不读不写任何 TNP 队列；计数全部由主线程在 join 之后读取，避免测试本身
     * 制造跨线程访问。
     *
     * <p>mode：{@code live} 连接正常；{@code channel} 先关通道（物理断连）；
     * {@code flag} 只置逻辑断连标志（通道还在）。
     */
    private static int testOffThread(CommandSourceStack src, ServerPlayer target, String kind, String mode) {
        Packet<?> packet;
        try {
            packet = entityPacket(kind, 9_400_001, target);
        } catch (IllegalArgumentException e) {
            src.sendFailure(Component.literal("[TNP][TEST] kind 只能是 spawn / data / remove / bundle"));
            return 0;
        }
        Connection conn = target.connection.connection;
        switch (mode) {
            case "live" -> {
            }
            case "channel" -> {
                if (conn == null) {
                    src.sendFailure(Component.literal("[TNP][TEST] 该玩家没有 Connection"));
                    return 0;
                }
                conn.disconnect(Component.literal("TNP test: offthread closed"));
            }
            case "flag" -> target.disconnect();
            default -> {
                src.sendFailure(Component.literal("[TNP][TEST] mode 只能是 live / channel / flag"));
                return 0;
            }
        }

        long offBefore = DeferredPackets.offThreadSends();
        long cancelBefore = DeferredPackets.offThreadClosedCancelled();
        long failBefore = DeferredPackets.sendFailures();
        int queuedBefore = DeferredPackets.queuedEntitiesTotal();
        long bytesBefore = DeferredPackets.entityBytes();
        int qBefore = connQueueSize(target);

        boolean[] wasServerThread = new boolean[1];
        Throwable[] error = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                wasServerThread[0] = DeferredPackets.onServerThread();
                target.connection.send(packet);
            } catch (Throwable t) {
                error[0] = t;
            }
        }, "tnp-offthread-test");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        final boolean alive = worker.isAlive();

        String name = target.getGameProfile().getName();
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] offthread %s %s → %s：线程内 onServerThread=%s，线程结束=%s；"
                        + "非主线程 %d→%d（断连取消 %d→%d）；发送失败 %d→%d；"
                        + "TNP 队列 %d→%d 条 / %d→%d 字节；Connection 内部队列 %d→%d；异常 %s",
                kind, mode, name, wasServerThread[0], !alive,
                offBefore, DeferredPackets.offThreadSends(),
                cancelBefore, DeferredPackets.offThreadClosedCancelled(),
                failBefore, DeferredPackets.sendFailures(),
                queuedBefore, DeferredPackets.queuedEntitiesTotal(),
                bytesBefore, DeferredPackets.entityBytes(),
                qBefore, connQueueSize(target),
                error[0] == null ? "无" : error[0].toString())), false);
        return 1;
    }

    /**
     * 测试专用：把一个<b>指定形状</b>的 Bundle 打到目标玩家的发包出口。
     *
     * <p>用来验证"断连保护是否逐个子包检查"。判据有三个，必须同时对上：
     * <ol>
     *   <li>{@link PacketKind#classify} 给出的分类 —— 证明老口径会漏（例如 {@code CHUNK}）；</li>
     *   <li>{@link PacketKind#containsEntityLifecycle} 的布尔结果 —— 证明新口径命中；</li>
     *   <li>取消计数与 {@code Connection} 内部队列长度 —— 证明包确实没进黑洞。</li>
     * </ol>
     *
     * <p>case 取值：{@code spawn} / {@code data} / {@code remove} / {@code mixed} /
     * {@code chunkfirst} / {@code late} / {@code nested} / {@code deep} / {@code plain}。
     * mode 取值：{@code live}（连接正常）/ {@code flag}（逻辑断连）/ {@code channel}（通道关闭）。
     */
    private static int testBundleCase(CommandSourceStack src, ServerPlayer target, String testCase, String mode) {
        Packet<?> packet;
        try {
            packet = bundleCasePacket(testCase, target);
        } catch (IllegalArgumentException e) {
            src.sendFailure(Component.literal("[TNP][TEST] case 只能是 spawn / data / remove / mixed / "
                    + "chunkfirst / late / nested / deep / plain"));
            return 0;
        }
        // 两个判定都是纯函数，先算好再动连接状态，避免"看到的是断连后的结果"这种歧义
        PacketKind classified = PacketKind.classify(packet);
        boolean contains = PacketKind.containsEntityLifecycle(packet, 0);

        Connection conn = target.connection.connection;
        switch (mode) {
            case "live" -> {
            }
            case "flag" -> target.disconnect();
            case "channel" -> {
                if (conn == null) {
                    src.sendFailure(Component.literal("[TNP][TEST] 该玩家没有 Connection"));
                    return 0;
                }
                conn.disconnect(Component.literal("TNP test: bundlecase"));
                // 通道关闭是 Netty 线程上的异步动作；这里等它真的落地，
                // 否则测到的是"还没关"，与 isConnected() 的时序无关。
                // 只在测试命令里等，生产路径没有任何等待。
                for (int i = 0; i < 200 && conn.isConnected(); i++) {
                    try {
                        Thread.sleep(1L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            default -> {
                src.sendFailure(Component.literal("[TNP][TEST] mode 只能是 live / flag / channel"));
                return 0;
            }
        }
        boolean hasDisc = target.hasDisconnected();
        boolean open = conn != null && conn.isConnected();
        int queueBefore = connQueueSize(target);
        int discBefore = (int) DeferredPackets.disconnectCancelled();
        int closedBefore = (int) DeferredPackets.closedCancelled();
        int isoBefore = (int) DeferredPackets.isolationCancelled();
        String error = "无";
        try {
            target.connection.send(packet);
        } catch (RuntimeException e) {
            error = e.toString();
        }
        final String err = error;
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] bundlecase %s %s：hasDisconnected=%s isConnected=%s；"
                        + "classify=%s contains=%s；取消 断连 %d→%d / 关闭 %d→%d / 隔离 %d→%d；"
                        + "Connection 内部队列 %d→%d；异常 %s",
                testCase, mode, hasDisc, open, classified, contains,
                discBefore, (int) DeferredPackets.disconnectCancelled(),
                closedBefore, (int) DeferredPackets.closedCancelled(),
                isoBefore, (int) DeferredPackets.isolationCancelled(),
                queueBefore, connQueueSize(target), err)), false);
        return 1;
    }

    /**
     * 按 case 拼出一个 Bundle。全部用真实包对象，不走任何 mock ——
     * 只有真实对象才能保证 {@code instanceof} 判定与线上完全一致。
     */
    private static Packet<?> bundleCasePacket(String testCase, ServerPlayer target) {
        int id = 9_500_001;
        List<Packet<ClientGamePacketListener>> parts = new ArrayList<>();
        switch (testCase) {
            case "spawn" -> parts.add(spawnPacket(id, target));
            case "data" -> parts.add(new ClientboundSetEntityDataPacket(id, List.of()));
            case "remove" -> parts.add(new ClientboundRemoveEntitiesPacket(id));
            case "mixed" -> {
                // 实体包 + 区块包混在一起：classify 因为"最重"会返回 CHUNK
                parts.add(chunkPacket(target));
                parts.add(spawnPacket(id, target));
                parts.add(new ClientboundSetEntityDataPacket(id, List.of()));
            }
            case "chunkfirst" -> {
                // 区块包在前、Remove 在最后：老口径 100% 判成 CHUNK，Remove 被彻底漏掉
                parts.add(chunkPacket(target));
                parts.add(new ClientboundForgetLevelChunkPacket(target.chunkPosition().x, target.chunkPosition().z));
                parts.add(new ClientboundRemoveEntitiesPacket(id));
            }
            case "late" -> {
                // Remove 位于第 17 项：越过 classify 的 16 项上限
                for (int i = 0; i < 16; i++) {
                    parts.add(new ClientboundSetTimePacket(1_000L + i, 1_000L + i, false));
                }
                parts.add(new ClientboundRemoveEntitiesPacket(id));
            }
            case "nested" -> {
                List<Packet<ClientGamePacketListener>> inner = new ArrayList<>(1);
                inner.add(new ClientboundRemoveEntitiesPacket(id));
                parts.add(new ClientboundBundlePacket(inner));
            }
            case "deep" -> {
                // 嵌套到超过 MAX_BUNDLE_DEPTH：必须走"保守命中"分支
                Packet<ClientGamePacketListener> cursor = new ClientboundRemoveEntitiesPacket(id);
                for (int i = 0; i <= PacketKind.MAX_BUNDLE_DEPTH + 1; i++) {
                    List<Packet<ClientGamePacketListener>> one = new ArrayList<>(1);
                    one.add(cursor);
                    cursor = new ClientboundBundlePacket(one);
                }
                parts.add(cursor);
            }
            case "plain" -> {
                // 非 Bundle 的裸 Remove，作为"不该因 Bundle 改造而改变"的对照
                return new ClientboundRemoveEntitiesPacket(id);
            }
            default -> throw new IllegalArgumentException(testCase);
        }
        return new ClientboundBundlePacket(parts);
    }

    private static ClientboundAddEntityPacket spawnPacket(int id, ServerPlayer at) {
        return new ClientboundAddEntityPacket(id, UUID.randomUUID(),
                at.getX(), at.getY(), at.getZ(), 0.0F, 0.0F,
                EntityType.ARMOR_STAND, 0, Vec3.ZERO, 0.0D);
    }

    /** 取玩家当前区块的真实区块包；体积与线上一致，能让"最重分类"真的压过实体包。 */
    private static ClientboundLevelChunkWithLightPacket chunkPacket(ServerPlayer at) {
        ServerLevel level = (ServerLevel) at.level();
        LevelChunk chunk = level.getChunk(at.chunkPosition().x, at.chunkPosition().z);
        return new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null);
    }

    private static Packet<?> entityPacket(String kind, int id, ServerPlayer at) {
        return switch (kind) {
            case "spawn" -> new ClientboundAddEntityPacket(id, UUID.randomUUID(),
                    at.getX(), at.getY(), at.getZ(), 0.0F, 0.0F,
                    EntityType.ARMOR_STAND, 0, Vec3.ZERO, 0.0D);
            case "data" -> new ClientboundSetEntityDataPacket(id, List.of());
            case "remove" -> new ClientboundRemoveEntitiesPacket(id);
            // 混合 Bundle：区块包在前、Remove 在最后。classify 会判成 CHUNK，
            // 只有 containsEntityLifecycle 才能看出里面藏着 Remove。
            case "bundle" -> bundleCasePacket("chunkfirst", at);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    /**
     * 测试专用：制造"普通断连"的两种形态。
     *
     * <ul>
     *   <li>{@code flag}：只置 {@code ServerPlayer.disconnected}（逻辑断连，通道还在）；</li>
     *   <li>{@code channel}：关掉底层 Channel（物理断连，逻辑标志尚未置位）。</li>
     * </ul>
     * 两者都不是 TNP 的发送失败隔离，必须分别走 Mixin 的断连分支。
     */
    private static int testDisconnect(CommandSourceStack src, ServerPlayer target, String mode) {
        Connection conn = target.connection.connection;
        switch (mode) {
            case "flag" -> target.disconnect();
            case "channel" -> {
                if (conn == null) {
                    src.sendFailure(Component.literal("[TNP][TEST] 该玩家没有 Connection"));
                    return 0;
                }
                conn.disconnect(Component.literal("TNP test: normal disconnect"));
            }
            default -> {
                src.sendFailure(Component.literal("[TNP][TEST] mode 只能是 flag / channel"));
                return 0;
            }
        }
        boolean open = conn != null && conn.isConnected();
        src.sendSuccess(() -> Component.literal(String.format(
                "[TNP][TEST] 已制造普通断连（%s）：hasDisconnected=%s isConnected=%s；隔离中=%s",
                mode, target.hasDisconnected(), open, TeleportMonitor.entityIsolationActive(target))), false);
        return 1;
    }

    /** 读 {@code Connection} 里的 Queue 字段总长度，用于证明"没有提交给原版内部队列"。 */
    private static int connQueueSize(ServerPlayer player) {
        try {
            Connection conn = player.connection.connection;
            if (conn == null) {
                return -1;
            }
            int total = 0;
            for (Field f : Connection.class.getDeclaredFields()) {
                if (!Queue.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                f.setAccessible(true);
                Object v = f.get(conn);
                if (v instanceof Queue<?> q) {
                    total += q.size();
                }
            }
            return total;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    private static String resultName(int code) {
        return switch (code) {
            case DeferredPackets.ENT_QUEUED -> "QUEUED";
            case DeferredPackets.ENT_PASS -> "PASS";
            case DeferredPackets.ENT_YIELDED -> "YIELDED";
            case DeferredPackets.ENT_CLOSED -> "CLOSED";
            case DeferredPackets.ENT_FAILED -> "FAILED";
            default -> "?" + code;
        };
    }

    private static int status(CommandSourceStack src) {
        Settings.Snapshot cfg = Settings.get();
        List<String> active = TeleportMonitor.activePlayerNames();

        head(src, "Teleport NetOpt 状态");
        line(src, "总开关: " + onOff(cfg.enabled)
                + (cfg.enabled ? "" : "（关闭后主线程与非主线程都不拦截、不取消任何包）")
                + "   统计: " + onOff(cfg.metricsEnabled));
        if (CompatCheck.chunkControlYielded()) {
            line(src, String.format("区块预算: 已让出（检测到 %s），窗口参数保留但不生效",
                    String.join(", ", CompatCheck.detected())), ChatFormatting.YELLOW);
        } else {
            line(src, String.format("区块排空: 目标 %d tick（%.1f 秒）内铺完，速率 %d~%d/tick 自适应，%s",
                    cfg.drainTargetTicks, cfg.drainTargetTicks / 20.0,
                    cfg.effectiveChunkBudget(), cfg.maxChunkBudgetPerTick,
                    cfg.sortByDistance ? "按距离排序" : "按到达顺序"));
            line(src, String.format("直通半径: %d 区块（脚下 %dx%d 立即发送，不排队）",
                    cfg.instantRadiusChunks,
                    cfg.instantRadiusChunks * 2 + 1, cfg.instantRadiusChunks * 2 + 1));
        }
        line(src, String.format("实体延迟: %s（抑制 %d tick，在队 %d，吞掉移动 %d，位置校正 %d，"
                        + "实体消失丢弃 %d）",
                onOff(cfg.suppressEntitySpawn), cfg.entityTrackSuppressTicks,
                DeferredPackets.pendingEntityLifecycle(),
                DeferredPackets.absorbedMoves(), DeferredPackets.positionFixups(),
                DeferredPackets.deadEntityDrops()));
        line(src, String.format("实体队列: 在队 %d（峰值 %d / 单玩家 %d），估算 %d KB，已投递记录 %d，"
                        + "上限 %d 条/玩家、%d 条/全服、%d KB",
                DeferredPackets.queuedEntitiesTotal(), DeferredPackets.peakEntityEntries(),
                DeferredPackets.peakEntityPerPlayer(), DeferredPackets.entityBytes() / 1024,
                DeferredPackets.deliveredRecords(),
                cfg.entityQueue.maxPerPlayer, cfg.entityQueue.maxGlobal,
                cfg.entityQueue.maxBytes / 1024));
        line(src, String.format("实体生命周期: 扣留移除 %d，发出移除 %d，取消生成 %d，远距丢弃 %d，"
                        + "溢出 %d 次（出队 %d 条，其中提交成功 %d 条 / 降级 %d 次），"
                        + "提交异常 %d（异步 %d），非主线程 %d（断连取消 %d）",
                DeferredPackets.heldRemovals(), DeferredPackets.deliveredRemovals(),
                DeferredPackets.cancelledSpawns(), DeferredPackets.culledFar(),
                DeferredPackets.overflowEvents(), DeferredPackets.overflowReleased(),
                DeferredPackets.overflowCommitted(), DeferredPackets.yieldEvents(),
                DeferredPackets.sendFailures(), DeferredPackets.asyncFailures(),
                DeferredPackets.offThreadSends(), DeferredPackets.offThreadClosedCancelled()));
        line(src, String.format("实体投递: 生成提交 %d（位置校正失败 %d），移除提交 %d id（批次失败 %d），"
                        + "释放结果 提交 %d / 跳过 %d / 失败 %d",
                DeferredPackets.spawnCommitted(), DeferredPackets.spawnFixupFailed(),
                DeferredPackets.deliveredRemovals(), DeferredPackets.removeBatchFailures(),
                DeferredPackets.committedEntries(), DeferredPackets.skippedEntries(),
                DeferredPackets.failedEntries()));
        line(src, String.format("失败处理: 保守断开 %d 次（失败条目 %d，失败丢弃 %d 条），"
                        + "移除失败 %d id，断连清理 %d 条（区块 %d），故障注入 %s",
                DeferredPackets.poisonWindows(), DeferredPackets.failedEntries(),
                DeferredPackets.failedDrops(), DeferredPackets.removeSendFailed(),
                DeferredPackets.closedDrops(), DeferredPackets.chunkClosedDrops(),
                FaultInject.describe()));
        line(src, String.format("失败隔离: %d 名玩家（隔离取消 %d 包，关闭取消 %d 包，断连取消 %d 包，"
                        + "失败取消 %d 包）；区块失败 %d 次（失败清理 %d 条，断连 %d 次）",
                TeleportMonitor.isolationCount(), DeferredPackets.isolationCancelled(),
                DeferredPackets.closedCancelled(), DeferredPackets.disconnectCancelled(),
                DeferredPackets.failedCancelled(),
                DeferredPackets.chunkSendFailures(),
                DeferredPackets.chunkFailedDrops(), DeferredPackets.chunkPoisonWindows()));
        line(src, "注入点累计看到生成包: " + DeferredPackets.spawnSeenTotal()
                + " 个（按类名 " + DeferredPackets.spawnByClassTotal()
                + "，Bundle " + DeferredPackets.bundleSeenTotal()
                + "，总包 " + DeferredPackets.interceptTotal() + "）");
        line(src, String.format("快照: 前 %ds / 后 %ds，自动保存 %s（异步写 %s，待写 %d [执行 %d / 排队 %d]，"
                        + "丢弃 %d，失败 %d，跳过 %d）",
                cfg.snapshotBeforeSeconds, cfg.snapshotAfterSeconds, onOff(cfg.autoSnapshot),
                onOff(cfg.snapshotAsync), SnapshotStore.pendingWrites(),
                SnapshotStore.activeWrites(), SnapshotStore.queuedTasks(),
                SnapshotStore.droppedWrites(),
                SnapshotStore.failedWrites(), SnapshotStore.skippedWrites()));
        line(src, "快照目录: logs/" + com.teleportnetopt.TeleportNetOpt.MODID
                + "（" + SnapshotStore.fileCount() + " 个文件，上限 " + cfg.keepSnapshotFiles + "）");
        line(src, String.format("传送判定: 单 tick 位移 > %.1f 格", cfg.teleportDistanceThreshold));
        line(src, String.format("位置确认观测: %s，字段身份 %s（注入 %d，窗口内移动包 %d，待确认态 %d，"
                        + "若旧逻辑会命中 %d，真丢包 %d，异常 %d）",
                cfg.ackObserve && com.teleportnetopt.opt.TeleportAck.available()
                        ? (cfg.ackObserveRadius > 0
                                ? "开启，分档线 " + cfg.ackObserveRadius + " 格（只记录，不干预）"
                                : "开启，不分档（只记录，不干预）")
                        : "关闭",
                com.teleportnetopt.opt.TeleportAck.identity(),
                com.teleportnetopt.opt.TeleportAck.markedCount(),
                com.teleportnetopt.opt.TeleportAck.observedCount(),
                com.teleportnetopt.opt.TeleportAck.pendingCount(),
                com.teleportnetopt.opt.TeleportAck.softenedCount(),
                com.teleportnetopt.opt.TeleportAck.leftAloneCount(),
                com.teleportnetopt.opt.TeleportAck.errorCount()));
        line(src, "活跃窗口: " + active.size() + (active.isEmpty() ? "" : "  " + String.join(", ", active)));
        line(src, "跟踪玩家: " + MeterRegistry.size());
        line(src, String.format("网络层: 压缩级别 %s，阈值 %d，flush 合并 %s",
                cfg.network.compressionLevel < 0 ? "原版(6)" : String.valueOf(cfg.network.compressionLevel),
                cfg.network.compressionThreshold,
                onOff(cfg.network.flushConsolidate)));

        if (CompatCheck.chunkControlYielded()) {
            line(src, "兼容性: 已让出区块控制权（" + String.join(", ", CompatCheck.detected()) + "）",
                    ChatFormatting.YELLOW);
        } else if (!CompatCheck.detected().isEmpty()) {
            line(src, "兼容性: 叠加工作（" + String.join(", ", CompatCheck.detected()) + "）",
                    ChatFormatting.GRAY);
        } else {
            line(src, "兼容性: 无冲突模组");
        }
        return 1;
    }

    /**
     * {@code /tnp net} —— 网络层自检。
     *
     * <p>输出的统计是"自上次执行本命令以来"的增量，不是开机至今的累计值。
     * 累计值只能说明"跑了很久"，增量才能回答"现在压缩到底吃了多少 CPU"。
     */
    private static int net(CommandSourceStack src) {
        head(src, "Teleport NetOpt 网络层");
        for (String l : com.teleportnetopt.net.NetTuning.report().split("\n")) {
            final String line = l;
            src.sendSuccess(() -> Component.literal(line).withStyle(ChatFormatting.GRAY), false);
        }
        line(src, "提示: 本命令会重置采样点，连续执行两次可得到两个区间的对比", ChatFormatting.DARK_GRAY);
        return 1;
    }

    private static int reload(CommandSourceStack src) {
        Settings.reload();
        Settings.Snapshot cfg = Settings.get();
        src.sendSuccess(() -> Component.literal("[TNP] 配置已重新读取：排空目标 "
                + cfg.drainTargetTicks + " tick，速率 " + cfg.effectiveChunkBudget()
                + "~" + cfg.maxChunkBudgetPerTick + "/tick，实体抑制 "
                + cfg.entityTrackSuppressTicks + " tick")
                .withStyle(ChatFormatting.GREEN), true);
        return 1;
    }

    private static int dump(CommandSourceStack src, String name) {
        TeleportSnapshot snapshot = TeleportMonitor.findByName(name);
        if (snapshot == null) {
            src.sendFailure(Component.literal("[TNP] 没有找到 " + name + " 的传送记录。"
                    + "让他传送一次（窗口约 5 秒后生成），或者检查名字是否拼错。"));
            return 0;
        }

        String text = snapshot.render();
        String[] lines = text.split("\n");
        head(src, "传送快照：" + snapshot.playerName);
        int shown = 0;
        for (String line : lines) {
            if (shown >= MAX_CHAT_LINES) {
                break;
            }
            final String l = line;
            src.sendSuccess(() -> Component.literal(l).withStyle(ChatFormatting.GRAY), false);
            shown++;
        }
        if (lines.length > MAX_CHAT_LINES) {
            line(src, "...（还有 " + (lines.length - MAX_CHAT_LINES) + " 行，见文件）", ChatFormatting.YELLOW);
        }
        line(src, "文件: logs/" + com.teleportnetopt.TeleportNetOpt.MODID, ChatFormatting.DARK_GRAY);
        return 1;
    }

    private static void head(CommandSourceStack src, String text) {
        src.sendSuccess(() -> Component.literal("===== " + text + " =====")
                .withStyle(ChatFormatting.AQUA), false);
    }

    private static void line(CommandSourceStack src, String text) {
        line(src, text, ChatFormatting.WHITE);
    }

    private static void line(CommandSourceStack src, String text, ChatFormatting color) {
        src.sendSuccess(() -> Component.literal(text).withStyle(color), false);
    }

    private static String onOff(boolean v) {
        return v ? "开启" : "关闭";
    }

    /** 让 IDE 别抱怨未使用的导入（ServerPlayer 在签名里留作未来扩展）。 */
    static boolean isOnline(CommandSourceStack src, String name) {
        ServerPlayer p = src.getServer().getPlayerList().getPlayerByName(name);
        return p != null;
    }
}
