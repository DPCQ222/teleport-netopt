package com.teleportnetopt.diag;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 玩家 → 计量器的映射。
 *
 * <p>热路径上刻意不用 {@code computeIfAbsent}：它在命中时也会走一次 lambda 检查，
 * 而这里每秒要被调用上千次。先 {@code get}，未命中才创建。
 */
public final class MeterRegistry {

    private static final Map<UUID, PacketMeter> METERS = new ConcurrentHashMap<>();

    private MeterRegistry() {
    }

    public static PacketMeter of(ServerPlayer player) {
        UUID id = player.getUUID();
        PacketMeter meter = METERS.get(id);
        if (meter == null) {
            meter = new PacketMeter();
            PacketMeter prev = METERS.putIfAbsent(id, meter);
            if (prev != null) {
                meter = prev;
            }
        }
        return meter;
    }

    public static PacketMeter find(UUID id) {
        return METERS.get(id);
    }

    public static void record(ServerPlayer player, PacketKind kind) {
        PacketMeter meter = METERS.get(player.getUUID());
        if (meter == null) {
            meter = of(player);
        }
        meter.record(kind);
    }

    /** 每 tick 末压表。调用方保证在主线程。 */
    public static void advanceAll() {
        for (PacketMeter meter : METERS.values()) {
            meter.advanceTick();
        }
    }

    public static void forget(UUID id) {
        METERS.remove(id);
    }

    /** 玩家下线后把没有被传送会话引用的计量器清掉，避免长期运行越攒越多。 */
    public static void prune(MinecraftServer server) {
        if (METERS.size() <= server.getPlayerList().getPlayerCount() + 8) {
            return;
        }
        for (UUID id : METERS.keySet()) {
            if (server.getPlayerList().getPlayer(id) == null && !TeleportMonitor.hasSession(id)) {
                METERS.remove(id);
            }
        }
    }

    public static int size() {
        return METERS.size();
    }

    public static void clearAll() {
        METERS.clear();
    }
}
