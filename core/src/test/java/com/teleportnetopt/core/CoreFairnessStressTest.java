package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * P3 (v2.2.5 — Fixed Waiting-Time Telemetry): Standalone Long-Horizon Fairness Stress Test Suite
 * directly driving com.teleportnetopt.core.FairChunkScheduler (independent of ReferenceScheduler).
 *
 * Strictly separates TWO distinct waiting-time concepts (never conflated):
 * 1. Player-level consecutive unserved streak (PlayerUnserved):
 *      - Counts consecutive active eligible ticks where a backlogged player received 0 dispatches.
 * 2. True per-task queueing wait (TaskWait — measured directly from exact dispatchToken enqueue -> commit):
 *      - Every enqueued dispatchToken records its exact enqueueTick and player active-schedulable clock.
 *      - Every committed dispatchToken computes exact wait = (commitTick - enqueueTick) in wall ticks
 *        AND activeWait = (commitActiveClock - enqueueActiveClock) excluding NET_PAUSED / unwritable ticks.
 *      - Tracks per-player oldest uncommitted task age (peak & end-of-run), global Max / Avg / P95 / P99,
 *        cross-player average-wait distribution (min / P50 / P95 / max), and explicit lifecycle accounting
 *        for paused, unwritable, disconnected, and exited players.
 */
public final class CoreFairnessStressTest {

    private static final long KiB = 1024L;
    private static final long[] SEEDS = {22501L, 22502L, 22503L, 22504L, 22505L};
    private static int passed = 0;

    /** Growable primitive int list for exact P50/P95/P99 sorting with zero Integer boxing overhead. */
    private static final class IntList {
        private int[] data = new int[256];
        private int size;

        void add(int v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = v;
        }

        int size() { return size; }

        int[] toSortedCopy() {
            int[] copy = Arrays.copyOf(data, size);
            Arrays.sort(copy);
            return copy;
        }
    }

    private record PendingTask(long token, PlayerSessionKey owner, long coordKey, int enqueueTick, int enqueueActiveClock) {}

    /**
     * Tracks BOTH:
     * - Player-level unserved streak (consecutive eligible ticks with 0 dispatches)
     * - Per-player active schedulable clock (freezes during NET_PAUSED / unwritable / isolated)
     * - Per-player pending tasks in O(1) insertion order for exact oldest uncommitted task age
     * - Per-player committed task wait totals for cross-player waiting-time distribution
     */
    private static final class PlayerTelemetry {
        // Player-level unserved streak (distinct from per-task wait!)
        int currentUnservedStreak;
        int maxUnservedStreak;
        long totalUnservedEligibleTicks;
        long eligibleBacklogTicks;

        // Active schedulable clock (increments only when player is NOT paused, NOT isolated, and channel writable)
        int activeClock;
        int pausedOrUnwritableTicks;
        int maxQueueSeen;
        int prevSentChunks;

        // True per-task tracking (insertion-ordered by enqueueTick -> iterator().next() is O(1) oldest task!)
        final LinkedHashMap<Long, PendingTask> pendingByToken = new LinkedHashMap<>();
        final Map<Long, Long> pendingTokenByCoord = new HashMap<>();

        int committedTaskCount;
        long sumTaskWaitWall;
        long sumTaskWaitActive;
        int maxTaskWaitWall;
        int maxTaskWaitActive;

        int maxOldestPendingAgeWall;
        int maxOldestPendingAgeActive;
        int endOldestPendingAgeWall;
        int endOldestPendingAgeActive;

        int abortedOnDisconnectTasks;
        int replacedTasks;

        void onTickAdvanceBeforeDrain(FairChunkScheduler.PlayerState p, boolean channelWritable) {
            if (p.isPaused() || p.isolated || !channelWritable) {
                pausedOrUnwritableTicks++;
            } else {
                activeClock++;
            }
        }

        void onTickAfterDrain(FairChunkScheduler.PlayerState p, int tick, boolean channelWritable) {
            maxQueueSeen = Math.max(maxQueueSeen, p.queue.size());
            int delta = p.totalSentChunks - prevSentChunks;
            prevSentChunks = p.totalSentChunks;

            boolean activeEligible = !p.isPaused() && !p.isolated && channelWritable;
            if (activeEligible) {
                if (delta > 0) {
                    eligibleBacklogTicks++;
                    currentUnservedStreak = 0;
                } else if (!p.queue.isEmpty()) {
                    eligibleBacklogTicks++;
                    currentUnservedStreak++;
                    totalUnservedEligibleTicks++;
                    if (currentUnservedStreak > maxUnservedStreak) {
                        maxUnservedStreak = currentUnservedStreak;
                    }
                }
            }

            if (!pendingByToken.isEmpty()) {
                PendingTask oldest = pendingByToken.values().iterator().next();
                int ageWall = tick - oldest.enqueueTick();
                int ageActive = activeClock - oldest.enqueueActiveClock();
                if (ageWall > maxOldestPendingAgeWall) maxOldestPendingAgeWall = ageWall;
                if (ageActive > maxOldestPendingAgeActive) maxOldestPendingAgeActive = ageActive;
                endOldestPendingAgeWall = ageWall;
                endOldestPendingAgeActive = ageActive;
            } else {
                endOldestPendingAgeWall = 0;
                endOldestPendingAgeActive = 0;
            }
        }

        double unservedRatio() {
            return eligibleBacklogTicks == 0 ? 0.0 : (double) totalUnservedEligibleTicks / eligibleBacklogTicks;
        }

        double avgTaskWaitWall() {
            return committedTaskCount == 0 ? 0.0 : (double) sumTaskWaitWall / committedTaskCount;
        }

        double avgTaskWaitActive() {
            return committedTaskCount == 0 ? 0.0 : (double) sumTaskWaitActive / committedTaskCount;
        }
    }

    /**
     * Global exact dispatchToken -> enqueue/commit latency collector.
     * Never infers task wait from per-player dispatch booleans.
     */
    private static final class ScenarioLatencyCollector {
        final Map<PlayerSessionKey, PlayerTelemetry> byPlayer = new HashMap<>();
        final Map<Long, PendingTask> globalPending = new HashMap<>();
        final IntList allCommittedWallWaits = new IntList();
        final IntList allCommittedActiveWaits = new IntList();
        long totalAbortedOnDisconnect;
        long totalReplaced;
        long totalEnqueueRejected;

