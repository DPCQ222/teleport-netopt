package com.teleportnetopt.diag;

import com.teleportnetopt.TeleportNetOpt;
import com.teleportnetopt.config.Settings;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 快照落盘。
 *
 * <p>1.2.0 起改为**后台单线程异步写**。原因不是文件大（一份只有几 KB），而是
 * 多人同时传送时，主线程上连续的 {@code createDirectories} + {@code writeString} +
 * 目录扫描会串起来变成 3~10ms 的停顿，而那正是玩家最不能接受卡顿的时刻。
 *
 * <h2>1.2.1：彻底断开主线程与磁盘</h2>
 *
 * <p>1.2.0 留了两条"同步回退"：执行器建不出来、或任务被拒绝时，会直接在调用线程
 * （也就是服务器主线程）把文件写完。那是好意，但违反了这个类唯一的存在理由 ——
 * 磁盘慢的时候，回退路径反而会把主线程按在 IO 上。1.2.1 把两条路径全部删掉：
 *
 * <ul>
 *   <li>执行器用 {@link ThreadPoolExecutor} + {@link ArrayBlockingQueue}，**真正有界**；
 *       队列满时抛 {@link RejectedExecutionException}，由调用方计数丢弃，不阻塞、不重试。</li>
 *   <li>任何失败（建池失败、被拒绝、写盘异常）只累加计数并**限流打日志**，
 *       绝不在主线程补写。</li>
 *   <li>关服时 {@link #shutdown()} 先 {@code shutdown()} 等 2 秒，再 {@code shutdownNow()}，
 *       被丢弃的排队任务计入 {@link #droppedCount()}。</li>
 * </ul>
 *
 * <p>{@code snapshotAsync=false} 不再是"主线程同步写"，而是"不落盘"——要排查落盘问题，
 * 用 {@code /tnp dump <player> --save} 手动触发（那条路径在命令线程上，与主循环无关）。
 *
 * <p>线程是 daemon，即使没等到也不会拖住 JVM；写盘失败只影响诊断数据，不影响服务器运行。
 */
public final class SnapshotStore {

    private static final DateTimeFormatter NAME_TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    /**
     * 线程池队列的硬上界，等于配置项 {@code snapshotQueueCapacity} 的最大允许值。
     *
     * <p>1.2.2 起两边必须严格一致：{@link Settings.Snapshot} 把配置钳在 {@code [8, 256]}，
     * 池容量就是 256 常量。1.2.1 用的是 {@code Math.min(配置, 256)}，配置写 512 时
     * 实际只有 256，但状态页仍显示 512 —— 这种"看起来按配置来、其实没按"的行为
     * 比配置本身更有害，所以要么改池、要么改钳位，这里选了后者。
     */
    private static final int POOL_QUEUE_CAPACITY = 256;

    /** 参与排队的任务数（含正在执行的那一个）。 */
    private static final AtomicInteger PENDING = new AtomicInteger();
    /** 队列已满 / 关服时被丢弃的任务数。 */
    private static final AtomicLong DROPPED = new AtomicLong();
    /** 成功落盘的文件数。 */
    private static final AtomicLong WRITTEN = new AtomicLong();
    /** 写入或提交失败的次数（建池失败、写盘异常、执行异常）。 */
    private static final AtomicLong FAILED = new AtomicLong();
    /** 因为 async 关闭而被跳过的次数。 */
    private static final AtomicLong SKIPPED = new AtomicLong();

    /** 日志限流：失败日志最多每 {@link #LOG_EVERY} 次打一条，避免磁盘坏掉时刷屏。 */
    private static final long LOG_EVERY = 50L;

    private static volatile ThreadPoolExecutor executor;

    private SnapshotStore() {
    }

    public static Path directory() {
        return FMLPaths.GAMEDIR.get().resolve("logs").resolve(TeleportNetOpt.MODID);
    }

    private static ThreadPoolExecutor executor() {
        ThreadPoolExecutor e = executor;
        if (e != null) {
            return e;
        }
        synchronized (SnapshotStore.class) {
            if (executor == null) {
                executor = new ThreadPoolExecutor(
                        1, 1,
                        0L, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(POOL_QUEUE_CAPACITY),
                        r -> {
                            Thread t = new Thread(r, "TNP-snapshot-writer");
                            t.setDaemon(true);
                            t.setPriority(Thread.MIN_PRIORITY);
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
            }
            return executor;
        }
    }

    /**
     * 异步落盘。**任何情况下都不会在当前线程（主线程）写文件**。
     *
     * <p>丢弃优先级：配置关闭 → 计数跳过；建池失败 → 计数失败；队列满 → 计数丢弃。
     * 诊断数据丢几份没有代价，主线程被 IO 卡住有代价。
     */
    public static void writeAsync(TeleportSnapshot snapshot, Settings.Snapshot cfg) {
        if (!cfg.autoSnapshot) {
            SKIPPED.incrementAndGet();
            return;
        }
        if (!cfg.snapshotAsync) {
            // 1.2.1: 不再退回主线程同步写。想手动落盘请用 /tnp dump --save。
            SKIPPED.incrementAndGet();
            logThrottled(SKIPPED.get(),
                    "[TNP] diagnostics.snapshotAsync=false，已跳过自动快照落盘（不再主线程同步写）。");
            return;
        }

        ThreadPoolExecutor exec;
        try {
            exec = executor();
        } catch (Throwable t) {
            long n = FAILED.incrementAndGet();
            logThrottled(n, "[TNP] 快照线程池创建失败，本次快照丢弃：" + t);
            return;
        }

        // 先占位再判断：1.2.1 是 get() 之后才 increment()，两个线程（主线程 + 任何外部调用）
        // 同时通过检查时会多进一个任务，PENDING 能短暂越过上限。现在把"占位"和"判断"
        // 合并成一次原子操作，越界就当场回滚 —— 单线程调用时行为不变，多线程时不再漏计。
        int cap = Math.min(Math.max(1, cfg.snapshotQueueCapacity), POOL_QUEUE_CAPACITY);
        if (PENDING.incrementAndGet() > cap) {
            PENDING.decrementAndGet();
            DROPPED.incrementAndGet();
            return;
        }
        try {            exec.execute(() -> {
                try {
                    write(snapshot, cfg);
                } catch (Throwable t) {
                    long n = FAILED.incrementAndGet();
                    logThrottled(n, "[TNP] 快照写入异常：" + t);
                } finally {
                    PENDING.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            // 池已 shutdown 或队列被占满：直接丢，绝不回退同步写
            PENDING.decrementAndGet();
            DROPPED.incrementAndGet();
        }
    }

    /** 同步写一份快照。**只允许在工作线程或命令线程调用**，不要在主 tick 里用。 */
    public static Path write(TeleportSnapshot snapshot, Settings.Snapshot cfg) {
        try {
            Path dir = directory();
            Files.createDirectories(dir);
            String name = sanitize(snapshot.playerName) + "-" + NAME_TS.format(Instant.ofEpochMilli(snapshot.epochMs))
                    + "-" + (snapshot.epochMs % 1000) + ".txt";
            Path file = dir.resolve(name);

            String text = snapshot.render();
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > cfg.maxSnapshotBytes) {
                // 理论上不会发生（render 是定长表格），留着防御异常数据把磁盘写爆
                int cut = cfg.maxSnapshotBytes - 200;
                if (cut < 0) {
                    cut = 0;
                }
                text = text.substring(0, Math.min(text.length(), cut))
                        + "\n...（超出 maxSnapshotBytes，已截断）\n";
            }
            Files.writeString(file, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            WRITTEN.incrementAndGet();
            rotate(cfg.keepSnapshotFiles);
            return file;
        } catch (IOException e) {
            long n = FAILED.incrementAndGet();
            logThrottled(n, "[TNP] 快照写入失败：" + e);
            return null;
        }
    }

    /**
     * 关服时调用：停止接收新任务，最多等 2 秒把队列里的写完，然后强制结束。
     *
     * <p>三件事必须一起做，否则账目对不上：
     * <ul>
     *   <li>已经排队但**从未启动**的任务，{@code shutdownNow()} 会把它们还回来 ——
     *       它们不会再执行，所以其 {@code finally} 里的 {@code PENDING--} 永远不会发生，
     *       必须在外面手动扣减，否则 {@link #pendingWrites()} 会永久显示一个假的积压；</li>
     *   <li>正在执行的那一个不受影响，它会自己走完 {@code finally}；</li>
     *   <li>关服时打一行汇总，把这轮运行的落盘/丢弃/失败/残留一次性交代清楚，
     *       管理员不用翻日志猜"是不是有东西没写完"。</li>
     * </ul>
     */
    public static void shutdown() {
        ThreadPoolExecutor e;
        synchronized (SnapshotStore.class) {
            e = executor;
            executor = null;
        }
        if (e == null) {
            return;
        }
        int pendingAtShutdown = PENDING.get();
        e.shutdown();
        boolean clean = false;
        try {
            clean = e.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (!clean) {
            List<Runnable> rest = e.shutdownNow();
            if (!rest.isEmpty()) {
                DROPPED.addAndGet(rest.size());
                PENDING.addAndGet(-rest.size());
            }
        }
        int left = PENDING.get();
        if (left > 0) {
            // 正常情况下最多只剩"正在写的那一个"，它会在毫秒级结束。
            // 这里只报告不修改，免得掩盖真实的写盘卡死。
            TeleportNetOpt.LOGGER.warn("[TNP] 关服时仍有 {} 个快照写入未完成（排队 {}/丢弃 {}）",
                    left, pendingAtShutdown, DROPPED.get());
        }
        TeleportNetOpt.LOGGER.info("[TNP] 快照线程池已关闭：写盘 {}，丢弃 {}，失败 {}，跳过 {}，关服时排队 {}",
                WRITTEN.get(), DROPPED.get(), FAILED.get(), SKIPPED.get(), pendingAtShutdown);
    }

    /** 失败日志限流：第 1 次必打，其后每 {@link #LOG_EVERY} 次打一条。 */
    private static void logThrottled(long n, String msg) {
        if (n == 1L || n % LOG_EVERY == 0L) {
            TeleportNetOpt.LOGGER.warn("{}（累计失败 {} 次，队列丢弃 {} 次）", msg, n, DROPPED.get());
        }
    }

    public static int pendingWrites() {
        return PENDING.get();
    }

    /**
     * 正在执行的任务数。有界池只有 1 个线程，所以正常只可能是 0 或 1。
     *
     * <p>{@link #pendingWrites()} 是"已提交未完成"，含排队 + 执行中；这两个值分开看，
     * 才能区分"积压"（排队多）和"写盘卡住"（active=1 且长时间不变）。
     */
    public static int activeWrites() {
        ThreadPoolExecutor e = executor;
        return e == null ? 0 : e.getActiveCount();
    }

    /** 队列中尚未开始执行的任务数。 */
    public static int queuedTasks() {
        ThreadPoolExecutor e = executor;
        return e == null ? 0 : e.getQueue().size();
    }

    public static long droppedWrites() {
        return DROPPED.get();
    }

    public static long writtenCount() {
        return WRITTEN.get();
    }

    /** 写入失败次数（含建池失败、写盘异常、执行异常）。 */
    public static long failedWrites() {
        return FAILED.get();
    }

    /** 因 async 关闭而跳过的次数。 */
    public static long skippedWrites() {
        return SKIPPED.get();
    }

    private static void rotate(int keep) {
        Path dir = directory();
        if (!Files.isDirectory(dir)) {
            return;
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path p : stream) {
                files.add(p);
            }
        } catch (IOException e) {
            return;
        }
        if (files.size() <= keep) {
            return;
        }
        files.sort(Comparator.comparingLong(p -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return 0L;
            }
        }));
        int remove = files.size() - keep;
        for (int i = 0; i < remove; i++) {
            try {
                Files.deleteIfExists(files.get(i));
            } catch (IOException ignored) {
                // 删不掉就算了，下一次轮转再试
            }
        }
    }

    private static String sanitize(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            sb.append(Character.isLetterOrDigit(c) || c == '_' || c == '-' ? c : '_');
        }
        return sb.length() == 0 ? "player" : sb.toString();
    }

    public static int fileCount() {
        Path dir = directory();
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        int n = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.txt")) {
            for (Path ignored : stream) {
                n++;
            }
        } catch (IOException ignored) {
        }
        return n;
    }
}
