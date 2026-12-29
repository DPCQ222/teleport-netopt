package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * P3 (v2.2.5): Standalone Long-Horizon Fairness Stress Test Suite directly driving
 * com.teleportnetopt.core.FairChunkScheduler (completely independent of drrmodel.ReferenceScheduler).
 *
 * Covers:
 * - All 5 required player scales: 100, 500, 1000, 3000, 5000
 * - All 3 required run lengths: 1000 ticks, 3000 ticks, 5000 ticks
 * - 5 fixed reproducible random seeds: 22501L, 22502L, 22503L, 22504L, 22505L
 * - All 10 required operational scenarios (equal arrival, heterogeneous sizes, join/leave churn,
 *   network state transitions, continuous CPU scale, PAUSED/THROTTLED alternation, Tier-2 vs Normal,
 *   long backlog & recovery, disconnect/reconnect, interleaved multi-session tasks)
 * - All 5 required fairness metrics (Jain Index, Max-Min gap, Max consecutive wait, Avg wait,
 *   Coefficient of Variation CV, and queue backlog time-series trend).
 */
public final class CoreFairnessStressTest {

    private static final long KiB = 1024L;
    private static final long[] SEEDS = {22501L, 22502L, 22503L, 22504L, 22505L};
    private static int passed = 0;

    private static final class WaitTracker {
        int currentWait;
        int maxWait;
        long totalWaitTicks;
        long eligibleBacklogTicks;
        int maxQueueSeen;
        int prevSentChunks;

        void recordTick(FairChunkScheduler.PlayerState p) {
            maxQueueSeen = Math.max(maxQueueSeen, p.queue.size());
            int delta = p.totalSentChunks - prevSentChunks;
            prevSentChunks = p.totalSentChunks;
            if (p.isPaused() || p.isolated) {
                return;
            }
            if (delta > 0) {
                eligibleBacklogTicks++;
                currentWait = 0;
            } else if (!p.queue.isEmpty()) {
                eligibleBacklogTicks++;
                currentWait++;
                totalWaitTicks++;
                if (currentWait > maxWait) maxWait = currentWait;
            }
        }

        double avgWaitRatio() {
            return eligibleBacklogTicks == 0 ? 0.0 : (double) totalWaitTicks / eligibleBacklogTicks;
        }
    }

    private record FairnessSummary(
            double jainBytes,
            double jainChunks,
            double cvBytes,
            long minBytesKiB,
            long avgBytesKiB,
            long maxBytesKiB,
            long gapBytesKiB,
            int minChunks,
            int maxChunks,
            int maxWaitTicks,
            double avgWaitRatio,
            int starvedCount
    ) {}

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.5 P3 CoreFairnessStressTest (Direct FairChunkScheduler) ===");
        long t0 = System.nanoTime();
        runS1EqualArrivalRate();
        runS2HeterogeneousPacketSizes();
        runS3MultiSeedDynamicJoinLeaveChurn();
        runS4S6NetworkStateAndPauseThrottleAlternation();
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

    private static FairnessSummary summarize(List<FairChunkScheduler.PlayerState> cohort,
                                             Map<PlayerSessionKey, WaitTracker> waits) {
        int n = cohort.size();
        double sumB = 0, sumBSq = 0, sumC = 0, sumCSq = 0;
        long minB = Long.MAX_VALUE, maxB = 0;
        int minC = Integer.MAX_VALUE, maxC = 0;
        int maxWait = 0, starved = 0;
        double sumAvgWait = 0;

        for (FairChunkScheduler.PlayerState p : cohort) {
            double b = p.totalSentBytes;
            double c = p.totalSentChunks;
            sumB += b; sumBSq += b * b;
            sumC += c; sumCSq += c * c;
            minB = Math.min(minB, p.totalSentBytes);
            maxB = Math.max(maxB, p.totalSentBytes);
            minC = Math.min(minC, p.totalSentChunks);
            maxC = Math.max(maxC, p.totalSentChunks);
            if (p.totalSentChunks == 0) starved++;
            WaitTracker wt = waits.get(p.sessionKey);
            if (wt != null) {
                maxWait = Math.max(maxWait, wt.maxWait);
                sumAvgWait += wt.avgWaitRatio();
            }
        }
        double meanB = sumB / n;
        double varB = Math.max(0.0, (sumBSq / n) - (meanB * meanB));
        double cvB = meanB == 0.0 ? 0.0 : Math.sqrt(varB) / meanB;
        double jfiB = sumBSq == 0.0 ? 1.0 : (sumB * sumB) / (n * sumBSq);
        double jfiC = sumCSq == 0.0 ? 1.0 : (sumC * sumC) / (n * sumCSq);
        return new FairnessSummary(jfiB, jfiC, cvB, minB / KiB, Math.round(meanB / KiB), maxB / KiB,
                (maxB - minB) / KiB, minC, maxC, maxWait, sumAvgWait / n, starved);
    }

