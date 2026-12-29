import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.netty.NettyChunkTransportAdapter;
import io.netty.buffer.ByteBuf;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * Real-time 30-Minute (36,000 ticks @ 20 TPS) Pure Java 17 Core + Real Netty 4.1.82.Final EmbeddedChannel Soak Test.
 * Runs alongside the real Forge 47.4.29 dedicated server 30-minute soak so BOTH:
 *   - Real Forge 47.4.29 JVM/Server stability (0 live MC clients), AND
 *   - Real 30-minute Core + Netty EmbeddedChannel continuous load (50 simulated sessions, churn, backpressure, dim switch, Forget)
 * are measured with exact minute-by-minute telemetry and strictly separated in 30-MINUTE-SOAK-REPORT.md.
 */
public final class CoreNetty30MinSoak {
    private static final long KiB = 1024L;

    public static void main(String[] args) throws Exception {
        int durationMinutes = (args.length > 0) ? Integer.parseInt(args[0]) : 30;
        int ticksPerMinute = 1_200; // 20 TPS * 60 s
        int totalTicks = durationMinutes * ticksPerMinute;

        System.out.printf("=== Core + Real Netty %s 30-Minute Real-Time Soak (%d min = %d ticks @ 20 TPS, JDK %s) ===%n",
                EmbeddedChannel.class.getPackage().getImplementationVersion(),
                durationMinutes, totalTicks, System.getProperty("java.version"));
        System.out.println("NOTE: Companion Core+Netty EmbeddedChannel soak (explicitly NOT multiplayer Forge TCP test).");
        System.out.println("Minute | HeapUsedMiB | HeapCommMiB | GC_Cnt | GC_Ms | Players | QueueLen | InFlight | Inbox | UnwritableTicks | Committed | AsyncFail | DupIgnored | HistorySize");

        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, false);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);

        Random rng = new Random(20261229L);
        List<FairChunkScheduler.PlayerState> roster = new ArrayList<>();
        List<EmbeddedChannel> channels = new ArrayList<>();
        long[] epochs = new long[50];
        UUID[] uuids = new UUID[50];
        for (int i = 0; i < 50; i++) {
            uuids[i] = UUID.nameUUIDFromBytes(("SoakP_" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            epochs[i] = 1L;
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuids[i], 1L), "S" + i);
            EmbeddedChannel ch = new EmbeddedChannel();
            ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 64 * 1024));
            adapter.bindChannel(p.sessionKey, ch);
            roster.add(p);
            channels.add(ch);
        }

        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        long unwritablePlayerTicks = 0;
        long totalCommitted = 0;
        long duplicateCommitViolations = 0;
        long callbackExceptions = 0;
        Set<Long> recentCommittedWindow = new HashSet<>();

        long startMs = System.currentTimeMillis();
        printRow(0, mem, roster, tracker, unwritablePlayerTicks, totalCommitted);

        for (int t = 1; t <= totalTicks; t++) {
            long tickTargetMs = startMs + t * 50L;

            // Periodic realistic lifecycle events:
            // 1. Every 200 ticks (10s): reconnect 1 player on new epoch (disconnect + stale cleanup + fresh EmbeddedChannel)
            if (t % 200 == 0) {
                int idx = (t / 200) % 50;
                FairChunkScheduler.PlayerState oldP = roster.get(idx);
                EmbeddedChannel oldCh = channels.get(idx);
                sched.onPlayerDisconnect(oldP);
                adapter.unbindChannel(oldP.sessionKey);
                oldCh.finishAndReleaseAll();

                epochs[idx]++;
                FairChunkScheduler.PlayerState newP = new FairChunkScheduler.PlayerState(
                        new PlayerSessionKey(uuids[idx], epochs[idx]), "S" + idx);
                EmbeddedChannel newCh = new EmbeddedChannel();
                newCh.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 64 * 1024));
                adapter.bindChannel(newP.sessionKey, newCh);
                roster.set(idx, newP);
                channels.set(idx, newCh);
            }

            // 2. Every 100 ticks (5s): dimension switch on 1 player + Forget on 2 players
            if (t % 100 == 0) {
                int dIdx = (t / 100) % 50;
                sched.onDimensionSwitch(roster.get(dIdx));
                for (int k = 1; k <= 2; k++) {
                    FairChunkScheduler.PlayerState fp = roster.get((dIdx + k) % 50);
                    if (!fp.queue.isEmpty()) {
                        var head = fp.queue.peekBest();
                        if (head != null) sched.onForgetChunk(fp, head.cx, head.cz);
                    }
                }
            }

            // 3. Steady chunk arrivals + periodic backpressure simulation (delay flush for 10 ticks every 120 ticks on 5 players)
            boolean holdFlush = (t % 120) >= 100 && (t % 120) < 110;
            for (int i = 0; i < 50; i++) {
                FairChunkScheduler.PlayerState p = roster.get(i);
                EmbeddedChannel ch = channels.get(i);
                adapter.syncBackpressureFromChannel(p);
                if (!ch.isWritable()) unwritablePlayerTicks++;
                if (p.queue.size() < 4 && rng.nextDouble() < 0.65) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 3;
                    long sz = (rng.nextInt(4) == 0 ? 64 : 40) * KiB;
                    sched.enqueueChunk(p, "c", seq & 1023, seq >>> 10, p.currentGeneration, sz, 64);
                }
            }

            try {
                List<Long> committed = sched.drainTickNoSnapshot(roster, 1.0);
                totalCommitted += committed.size();
                if (recentCommittedWindow.size() > 200_000) recentCommittedWindow.clear();
                for (long tok : committed) {
                    if (!recentCommittedWindow.add(tok)) duplicateCommitViolations++;
                }
            } catch (Throwable ex) {
                callbackExceptions++;
                ex.printStackTrace();
            }

            // Flush channels (except 5 backpressured players during holdFlush window to exercise real WriteBufferWaterMark!)
            for (int i = 0; i < 50; i++) {
                if (holdFlush && i < 5) continue;
                EmbeddedChannel ch = channels.get(i);
                ch.flush();
                ByteBuf out;
                while ((out = ch.readOutbound()) != null) out.release();
            }

            // Inject occasional synthetic async failure on stale/closed token to test resilience
            if (t % 600 == 0) {
                tracker.postFutureFailure(roster.get(0).sessionKey, 1L, "soak-late-dup-probe");
            }

            if (t % ticksPerMinute == 0) {
                printRow(t / ticksPerMinute, mem, roster, tracker, unwritablePlayerTicks, totalCommitted);
            }

            long sleepMs = tickTargetMs - System.currentTimeMillis();
            if (sleepMs > 1) Thread.sleep(sleepMs);
        }

        // Final drain & graceful shutdown check
        for (EmbeddedChannel ch : channels) {
            ch.flush();
            ByteBuf out;
            while ((out = ch.readOutbound()) != null) out.release();
        }
        for (int k = 0; k < 20; k++) {
            for (FairChunkScheduler.PlayerState p : roster) adapter.syncBackpressureFromChannel(p);
            sched.drainTickNoSnapshot(roster, 1.0);
            for (EmbeddedChannel ch : channels) {
                ch.flush();
                ByteBuf out;
                while ((out = ch.readOutbound()) != null) out.release();
            }
        }
        long stopStart = System.nanoTime();
        int settledOnStop = sched.onServerStop(roster);
        long stopMs = (System.nanoTime() - stopStart) / 1_000_000L;
        for (EmbeddedChannel ch : channels) ch.finishAndReleaseAll();

        int remainingQueue = 0;
        long remainingInFlightBytes = 0;
        for (FairChunkScheduler.PlayerState p : roster) {
            remainingQueue += p.queue.size();
            remainingInFlightBytes += p.inFlightChunkBytes;
        }
        long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
        System.out.printf("%n=== SOAK SHUTDOWN VERIFICATION (elapsed=%ds, onServerStop=%dms) ===%n", elapsedSec, stopMs);
        System.out.printf("totalCommitted=%d | settledOnStop=%d | remainingQueue=%d | remainingInFlightBytes=%d | trackerInFlight=%d | pendingInbox=%d | historySize=%d | dupCommits=%d | exceptions=%d%n",
                totalCommitted, settledOnStop, remainingQueue, remainingInFlightBytes,
                tracker.inFlightCount(), tracker.pendingInboxSize(), tracker.historySize(),
                duplicateCommitViolations, callbackExceptions);

        if (remainingQueue != 0 || remainingInFlightBytes != 0 || tracker.inFlightCount() != 0
                || tracker.pendingInboxSize() != 0 || duplicateCommitViolations != 0 || callbackExceptions != 0) {
            throw new AssertionError("SOAK INVARIANT VIOLATION!");
        }
        System.out.println("CORE+NETTY 30-MINUTE REAL-TIME SOAK: PASS");
    }

    private static void printRow(int min, MemoryMXBean mem, List<FairChunkScheduler.PlayerState> roster,
                                 AsyncDispatchTracker tracker, long unwritableTicks, long totalCommitted) {
        MemoryUsage heap = mem.getHeapMemoryUsage();
        long gcCnt = 0, gcMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc.getCollectionCount() > 0) gcCnt += gc.getCollectionCount();
            if (gc.getCollectionTime() > 0) gcMs += gc.getCollectionTime();
        }
        int qSum = 0;
        for (FairChunkScheduler.PlayerState p : roster) qSum += p.queue.size();
        System.out.printf("T+%02dm  | %11.2f | %11.2f | %6d | %5d | %7d | %8d | %8d | %5d | %15d | %9d | %9d | %10d | %11d%n",
                min, heap.getUsed() / (1024.0 * 1024.0), heap.getCommitted() / (1024.0 * 1024.0),
                gcCnt, gcMs, roster.size(), qSum, tracker.inFlightCount(), tracker.pendingInboxSize(),
                unwritableTicks, totalCommitted, tracker.asyncFailureCount(),
                tracker.lateOrDuplicateCallbackIgnoredCount(), tracker.historySize());
        System.out.flush();
    }
}
