package com.teleportnetopt.diag;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 一次传送的完整快照。不可变，生成后只读。
 *
 * <p>除了"前后各 5 秒发了什么包"，还记录本模组自己动了什么（排队了多少区块、
 * 延迟了多少实体）。没有这一栏，管理员看到包量下降也说不清是优化起效还是玩家
 * 这次传送本来就不卡。
 */
public final class TeleportSnapshot {

    /**
     * 快照文本格式版本。
     *
     * <p>解析工具靠这一行判断字段含义。1 = 1.1.x（无字段版本号、无丢弃计数）；
     * 2 = 1.2.0（新增版本行、连续传送清理计数、字节数为估算的显式声明）。
     * 以后加字段只递增，不删旧行 —— 旧版本的解析脚本至少还能读出前缀部分。
     */
    public static final int FORMAT_VERSION = 2;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public final String playerName;
    public final java.util.UUID playerId;
    public final long epochMs;
    public final String fromDim;
    public final String toDim;
    public final double fromX;
    public final double fromY;
    public final double fromZ;
    public final double toX;
    public final double toY;
    public final double toZ;
    public final int beforeSeconds;
    public final int afterSeconds;
    public final long[] before;
    public final long[] after;
    public final int peakPerTick;
    public final int peakKind;
    public final int[] peakByKind;
    public final int queuedChunks;
    public final int deferredEntities;
    public final int droppedChunks;
    public final int droppedEntities;
    public final int chunkBudget;
    public final boolean budgetDisabledByCompat;

    public TeleportSnapshot(String playerName, java.util.UUID playerId, long epochMs,
                            String fromDim, String toDim,
                            double fromX, double fromY, double fromZ,
                            double toX, double toY, double toZ,
                            int beforeSeconds, int afterSeconds,
                            long[] before, long[] after,
                            int peakPerTick, int peakKind, int[] peakByKind,
                            int queuedChunks, int deferredEntities,
                            int droppedChunks, int droppedEntities,
                            int chunkBudget, boolean budgetDisabledByCompat) {
        this.playerName = playerName;
        this.playerId = playerId;
        this.epochMs = epochMs;
        this.fromDim = fromDim;
        this.toDim = toDim;
        this.fromX = fromX;
        this.fromY = fromY;
        this.fromZ = fromZ;
        this.toX = toX;
        this.toY = toY;
        this.toZ = toZ;
        this.beforeSeconds = beforeSeconds;
        this.afterSeconds = afterSeconds;
        this.before = before;
        this.after = after;
        this.peakPerTick = peakPerTick;
        this.peakKind = peakKind;
        this.peakByKind = peakByKind;
        this.queuedChunks = queuedChunks;
        this.deferredEntities = deferredEntities;
        this.droppedChunks = droppedChunks;
        this.droppedEntities = droppedEntities;
        this.chunkBudget = chunkBudget;
        this.budgetDisabledByCompat = budgetDisabledByCompat;
    }

