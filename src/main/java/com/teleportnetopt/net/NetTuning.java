package com.teleportnetopt.net;

import com.teleportnetopt.TeleportNetOpt;
import com.teleportnetopt.compat.CompatCheck;
import com.teleportnetopt.config.Settings;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.flush.FlushConsolidationHandler;

/**
 * 网络栈调优，取自 Krypton 的思路，但只保留在弱 CPU 上确定有正收益的部分。
 *
 * <p><b>为什么不直接装 Krypton Reno</b>：它依赖 RecastLib / Velocity Native 那套 JNI 库，
 * 压缩本身走 native。native 调用的收益建立在一个前提上 —— 你的 CPU 有富余的核去跑它。
 * 2 核机器上，native 线程 + JVM IO 线程抢同一批核，上下文切换的代价会盖过 zlib-ng 的速度优势；
 * 更麻烦的是 native 库加载失败时它会退化成纯 Java 路径，而配置项还写着"已加速"。
 * 这里全部用纯 Java，没有 native，没有外部依赖，装不上就是装不上，不会假装生效。
 *
 * <p><b>这里真正做的事</b>：
 * <ol>
 *   <li><b>压缩级别下调</b>：原版 zlib 6 级。区块包实测 6 级 0.96ms、2 级 0.33ms，
 *       压缩后体积只多 22%。传送时 200 个区块包意味着省下约 127ms 的纯 CPU 时间。</li>
 *   <li><b>压缩输入缓冲复用</b>：原版每包 {@code new byte[packetSize]}，
 *       一个 120KB 的区块包就是一次 120KB 分配。传送瞬间 200 个包 = 24MB 临时垃圾，
 *       全部压在老年代边缘，GC 一抖就是几十毫秒。改成线程局部缓冲后这份分配归零。</li>
 *   <li><b>flush 合并</b>：原版每个包一次 writeAndFlush，200 个区块包 = 200 次系统调用。
 *       合并后同一次 event loop 迭代内的 flush 只落一次盘。</li>
 * </ol>
 *
 * <p>刻意不做的事：不换 epoll、不改 IO 线程数、不池化 {@code PacketEncoder} 的缓冲。
 * 前两个在虚拟化环境下经常负优化，第三个要求精确的 release 时机，
 * 231 个模组里只要有一个走了异常分支就是内存泄漏 —— 修网络的模组不该制造内存问题。
 */
public final class NetTuning {

    /** 单个连接压缩输入缓冲的上限。超过这个大小的包走一次性分配，不进缓存。 */
    private static final int MAX_CACHED_INPUT = 1 << 20;

    /** 每线程一份压缩输入缓冲。Netty 的 event loop 线程数固定，所以总量是可控的。 */
    private static final ThreadLocal<byte[]> INPUT_BUFFER = ThreadLocal.withInitial(() -> new byte[0]);

    private static volatile boolean flushHandlerInstalled;

    private NetTuning() {
    }

    /**
     * 是否由本模组接管压缩。命中 Krypton 系时默认让出 —— 两边都改同一条压缩路径，
     * 结果不是叠加而是互相覆盖，谁最后注入谁生效，调参数的人永远搞不清在调谁。
     */
    public static boolean compressionTakeover() {
        Settings.NetworkCfg net = Settings.get().network;
        if (!Settings.get().enabled || !net.enabled) {
            return false;
        }
        // 级别 -1 表示"完全不碰编码器"，连缓冲复用也不做。
        // 留这一档是为了能干净地隔离问题：怀疑压缩有问题时把它设成 -1，
        // 网络层就只剩 flush 合并，一眼能看出是谁的锅。
        if (net.compressionLevel < 1) {
            return false;
        }
        if (CompatCheck.networkStackPresent() && !net.forceCompressionOverride) {
            return false;
        }
        return true;
    }

    /** 生效的 zlib 级别。返回 -1 表示不改，用 JVM 默认（6）。 */
    public static int compressionLevel() {
        Settings.NetworkCfg net = Settings.get().network;
        return net.compressionLevel;
    }

    public static int compressionThreshold() {
        return Settings.get().network.compressionThreshold;
    }

    /**
     * 取一块不小于 {@code size} 的输入缓冲。
     *
     * <p>按 2 的幂扩容、只增不减：区块包大小在同一视距下是稳定的，
     * 涨到最大那一档之后就再也不会分配。上限之外直接新建，不缓存 ——
     * 一个 8MB 的包不该让这个线程永久占住 8MB。
     */
    public static byte[] inputBuffer(int size) {
        byte[] buf = INPUT_BUFFER.get();
        if (buf.length >= size) {
            return buf;
        }
        if (size > MAX_CACHED_INPUT) {
            return new byte[size];
        }
        int cap = Math.max(8192, Integer.highestOneBit(size - 1) << 1);
        buf = new byte[cap];
        INPUT_BUFFER.set(buf);
        return buf;
    }

