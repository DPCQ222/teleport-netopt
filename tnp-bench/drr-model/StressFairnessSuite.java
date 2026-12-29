package drrmodel;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * P2 (v2.2.4): Additional Fairness & Stress Verification Suite (FAIR-11 .. FAIR-14).
 * Goes beyond Jain Index alone by measuring:
 * - Multi-seed stability across 5 fixed seeds
 * - Equal arrival rate with heterogeneous packet sizes (8 KiB .. 1800 KiB)
 * - Long-horizon queue backlog trends & max consecutive wait streaks
 * - Admission fairness across N = {100, 500, 1000, 2500, 5000} active players
 */
public final class StressFairnessSuite {

    private static final long KiB = 1024L;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.4 P2 Stress & Extended Fairness Suite (FAIR-11 .. FAIR-14) ===");
        runFair11MultiSeedRandomFairness();
        runFair12EqualArrivalRateDifferentPacketSizes();
        runFair13LongHorizonQueueBacklogTrend();
        runFair14AdmissionFairnessSweepAcrossActiveCounts();
        System.out.println("ALL P2 STRESS & EXTENDED FAIRNESS TESTS (FAIR-11..FAIR-14) PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static double jainIndex(double[] values) {
        double sum = 0.0, sumSq = 0.0;
        for (double v : values) { sum += v; sumSq += v * v; }
        return (sumSq == 0.0) ? 1.0 : (sum * sum) / (values.length * sumSq);
    }

    private static void settleAll(ReferenceScheduler sched, List<Long> tokens) {
        for (long tok : tokens) {
            PlayerSessionKey owner = sched.tracker().sessionOfInFlight(tok);
            if (owner != null) sched.tracker().postFutureSuccess(owner, tok);
        }
    }

