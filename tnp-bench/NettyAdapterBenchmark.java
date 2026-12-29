import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.netty.NettyChunkTransportAdapter;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Real Netty 4.1.82.Final EmbeddedChannel Adapter Performance Baseline (Real JDK 17).
 * Measures adapter dispatch + ByteBuf write + ChannelFutureListener -> Core inbox -> drain overhead.
 * Strictly labeled as Netty EmbeddedChannel microbenchmark (NOT real TCP / OS socket / Forge throughput).
 */
public final class NettyAdapterBenchmark {
    private static final long KiB = 1024L;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.5 Netty Adapter EmbeddedChannel Baseline (Real JDK "
                + System.getProperty("java.version") + ", Netty "
                + EmbeddedChannel.class.getPackage().getImplementationVersion() + ") ===");
        runBench("WARMUP", 10, 200, true);
        runBench("NETTY-BENCH-10P  (10 players, 38 chunks/tick)", 10, 500, false);
        runBench("NETTY-BENCH-50P  (50 players, 38 chunks/tick)", 50, 500, false);
        runBench("NETTY-BENCH-100P (100 players, 38 chunks/tick)", 100, 500, false);
    }

    private static long currentThreadAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean && sunBean.isThreadAllocatedMemorySupported()) {
            return sunBean.getCurrentThreadAllocatedBytes();
        }
        return -1L;
    }

    private static long[] snapshotGc() {
        long c = 0, t = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc.getCollectionCount() > 0) c += gc.getCollectionCount();
            if (gc.getCollectionTime() > 0) t += gc.getCollectionTime();
        }
        return new long[]{c, t};
    }

    private static void runBench(String label, int nPlayers, int ticks, boolean silent) {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(nPlayers);
        List<EmbeddedChannel> channels = new ArrayList<>(nPlayers);

        for (int i = 0; i < nPlayers; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                    PlayerSessionKey.fromSeed("NB_" + nPlayers + "_" + i, 1L), "N" + i);
            EmbeddedChannel ch = new EmbeddedChannel();
            adapter.bindChannel(p.sessionKey, ch);
            players.add(p);
            channels.add(ch);
            for (int c = 0; c < 4; c++) sched.enqueueChunk(p, "i", c, 0, 1, 40 * KiB, 32);
        }

        long[] tickNs = new long[ticks];
        long totalChunks = 0;
        long allocBefore = currentThreadAllocatedBytes();
        long[] gcBefore = snapshotGc();

        for (int t = 0; t < ticks; t++) {
            for (int i = 0; i < nPlayers; i++) {
                FairChunkScheduler.PlayerState p = players.get(i);
                if (p.queue.size() < 2) {
                    int base = p.totalSentChunks + p.queue.size() + 4;
                    sched.enqueueChunk(p, "r", base & 511, base >>> 9, 1, 40 * KiB, 32);
                }
            }
            long t0 = System.nanoTime();
            List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
            for (EmbeddedChannel ch : channels) {
                ByteBuf out;
                while ((out = ch.readOutbound()) != null) out.release();
            }
            long t1 = System.nanoTime();
            tickNs[t] = t1 - t0;
            totalChunks += committed.size();
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        long allocAfter = currentThreadAllocatedBytes();
        long[] gcAfter = snapshotGc();
        for (EmbeddedChannel ch : channels) ch.finishAndReleaseAll();
        if (silent) return;

        Arrays.sort(tickNs);
        long sum = 0;
        for (long v : tickNs) sum += v;
        double avgUs = (double) sum / ticks / 1_000.0;
        double p95Us = tickNs[(int) Math.ceil(0.95 * ticks) - 1] / 1_000.0;
        double p99Us = tickNs[(int) Math.ceil(0.99 * ticks) - 1] / 1_000.0;
        double usPerChunk = (double) sum / Math.max(1L, totalChunks) / 1_000.0;
        double allocKiBPerTick = (allocBefore >= 0 && allocAfter >= allocBefore)
                ? (double) (allocAfter - allocBefore) / (ticks * 1024.0) : -1.0;

        System.out.printf("  %-46s | tick[avg=%6.1fus p95=%6.1fus p99=%7.1fus] | perChunk=%5.2fus | chunks=%5d | alloc=%7.1fKiB/t | GC=+%d (%dms)%n",
                label, avgUs, p95Us, p99Us, usPerChunk, totalChunks, allocKiBPerTick,
                gcAfter[0] - gcBefore[0], gcAfter[1] - gcBefore[1]);
    }
}