        PlayerTelemetry register(PlayerSessionKey key) {
            return byPlayer.computeIfAbsent(key, k -> new PlayerTelemetry());
        }

        long enqueueTracked(FairChunkScheduler sched, FairChunkScheduler.PlayerState p,
                            String label, int cx, int cz, int gen, long bytes, int maxQueued, int tick) {
            PlayerTelemetry pt = register(p.sessionKey);
            long tok = sched.enqueueChunk(p, label, cx, cz, gen, bytes, maxQueued);
            if (tok <= 0) {
                totalEnqueueRejected++;
                return tok;
            }
            long coordKey = PlayerChunkQueue.ChunkTask.pack(cx, cz);
            Long replacedTok = pt.pendingTokenByCoord.put(coordKey, tok);
            if (replacedTok != null) {
                pt.pendingByToken.remove(replacedTok);
                globalPending.remove(replacedTok);
                pt.replacedTasks++;
                totalReplaced++;
            }
            PendingTask task = new PendingTask(tok, p.sessionKey, coordKey, tick, pt.activeClock);
            pt.pendingByToken.put(tok, task);
            globalPending.put(tok, task);
            return tok;
        }

        void onBeforeTick(List<FairChunkScheduler.PlayerState> roster) {
            onBeforeTick(roster, Map.of());
        }

        void onBeforeTick(List<FairChunkScheduler.PlayerState> roster, Map<PlayerSessionKey, Boolean> writableOverride) {
            for (FairChunkScheduler.PlayerState p : roster) {
                boolean writable = writableOverride.getOrDefault(p.sessionKey, true);
                register(p.sessionKey).onTickAdvanceBeforeDrain(p, writable);
            }
        }

        void onCommittedTokens(List<Long> committedTokens, int commitTick) {
            for (long tok : committedTokens) {
                PendingTask task = globalPending.remove(tok);
                if (task == null) {
                    throw new AssertionError("Committed token " + tok + " was not tracked in globalPending!");
                }
                PlayerTelemetry pt = byPlayer.get(task.owner());
                pt.pendingByToken.remove(tok);
                Long mapped = pt.pendingTokenByCoord.get(task.coordKey());
                if (mapped != null && mapped == tok) {
                    pt.pendingTokenByCoord.remove(task.coordKey());
                }
                int waitWall = commitTick - task.enqueueTick();
                int waitActive = pt.activeClock - task.enqueueActiveClock();
                if (waitWall < 0 || waitActive < 0) {
                    throw new AssertionError("Negative wait detected: wall=" + waitWall + ", active=" + waitActive);
                }
                allCommittedWallWaits.add(waitWall);
                allCommittedActiveWaits.add(waitActive);
                pt.committedTaskCount++;
                pt.sumTaskWaitWall += waitWall;
                pt.sumTaskWaitActive += waitActive;
                if (waitWall > pt.maxTaskWaitWall) pt.maxTaskWaitWall = waitWall;
                if (waitActive > pt.maxTaskWaitActive) pt.maxTaskWaitActive = waitActive;
            }
        }

        void onAfterTick(List<FairChunkScheduler.PlayerState> roster, int tick) {
            onAfterTick(roster, tick, Map.of());
        }

        void onAfterTick(List<FairChunkScheduler.PlayerState> roster, int tick, Map<PlayerSessionKey, Boolean> writableOverride) {
            for (FairChunkScheduler.PlayerState p : roster) {
                boolean writable = writableOverride.getOrDefault(p.sessionKey, true);
                register(p.sessionKey).onTickAfterDrain(p, tick, writable);
            }
        }

        /**
         * Disconnect / Leave rule:
         * All uncommitted tasks for the departing session are retired as abortedOnDisconnectTasks,
         * NOT fabricated as completed latencies, and removed from live pending maps.
         */
        void onDisconnect(FairChunkScheduler sched, FairChunkScheduler.PlayerState p) {
            sched.onPlayerDisconnect(p);
            PlayerTelemetry pt = byPlayer.get(p.sessionKey);
            if (pt != null) {
                int aborted = pt.pendingByToken.size();
                for (Long tok : pt.pendingByToken.keySet()) {
                    globalPending.remove(tok);
                }
                pt.pendingByToken.clear();
                pt.pendingTokenByCoord.clear();
                pt.endOldestPendingAgeWall = 0;
                pt.endOldestPendingAgeActive = 0;
                pt.abortedOnDisconnectTasks += aborted;
                totalAbortedOnDisconnect += aborted;
            }
        }
    }