    private static FairChunkScheduler.DispatchTransport settlingTransport(
            List<Long> sentTokens, List<PlayerSessionKey> sentKeys) {
        return new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(
                    FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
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

    /** CF-S1: Equal arrival rate across 100 players over 1,000 ticks (Core direct). */
    private static void runS1EqualArrivalRate() {
        System.out.println("\n--- CF-S1: Equal Arrival Rate (100 Players, 1,000 Ticks, 40 KiB) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(100);
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();
        for (int i = 0; i < 100; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S1_" + i, 1L), "P" + i);
            players.add(p);
            waits.put(p.sessionKey, new WaitTracker());
        }

        StringBuilder qTrend = new StringBuilder();
        for (int t = 1; t <= 1_000; t++) {
            for (int i = 0; i < 100; i++) {
                FairChunkScheduler.PlayerState p = players.get(i);
                if ((t + i) % 3 == 0) { // exact equal arrival rate across all 100 players
                    sched.enqueueChunk(p, "c", (t * 3 + i) & 1023, t >>> 6, 1, 40 * KiB, 64);
                }
            }
            sched.drainTickNoSnapshot(players, 1.0);
            postAndClear(sched, st, sk);
            int qSum = 0;
            for (FairChunkScheduler.PlayerState p : players) {
                waits.get(p.sessionKey).recordTick(p);
                qSum += p.queue.size();
            }
            if (t % 250 == 0) qTrend.append(qTrend.length() > 0 ? " -> " : "").append("T").append(t).append("=").append(qSum);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FairnessSummary s = summarize(players, waits);
        System.out.printf("  JFI(bytes)=%.6f JFI(chunks)=%.6f CV=%.5f | bytes[min=%d avg=%d max=%d gap=%dKiB] | chunks[%d..%d]%n",
                s.jainBytes(), s.jainChunks(), s.cvBytes(), s.minBytesKiB(), s.avgBytesKiB(), s.maxBytesKiB(), s.gapBytesKiB(),
                s.minChunks(), s.maxChunks());
        System.out.printf("  maxWait=%d avgWaitRatio=%.4f | backlog: %s | starved=%d%n",
                s.maxWaitTicks(), s.avgWaitRatio(), qTrend, s.starvedCount());
        require(s.starvedCount() == 0 && s.jainBytes() > 0.9999 && s.cvBytes() < 0.01 && s.maxWaitTicks() <= 4,
                "CF-S1 fairness failed: " + s);
        pass("CF-S1");
    }

    /** CF-S2: Heterogeneous packet sizes (8/40/160/320/500 T1/1800 T2 KiB) at equal chunk arrival rate (1,000 ticks). */
    private static void runS2HeterogeneousPacketSizes() {
        System.out.println("\n--- CF-S2: Heterogeneous Packet Sizes (6 Classes, 1,000 Ticks) ---");
        long[] sizesKiB = {8, 40, 160, 320, 500, 1800};
        String[] names = {"C_8K", "C_40K", "C_160K", "C_320K", "C_500K_T1", "C_1800K_T2"};
        List<Long> st = new ArrayList<>(64);
        List<PlayerSessionKey> sk = new ArrayList<>(64);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>();
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();
        for (String nm : names) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed(nm, 1L), nm);
            players.add(p);
            waits.put(p.sessionKey, new WaitTracker());
        }

        for (int t = 1; t <= 1_000; t++) {
            for (int i = 0; i < 6; i++) {
                sched.enqueueChunk(players.get(i), "h", t & 511, t >>> 9, 1, sizesKiB[i] * KiB, 128);
            }
            sched.drainTickNoSnapshot(players, 1.0);
            postAndClear(sched, st, sk);
            for (FairChunkScheduler.PlayerState p : players) waits.get(p.sessionKey).recordTick(p);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        for (int i = 0; i < 6; i++) {
            FairChunkScheduler.PlayerState p = players.get(i);
            WaitTracker wt = waits.get(p.sessionKey);
            System.out.printf("  %-10s (%4dKiB): bytes=%,7dKiB chunks=%4d | maxWait=%2d avgWait=%.3f | endQ=%3d maxQ=%3d%n",
                    p.displayName, sizesKiB[i], p.totalSentBytes / KiB, p.totalSentChunks,
                    wt.maxWait, wt.avgWaitRatio(), p.queue.size(), wt.maxQueueSeen);
        }
        FairnessSummary sat = summarize(players.subList(3, 6), waits);
        System.out.printf("  Saturated 3-tier (320K/500K/1800K): JFI(bytes)=%.6f CV=%.5f gap=%dKiB maxWait=%d starved=%d%n",
                sat.jainBytes(), sat.cvBytes(), sat.gapBytesKiB(), sat.maxWaitTicks(), sat.starvedCount());
        require(sat.starvedCount() == 0 && sat.jainBytes() > 0.999 && sat.cvBytes() < 0.01 && sat.maxWaitTicks() <= 8,
                "CF-S2 saturated fairness failed: " + sat);
        require(players.get(0).totalSentChunks == 1000 && players.get(1).totalSentChunks == 1000
                && waits.get(players.get(0).sessionKey).maxWait <= 2, "lightweight classes delayed");
        pass("CF-S2");
    }

    /** CF-S3: Multi-seed (5 seeds) dynamic join/leave churn over 3,000 ticks (20 steady + dynamic churn). */
    private static void runS3MultiSeedDynamicJoinLeaveChurn() {
        System.out.println("\n--- CF-S3: 5-Seed Dynamic Join/Leave Churn (3,000 Ticks/Seed) ---");
        long[] sizesKiB = {16, 40, 80, 160};
        for (long seed : SEEDS) {
            Random rng = new Random(seed);
            List<Long> st = new ArrayList<>(128);
            List<PlayerSessionKey> sk = new ArrayList<>(128);
            FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

            List<FairChunkScheduler.PlayerState> steady = new ArrayList<>();
            List<FairChunkScheduler.PlayerState> churn = new ArrayList<>();
            List<FairChunkScheduler.PlayerState> roster = new ArrayList<>();
            Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();

            for (int i = 0; i < 20; i++) {
                FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                        PlayerSessionKey.fromSeed("S3_" + seed + "_St" + i, 1L), "St" + i);
                steady.add(p); roster.add(p); waits.put(p.sessionKey, new WaitTracker());
            }

            int churnSeq = 0, joined = 0, left = 0, peakQ = 0, endQ = 0;
            for (int t = 1; t <= 3_000; t++) {
                if (rng.nextDouble() < 0.20 && churn.size() < 25) {
                    FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(
                            PlayerSessionKey.fromSeed("S3_" + seed + "_Ch" + churnSeq++, 1L), "Ch");
                    churn.add(cp); roster.add(cp); waits.put(cp.sessionKey, new WaitTracker());
                    joined++;
                }
                if (rng.nextDouble() < 0.20 && !churn.isEmpty()) {
                    FairChunkScheduler.PlayerState lp = churn.remove(rng.nextInt(churn.size()));
                    sched.onPlayerDisconnect(lp);
                    roster.remove(lp);
                    left++;
                }
                for (FairChunkScheduler.PlayerState p : roster) {
                    if (p.queue.size() < 8 && rng.nextDouble() < 0.85) {
                        long sz = sizesKiB[rng.nextInt(sizesKiB.length)] * KiB;
                        int seq = p.totalSentChunks + p.queue.size() + t * 3;
                        sched.enqueueChunk(p, "c", seq & 1023, seq >>> 10, 1, sz, 64);
                    }
                }
                sched.drainTickNoSnapshot(roster, 1.0);
                postAndClear(sched, st, sk);
                int qSum = 0;
                for (FairChunkScheduler.PlayerState p : roster) {
                    waits.get(p.sessionKey).recordTick(p);
                    qSum += p.queue.size();
                }
                peakQ = Math.max(peakQ, qSum);
                if (t == 3_000) endQ = qSum;
            }
            sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

            FairnessSummary s = summarize(steady, waits);
            System.out.printf("  seed=%d | +join=%d -leave=%d | Steady-20: JFI(B)=%.5f CV=%.4f gap=%dKiB maxWait=%2d avgWait=%.3f | q(end=%d,peak=%d) starved=%d%n",
                    seed, joined, left, s.jainBytes(), s.cvBytes(), s.gapBytesKiB(), s.maxWaitTicks(), s.avgWaitRatio(),
                    endQ, peakQ, s.starvedCount());
            require(s.starvedCount() == 0 && s.jainBytes() > 0.99 && s.cvBytes() < 0.08 && s.maxWaitTicks() <= 10,
                    "CF-S3 seed " + seed + " failed: " + s);
        }
        pass("CF-S3");
    }

    /** CF-S4 & S6: Network state transitions & NET_PAUSED / NET_THROTTLED alternation (1,000 ticks, 12 players). */
    private static void runS4S6NetworkStateAndPauseThrottleAlternation() {
        System.out.println("\n--- CF-S4/S6: Network State Changes & PAUSED/THROTTLED Alternation (12 Players, 1,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> healthy = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> throttled = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> alternating = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> all = new ArrayList<>();
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();

        for (int i = 0; i < 4; i++) {
            FairChunkScheduler.PlayerState h = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4H" + i, 1L), "H" + i);
            FairChunkScheduler.PlayerState th = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4T" + i, 1L), "TH" + i);
            th.netState = FairChunkScheduler.NetState.NET_THROTTLED;
            FairChunkScheduler.PlayerState alt = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S4A" + i, 1L), "ALT" + i);
            healthy.add(h); throttled.add(th); alternating.add(alt);
            all.add(h); all.add(th); all.add(alt);
            waits.put(h.sessionKey, new WaitTracker());
            waits.put(th.sessionKey, new WaitTracker());
            waits.put(alt.sessionKey, new WaitTracker());
        }

        for (int t = 1; t <= 1_000; t++) {
            // Alternating group cycles HEALTHY (40t) -> THROTTLED (30t) -> PAUSED (30t)
            int phase = t % 100;
            FairChunkScheduler.NetState altState = (phase < 40) ? FairChunkScheduler.NetState.NET_HEALTHY
                    : (phase < 70) ? FairChunkScheduler.NetState.NET_THROTTLED
                    : FairChunkScheduler.NetState.NET_PAUSED;
            for (FairChunkScheduler.PlayerState ap : alternating) ap.netState = altState;

            for (FairChunkScheduler.PlayerState p : all) {
                while (p.queue.size() < 6) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 7;
                    sched.enqueueChunk(p, "n", seq & 1023, seq >>> 10, 1, 40 * KiB, 64);
                }
            }
            sched.drainTickNoSnapshot(all, 1.0);
            postAndClear(sched, st, sk);
            for (FairChunkScheduler.PlayerState p : all) waits.get(p.sessionKey).recordTick(p);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FairnessSummary sh = summarize(healthy, waits);
        FairnessSummary sth = summarize(throttled, waits);
        FairnessSummary salt = summarize(alternating, waits);
        double ratioHtoTh = (double) sh.avgBytesKiB() / sth.avgBytesKiB();
        System.out.printf("  HEALTHY(4)    : avg=%dKiB JFI=%.6f CV=%.5f maxWait=%d starved=%d%n",
                sh.avgBytesKiB(), sh.jainBytes(), sh.cvBytes(), sh.maxWaitTicks(), sh.starvedCount());
        System.out.printf("  THROTTLED(4)  : avg=%dKiB JFI=%.6f CV=%.5f maxWait=%d starved=%d | H:TH ratio=%.3f (spec~2.0)%n",
                sth.avgBytesKiB(), sth.jainBytes(), sth.cvBytes(), sth.maxWaitTicks(), sth.starvedCount(), ratioHtoTh);
        System.out.printf("  ALTERNATING(4): avg=%dKiB JFI=%.6f CV=%.5f maxWait=%d starved=%d%n",
                salt.avgBytesKiB(), salt.jainBytes(), salt.cvBytes(), salt.maxWaitTicks(), salt.starvedCount());
        require(sh.jainBytes() > 0.9999 && sth.jainBytes() > 0.9999 && salt.jainBytes() > 0.9999, "intra-group JFI < 0.9999");
        require(ratioHtoTh > 1.85 && ratioHtoTh < 2.15, "H:TH ratio drifted from 2:1: " + ratioHtoTh);
        require(sh.starvedCount() == 0 && sth.starvedCount() == 0 && salt.starvedCount() == 0, "starvation detected");
        pass("CF-S4/S6");
    }

    /** CF-S5: Continuous CPU Scale oscillation (0.50..1.00) across 20 players for 1,000 ticks. */
    private static void runS5ContinuousCpuScaleOscillation() {
        System.out.println("\n--- CF-S5: Continuous CPU Scale Oscillation (20 Players, 1,000 Ticks) ---");
        Random rng = new Random(22505L);
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>(20);
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S5_" + i, 1L), "C" + i);
            players.add(p); waits.put(p.sessionKey, new WaitTracker());
        }

        for (int t = 1; t <= 1_000; t++) {
            double cpuScale = 0.50 + 0.50 * Math.abs(Math.sin(t * 0.05)) + (rng.nextDouble() - 0.5) * 0.10;
            for (FairChunkScheduler.PlayerState p : players) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    sched.enqueueChunk(p, "c", seq & 1023, seq >>> 10, 1, 40 * KiB, 64);
                }
            }
            sched.drainTickNoSnapshot(players, cpuScale);
            postAndClear(sched, st, sk);
            for (FairChunkScheduler.PlayerState p : players) waits.get(p.sessionKey).recordTick(p);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FairnessSummary s = summarize(players, waits);
        System.out.printf("  JFI(B)=%.6f CV=%.5f bytes[%d..%dKiB gap=%dKiB] maxWait=%d avgWait=%.3f starved=%d%n",
                s.jainBytes(), s.cvBytes(), s.minBytesKiB(), s.maxBytesKiB(), s.gapBytesKiB(),
                s.maxWaitTicks(), s.avgWaitRatio(), s.starvedCount());
        require(s.starvedCount() == 0 && s.jainBytes() > 0.9999 && s.cvBytes() < 0.01 && s.maxWaitTicks() <= 3,
                "CF-S5 failed: " + s);
        pass("CF-S5");
    }

    /** CF-S7: Tier-2 vs Normal competition over 3,000 ticks (2 Tier-2 1800 KiB + 10 Normal 40 KiB). */
    private static void runS7Tier2VsNormalCompetition3000Ticks() {
        System.out.println("\n--- CF-S7: Tier-2 vs Normal Competition (2 T2 + 10 Normal, 3,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> t2 = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> norm = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> all = new ArrayList<>();
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();

        for (int i = 0; i < 2; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S7T2_" + i, 1L), "T2_" + i);
            t2.add(p); all.add(p); waits.put(p.sessionKey, new WaitTracker());
        }
        for (int i = 0; i < 10; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S7N_" + i, 1L), "N_" + i);
            norm.add(p); all.add(p); waits.put(p.sessionKey, new WaitTracker());
        }

        for (int t = 1; t <= 3_000; t++) {
            for (FairChunkScheduler.PlayerState p : t2) {
                if (p.queue.size() < 2) sched.enqueueChunk(p, "t2", t & 511, t >>> 9, 1, 1800 * KiB, 16);
            }
            for (FairChunkScheduler.PlayerState p : norm) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    sched.enqueueChunk(p, "n", seq & 1023, seq >>> 10, 1, 40 * KiB, 32);
                }
            }
            sched.drainTickNoSnapshot(all, 1.0);
            postAndClear(sched, st, sk);
            for (FairChunkScheduler.PlayerState p : all) waits.get(p.sessionKey).recordTick(p);
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FairnessSummary sn = summarize(norm, waits);
        FairnessSummary st2 = summarize(t2, waits);
        FairnessSummary sall = summarize(all, waits);
        System.out.printf("  Normal(10): avg=%dKiB JFI=%.6f CV=%.5f maxWait=%d avgWait=%.3f starved=%d%n",
                sn.avgBytesKiB(), sn.jainBytes(), sn.cvBytes(), sn.maxWaitTicks(), sn.avgWaitRatio(), sn.starvedCount());
        System.out.printf("  Tier-2(2) : avg=%dKiB JFI=%.6f CV=%.5f maxWait=%d avgWait=%.3f starved=%d%n",
                st2.avgBytesKiB(), st2.jainBytes(), st2.cvBytes(), st2.maxWaitTicks(), st2.avgWaitRatio(), st2.starvedCount());
        System.out.printf("  Combined12: JFI(bytes)=%.6f CV=%.5f%n", sall.jainBytes(), sall.cvBytes());
        require(sn.starvedCount() == 0 && st2.starvedCount() == 0, "starvation detected");
        require(sn.jainBytes() > 0.9999 && st2.jainBytes() > 0.9999 && sall.jainBytes() > 0.99, "JFI degraded");
        require(sn.maxWaitTicks() <= 2 && st2.maxWaitTicks() <= 20, "wait exceeded bound");
        pass("CF-S7");
    }

    /** CF-S8: 5,000-tick long backlog build-up & recovery drain test (10 players). */
    private static void runS8LongBacklogAndRecovery5000Ticks() {
        System.out.println("\n--- CF-S8: Long Backlog & Recovery (10 Players, 5,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        List<FairChunkScheduler.PlayerState> players = new ArrayList<>();
        Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>();
        for (int i = 0; i < 10; i++) {
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("S8_" + i, 1L), "B" + i);
            players.add(p); waits.put(p.sessionKey, new WaitTracker());
        }

        int peakQ = 0, endQ = 0;
        StringBuilder trend = new StringBuilder();
        for (int t = 1; t <= 5_000; t++) {
            // Burst (T1..1000: 5/t=2000KiB>BG) -> Steady (T1001..2500: 2/t=800KiB)
            // -> Burst2 (T2501..3500: 4/t=1600KiB>BG) -> Recovery (T3501..5000: 1/t=400KiB)
            int arr = (t <= 1000) ? 5 : (t <= 2500) ? 2 : (t <= 3500) ? 4 : 1;
            for (FairChunkScheduler.PlayerState p : players) {
                for (int k = 0; k < arr; k++) {
                    int seq = t * 6 + k;
                    sched.enqueueChunk(p, "b", seq & 1023, seq >>> 10, 1, 40 * KiB, 512);
                }
            }
            sched.drainTickNoSnapshot(players, 1.0);
            postAndClear(sched, st, sk);
            int qSum = 0;
            for (FairChunkScheduler.PlayerState p : players) {
                waits.get(p.sessionKey).recordTick(p);
                qSum += p.queue.size();
            }
            peakQ = Math.max(peakQ, qSum);
            if (t == 500 || t == 1000 || t == 2000 || t == 3000 || t == 3500 || t == 4000 || t == 5000) {
                if (trend.length() > 0) trend.append(" -> ");
                trend.append("T").append(t).append("=").append(qSum);
            }
            if (t == 5_000) endQ = qSum;
        }
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        FairnessSummary s = summarize(players, waits);
        System.out.printf("  Backlog trend: %s (peak=%d)%n", trend, peakQ);
        System.out.printf("  JFI(B)=%.6f CV=%.5f gap=%dKiB maxWait=%d avgWait=%.4f endQ=%d starved=%d%n",
                s.jainBytes(), s.cvBytes(), s.gapBytesKiB(), s.maxWaitTicks(), s.avgWaitRatio(), endQ, s.starvedCount());
        require(endQ == 0 && s.starvedCount() == 0 && s.jainBytes() > 0.9999 && s.maxWaitTicks() <= 2,
                "CF-S8 recovery/fairness failed");
        pass("CF-S8");
    }

    /** CF-S9 & S10: Disconnect + same-UUID reconnect + interleaved multi-session tasks (20 players, 1,000 ticks). */
    private static void runS9S10ReconnectAndInterleavedSessions() {
        System.out.println("\n--- CF-S9/S10: Disconnect/Reconnect & Multi-Session Interleaving (20 Players, 1,000 Ticks) ---");
        List<Long> st = new ArrayList<>(128);
        List<PlayerSessionKey> sk = new ArrayList<>(128);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), settlingTransport(st, sk));