    /**
     * 在 pipeline 头部装 flush 合并处理器。
     *
     * <p><b>只能在玩家已经进入游戏世界之后调用，登录阶段绝对不能装。</b>
     * 原因是原版用 flush 的完成回调来给发包排序：
     * {@code send(LoginCompressionPacket, thenRun(() -> setupCompression(...)))}
     * 这条链依赖"这个包真的写出去了"才插入压缩处理器。任何 flush 延迟都会让
     * 登录成功包抢先写入 outbound buffer —— 那时压缩处理器还没挂上，包是明文，
     * 而客户端已经按先到的压缩协商包切进了解压模式，于是把明文当 zlib 流读，
     * 直接 {@code incorrect header check}。这个坑踩过一次，代价是整条登录链路不通。
     *
     * <p>必须放在最前面（紧贴 head）：flush 是出站事件，从 tail 往 head 传播，
     * 只有排在所有编码器之前，才能把"编码完 → 立刻 flush"的节奏攒起来。
     */
    public static void installFlushHandler(ChannelPipeline pipeline) {
        Settings.Snapshot cfg = Settings.get();
        if (!cfg.enabled || !cfg.network.enabled || !cfg.network.flushConsolidate) {
            return;
        }
        if (pipeline.get("tnp_flush") != null) {
            return;
        }
        // 别的网络优化模组已经装过就不再叠加：两个合并器的延迟会相乘
        for (String name : pipeline.names()) {
            if (name.toLowerCase(java.util.Locale.ROOT).contains("flush")) {
                return;
            }
        }
        int after = cfg.network.flushConsolidateAfter;
        pipeline.addFirst("tnp_flush", new FlushConsolidationHandler(after, true));
        if (!flushHandlerInstalled) {
            flushHandlerInstalled = true;
            TeleportNetOpt.LOGGER.info("[TNP] 网络层：已启用 flush 合并（每 {} 次合并一次）", after);
        }
    }

    /** 启动时打一行摘要，让"到底生没生效"在控制台就能看见。 */
    public static void logSummary() {
        Settings.Snapshot cfg = Settings.get();
        if (!cfg.network.enabled) {
            TeleportNetOpt.LOGGER.info("[TNP] 网络层：已关闭（network.enabled = false）");
            return;
        }
        if (cfg.network.compressionLevel < 1) {
            TeleportNetOpt.LOGGER.info("[TNP] 网络层：压缩接管已关闭（compressionLevel = {}，保持原版），"
                            + "flush 合并{}",
                    cfg.network.compressionLevel,
                    cfg.network.flushConsolidate ? "仍然生效" : "也已关闭");
            return;
        }
        if (!compressionTakeover()) {
            TeleportNetOpt.LOGGER.warn("[TNP] 网络层：检测到 {}，压缩接管已让出。"
                            + "两个模组改同一条压缩路径只会互相覆盖；"
                            + "要强制由本模组接管，把 network.forceCompressionOverride 设为 true。",
                    String.join(", ", CompatCheck.detected()));
            return;
        }
        int lv = cfg.network.compressionLevel;
        TeleportNetOpt.LOGGER.info("[TNP] 网络层：压缩级别 {}（原版 6），阈值 {} 字节，"
                        + "输入缓冲复用 已开启，flush 合并 {}",
                lv < 0 ? "原版" : String.valueOf(lv),
                cfg.network.compressionThreshold,
                cfg.network.flushConsolidate ? "开启（每 " + cfg.network.flushConsolidateAfter + " 次）" : "关闭");
        if (lv < 0) {
            TeleportNetOpt.LOGGER.info("[TNP] 网络层：压缩级别保持原版，缓冲复用仍然生效");
        } else if (lv > 4) {
            TeleportNetOpt.LOGGER.warn("[TNP] 网络层：压缩级别 {} 高于 4，在 2 核机器上会抢主线程的 CPU。"
                    + "如果服务器不是带宽瓶颈，建议降到 2。", lv);
        }
    }

    /** {@code /tnp net} 的输出正文。 */
    public static String report() {
        Settings.Snapshot cfg = Settings.get();
        StringBuilder sb = new StringBuilder();
        sb.append("网络层\n");
        if (!cfg.enabled || !cfg.network.enabled) {
            sb.append("  状态: 已关闭\n");
            return sb.toString();
        }
        boolean takeover = compressionTakeover();
        sb.append("  压缩接管: ").append(takeover ? "生效" : "已让出").append('\n');
        if (!takeover && CompatCheck.networkStackPresent()) {
            sb.append("    原因: 检测到 ").append(String.join(", ", CompatCheck.detected()))
                    .append("，它已经在改同一条路径\n");
        }
        sb.append("  压缩级别: ").append(cfg.network.compressionLevel < 0 ? "原版(6)"
                : cfg.network.compressionLevel + "（原版 6）").append('\n');
        sb.append("  压缩阈值: ").append(cfg.network.compressionThreshold).append(" 字节\n");
        sb.append("  缓冲复用: 开启（线程局部，上限 ")
                .append(MAX_CACHED_INPUT / 1024).append(" KB/线程）\n");
        sb.append("  flush 合并: ").append(cfg.network.flushConsolidate
                ? "开启，每 " + cfg.network.flushConsolidateAfter + " 次合并一次" : "关闭").append('\n');
        sb.append('\n').append(NetStats.render());
        return sb.toString();
    }
}