    private record FullFairnessReport(
            // Original throughput fairness metrics (preserved intact)
            double jainBytes,
            double jainChunks,
            double cvBytes,
            long minBytesKiB,
            long avgBytesKiB,
            long maxBytesKiB,
            long gapBytesKiB,
            int minChunks,
            int maxChunks,
            int starvedCount,
            // Metric Group A: Player-level consecutive unserved streak
            int playerMaxUnservedTicks,
            double playerAvgUnservedRatio,
            // Metric Group B: True per-task queueing delay (Wall ticks & Active ticks)
            int totalCommittedTasks,
            double taskAvgWaitWall,
            int taskP95WaitWall,
            int taskP99WaitWall,
            int taskMaxWaitWall,
            double taskAvgWaitActive,
            int taskP95WaitActive,
            int taskP99WaitActive,
            int taskMaxWaitActive,
            // Oldest uncommitted task age across cohort
            int maxOldestPendingAgeWall,
            int endOldestPendingAgeWall,
            // Cross-player task wait distribution (distribution of per-player avg wall wait)
            double playerAvgTaskWaitMin,
            double playerAvgTaskWaitP50,
            double playerAvgTaskWaitP95,
            double playerAvgTaskWaitMax
    ) {}

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.5 P3 CoreFairnessStressTest (Fixed Per-Task & Unserved Telemetry) ===");
        long t0 = System.nanoTime();
        runS1EqualArrivalRate();
        runS2HeterogeneousPacketSizes();
        runS3MultiSeedDynamicJoinLeaveChurn();
        runS4S6NetworkStatePauseThrottleAndUnwritable();
        runS5ContinuousCpuScaleOscillation();
        runS7Tier2VsNormalCompetition3000Ticks();
        runS8LongBacklogAndRecovery5000Ticks();
        runS9S10ReconnectAndInterleavedSessions();
        runScaleSweep100To5000Players();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        System.out.printf("%nCORE FAIRNESS STRESS SUITE: ALL %d SCENARIOS PASSED in %d ms.%n", passed, elapsedMs);
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("CORE FAIRNESS FAILED: " + msg);
    }

    private static void pass(String id) {
        passed++;
        System.out.println("[PASS] " + id);
    }

    private static int percentile(int[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static double percentileDouble(double[] sorted, double p) {
        if (sorted.length == 0) return 0.0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static FullFairnessReport summarize(List<FairChunkScheduler.PlayerState> cohort,
                                                ScenarioLatencyCollector collector,
                                                boolean useGlobalTaskSamples) {
        int n = cohort.size();
        double sumB = 0, sumBSq = 0, sumC = 0, sumCSq = 0;
        long minB = Long.MAX_VALUE, maxB = 0;
        int minC = Integer.MAX_VALUE, maxC = 0;
        int starved = 0;

        int pMaxUnserved = 0;
        double sumUnservedRatio = 0.0;
        int maxOldestPeak = 0;
        int maxOldestEnd = 0;

        double[] perPlayerAvgWall = new double[n];
        long cohortCommittedCount = 0;
        long cohortSumWall = 0;
        long cohortSumActive = 0;
        int cohortMaxWall = 0;
        int cohortMaxActive = 0;

        for (int i = 0; i < n; i++) {
            FairChunkScheduler.PlayerState p = cohort.get(i);
            double b = p.totalSentBytes;
            double c = p.totalSentChunks;
            sumB += b; sumBSq += b * b;
            sumC += c; sumCSq += c * c;
            minB = Math.min(minB, p.totalSentBytes);
            maxB = Math.max(maxB, p.totalSentBytes);
            minC = Math.min(minC, p.totalSentChunks);
            maxC = Math.max(maxC, p.totalSentChunks);
            if (p.totalSentChunks == 0) starved++;

            PlayerTelemetry pt = collector.byPlayer.get(p.sessionKey);
            if (pt != null) {
                pMaxUnserved = Math.max(pMaxUnserved, pt.maxUnservedStreak);
                sumUnservedRatio += pt.unservedRatio();
                maxOldestPeak = Math.max(maxOldestPeak, pt.maxOldestPendingAgeWall);
                maxOldestEnd = Math.max(maxOldestEnd, pt.endOldestPendingAgeWall);
                perPlayerAvgWall[i] = pt.avgTaskWaitWall();
                cohortCommittedCount += pt.committedTaskCount;
                cohortSumWall += pt.sumTaskWaitWall;
                cohortSumActive += pt.sumTaskWaitActive;
                cohortMaxWall = Math.max(cohortMaxWall, pt.maxTaskWaitWall);
                cohortMaxActive = Math.max(cohortMaxActive, pt.maxTaskWaitActive);
            }
        }
        Arrays.sort(perPlayerAvgWall);

        double meanB = sumB / n;
        double varB = Math.max(0.0, (sumBSq / n) - (meanB * meanB));
        double cvB = meanB == 0.0 ? 0.0 : Math.sqrt(varB) / meanB;
        double jfiB = sumBSq == 0.0 ? 1.0 : (sumB * sumB) / (n * sumBSq);
        double jfiC = sumCSq == 0.0 ? 1.0 : (sumC * sumC) / (n * sumCSq);

        int[] sortedWall = collector.allCommittedWallWaits.toSortedCopy();
        int[] sortedActive = collector.allCommittedActiveWaits.toSortedCopy();
        double avgWall;
        double avgActive;
        int p95Wall, p99Wall, maxWall, p95Active, p99Active, maxActive, totalTasks;

        if (useGlobalTaskSamples && sortedWall.length > 0) {
            long sw = 0, sa = 0;
            for (int v : sortedWall) sw += v;
            for (int v : sortedActive) sa += v;
            totalTasks = sortedWall.length;
            avgWall = (double) sw / totalTasks;
            avgActive = (double) sa / totalTasks;
            p95Wall = percentile(sortedWall, 0.95);
            p99Wall = percentile(sortedWall, 0.99);
            maxWall = sortedWall[sortedWall.length - 1];
            p95Active = percentile(sortedActive, 0.95);
            p99Active = percentile(sortedActive, 0.99);
            maxActive = sortedActive[sortedActive.length - 1];
        } else {
            totalTasks = (int) cohortCommittedCount;
            avgWall = cohortCommittedCount == 0 ? 0.0 : (double) cohortSumWall / cohortCommittedCount;
            avgActive = cohortCommittedCount == 0 ? 0.0 : (double) cohortSumActive / cohortCommittedCount;
            p95Wall = percentile(sortedWall, 0.95);
            p99Wall = percentile(sortedWall, 0.99);
            maxWall = cohortMaxWall;
            p95Active = percentile(sortedActive, 0.95);
            p99Active = percentile(sortedActive, 0.99);
            maxActive = cohortMaxActive;
        }

        return new FullFairnessReport(
                jfiB, jfiC, cvB,
                minB / KiB, Math.round(meanB / KiB), maxB / KiB, (maxB - minB) / KiB,
                minC, maxC, starved,
                pMaxUnserved, sumUnservedRatio / n,
                totalTasks,
                avgWall, p95Wall, p99Wall, maxWall,
                avgActive, p95Active, p99Active, maxActive,
                maxOldestPeak, maxOldestEnd,
                perPlayerAvgWall[0],
                percentileDouble(perPlayerAvgWall, 0.50),
                percentileDouble(perPlayerAvgWall, 0.95),
                perPlayerAvgWall[n - 1]
        );
    }

    private static void printReport(String prefix, FullFairnessReport r) {
        System.out.printf("%sThroughput : JFI(B)=%.6f JFI(C)=%.6f CV=%.5f | bytes[%d..%d gap=%dKiB] chunks[%d..%d] starved=%d%n",
                prefix, r.jainBytes(), r.jainChunks(), r.cvBytes(),
                r.minBytesKiB(), r.maxBytesKiB(), r.gapBytesKiB(), r.minChunks(), r.maxChunks(), r.starvedCount());
        System.out.printf("%sPlayerGap  : maxUnservedStreak=%d ticks | avgUnservedRatio=%.4f%n",
                prefix, r.playerMaxUnservedTicks(), r.playerAvgUnservedRatio());
        System.out.printf("%sTaskWait   : n=%d | wall[avg=%.2f p95=%d p99=%d max=%d] | active[avg=%.2f p95=%d p99=%d max=%d] | oldestPending[peak=%d end=%d]%n",
                prefix, r.totalCommittedTasks(),
                r.taskAvgWaitWall(), r.taskP95WaitWall(), r.taskP99WaitWall(), r.taskMaxWaitWall(),
                r.taskAvgWaitActive(), r.taskP95WaitActive(), r.taskP99WaitActive(), r.taskMaxWaitActive(),
                r.maxOldestPendingAgeWall(), r.endOldestPendingAgeWall());
        System.out.printf("%sWaitDist   : perPlayerAvgTaskWait[min=%.2f p50=%.2f p95=%.2f max=%.2f]%n",
                prefix, r.playerAvgTaskWaitMin(), r.playerAvgTaskWaitP50(),
                r.playerAvgTaskWaitP95(), r.playerAvgTaskWaitMax());
    }

    private static FairChunkScheduler.DispatchTransport settlingTransport(
            List<Long> sentTokens, List<PlayerSessionKey> sentKeys,
            Map<PlayerSessionKey, Boolean> writableOverride) {
        return new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) {
                return writableOverride.getOrDefault(p.sessionKey, true);
            }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(
                    FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
                if (!writableOverride.getOrDefault(p.sessionKey, true)) {
                    return FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
                }
                sentTokens.add(t.dispatchToken);
                sentKeys.add(p.sessionKey);
                return FairChunkScheduler.DispatchOutcome.ACCEPTED;
            }
        };
    }

    private static void postAndClear(FairChunkScheduler sched, List<Long> toks, List<PlayerSessionKey> keys) {
        for (int i = 0; i < toks.size(); i++) {
            sched.tracker().postFutureSuccess(keys.get(i), toks.get(i));
        }
        toks.clear();
        keys.clear();
    }

    /** CF-S1: Equal arrival rate across 100 players over 1,000 ticks. */
    private static void runS1EqualArrivalRate() {
        System.out.println("\n--- CF-S1: Equal Arrival Rate (100 Players, 1,000 Ticks, 40 KiB) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(100);
        for (int i = 0; i < 100; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S1_" + i, 1L), "P" + i);
            players.add(p);
            col.register(p.sessionKey);
        }

        StringBuilder qTrend = new StringBuilder();
        for (int t = 1; t <= 1_000; t++) {
            col.onBeforeTick(players);
            for (int i = 0; i < 100; i++) {
                if ((t + i) % 3 == 0) {
                    col.enqueueTracked(sched, players.get(i), "c", (t * 3 + i) & 1023, t >>> 6, 1, 40 * KiB, 64, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(players, t);
            if (t % 250 == 0) {
                int qSum = 0;
                for (FairChunkScheduler.PlayerState p : players) qSum += p.queue.size();
                qTrend.append(qTrend.length() > 0 ? " -> " : "").append("T").append(t).append("=").append(qSum);
            }
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FullFairnessReport r = summarize(players, col, true);
        printReport("  ", r);
        System.out.println("  Backlog    : " + qTrend);
        require(r.starvedCount() == 0 && r.jainBytes() > 0.9999 && r.cvBytes() < 0.01
                && r.playerMaxUnservedTicks() <= 4 && r.taskMaxWaitWall() <= 4,
                "CF-S1 failed: " + r);
        pass("CF-S1");
    }

    /** CF-S2: Heterogeneous packet sizes (8/40/160/320/500 T1/1800 T2 KiB) at equal 1 chunk/tick arrival rate (1,000 ticks). */
    private static void runS2HeterogeneousPacketSizes() {
        System.out.println("\n--- CF-S2: Heterogeneous Packet Sizes (6 Classes, 1,000 Ticks) ---");
        long[] sizesKiB = {8, 40, 160, 320, 500, 1800};
        String[] names = {"C_8K", "C_40K", "C_160K", "C_320K", "C_500K_T1", "C_1800K_T2"};
        List<Long> st = new ArrayList<>(64);
        List<PlayerSessionKey> sk = new ArrayList<>(64);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>();
        for (String nm : names) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed(nm, 1L), nm);
            players.add(p);
            col.register(p.sessionKey);
        }

        for (int t = 1; t <= 1_000; t++) {
            col.onBeforeTick(players);
            for (int i = 0; i < 6; i++) {
                col.enqueueTracked(sched, players.get(i), "h", t & 511, t >>> 9, 1, sizesKiB[i] * KiB, 128, t);
            }
            List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(players, t);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        for (int i = 0; i < 6; i++) {
            FairChunkScheduler.PlayerState p = players.get(i);
            PlayerTelemetry pt = col.byPlayer.get(p.sessionKey);
            System.out.printf("  %-10s (%4dKiB): bytes=%,7dKiB c=%4d | unservedMax=%2d | taskWait[avg=%6.2f max=%3d] | oldestPending[peak=%3d end=%3d] | endQ=%3d%n",
                    p.displayName, sizesKiB[i], p.totalSentBytes / KiB, p.totalSentChunks,
                    pt.maxUnservedStreak, pt.avgTaskWaitWall(), pt.maxTaskWaitWall,
                    pt.maxOldestPendingAgeWall, pt.endOldestPendingAgeWall, p.queue.size());
        }
        FullFairnessReport globalR = summarize(players, col, true);
        FullFairnessReport sat = summarize(players.subList(3, 6), col, false);
        System.out.printf("  GlobalTaskWait: n=%d | wall[avg=%.2f p95=%d p99=%d max=%d] | enqueueRejected=%d%n",
                globalR.totalCommittedTasks(), globalR.taskAvgWaitWall(), globalR.taskP95WaitWall(),
                globalR.taskP99WaitWall(), globalR.taskMaxWaitWall(), col.totalEnqueueRejected);
        System.out.printf("  Saturated 3-tier (320K/500K/1800K): JFI(B)=%.6f CV=%.5f gap=%dKiB unservedMax=%d taskWaitMax=%d starved=%d%n",
                sat.jainBytes(), sat.cvBytes(), sat.gapBytesKiB(), sat.playerMaxUnservedTicks(), sat.taskMaxWaitWall(), sat.starvedCount());
        require(sat.starvedCount() == 0 && sat.jainBytes() > 0.999 && sat.cvBytes() < 0.01 && sat.playerMaxUnservedTicks() <= 8,
                "CF-S2 saturated fairness failed: " + sat);
        require(players.get(0).totalSentChunks == 1000 && players.get(1).totalSentChunks == 1000
                && col.byPlayer.get(players.get(0).sessionKey).maxTaskWaitWall <= 2, "lightweight classes delayed");
        pass("CF-S2");
    }

    /** CF-S3: 5-seed dynamic join/leave churn over 3,000 ticks per seed. */
    private static void runS3MultiSeedDynamicJoinLeaveChurn() {
        System.out.println("\n--- CF-S3: 5-Seed Dynamic Join/Leave Churn (3,000 Ticks/Seed) ---");
        long[] sizesKiB = {16, 40, 80, 160};
        for (long seed : SEEDS) {
            Random rng = new Random(seed);
            List<Long> st = new ArrayList<>(128);
            List<PlayerSessionKey> sk = new ArrayList<>(128);
            FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                    settlingTransport(st, sk, Map.of()));
            ScenarioLatencyCollector col = new ScenarioLatencyCollector();

            List<FairChunkScheduler.PlayerState> steady = new ArrayList<>();
            List<FairChunkScheduler.PlayerState> churn = new ArrayList<>();
            List<FairChunkScheduler.PlayerState> roster = new ArrayList<>();

            for (int i = 0; i < 20; i++) {
                FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                        PlayerSessionKey.fromSeed("S3_" + seed + "_St" + i, 1L), "St" + i);
                steady.add(p); roster.add(p); col.register(p.sessionKey);
            }

            int churnSeq = 0, joined = 0, left = 0, peakQ = 0, endQ = 0;
            for (int t = 1; t <= 3_000; t++) {
                if (rng.nextDouble() < 0.20 && churn.size() < 25) {
                    FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(
                            PlayerSessionKey.fromSeed("S3_" + seed + "_Ch" + churnSeq++, 1L), "Ch");
                    churn.add(cp); roster.add(cp); col.register(cp.sessionKey);
                    joined++;
                }
                if (rng.nextDouble() < 0.20 && !churn.isEmpty()) {
                    FairChunkScheduler.PlayerState lp = churn.remove(rng.nextInt(churn.size()));
                    col.onDisconnect(sched, lp);
                    roster.remove(lp);
                    left++;
                }
                col.onBeforeTick(roster);
                for (FairChunkScheduler.PlayerState p : roster) {
                    if (p.queue.size() < 8 && rng.nextDouble() < 0.85) {
                        long sz = sizesKiB[rng.nextInt(sizesKiB.length)] * KiB;
                        int seq = p.totalSentChunks + p.queue.size() + t * 3;
                        col.enqueueTracked(sched, p, "c", seq & 1023, seq >>> 10, 1, sz, 64, t);
                    }
                }
                List<Long> committed = sched.drainTickNoSnapshot(roster, 1.0);
                col.onCommittedTokens(committed, t);
                postAndClear(sched, st, sk);
                col.onAfterTick(roster, t);
                int qSum = 0;
                for (FairChunkScheduler.PlayerState p : roster) qSum += p.queue.size();
                peakQ = Math.max(peakQ, qSum);
                if (t == 3_000) endQ = qSum;
            }
            sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

            FullFairnessReport r = summarize(steady, col, true);
            System.out.printf("  seed=%d (+%d/-%d, aborted=%d) | Steady20: JFI(B)=%.5f CV=%.4f unservedMax=%d | TaskWait[avg=%.2f p95=%d p99=%d max=%d oldestPeak=%d] | dist[%.2f..%.2f] q(%d/%d)%n",
                    seed, joined, left, col.totalAbortedOnDisconnect,
                    r.jainBytes(), r.cvBytes(), r.playerMaxUnservedTicks(),
                    r.taskAvgWaitWall(), r.taskP95WaitWall(), r.taskP99WaitWall(), r.taskMaxWaitWall(),
                    r.maxOldestPendingAgeWall(), r.playerAvgTaskWaitMin(), r.playerAvgTaskWaitMax(), endQ, peakQ);
            require(r.starvedCount() == 0 && r.jainBytes() > 0.99 && r.cvBytes() < 0.08 && r.playerMaxUnservedTicks() <= 10,
                    "CF-S3 seed " + seed + " failed: " + r);
        }
        pass("CF-S3");
    }

    /** CF-S4 & S6: Network state transitions, PAUSED/THROTTLED alternation, and Unwritable backpressure window. */
    private static void runS4S6NetworkStatePauseThrottleAndUnwritable() {
        System.out.println("\n--- CF-S4/S6: Network States, PAUSED/THROTTLED Alternation & Unwritable Channel (12 Players, 1,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        Map<PlayerSessionKey, Boolean> writableMap = new HashMap<>();
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, writableMap));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> healthy = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> throttled = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> alternating = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> all = new ArrayList<>();

        for (int i = 0; i < 4; i++) {
            FairChunkScheduler.PlayerState h = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4H" + i, 1L), "H" + i);
            FairChunkScheduler.PlayerState th = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4T" + i, 1L), "TH" + i);
            th.netState = FairChunkScheduler.NetState.NET_THROTTLED;
            FairChunkScheduler.PlayerState alt = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4A" + i, 1L), "ALT" + i);
            healthy.add(h); throttled.add(th); alternating.add(alt);
            all.add(h); all.add(th); all.add(alt);
            col.register(h.sessionKey); col.register(th.sessionKey); col.register(alt.sessionKey);
        }

        for (int t = 1; t <= 1_000; t++) {
            int phase = t % 100;
            // Alternating group: 0..39 HEALTHY, 40..69 THROTTLED, 70..89 NET_PAUSED, 90..99 UNWRITABLE channel!
            for (FairChunkScheduler.PlayerState ap : alternating) {
                if (phase < 40) {
                    ap.netState = FairChunkScheduler.NetState.NET_HEALTHY;
                    writableMap.put(ap.sessionKey, true);
                } else if (phase < 70) {
                    ap.netState = FairChunkScheduler.NetState.NET_THROTTLED;
                    writableMap.put(ap.sessionKey, true);
                } else if (phase < 90) {
                    ap.netState = FairChunkScheduler.NetState.NET_PAUSED;
                    writableMap.put(ap.sessionKey, true);
                } else {
                    ap.netState = FairChunkScheduler.NetState.NET_HEALTHY;
                    writableMap.put(ap.sessionKey, false); // unwritable backpressure -> Core pauses on dispatch!
                }
            }
            col.onBeforeTick(all, writableMap);
            for (FairChunkScheduler.PlayerState p : all) {
                while (p.queue.size() < 6) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 7;
                    col.enqueueTracked(sched, p, "n", seq & 1023, seq >>> 10, 1, 40 * KiB, 64, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(all, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(all, t, writableMap);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FullFairnessReport sh = summarize(healthy, col, false);
        FullFairnessReport sth = summarize(throttled, col, false);
        FullFairnessReport salt = summarize(alternating, col, false);
        FullFairnessReport sAll = summarize(all, col, true);
        double ratioHtoTh = (double) sh.avgBytesKiB() / sth.avgBytesKiB();
        System.out.printf("  HEALTHY(4)    : avg=%dKiB JFI=%.6f unservedMax=%d | taskWait wall[avg=%.2f max=%d] active[avg=%.2f max=%d]%n",
                sh.avgBytesKiB(), sh.jainBytes(), sh.playerMaxUnservedTicks(),
                sh.taskAvgWaitWall(), sh.taskMaxWaitWall(), sh.taskAvgWaitActive(), sh.taskMaxWaitActive());
        System.out.printf("  THROTTLED(4)  : avg=%dKiB JFI=%.6f unservedMax=%d | taskWait wall[avg=%.2f max=%d] | H:TH=%.3f%n",
                sth.avgBytesKiB(), sth.jainBytes(), sth.playerMaxUnservedTicks(),
                sth.taskAvgWaitWall(), sth.taskMaxWaitWall(), ratioHtoTh);
        System.out.printf("  ALT(PAUSED+UNW): avg=%dKiB JFI=%.6f unservedMax=%d | taskWait wall[avg=%.2f max=%d] vs active[avg=%.2f max=%d] (paused/unw excluded)%n",
                salt.avgBytesKiB(), salt.jainBytes(), salt.playerMaxUnservedTicks(),
                salt.taskAvgWaitWall(), salt.taskMaxWaitWall(), salt.taskAvgWaitActive(), salt.taskMaxWaitActive());
        System.out.printf("  GlobalTaskWait: n=%d wall[p95=%d p99=%d max=%d] active[p95=%d p99=%d max=%d]%n",
                sAll.totalCommittedTasks(), sAll.taskP95WaitWall(), sAll.taskP99WaitWall(), sAll.taskMaxWaitWall(),
                sAll.taskP95WaitActive(), sAll.taskP99WaitActive(), sAll.taskMaxWaitActive());
        require(sh.jainBytes() > 0.9999 && sth.jainBytes() > 0.9999 && salt.jainBytes() > 0.9999, "intra-group JFI < 0.9999");
        require(ratioHtoTh > 1.85 && ratioHtoTh < 2.15, "H:TH ratio drifted: " + ratioHtoTh);
        // Active wait for alternating group MUST be strictly smaller than wall wait because 30% ticks were paused/unwritable
        require(salt.taskMaxWaitActive() < salt.taskMaxWaitWall(), "active wait must exclude paused/unwritable ticks");
        pass("CF-S4/S6");
    }

    /** CF-S5: Continuous CPU Scale oscillation (0.50..1.00) across 20 players for 1,000 ticks. */
    private static void runS5ContinuousCpuScaleOscillation() {
        System.out.println("\n--- CF-S5: Continuous CPU Scale Oscillation (20 Players, 1,000 Ticks) ---");
        Random rng = new Random(22505L);
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(20);
        for (int i = 0; i < 20; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S5_" + i, 1L), "C" + i);
            players.add(p); col.register(p.sessionKey);
        }

        for (int t = 1; t <= 1_000; t++) {
            double cpuScale = 0.50 + 0.50 * Math.abs(Math.sin(t * 0.05)) + (rng.nextDouble() - 0.5) * 0.10;
            col.onBeforeTick(players);
            for (FairChunkScheduler.PlayerState p : players) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    col.enqueueTracked(sched, p, "c", seq & 1023, seq >>> 10, 1, 40 * KiB, 64, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(players, cpuScale);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(players, t);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FullFairnessReport r = summarize(players, col, true);
        printReport("  ", r);
        require(r.starvedCount() == 0 && r.jainBytes() > 0.9999 && r.cvBytes() < 0.01 && r.playerMaxUnservedTicks() <= 3,
                "CF-S5 failed: " + r);
        pass("CF-S5");
    }

    /** CF-S7: Tier-2 vs Normal competition over 3,000 ticks (2 Tier-2 1800 KiB + 10 Normal 40 KiB). */
    private static void runS7Tier2VsNormalCompetition3000Ticks() {
        System.out.println("\n--- CF-S7: Tier-2 vs Normal Competition (2 T2 + 10 Normal, 3,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> t2 = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> norm = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> all = new ArrayList<>();

        for (int i = 0; i < 2; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S7T2_" + i, 1L), "T2_" + i);
            t2.add(p); all.add(p); col.register(p.sessionKey);
        }
        for (int i = 0; i < 10; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S7N_" + i, 1L), "N_" + i);
            norm.add(p); all.add(p); col.register(p.sessionKey);
        }

        for (int t = 1; t <= 3_000; t++) {
            col.onBeforeTick(all);
            for (FairChunkScheduler.PlayerState p : t2) {
                if (p.queue.size() < 2) col.enqueueTracked(sched, p, "t2", t & 511, t >>> 9, 1, 1800 * KiB, 16, t);
            }
            for (FairChunkScheduler.PlayerState p : norm) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    col.enqueueTracked(sched, p, "n", seq & 1023, seq >>> 10, 1, 40 * KiB, 32, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(all, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(all, t);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FullFairnessReport sn = summarize(norm, col, false);
        FullFairnessReport st2 = summarize(t2, col, false);
        FullFairnessReport sall = summarize(all, col, true);
        System.out.printf("  Normal(10): avg=%dKiB JFI=%.6f unservedMax=%d | taskWait[avg=%.2f max=%d] oldestPeak=%d%n",
                sn.avgBytesKiB(), sn.jainBytes(), sn.playerMaxUnservedTicks(),
                sn.taskAvgWaitWall(), sn.taskMaxWaitWall(), sn.maxOldestPendingAgeWall());
        System.out.printf("  Tier-2(2) : avg=%dKiB JFI=%.6f unservedMax=%d | taskWait[avg=%.2f max=%d] oldestPeak=%d%n",
                st2.avgBytesKiB(), st2.jainBytes(), st2.playerMaxUnservedTicks(),
                st2.taskAvgWaitWall(), st2.taskMaxWaitWall(), st2.maxOldestPendingAgeWall());
        System.out.printf("  Combined12: JFI(B)=%.6f CV=%.5f | GlobalTaskWait[n=%d avg=%.2f p95=%d p99=%d max=%d]%n",
                sall.jainBytes(), sall.cvBytes(), sall.totalCommittedTasks(),
                sall.taskAvgWaitWall(), sall.taskP95WaitWall(), sall.taskP99WaitWall(), sall.taskMaxWaitWall());
        require(sn.starvedCount() == 0 && st2.starvedCount() == 0, "starvation detected");
        require(sn.jainBytes() > 0.9999 && st2.jainBytes() > 0.9999 && sall.jainBytes() > 0.99, "JFI degraded");
        require(sn.playerMaxUnservedTicks() <= 2 && st2.playerMaxUnservedTicks() <= 20, "unserved exceeded bound");
        pass("CF-S7");
    }

    /**
     * CF-S8: 5,000-tick long backlog build-up & recovery drain test (10 players).
     * Previously masked backlog queueing delay because playerUnservedStreak was 0 every tick!
     * Now honestly exposes true per-task queueing wait (avg/P95/P99/max) and oldest pending task age!
     */
    private static void runS8LongBacklogAndRecovery5000Ticks() {
        System.out.println("\n--- CF-S8: Long Backlog & Recovery (10 Players, 5,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S8_" + i, 1L), "B" + i);
            players.add(p); col.register(p.sessionKey);
        }

        int peakQ = 0, endQ = 0;
        StringBuilder trend = new StringBuilder();
        for (int t = 1; t <= 5_000; t++) {
            col.onBeforeTick(players);
            int arr = (t <= 1000) ? 5 : (t <= 2500) ? 2 : (t <= 3500) ? 4 : 1;
            for (FairChunkScheduler.PlayerState p : players) {
                for (int k = 0; k < arr; k++) {
                    int seq = t * 6 + k;
                    col.enqueueTracked(sched, p, "b", seq & 1023, seq >>> 10, 1, 40 * KiB, 512, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(players, t);
            int qSum = 0;
            for (FairChunkScheduler.PlayerState p : players) qSum += p.queue.size();
            peakQ = Math.max(peakQ, qSum);
            if (t == 500 || t == 1000 || t == 2000 || t == 3000 || t == 3500 || t == 4000 || t == 5000) {
                if (trend.length() > 0) trend.append(" -> ");
                trend.append("T").append(t).append("=").append(qSum);
            }
            if (t == 5_000) endQ = qSum;
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FullFairnessReport r = summarize(players, col, true);
        System.out.printf("  Backlog    : %s (peak=%d, rejected=%d)%n", trend, peakQ, col.totalEnqueueRejected);
        printReport("  ", r);
        require(endQ == 0 && r.starvedCount() == 0 && r.jainBytes() > 0.9999 && r.playerMaxUnservedTicks() <= 2,
                "CF-S8 recovery/fairness failed");
        // Verify per-task wait genuinely captured real backlog delay (cannot be falsely 0!)
        require(r.taskMaxWaitWall() > 50 && r.maxOldestPendingAgeWall() > 50,
                "CF-S8 task wait failed to reflect actual backlog delay!");
        pass("CF-S8");
    }

    /** CF-S9 & S10: Disconnect + same-UUID reconnect + interleaved multi-session tasks (20 players, 1,000 ticks). */
    private static void runS9S10ReconnectAndInterleavedSessions() {
        System.out.println("\n--- CF-S9/S10: Disconnect/Reconnect & Multi-Session Interleaving (20 Players, 1,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(),
                settlingTransport(st, sk, Map.of()));
        ScenarioLatencyCollector col = new ScenarioLatencyCollector();

        UUID[] uuids = new UUID[20];
        long[] epochs = new long[20];
        long[] cumulativeBytesByUuid = new long[20];
        int[] cumulativeChunksByUuid = new int[20];
        List<FairChunkScheduler.PlayerState> roster = new ArrayList<>(20);

        for (int i = 0; i < 20; i++) {
            uuids[i] = UUID.nameUUIDFromBytes(("S9U_" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            epochs[i] = 1L;
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuids[i], 1L), "U" + i);
            roster.add(p);
            col.register(p.sessionKey);
        }

        int reconnects = 0;
        long stalePosted = 0;
        for (int t = 1; t <= 1_000; t++) {
            if (t % 10 == 0) {
                int idx = (t / 10) % 20;
                FairChunkScheduler.PlayerState oldConn = roster.get(idx);
                cumulativeBytesByUuid[idx] += oldConn.totalSentBytes;
                cumulativeChunksByUuid[idx] += oldConn.totalSentChunks;
                PlayerSessionKey oldKey = oldConn.sessionKey;
                col.onDisconnect(sched, oldConn);

                epochs[idx]++;
                FairChunkScheduler.PlayerState newConn = new FairChunkScheduler.PlayerState(
                        new PlayerSessionKey(uuids[idx], epochs[idx]), "U" + idx);
                roster.set(idx, newConn);
                col.register(newConn.sessionKey);
                sched.tracker().postFutureFailure(oldKey, Math.max(1L, t), "stale-old-session");
                stalePosted++;
                reconnects++;
            }
            col.onBeforeTick(roster);
            for (FairChunkScheduler.PlayerState p : roster) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    col.enqueueTracked(sched, p, "m", seq & 1023, seq >>> 10, 1, 40 * KiB, 32, t);
                }
            }
            List<Long> committed = sched.drainTickNoSnapshot(roster, 1.0);
            col.onCommittedTokens(committed, t);
            postAndClear(sched, st, sk);
            col.onAfterTick(roster, t);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        double sumB = 0, sumBSq = 0;
        long minB = Long.MAX_VALUE, maxB = 0;
        int starved = 0;
        long totalAsyncFailsOnActive = 0;
        for (int i = 0; i < 20; i++) {
            cumulativeBytesByUuid[i] += roster.get(i).totalSentBytes;
            cumulativeChunksByUuid[i] += roster.get(i).totalSentChunks;
            totalAsyncFailsOnActive += roster.get(i).asyncWriteFailures;
            double b = cumulativeBytesByUuid[i];
            sumB += b; sumBSq += b * b;
            minB = Math.min(minB, cumulativeBytesByUuid[i]);
            maxB = Math.max(maxB, cumulativeBytesByUuid[i]);
            if (cumulativeChunksByUuid[i] == 0) starved++;
        }
        double jfi = (sumB * sumB) / (20 * sumBSq);
        double mean = sumB / 20.0;
        double cv = Math.sqrt(Math.max(0.0, (sumBSq / 20.0) - mean * mean)) / mean;
        int[] sortedWall = col.allCommittedWallWaits.toSortedCopy();
        long sumW = 0;
        for (int v : sortedWall) sumW += v;
        double avgW = sortedWall.length == 0 ? 0.0 : (double) sumW / sortedWall.length;

        System.out.printf("  reconnects=%d abortedOnDisc=%d stalePosted=%d activeFails=%d | UUID-20: JFI(B)=%.6f CV=%.5f bytes[%d..%dKiB] starved=%d%n",
                reconnects, col.totalAbortedOnDisconnect, stalePosted, totalAsyncFailsOnActive,
                jfi, cv, minB / KiB, maxB / KiB, starved);
        System.out.printf("  TaskWait   : n=%d wall[avg=%.2f p95=%d p99=%d max=%d]%n",
                sortedWall.length, avgW, percentile(sortedWall, 0.95), percentile(sortedWall, 0.99),
                sortedWall[sortedWall.length - 1]);
        require(totalAsyncFailsOnActive == 0 && starved == 0 && jfi > 0.999 && cv < 0.02, "CF-S9/S10 failed");
        pass("CF-S9/S10");
    }

    /** CF-SCALE: Direct Core scale sweep across N = {100, 500, 1000, 3000, 5000} (cap=500, 1,000 ticks each). */
    private static void runScaleSweep100To5000Players() {
        System.out.println("\n--- CF-SCALE: Direct Core Scale Sweep (N = 100, 500, 1000, 3000, 5000 | cap=500, 1,000 Ticks) ---");
        int[] scales = {100, 500, 1000, 3000, 5000};
        final int cap = 500;
        final int ticks = 1_000;

        for (int n : scales) {
            FairChunkScheduler.Config cfg = new FairChunkScheduler.Config(
                    4096 * KiB, 100, 384 * KiB, 1, 8, 1, 3, 80, 90, false, cap);
            List<Long> st = new ArrayList<>(128);
            List<PlayerSessionKey> sk = new ArrayList<>(128);
            FairChunkScheduler sched = new FairChunkScheduler(cfg, settlingTransport(st, sk, Map.of()));
            ScenarioLatencyCollector col = new ScenarioLatencyCollector();

            List<FairChunkScheduler.PlayerState> players = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                        PlayerSessionKey.fromSeed("CoreScale" + n + "_" + i, 1L), "P" + i);
                players.add(p);
                col.register(p.sessionKey);
                for (int c = 0; c < 4; c++) col.enqueueTracked(sched, p, "init", c, 0, 1, 40 * KiB, 16, 0);
            }

            long tStart = System.nanoTime();
            for (int t = 1; t <= ticks; t++) {
                col.onBeforeTick(players);
                for (int i = 0; i < n; i++) {
                    FairChunkScheduler.PlayerState p = players.get(i);
                    if (p.queue.size() < 2) {
                        int base = p.totalSentChunks + p.queue.size() + 4;
                        col.enqueueTracked(sched, p, "r", base & 1023, base >>> 10, 1, 40 * KiB, 16, t);
                        col.enqueueTracked(sched, p, "r2", (base + 1) & 1023, (base + 1) >>> 10, 1, 40 * KiB, 16, t);
                    }
                }
                List<Long> committed = sched.drainTickNoSnapshot(players, 1.0);
                col.onCommittedTokens(committed, t);
                postAndClear(sched, st, sk);
                col.onAfterTick(players, t);
            }
            sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
            long ms = (System.nanoTime() - tStart) / 1_000_000L;

            FullFairnessReport r = summarize(players, col, true);
            System.out.printf("  N=%4d (%4d ms) | JFI(B)=%.6f CV=%.5f gap=%dKiB | PlayerUnservedMax=%2d | TaskWait[avg=%6.2f p95=%3d p99=%3d max=%3d] | OldestPend[peak=%3d end=%3d] | Dist[%.1f..%.1f] starved=%d%n",
                    n, ms, r.jainBytes(), r.cvBytes(), r.gapBytesKiB(),
                    r.playerMaxUnservedTicks(),
                    r.taskAvgWaitWall(), r.taskP95WaitWall(), r.taskP99WaitWall(), r.taskMaxWaitWall(),
                    r.maxOldestPendingAgeWall(), r.endOldestPendingAgeWall(),
                    r.playerAvgTaskWaitMin(), r.playerAvgTaskWaitMax(), r.starvedCount());
            require(r.starvedCount() == 0, "starvation at N=" + n);
            require(r.jainBytes() > 0.999, "JFI(B) < 0.999 at N=" + n + ": " + r.jainBytes());
            require(r.cvBytes() < 0.05, "CV >= 0.05 at N=" + n + ": " + r.cvBytes());
        }
        pass("CF-SCALE");
    }
}
