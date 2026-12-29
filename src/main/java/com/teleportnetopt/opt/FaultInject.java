package com.teleportnetopt.opt;

import com.teleportnetopt.TeleportNetOpt;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试专用故障注入。**只在 JVM 系统属性里显式开启时生效**，默认完全不介入。
 *
 * <p>为什么需要它：{@code SEND_FAILED} 只在 {@code Connection.send} 抛
 * {@link RuntimeException} 时产生，而 1.20.1 的编码错误发生在 Netty 线程，不会在
 * 提交点抛出。也就是说这条分支在正常环境里几乎不可达 —— 不做注入就只能"代码审查认为它对"，
 * 无法给出真实日志。
 *
 * <p>设计约束（对应交付要求）：
 * <ul>
 *   <li>不读 {@code TnpConfig}，不写进配置文件 → <b>不进默认生产配置</b>；</li>
 *   <li>注入点在 {@link DeferredPackets#send} 内部、真正提交之前，正常路径（无属性）
 *       连一次 {@code AtomicInteger.get()} 都不多花几个字节的代价；</li>
 *   <li>每次注入都打 {@code [TNP][FAULT]} 日志，能证明走的是哪条分支；</li>
 *   <li>命中一次后复位，避免测试自己把自己锁死（需要连续失败时用 {@code all}）。</li>
 * </ul>
 *
 * <p>用法：{@code -Dtnp.fault.spawn=3} 表示"第 3 次生成包提交失败一次"。
 * 属性值为负数或 0 视为关闭。
 */
public final class FaultInject {

    private static final int SPAWN_AT = intProp("tnp.fault.spawn");
    private static final int FIXUP_AT = intProp("tnp.fault.fixup");
    private static final int REMOVE_AT = intProp("tnp.fault.remove");
    private static final int DATA_AT = intProp("tnp.fault.data");
    private static final int CHUNK_AT = intProp("tnp.fault.chunk");
    /** 让第 N 次移除提交返回 SEND_CLOSED（模拟"检查时还连着、提交时已断开"）。 */
    private static final int CLOSESEND_AT = intProp("tnp.fault.closesend");
    private static final boolean ALL = Boolean.getBoolean("tnp.fault.all");
    /** 只开启测试命令（隔离/队列检查），不注入任何失败。 */
    private static final boolean TEST = Boolean.getBoolean("tnp.fault.test");

    private static final AtomicInteger SPAWN_SEQ = new AtomicInteger();
    private static final AtomicInteger FIXUP_SEQ = new AtomicInteger();
    private static final AtomicInteger REMOVE_SEQ = new AtomicInteger();
    private static final AtomicInteger DATA_SEQ = new AtomicInteger();
    private static final AtomicInteger CHUNK_SEQ = new AtomicInteger();
    private static final AtomicInteger CLOSESEND_SEQ = new AtomicInteger();
    private static final AtomicBoolean SPAWN_SPENT = new AtomicBoolean();
    private static final AtomicBoolean FIXUP_SPENT = new AtomicBoolean();
    private static final AtomicBoolean REMOVE_SPENT = new AtomicBoolean();
    private static final AtomicBoolean DATA_SPENT = new AtomicBoolean();
    private static final AtomicBoolean CHUNK_SPENT = new AtomicBoolean();
    private static final AtomicBoolean CLOSESEND_SPENT = new AtomicBoolean();

    private FaultInject() {
    }

    private static int intProp(String key) {
        try {
            return Integer.parseInt(System.getProperty(key, "0").trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** 是否启用了任意注入。启动日志与状态页用。 */
    public static boolean active() {
        return ALL || TEST || SPAWN_AT > 0 || FIXUP_AT > 0 || REMOVE_AT > 0 || DATA_AT > 0
                || CHUNK_AT > 0 || CLOSESEND_AT > 0;
    }

    /** 供启动日志原样打印，避免日志与实际属性不一致。 */
    public static String describe() {
        if (!active()) {
            return "关闭";
        }
        return "spawn=" + (ALL ? "all" : SPAWN_AT)
                + " fixup=" + (ALL ? "all" : FIXUP_AT)
                + " remove=" + (ALL ? "all" : REMOVE_AT)
                + " data=" + (ALL ? "all" : DATA_AT)
                + " chunk=" + (ALL ? "all" : CHUNK_AT)
                + " closesend=" + (ALL ? "all" : CLOSESEND_AT)
                + (TEST ? " test=on" : "");
    }

    /** 生成包本体提交。 */
    public static boolean failSpawn() {
        return hit(SPAWN_AT, SPAWN_SEQ, SPAWN_SPENT, "生成");
    }

    /** 生成包之后的位置校正提交。 */
    public static boolean failFixup() {
        return hit(FIXUP_AT, FIXUP_SEQ, FIXUP_SPENT, "位置校正");
    }

    /** 移除包提交（含批次与 holdRemove 的 immediate 批）。 */
    public static boolean failRemove() {
        return hit(REMOVE_AT, REMOVE_SEQ, REMOVE_SPENT, "移除");
    }

    /** 实体数据包提交。 */
    public static boolean failData() {
        return hit(DATA_AT, DATA_SEQ, DATA_SPENT, "数据");
    }

    /** 区块包提交（drainChunks / flushChunks）。 */
    public static boolean failChunk() {
        return hit(CHUNK_AT, CHUNK_SEQ, CHUNK_SPENT, "区块");
    }

    /**
     * 让第 N 次<b>移除</b>提交返回 {@code SEND_CLOSED}。
     *
     * <p>只用于证明 {@code holdRemove} 的"提交瞬间连接已断"分支：
     * 真实环境里这个窗口只有微秒级，既不能靠 disconnnect 制造（那样入口就会先判关闭），
     * 也不能靠 kill 客户端（时序不可控）。
     */
    public static boolean failClosedRemove() {
        return hit(CLOSESEND_AT, CLOSESEND_SEQ, CLOSESEND_SPENT, "断连（伪造 CLOSED）");
    }

    private static boolean hit(int limit, AtomicInteger seq, AtomicBoolean spent, String kind) {
        if (ALL) {
            TeleportNetOpt.LOGGER.warn("[TNP][FAULT] 注入失败：{}（all 模式）", kind);
            return true;
        }
        if (limit <= 0 || spent.get()) {
            return false;
        }
        int n = seq.incrementAndGet();
        if (n == limit) {
            // 用 spent 而不是把计数清零：清零会让下一次调用又数到 limit，变成永久失败。
            spent.set(true);
            TeleportNetOpt.LOGGER.warn("[TNP][FAULT] 注入失败：{}（第 {} 次，仅一次）", kind, n);
            return true;
        }
        return false;
    }

    /**
     * 注入用的伪造异常。类型固定为 {@link IllegalStateException}（RuntimeException），
     * 与真实提交失败被 {@code catch (RuntimeException)} 捕获的路径完全一致。
     */
    public static RuntimeException injected(String where) {
        return new IllegalStateException("[TNP][FAULT] injected " + where);
    }
}
