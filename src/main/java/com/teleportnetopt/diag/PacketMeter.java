package com.teleportnetopt.diag;

/**
 * 单玩家的 S2C 数据包计量。
 *
 * <p>设计目标是"常驻开销可忽略"，所以全部用定长 int 数组，没有一个对象分配；
 * 一次记录只做三次数组自增。{@link #record} 在发送热路径上，任何装箱、map 查找
 * 都会在每秒上千包的场景下变成可观测的开销。
 *
 * <p>环形缓冲存最近 {@value #RING_TICKS} tick 的逐 tick 计数，传送发生时往里回看，
 * 就能拿到"传送前 5 秒"的分布 —— 这是判断"卡顿是传送前就在堆、还是传送瞬间才炸"
 * 的关键，事后再统计是补不出来的。
 *
 * <p>线程模型：只在服务端主线程调用（{@code send} 与 tick 都在主线程），故不加同步。
 */
public final class PacketMeter {

    /** 10 秒历史，够配置里的 5 秒窗口，留一倍余量。 */
    public static final int RING_TICKS = 200;

    private static final int KINDS = PacketKind.count();

    private final int[] ring = new int[RING_TICKS * KINDS];
    private final int[] current = new int[KINDS];
    private final long[] total = new long[KINDS];
    private final long[] window = new long[KINDS];

    private int cursor;
    private boolean windowOpen;

    public void record(PacketKind kind) {
        int k = kind.ordinal();
        current[k]++;
        total[k]++;
        if (windowOpen) {
            window[k]++;
        }
    }

    /** 每 tick 末尾调用一次：把本 tick 的计数压进环形缓冲。 */
    public void advanceTick() {
        int base = cursor * KINDS;
        System.arraycopy(current, 0, ring, base, KINDS);
        java.util.Arrays.fill(current, 0);
        cursor = (cursor + 1) % RING_TICKS;
    }

    /** 传送前 N tick 的聚合（N 上限为环形长度）。 */
    public long[] recent(int ticks) {
        int n = Math.max(1, Math.min(ticks, RING_TICKS));
        long[] out = new long[KINDS];
        for (int i = 0; i < n; i++) {
            int idx = (cursor - 1 - i + RING_TICKS * 2) % RING_TICKS;
            int base = idx * KINDS;
            for (int k = 0; k < KINDS; k++) {
                out[k] += ring[base + k];
            }
        }
        return out;
    }

    public void openWindow() {
        java.util.Arrays.fill(window, 0);
        windowOpen = true;
    }

    public long[] closeWindow() {
        windowOpen = false;
        return window.clone();
    }

    public boolean isWindowOpen() {
        return windowOpen;
    }

    public long total() {
        long sum = 0;
        for (long v : total) {
            sum += v;
        }
        return sum;
    }

    public long[] totals() {
        return total.clone();
    }

    /** 当前这一 tick 已经发了多少包。 */
    public int currentTickTotal() {
        int sum = 0;
        for (int v : current) {
            sum += v;
        }
        return sum;
    }

    /** 当前 tick 里数量最多的类型，用于给峰值标注来源。 */
    public int currentDominantKind() {
        int best = -1;
        int bestCount = 0;
        for (int k = 0; k < KINDS; k++) {
            if (current[k] > bestCount) {
                bestCount = current[k];
                best = k;
            }
        }
        return best;
    }

    /** 把本 tick 的逐类型计数拷进调用方提供的数组，零分配。 */
    public void copyCurrentInto(int[] out) {
        System.arraycopy(current, 0, out, 0, KINDS);
    }
}