    public double distance() {
        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** 按估算字节算"谁最吃带宽"，返回索引。 */
    public int dominantKind(long[] counts) {
        int best = -1;
        long bestBytes = -1;
        for (int k = 0; k < counts.length; k++) {
            long bytes = counts[k] * PacketKind.byOrdinal(k).avgBytes();
            if (bytes > bestBytes) {
                bestBytes = bytes;
                best = k;
            }
        }
        return best;
    }

    public long estimatedBytes(long[] counts) {
        long sum = 0;
        for (int k = 0; k < counts.length; k++) {
            sum += counts[k] * PacketKind.byOrdinal(k).avgBytes();
        }
        return sum;
    }

    /** 人可读的多行文本，直接落盘或贴到聊天栏。 */
    public String render() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("=== 传送快照 ").append(TS.format(Instant.ofEpochMilli(epochMs))).append(" ===\n");
        sb.append("格式版本: ").append(FORMAT_VERSION).append('\n');
        sb.append("玩家: ").append(playerName).append("  (").append(playerId).append(")\n");
        sb.append(String.format(Locale.ROOT, "起点: %s  (%.1f, %.1f, %.1f)%n",
                fromDim, fromX, fromY, fromZ));
        sb.append(String.format(Locale.ROOT, "终点: %s  (%.1f, %.1f, %.1f)   直线距离 %.1f 格%n",
                toDim, toX, toY, toZ, distance()));
        sb.append("窗口: 前 ").append(beforeSeconds).append("s / 后 ").append(afterSeconds).append("s\n\n");

        sb.append(String.format(Locale.ROOT, "%-14s %10s %10s %10s %10s%n",
                "类型", "前窗口", "后窗口", "增量", "估算KB"));
        int kinds = before.length;
        for (int k = 0; k < kinds; k++) {
            long a = before[k];
            long b = after[k];
            if (a == 0 && b == 0) {
                continue;
            }
            PacketKind kind = PacketKind.byOrdinal(k);
            sb.append(String.format(Locale.ROOT, "%-14s %10d %10d %+10d %10d%n",
                    kind.label(), a, b, b - a, (b * PacketKind.byOrdinal(k).avgBytes()) / 1024));
        }

        int dom = dominantKind(after);
        long domBytes = after[dom] * PacketKind.byOrdinal(dom).avgBytes();
        long totalBytes = Math.max(1, estimatedBytes(after));
        sb.append('\n');
        int chunkPeak = peakByKind.length > PacketKind.CHUNK.ordinal() ? peakByKind[PacketKind.CHUNK.ordinal()] : 0;
        sb.append("区块峰值: ").append(chunkPeak).append(" 个/tick");
        if (chunkBudget > 0 && !budgetDisabledByCompat) {
            sb.append("（预算 ").append(chunkBudget).append("）");
        } else {
            sb.append("（未限制，原版行为）");
        }
        sb.append('\n');
        sb.append("总包峰值: ").append(peakPerTick).append(" 包/tick");
        if (peakKind >= 0) {
            sb.append("（").append(PacketKind.byOrdinal(peakKind).label()).append("）");
        }
        sb.append('\n');
        sb.append(String.format(Locale.ROOT, "主要带宽占比: %s  %.0f%%（约 %d KB）%n",
                PacketKind.byOrdinal(dom).label(), 100.0 * domBytes / totalBytes, domBytes / 1024));

        sb.append("\n优化动作:\n");
        if (budgetDisabledByCompat) {
            sb.append("  区块预算: 已因兼容性让出（检测到其他区块发送类模组）\n");
        } else if (chunkBudget <= 0) {
            sb.append("  区块预算: 未启用\n");
        } else {
            sb.append("  区块预算: 排队 ").append(queuedChunks)
                    .append(" 个，峰值速率 ").append(chunkBudget).append(" 个/tick\n");
        }
        sb.append("  实体追踪: 延迟 ").append(deferredEntities).append(" 个生命周期包\n");
        if (droppedChunks > 0 || droppedEntities > 0) {
            sb.append("  连续传送清理: 区块 ").append(droppedChunks)
                    .append(" 个，实体 ").append(droppedEntities).append(" 个\n");
            sb.append("    （跨维度整批丢弃；同维度只裁新视距之外的区块，视距内的一块不少）\n");
        }

        sb.append("\n说明: 上表「估算KB」按包类型的平均体积换算，用于判断占比，不是真实网络流量。\n");

        sb.append("\n判断: ");
        if (dom == PacketKind.CHUNK.ordinal()) {
            sb.append("区块数据是主体。传送瞬间的卡顿来自地形下推，预算控制正是针对它。");
        } else if (dom == PacketKind.ENTITY_MOVE.ordinal() || dom == PacketKind.ENTITY_DATA.ordinal()) {
            sb.append("实体同步是主体。落点附近实体太多，考虑降低视距或改用实体剔除类模组。");
        } else if (dom == PacketKind.ENTITY_SPAWN.ordinal()) {
            sb.append("实体生成是主体。落点周围一次性涌入了大量实体（刷怪塔、村庄、农场）。");
        } else if (dom == PacketKind.LIGHT.ordinal()) {
            sb.append("光照更新是主体。跨维度或进入未加载区域时常见，通常伴随区块一起出现。");
        } else {
            sb.append("没有单一类型占绝对多数，卡顿更可能来自服务器 tick 而不是网络发送。");
        }
        sb.append('\n');
        return sb.toString();
    }
}
