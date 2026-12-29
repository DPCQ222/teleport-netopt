import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.core.PlayerSessionKey;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Pure Java 17 Performance Baseline Benchmark (Section 7 — Runtime Validation & Integration Audit).
 *
 * Measures on real JDK 17 with JVM warmup:
 *   1. PlayerChunkQueue microbenchmarks (sizes 64, 256, 1024 stationary, 1024 moving, 1024 Forget, 8192 stress)
 *      — sort time, pollBest time, Forget/cancelByKey time, total op latency, GC count/time, and exact heap allocation.
 *   2. FairChunkScheduler per-tick scheduling latency (avg/P50/P95/P99/max us/tick), per-player cost (ns/player/tick),
 *      and heap allocation pressure across player scales N = {10, 50, 100, 500, 1000, 3000, 5000}.
 *
 * Strictly labeled as Pure Java Core standalone benchmark — NOT real Minecraft/Forge server throughput.
 */
public final class CorePerformanceBenchmark {

    private static final long KiB = 1024L;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.5 Pure Java Core Performance Baseline (Real JDK "
                + System.getProperty("java.version") + ") ===");
        System.out.println("JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version"));
        System.out.println("CPUs: " + Runtime.getRuntime().availableProcessors()
                + " | MaxHeap: " + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MiB");

        runQueueMicrobenchmarks();
        runSchedulerScaleBenchmarks();
    }

    private static long currentThreadAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
            return sunBean.getCurrentThreadAllocatedBytes();
        }
        return -1L;
    }

    private static long[] snapshotGc() {
        long count = 0;
        long timeMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0) count += c;
            if (t > 0) timeMs += t;
        }
        return new long[]{count, timeMs};
    }

    private static long percentile(long[] sorted, double p) {
        if (sorted.length == 0) return 0L;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static void runQueueMicrobenchmarks() {
        System.out.println("\n--- [Part 1] PlayerChunkQueue Microbenchmarks (MB-1 .. MB-6) ---");
        // Warmup
        benchQueueCase("WARMUP", 256, 200, false, false, true);

        benchQueueCase("MB-1 (Q=64, stationary)", 64, 1_000, false, false, false);
        benchQueueCase("MB-2 (Q=256, stationary)", 256, 1_000, false, false, false);
        benchQueueCase("MB-3 (Q=1024, stationary)", 1024, 500, false, false, false);
        benchQueueCase("MB-4 (Q=1024, moving every tick)", 1024, 500, true, false, false);
        benchQueueCase("MB-5 (Q=1024, high-freq Forget 32/tick)", 1024, 500, false, true, false);
        benchQueueCase("MB-6 (Q=8192, stress moving)", 8192, 100, true, false, false);
    }

    private static void benchQueueCase(String label, int qSize, int ticks,
                                       boolean moveEveryTick, boolean highFreqForget, boolean silent) {
        PlayerChunkQueue q = new PlayerChunkQueue();
        long tok = 1;
        long seq = 1;
        int side = (int) Math.ceil(Math.sqrt(qSize));
        int coordSeq = 0;

        for (int i = 0; i < qSize; i++) {
            int cx = (coordSeq % side) - side / 2;
            int cz = (coordSeq / side) - side / 2;
            coordSeq++;
            q.enqueue(new PlayerChunkQueue.ChunkTask(tok++, "c", cx, cz, 1, seq++, 40 * KiB), qSize + 128, 1, null);
        }

        long[] sortNs = new long[ticks];
        long[] pollNs = new long[ticks];
        long[] forgetNs = new long[ticks];
        long[] totalTickNs = new long[ticks];

        long allocBefore = currentThreadAllocatedBytes();
        long[] gcBefore = snapshotGc();

        int px = 0, pz = 0;
        for (int t = 0; t < ticks; t++) {
            if (moveEveryTick) {
                px = (t & 15) - 8;
                pz = ((t >>> 4) & 15) - 8;
            }
            long t0 = System.nanoTime();
            q.ensureOrdered(px, pz, 3, 6, true);
            long t1 = System.nanoTime();

            // Poll 8 chunks per tick and refill 8 to keep queue steady at qSize
            int polls = Math.min(8, q.size());
            for (int k = 0; k < polls; k++) {
                PlayerChunkQueue.ChunkTask head = q.peekBest();
                if (head != null) q.pollExactTail(head.dispatchToken);
            }
            long t2 = System.nanoTime();

            int forgets = 0;
            if (highFreqForget) {
                for (int k = 0; k < 32; k++) {
                    int fIdx = (t * 32 + k) % qSize;
                    int fx = (fIdx % side) - side / 2;
                    int fz = (fIdx / side) - side / 2;
                    if (q.cancelByKey(PlayerChunkQueue.ChunkTask.pack(fx, fz)) != null) forgets++;
                }
            }
            long t3 = System.nanoTime();

            // Refill polled + forgotten slots
            int refill = polls + forgets;
            for (int k = 0; k < refill; k++) {
                int cx = (coordSeq % (side * 2)) - side;
                int cz = ((coordSeq / (side * 2)) % (side * 2)) - side;
                coordSeq++;
                q.enqueue(new PlayerChunkQueue.ChunkTask(tok++, "r", cx, cz, 1, seq++, 40 * KiB), qSize + 128, 1, null);
            }
            long t4 = System.nanoTime();

            sortNs[t] = t1 - t0;
            pollNs[t] = t2 - t1;
            forgetNs[t] = t3 - t2;
            totalTickNs[t] = t4 - t0;
        }

        long allocAfter = currentThreadAllocatedBytes();
        long[] gcAfter = snapshotGc();

        if (silent) return;
        Arrays.sort(sortNs);
        Arrays.sort(pollNs);
        Arrays.sort(forgetNs);
        Arrays.sort(totalTickNs);
        double avgSortUs = avg(sortNs) / 1_000.0;
        double avgPollUs = avg(pollNs) / 1_000.0;
        double avgForgetUs = avg(forgetNs) / 1_000.0;
        double avgTotalUs = avg(totalTickNs) / 1_000.0;
        double allocKBPerTick = (allocBefore >= 0 && allocAfter >= allocBefore)
                ? (double) (allocAfter - allocBefore) / (ticks * 1024.0) : -1.0;

        System.out.printf("  %-40s | sort avg=%7.2fus p99=%7.2fus | poll8=%5.2fus | forget=%5.2fus | total avg=%7.2fus p99=%7.2fus | alloc=%6.2fKiB/t | GC=+%d (%dms)%n",
                label, avgSortUs, percentile(sortNs, 0.99) / 1_000.0,
                avgPollUs, avgForgetUs, avgTotalUs, percentile(totalTickNs, 0.99) / 1_000.0,
                allocKBPerTick, gcAfter[0] - gcBefore[0], gcAfter[1] - gcBefore[1]);
    }

    private static void runSchedulerScaleBenchmarks() {
        System.out.println("\n--- [Part 2] FairChunkScheduler Tick Cost vs Player Scale (Real JDK 17) ---");
        // Warmup
        benchScale(100, 300, true, true);

        int[] scales = {10, 50, 100, 500, 1000, 3000, 5000};
        for (int n : scales) {
            benchScale(n, 500, true, false);
        }
        System.out.println("\n--- [Part 3] FairChunkScheduler Tick Cost (sortByDistance=false, FIFO mode, cap=500) ---");
        for (int n : new int[]{100, 500, 1000, 3000, 5000}) {
            benchScale(n, 500, false, false);
        }
    }

    private static void benchScale(int n, int ticks, boolean sortByDistance, boolean silent) {
        FairChunkScheduler.Config cfg = new FairChunkScheduler.Config(
                1536 * KiB, 96, 384 * KiB, 1, 8, 3, 6, 80, 90, sortByDistance, 500);
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler.DispatchTransport transport = new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(
                    FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
                st.add(t.dispatchToken);
                sk.add(p.sessionKey);
                return FairChunkScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        FairChunkScheduler sched = new FairChunkScheduler(cfg, transport);
        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                    PlayerSessionKey.fromSeed("Bench" + n + "_" + i, 1L), "B" + i);
            players.add(p);
            for (int c = 0; c < 4; c++) {
                sched.enqueueChunk(p, "i", c, 0, 1, 40 * KiB, 32);
            }
        }

        long[] tickNs = new long[ticks];
        long totalDispatched = 0;
        long allocBefore = currentThreadAllocatedBytes();
        long[] gcBefore = snapshotGc();

        for (int t = 0; t < ticks; t++) {
            for (int i = 0; i < n; i++) {
                FairChunkScheduler.PlayerState p = players.get(i);
                if (p.queue.size() < 2) {
                    int base = p.totalSentChunks + p.queue.size() + 4;
                    sched.enqueueChunk(p, "r", base & 511, base >>> 9, 1, 40 * KiB, 32);
                }
            }
            long t0 = System.nanoTime();
            List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
            long t1 = System.nanoTime();
            tickNs[t] = t1 - t0;
            totalDispatched += committed.size();
            for (int i = 0; i < st.size(); i++) {
                sched.tracker().postFutureSuccess(sk.get(i), st.get(i));
            }
            st.clear();
            sk.clear();
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        long allocAfter = currentThreadAllocatedBytes();
        long[] gcAfter = snapshotGc();
        if (silent) return;

        Arrays.sort(tickNs);
        double avgUs = avg(tickNs) / 1_000.0;
        double p50Us = percentile(tickNs, 0.50) / 1_000.0;
        double p95Us = percentile(tickNs, 0.95) / 1_000.0;
        double p99Us = percentile(tickNs, 0.99) / 1_000.0;
        double maxUs = tickNs[tickNs.length - 1] / 1_000.0;
        double nsPerPlayer = avg(tickNs) / n;
        double allocKBPerTick = (allocBefore >= 0 && allocAfter >= allocBefore)
                ? (double) (allocAfter - allocBefore) / (ticks * 1024.0) : -1.0;

        System.out.printf("  N=%4d (sort=%-5s) | tick[avg=%7.1fus p50=%7.1fus p95=%7.1fus p99=%7.1fus max=%8.1fus] | perPlayer=%6.1fns/t | sent=%5d | alloc=%7.1fKiB/t | GC=+%d (%dms)%n",
                n, sortByDistance, avgUs, p50Us, p95Us, p99Us, maxUs, nsPerPlayer,
                totalDispatched, allocKBPerTick, gcAfter[0] - gcBefore[0], gcAfter[1] - gcBefore[1]);
    }

    private static double avg(long[] arr) {
        long s = 0;
        for (long v : arr) s += v;
        return (double) s / arr.length;
    }
}