        UUID[] uuids = new UUID[20];
        long[] epochs = new long[20];
        long[] cumulativeBytesByUuid = new long[20];
        int[] cumulativeChunksByUuid = new int[20];
        List<FairChunkScheduler.PlayerState> roster = new ArrayList<>(20);

        for (int i = 0; i < 20; i++) {
            uuids[i] = UUID.nameUUIDFromBytes(("S9U_" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            epochs[i] = 1L;
            roster.add(new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuids[i], 1L), "U" + i));
        }

        int reconnects = 0;
        long stalePosted = 0;
        for (int t = 1; t <= 1_000; t++) {
            // Reconnect 1 rotating player every 10 ticks with same UUID & epoch+1, plus post stale old-epoch callback
            if (t % 10 == 0) {
                int idx = (t / 10) % 20;
                FairChunkScheduler.PlayerState oldConn = roster.get(idx);
                cumulativeBytesByUuid[idx] += oldConn.totalSentBytes;
                cumulativeChunksByUuid[idx] += oldConn.totalSentChunks;
                PlayerSessionKey oldKey = oldConn.sessionKey;
                sched.onPlayerDisconnect(oldConn);

                epochs[idx]++;
                FairChunkScheduler.PlayerState newConn = new FairChunkScheduler.PlayerState(
                        new PlayerSessionKey(uuids[idx], epochs[idx]), "U" + idx);
                roster.set(idx, newConn);
                // Interleave stale callback targeting oldKey
                sched.tracker().postFutureFailure(oldKey, Math.max(1L, t), "stale-old-session");
                stalePosted++;
                reconnects++;
            }
            for (FairChunkScheduler.PlayerState p : roster) {
                while (p.queue.size() < 4) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 5;
                    sched.enqueueChunk(p, "m", seq & 1023, seq >>> 10, 1, 40 * KiB, 32);
                }
            }
            sched.drainTickNoSnapshot(roster, 1.0);
            postAndClear(sched, st, sk);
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
        System.out.printf("  reconnects=%d staleCallbacks=%d activeAsyncFails=%d | UUID-20: JFI(B)=%.6f CV=%.5f bytes[%d..%dKiB] starved=%d%n",
                reconnects, stalePosted, totalAsyncFailsOnActive, jfi, cv, minB / KiB, maxB / KiB, starved);
        require(totalAsyncFailsOnActive == 0, "stale old-epoch callback polluted new session!");
        require(starved == 0 && jfi > 0.999 && cv < 0.02, "CF-S9/S10 fairness failed");
        pass("CF-S9/S10");
    }

    /** CF-SCALE: Full scale sweep directly on Core FairChunkScheduler across N = {100, 500, 1000, 3000, 5000} (1,000 ticks each). */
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
            FairChunkScheduler sched = new FairChunkScheduler(cfg, settlingTransport(st, sk));

            List<FairChunkScheduler.PlayerState> players = new ArrayList<>(n);
            Map<PlayerSessionKey, WaitTracker> waits = new HashMap<>(n * 2);
            for (int i = 0; i < n; i++) {
                FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                        PlayerSessionKey.fromSeed("CoreScale" + n + "_" + i, 1L), "P" + i);
                for (int c = 0; c < 4; c++) sched.enqueueChunk(p, "init", c, 0, 1, 40 * KiB, 16);
                players.add(p);
                waits.put(p.sessionKey, new WaitTracker());
            }

            long tStart = System.nanoTime();
            for (int t = 1; t <= ticks; t++) {
                for (int i = 0; i < n; i++) {
                    FairChunkScheduler.PlayerState p = players.get(i);
                    if (p.queue.size() < 2) {
                        int base = p.totalSentChunks + p.queue.size() + 4;
                        sched.enqueueChunk(p, "r", base & 1023, base >>> 10, 1, 40 * KiB, 16);
                        sched.enqueueChunk(p, "r2", (base + 1) & 1023, (base + 1) >>> 10, 1, 40 * KiB, 16);
                    }
                }
                sched.drainTickNoSnapshot(players, 1.0);
                postAndClear(sched, st, sk);
                for (int i = 0; i < n; i++) {
                    FairChunkScheduler.PlayerState p = players.get(i);
                    waits.get(p.sessionKey).recordTick(p);
                }
            }
            sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
            long ms = (System.nanoTime() - tStart) / 1_000_000L;

            FairnessSummary s = summarize(players, waits);
            System.out.printf("  N=%4d (%4d ms) | overload=%4d/%d | JFI(B)=%.6f CV=%.5f | bytes[%d..%d gap=%dKiB] | maxWait=%2d avgWait=%.3f | starved=%d%n",
                    n, ms, sched.admissionOverloadTicks(), ticks, s.jainBytes(), s.cvBytes(),
                    s.minBytesKiB(), s.maxBytesKiB(), s.gapBytesKiB(), s.maxWaitTicks(), s.avgWaitRatio(), s.starvedCount());
            require(s.starvedCount() == 0, "starvation at N=" + n);
            require(s.jainBytes() > 0.999, "JFI(B) < 0.999 at N=" + n + ": " + s.jainBytes());
            require(s.cvBytes() < 0.05, "CV >= 0.05 at N=" + n + ": " + s.cvBytes());
        }
        pass("CF-SCALE");
    }
}
