package com.teleportnetopt.net;

import java.util.concurrent.atomic.LongAdder;

/**
 * 压缩热路径上的计数器。
 *
 * <p>只做加法，不加锁、不分配。这三个 {@link LongAdder} 是在每个出站包上摸一次的，
 * 所以不能有任何对象创建 —— 一个为了省 GC 而存在的模组，自己不能制造 GC。
 *
 * <p>采样是"上次查询到现在"的差值，不是全量累计。服务器开三天之后，
 * 全量累计值对判断"现在有没有问题"毫无意义。
 */
public final class NetStats {

    /** 实测比例：同样数据，zlib 6 级耗时约为 2 级的 2.9 倍（120KB 区块包，取 200 次均值）。 */
    private static final double LEVEL6_OVER_LEVEL2 = 2.9D;

    private static final LongAdder COMPRESSED_PACKETS = new LongAdder();
    private static final LongAdder UNCOMPRESSED_PACKETS = new LongAdder();
    private static final LongAdder BYTES_IN = new LongAdder();
    private static final LongAdder BYTES_OUT = new LongAdder();
    private static final LongAdder NANOS = new LongAdder();

    private static long sampleTime = System.currentTimeMillis();
    private static long lastPackets;
    private static long lastUncompressed;
    private static long lastIn;
    private static long lastOut;
    private static long lastNanos;

    private NetStats() {
    }

    /** 记一次真正的压缩。{@code out} 是压缩后写出的字节数（不含长度前缀）。 */
    public static void recordCompressed(int in, int out, long nanos) {
        COMPRESSED_PACKETS.increment();
        BYTES_IN.add(in);
        BYTES_OUT.add(out);
        NANOS.add(nanos);
    }

    /** 记一次因低于阈值而直接透传的包。 */
    public static void recordPassthrough() {
        UNCOMPRESSED_PACKETS.increment();
    }

    public static void reset() {
        COMPRESSED_PACKETS.reset();
        UNCOMPRESSED_PACKETS.reset();
        BYTES_IN.reset();
        BYTES_OUT.reset();
        NANOS.reset();
        sampleTime = System.currentTimeMillis();
        lastPackets = lastUncompressed = lastIn = lastOut = lastNanos = 0;
    }

    /**
     * 渲染"自上次查询以来"的差值，然后把采样点推到当前。
     *
     * <p>这个方法有副作用（推进采样点），只应该在命令里调用。
     */
    public static String render() {
        long now = System.currentTimeMillis();
        long packets = COMPRESSED_PACKETS.sum();
        long passthrough = UNCOMPRESSED_PACKETS.sum();
        long in = BYTES_IN.sum();
        long out = BYTES_OUT.sum();
        long nanos = NANOS.sum();

        long dPackets = packets - lastPackets;
        long dPassthrough = passthrough - lastUncompressed;
        long dIn = in - lastIn;
        long dOut = out - lastOut;
        long dNanos = nanos - lastNanos;
        double seconds = Math.max(0.001D, (now - sampleTime) / 1000.0D);

        sampleTime = now;
        lastPackets = packets;
        lastUncompressed = passthrough;
        lastIn = in;
        lastOut = out;
        lastNanos = nanos;

        StringBuilder sb = new StringBuilder("  压缩统计（自上次查询，");
        sb.append(String.format("%.1f", seconds)).append(" 秒）:\n");
        if (dPackets == 0) {
            sb.append("    这段时间没有需要压缩的包");
            if (dPassthrough > 0) {
                sb.append("（").append(dPassthrough).append(" 个包低于阈值直接透传）");
            }
            sb.append('\n');
            return sb.toString();
        }

        double ms = dNanos / 1e6D;
        double ratio = dIn == 0 ? 0 : 100.0D * dOut / dIn;
        sb.append(String.format("    压缩 %d 个包，输入 %.2f MB → 输出 %.2f MB（保留 %.1f%%）%n",
                dPackets, dIn / 1048576.0D, dOut / 1048576.0D, ratio));
        sb.append(String.format("    压缩耗时 %.1f ms，平均 %.3f ms/包%n",
                ms, ms / dPackets));
        sb.append(String.format("    吞吐 %.2f MB/s（压缩前），%.2f MB/s（压缩后）%n",
                dIn / 1048576.0D / seconds, dOut / 1048576.0D / seconds));

        double level6 = ms * LEVEL6_OVER_LEVEL2;
        sb.append(String.format("    按实测比例估算：原版 6 级需 %.1f ms，本配置省下 %.1f ms 的 CPU 时间%n",
                level6, level6 - ms));
        if (dPassthrough > 0) {
            sb.append("    另有 ").append(dPassthrough).append(" 个包低于阈值直接透传（未触发压缩）\n");
        }
        return sb.toString();
    }
}