    /** FAIR-11: Multi-seed random fairness across 5 independent fixed seeds (500 ticks each, 8 players). */
    private static void runFair11MultiSeedRandomFairness() {
        System.out.println("\n--- FAIR-11: Multi-Seed Random Fairness (5 Seeds x 500 Ticks, 8 Players) ---");
        long[] seeds = {1001L, 2002L, 3003L, 4004L, 5005L};
        long[] sizesKiB = {16, 40, 96, 200, 500, 1800};

        for (long seed : seeds) {
            Random rng = new Random(seed);
            ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                    ReferenceScheduler.healthySink(), new InvariantChecker());
            List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
            for (int i = 0; i < 8; i++) players.add(new ReferenceScheduler.PlayerState("S" + seed + "_P" + i));

            int maxTotalBacklog = 0;
            int backlogMid = 0;
            for (int t = 1; t <= 500; t++) {
                for (int i = 0; i < 8; i++) {
                    ReferenceScheduler.PlayerState p = players.get(i);
                    if (p.queue.size() < 48 && rng.nextDouble() < 0.75) {
                        int u = rng.nextInt(100);
                        int cls = (u < 35) ? 0 : (u < 70) ? 1 : (u < 85) ? 2 : (u < 94) ? 3 : (u < 98) ? 4 : 5;
                        sched.enqueueChunk(p, "c", (t * 8 + i) & 1023, t >>> 6, 1, sizesKiB[cls] * KiB, 64);
                    }
                }
                ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
                settleAll(sched, r.committedTokens);
                int qSum = 0;
                for (ReferenceScheduler.PlayerState p : players) qSum += p.queue.size();
                maxTotalBacklog = Math.max(maxTotalBacklog, qSum);
                if (t == 250) backlogMid = qSum;
            }

            double[] bytes = new double[8];
            int maxWait = 0, endBacklog = 0;
            boolean starved = false;
            for (int i = 0; i < 8; i++) {
                ReferenceScheduler.PlayerState p = players.get(i);
                bytes[i] = p.totalSentBytes;
                maxWait = Math.max(maxWait, p.maxWaitTicks);
                endBacklog += p.queue.size();
                if (p.totalSentChunks == 0) starved = true;
            }
            double jfi = jainIndex(bytes);
            System.out.printf("  seed=%d | JFI=%.4f | maxWait=%2d | backlog(mid=%d, end=%d, max=%d) | starvation=%s%n",
                    seed, jfi, maxWait, backlogMid, endBacklog, maxTotalBacklog, starved ? "YES" : "NO");
            require(!starved, "starvation on seed " + seed);
            require(jfi > 0.90, "JFI unexpectedly low on seed " + seed + ": " + jfi);
            require(maxWait <= 20, "maxWait unbounded on seed " + seed + ": " + maxWait);
        }
        System.out.println("[PASS] FAIR-11");
    }

    /**
     * FAIR-12: Equal chunk arrival rate (1 chunk/tick each), different packet sizes across 6 players
     * (8 KiB, 40 KiB, 160 KiB, 320 KiB, 500 KiB Tier-1, 1800 KiB Tier-2) over 1,000 ticks.
     */
    private static void runFair12EqualArrivalRateDifferentPacketSizes() {
        System.out.println("\n--- FAIR-12: Equal Arrival Rate (1 chunk/tick), Heterogeneous Sizes (1,000 Ticks) ---");
        long[] sizesKiB = {8, 40, 160, 320, 500, 1800};
        String[] labels = {"P_8K", "P_40K", "P_160K", "P_320K", "P_500K_T1", "P_1800K_T2"};
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (String lb : labels) players.add(new ReferenceScheduler.PlayerState(lb));

        int[] maxQ = new int[6];
        for (int t = 1; t <= 1_000; t++) {
            for (int i = 0; i < 6; i++) {
                ReferenceScheduler.PlayerState p = players.get(i);
                // Identical arrival rate: 1 chunk/tick per player (capped at queue limit 128)
                sched.enqueueChunk(p, "eq", t & 511, t >>> 9, 1, sizesKiB[i] * KiB, 128);
            }
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, r.committedTokens);
            for (int i = 0; i < 6; i++) maxQ[i] = Math.max(maxQ[i], players.get(i).queue.size());
        }

        double[] bytes = new double[6];
        for (int i = 0; i < 6; i++) {
            ReferenceScheduler.PlayerState p = players.get(i);
            bytes[i] = p.totalSentBytes;
            System.out.printf("  %-10s (%4dKiB): sent=%,7dKiB (%4dc) | maxWait=%2d | endQ=%3d (maxQ=%3d) | maxDebt=%4dKiB%n",
                    p.name, sizesKiB[i], p.totalSentBytes / KiB, p.totalSentChunks,
                    p.maxWaitTicks, p.queue.size(), maxQ[i], p.maxByteDebtSeen / KiB);
            require(p.totalSentChunks > 0, "size class starved: " + p.name);
        }
        // Notice: P_8K..P_160K are arrival-rate limited (1000 chunks = 8000/40000/160000 KiB),
        // while P_320K, P_500K_T1, P_1800K_T2 saturate their byte share (~256-384 KiB/tick DRR fairness!).
        double saturatedJfi = jainIndex(new double[]{bytes[3], bytes[4], bytes[5]});
        System.out.printf("  Saturated-byte-share JFI (320K/500K/1800K)=%.4f | All-6 JFI=%.4f | starvation=NO%n",
                saturatedJfi, jainIndex(bytes));
        require(saturatedJfi > 0.90, "saturated byte-fairness across 320K/500K/1800K degraded: " + saturatedJfi);
        // Small packets (8K/40K/160K) must drain 100% with near-zero wait despite constant Tier-1 & Tier-2 pressure!
        require(players.get(0).totalSentChunks == 1000 && players.get(1).totalSentChunks == 1000,
                "lightweight players failed to drain all 1000 chunks");
        require(players.get(0).maxWaitTicks <= 2 && players.get(1).maxWaitTicks <= 2,
                "lightweight players experienced excessive wait");
        System.out.println("[PASS] FAIR-12");
    }

    /** FAIR-13: 3,000-tick multi-phase queue backlog trend & recovery drain test (10 players). */
    private static void runFair13LongHorizonQueueBacklogTrend() {
        System.out.println("\n--- FAIR-13: 3,000-Tick Queue Backlog Trend & Recovery (10 Players) ---");
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < 10; i++) players.add(new ReferenceScheduler.PlayerState("TrendP" + i));

        // Phase 1 (T1..500): heavy burst (5 chunks/tick/player = 2000 KiB/tick > BG 1536 KiB -> backlog builds)
        // Phase 2 (T501..2000): matched steady load (3 chunks/tick/player = 1200 KiB/tick < BG 1536 KiB -> drains!)
        // Phase 3 (T2001..2500): secondary burst (4 chunks/tick/player = 1600 KiB/tick -> slight rise)
        // Phase 4 (T2501..3000): quiet recovery (1 chunk/tick/player = 400 KiB/tick -> full drain to 0)
        int maxTotalBacklog = 0;
        StringBuilder trend = new StringBuilder();
        for (int t = 1; t <= 3_000; t++) {
            int perPlayerArrivals = (t <= 500) ? 5 : (t <= 2000) ? 3 : (t <= 2500) ? 4 : 1;
            for (int i = 0; i < 10; i++) {
                ReferenceScheduler.PlayerState p = players.get(i);
                for (int k = 0; k < perPlayerArrivals; k++) {
                    int seq = t * 6 + k;
                    sched.enqueueChunk(p, "q", seq & 1023, seq >>> 10, 1, 40 * KiB, 256);
                }
            }
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, r.committedTokens);
            int qSum = 0;
            for (ReferenceScheduler.PlayerState p : players) qSum += p.queue.size();
            maxTotalBacklog = Math.max(maxTotalBacklog, qSum);
            if (t % 500 == 0) {
                if (trend.length() > 0) trend.append(" -> ");
                trend.append("T").append(t).append("=").append(qSum);
            }
        }

        double[] bytes = new double[10];
        int maxWait = 0, endQ = 0;
        for (int i = 0; i < 10; i++) {
            bytes[i] = players.get(i).totalSentBytes;
            maxWait = Math.max(maxWait, players.get(i).maxWaitTicks);
            endQ += players.get(i).queue.size();
        }
        double jfi = jainIndex(bytes);
        System.out.printf("  Backlog trend: %s (peak=%d) | JFI=%.6f | maxWait=%d | endQ=%d | starvation=NO%n",
                trend, maxTotalBacklog, jfi, maxWait, endQ);
        require(endQ == 0, "expected full recovery to 0 backlog by T3000, got " + endQ);
        require(jfi > 0.9999, "FAIR-13 JFI < 0.9999: " + jfi);
        require(maxWait <= 2, "FAIR-13 maxWait > 2: " + maxWait);
        System.out.println("[PASS] FAIR-13");
    }

    /** FAIR-14: Admission fairness sweep across N ∈ {100, 500, 1000, 2500, 5000} active players (cap=500, 1,000 ticks each). */
    private static void runFair14AdmissionFairnessSweepAcrossActiveCounts() {
        System.out.println("\n--- FAIR-14: Admission Fairness Sweep (N = 100, 500, 1000, 2500, 5000 | cap=500, 1,000 Ticks) ---");
        int[] playerCounts = {100, 500, 1000, 2500, 5000};
        final int cap = 500;
        final int ticks = 1_000;

        for (int n : playerCounts) {
            ReferenceScheduler.Config cfg = new ReferenceScheduler.Config(
                    4096 * KiB, 100, 384 * KiB, 1, 8, 1, 3, 80, 90, false, cap);
            List<Long> sentTokens = new ArrayList<>(128);
            List<PlayerSessionKey> sentKeys = new ArrayList<>(128);
            ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
                @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
                @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
                @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                    sentTokens.add(c.dispatchToken);
                    sentKeys.add(p.sessionKey);
                    return ReferenceScheduler.DispatchOutcome.ACCEPTED;
                }
            };
            ReferenceScheduler sched = new ReferenceScheduler(cfg, sink, new InvariantChecker());
            List<ReferenceScheduler.PlayerState> players = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(
                        PlayerSessionKey.of("Sweep" + n + "_" + i, 1L), "P" + i);
                for (int c = 0; c < 4; c++) sched.enqueueChunk(p, "c", c, 0, 1, 40 * KiB, 16);
                players.add(p);
            }

            for (int t = 1; t <= ticks; t++) {
                for (int i = 0; i < n; i++) {
                    ReferenceScheduler.PlayerState p = players.get(i);
                    if (p.queue.size() < 2) {
                        int base = p.totalSentChunks + p.queue.size() + 4;
                        sched.enqueueChunk(p, "r", base & 1023, base >>> 10, 1, 40 * KiB, 16);
                        sched.enqueueChunk(p, "r2", (base + 1) & 1023, (base + 1) >>> 10, 1, 40 * KiB, 16);
                    }
                }
                sched.drainTick(players, 1.0, false, List.of());
                for (int k = 0; k < sentTokens.size(); k++) {
                    sched.tracker().postFutureSuccess(sentKeys.get(k), sentTokens.get(k));
                }
                sentTokens.clear();
                sentKeys.clear();
            }
            sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

            double[] adm = new double[n];
            double[] bytes = new double[n];
            int maxUnadm = 0, maxWait = 0, starved = 0;
            for (int i = 0; i < n; i++) {
                ReferenceScheduler.PlayerState p = players.get(i);
                adm[i] = p.admittedTicks;
                bytes[i] = p.totalSentBytes;
                maxUnadm = Math.max(maxUnadm, p.maxUnadmittedTicks);
                maxWait = Math.max(maxWait, p.maxWaitTicks);
                if (p.totalSentChunks == 0) starved++;
            }
            double admJfi = jainIndex(adm);
            double dispJfi = jainIndex(bytes);
            System.out.printf("  N=%4d | overload=%4d/%d | Adm-JFI=%.6f (maxUnadm=%2d) | Disp-JFI=%.6f (maxWait=%2d) | starved=%d%n",
                    n, sched.admissionOverloadTicks(), ticks, admJfi, maxUnadm, dispJfi, maxWait, starved);
            require(starved == 0, "starved players at N=" + n);
            require(admJfi > 0.9999, "Adm-JFI too low at N=" + n + ": " + admJfi);
            require(dispJfi > 0.99, "Disp-JFI too low at N=" + n + ": " + dispJfi);
        }
        System.out.println("[PASS] FAIR-14");
    }
}
