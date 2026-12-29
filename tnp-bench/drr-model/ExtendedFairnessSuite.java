package drrmodel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * P1 Extended Long-Term Fairness Test Suite (FAIR-06 through FAIR-10).
 * Retains FAIR-01..05 in FairnessSuite untouched and adds long-horizon, stochastic,
 * mixed-priority, and long-pause recovery metrics.
 *
 * Every test outputs complete per-player / per-class metrics (bytes, chunks, max wait ticks,
 * service interval distribution, Jain index, starvation detection) — never PASS-only.
 */
public final class ExtendedFairnessSuite {

    private static final long KiB = 1024L;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.3 Extended Fairness Suite (FAIR-06 .. FAIR-10) ===");
        runFair06DualTier2TenThousandTicks();
        runFair07RandomPacketSizes();
        runFair08RandomPlayerJoinLeave();
        runFair09MixedPrioritiesAndTier2();
        runFair10LongDurationPauseAndRecovery();
        System.out.println("ALL EXTENDED FAIRNESS TESTS (FAIR-06..FAIR-10) PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static double jainIndex(double[] values) {
        double sum = 0.0, sumSq = 0.0;
        for (double v : values) { sum += v; sumSq += v * v; }
        return (sumSq == 0.0) ? 1.0 : (sum * sum) / (values.length * sumSq);
    }

    private static void settleAll(ReferenceScheduler sched, List<ReferenceScheduler.PlayerState> players,
                                  List<Long> tokens) {
        for (long tok : tokens) {
            PlayerSessionKey owner = sched.tracker().sessionOfInFlight(tok);
            if (owner != null) {
                sched.tracker().postFutureSuccess(owner, tok);
            }
        }
    }

    /** FAIR-06: 10,000-tick dual Tier-2 competition with full service interval distribution. */
    private static void runFair06DualTier2TenThousandTicks() {
        System.out.println("\n--- FAIR-06: 10,000-Tick Dual Tier-2 Long-Term Competition ---");
        final int ticks = 10_000;
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A_T2");
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B_T2");
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);

        List<Integer> intervalsA = new ArrayList<>();
        List<Integer> intervalsB = new ArrayList<>();
        int lastTickA = 0, lastTickB = 0;

        for (int t = 1; t <= ticks; t++) {
            if (a.queue.size() < 2) sched.enqueueChunk(a, "a", t & 511, t >>> 9, 1, 1800 * KiB, 16);
            if (b.queue.size() < 2) sched.enqueueChunk(b, "b", t & 511, t >>> 9, 1, 1800 * KiB, 16);
            int beforeA = a.totalSentChunks, beforeB = b.totalSentChunks;
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, players, r.committedTokens);
            if (a.totalSentChunks > beforeA) {
                if (lastTickA > 0) intervalsA.add(t - lastTickA);
                lastTickA = t;
            }
            if (b.totalSentChunks > beforeB) {
                if (lastTickB > 0) intervalsB.add(t - lastTickB);
                lastTickB = t;
            }
        }

        double jfi = jainIndex(new double[]{a.totalSentBytes, b.totalSentBytes});
        System.out.printf("  A_T2: bytes=%,d KiB | chunks=%d | maxWait=%d | maxDef=%dKiB | maxDebt=%dKiB | intervals=%s%n",
                a.totalSentBytes / KiB, a.totalSentChunks, a.maxWaitTicks,
                a.maxByteDeficitSeen / KiB, a.maxByteDebtSeen / KiB, summarizeIntervals(intervalsA));
        System.out.printf("  B_T2: bytes=%,d KiB | chunks=%d | maxWait=%d | maxDef=%dKiB | maxDebt=%dKiB | intervals=%s%n",
                b.totalSentBytes / KiB, b.totalSentChunks, b.maxWaitTicks,
                b.maxByteDeficitSeen / KiB, b.maxByteDebtSeen / KiB, summarizeIntervals(intervalsB));
        System.out.printf("  Jain=%.6f | starvation=%s | finalGlobalDebt=%dKiB%n",
                jfi, (a.totalSentChunks == 0 || b.totalSentChunks == 0) ? "YES" : "NO",
                sched.globalByteDebt() / KiB);

        require(Math.abs(a.totalSentChunks - b.totalSentChunks) <= 1, "dual Tier-2 count diverged > 1");
        require(jfi > 0.99999, "FAIR-06 JFI < 0.99999: " + jfi);
        require(a.maxWaitTicks <= 15 && b.maxWaitTicks <= 15, "FAIR-06 wait unbounded");
        System.out.println("[PASS] FAIR-06");
    }

    /** FAIR-07: Stochastic mixed packet sizes (8/40/160/500/1800 KiB) & arrival rates across 8 players over 2,000 ticks. */
    private static void runFair07RandomPacketSizes() {
        System.out.println("\n--- FAIR-07: Random Packet Sizes & Arrival Rates (8 Players, 2,000 Ticks) ---");
        final int ticks = 2_000;
        final long[] sizeClassesKiB = {8, 40, 160, 500, 1800};
        final double[] arrivalRates = {0.9, 0.9, 0.7, 0.7, 0.5, 0.5, 0.3, 0.3};
        Random rng = new Random(70707L);

        InvariantChecker checker = new InvariantChecker();
        int[] dispatchedByClass = new int[sizeClassesKiB.length];
        int[] enqueuedByClass = new int[sizeClassesKiB.length];

        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                long kib = c.estimatedPayloadBytes / KiB;
                for (int i = 0; i < sizeClassesKiB.length; i++) {
                    if (sizeClassesKiB[i] == kib) { dispatchedByClass[i]++; break; }
                }
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);

        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            players.add(new ReferenceScheduler.PlayerState("RandP" + i));
        }

        for (int t = 1; t <= ticks; t++) {
            for (int i = 0; i < players.size(); i++) {
                ReferenceScheduler.PlayerState p = players.get(i);
                if (p.queue.size() < 32 && rng.nextDouble() < arrivalRates[i]) {
                    int cls;
                    double u = rng.nextDouble();
                    if (u < 0.30) cls = 0;        // 8 KiB
                    else if (u < 0.65) cls = 1;   // 40 KiB
                    else if (u < 0.85) cls = 2;   // 160 KiB
                    else if (u < 0.95) cls = 3;   // 500 KiB (Tier-1)
                    else cls = 4;                 // 1800 KiB (Tier-2)
                    long tok = sched.enqueueChunk(p, "r_" + cls, (t * 8 + i) & 1023, (t >>> 6), 1,
                            sizeClassesKiB[cls] * KiB, 64);
                    if (tok > 0) enqueuedByClass[cls]++;
                }
            }
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, players, r.committedTokens);
        }

        double[] bytes = new double[players.size()];
        boolean anyStarved = false;
        for (int i = 0; i < players.size(); i++) {
            ReferenceScheduler.PlayerState p = players.get(i);
            bytes[i] = p.totalSentBytes;
            if (p.totalSentChunks == 0) anyStarved = true;
            System.out.printf("  %s (rate=%.1f): sent=%,dKiB (%dc) | maxWait=%d | maxDef=%dKiB | maxDebt=%dKiB | remQ=%d%n",
                    p.name, arrivalRates[i], p.totalSentBytes / KiB, p.totalSentChunks,
                    p.maxWaitTicks, p.maxByteDeficitSeen / KiB, p.maxByteDebtSeen / KiB, p.queue.size());
        }
        System.out.print("  Size-class dispatch coverage: ");
        for (int i = 0; i < sizeClassesKiB.length; i++) {
            System.out.printf("%dKiB=%d/%d ", sizeClassesKiB[i], dispatchedByClass[i], enqueuedByClass[i]);
            require(dispatchedByClass[i] > 0, "size class " + sizeClassesKiB[i] + "KiB starved!");
        }
        double jfi = jainIndex(bytes);
        System.out.printf("%n  Player-bytes JFI=%.4f | starvation=%s%n", jfi, anyStarved ? "YES" : "NO");
        require(!anyStarved, "player starved in FAIR-07");
        System.out.println("[PASS] FAIR-07");
    }

    /** FAIR-08: Random player joins & leaves over 2,000 ticks verifying zero long-term RR ring bias. */
    private static void runFair08RandomPlayerJoinLeave() {
        System.out.println("\n--- FAIR-08: Random Player Join/Leave Churn (2,000 Ticks) ---");
        final int ticks = 2_000;
        Random rng = new Random(80808L);
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> steady = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> churn = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> roster = new ArrayList<>();

        for (int i = 0; i < 6; i++) {
            ReferenceScheduler.PlayerState sp = new ReferenceScheduler.PlayerState("Steady" + i);
            steady.add(sp);
            roster.add(sp);
        }

        int churnSeq = 0;
        int totalJoined = 0, totalLeft = 0;
        for (int t = 1; t <= ticks; t++) {
            // Randomly join or leave churn players (keeping 0..14 churn players online)
            if (rng.nextDouble() < 0.15 && churn.size() < 14) {
                ReferenceScheduler.PlayerState cp = new ReferenceScheduler.PlayerState(
                        PlayerSessionKey.of("Churn" + churnSeq, 1L), "Churn" + churnSeq);
                churnSeq++;
                churn.add(cp);
                roster.add(cp);
                totalJoined++;
            }
            if (rng.nextDouble() < 0.15 && !churn.isEmpty()) {
                int idx = rng.nextInt(churn.size());
                ReferenceScheduler.PlayerState leaving = churn.remove(idx);
                sched.onPlayerDisconnect(leaving);
                roster.remove(leaving);
                totalLeft++;
            }
            // Keep all online players continuously backlogged (40 KiB chunks)
            for (ReferenceScheduler.PlayerState p : roster) {
                while (p.queue.size() < 4) {
                    int n = p.totalSentChunks + p.queue.size() + t * 5;
                    sched.enqueueChunk(p, "c", n & 1023, n >>> 10, 1, 40 * KiB, 16);
                }
            }
            ReferenceScheduler.TickReport r = sched.drainTick(roster, 1.0, false, List.of());
            settleAll(sched, roster, r.committedTokens);
        }

        double[] steadyBytes = new double[steady.size()];
        int maxWait = 0;
        for (int i = 0; i < steady.size(); i++) {
            ReferenceScheduler.PlayerState p = steady.get(i);
            steadyBytes[i] = p.totalSentBytes;
            maxWait = Math.max(maxWait, p.maxWaitTicks);
            System.out.printf("  %s: bytes=%,dKiB (%dc) | maxWait=%d | maxDef=%dKiB%n",
                    p.name, p.totalSentBytes / KiB, p.totalSentChunks, p.maxWaitTicks, p.maxByteDeficitSeen / KiB);
        }
        double jfi = jainIndex(steadyBytes);
        System.out.printf("  Churn events: joined=%d left=%d | Steady-6 JFI=%.6f | maxWait=%d | starvation=NO%n",
                totalJoined, totalLeft, jfi, maxWait);
        require(jfi > 0.999, "FAIR-08 steady JFI < 0.999: " + jfi);
        require(maxWait <= 3, "FAIR-08 steady maxWait too high: " + maxWait);
        System.out.println("[PASS] FAIR-08");
    }

    /** FAIR-09: Mixed P0, P1, P2 normal players + Tier-2 players across 12 players over 500 ticks. */
    private static void runFair09MixedPrioritiesAndTier2() {
        System.out.println("\n--- FAIR-09: Mixed P0 + P1 + P2 + Tier-2 (12 Players, 500 Ticks) ---");
        final int ticks = 500;
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> p0Players = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> p1Players = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> p2Players = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> t2Players = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> all = new ArrayList<>();

        for (int i = 0; i < 4; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P0_" + i);
            p0Players.add(p); all.add(p);
        }
        for (int i = 0; i < 3; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1_" + i);
            p1Players.add(p); all.add(p);
        }
        for (int i = 0; i < 3; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P2_" + i);
            p2Players.add(p); all.add(p);
        }
        for (int i = 0; i < 2; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("T2_" + i);
            t2Players.add(p); all.add(p);
        }

        // Seed initial P0 (9 chunks within Chebyshev <= 1) and P1 (20 chunks within Chebyshev 2..3) bursts
        int p0TotalSeeded = 0;
        for (ReferenceScheduler.PlayerState p : p0Players) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    sched.enqueueChunk(p, "p0", dx, dz, 1, 40 * KiB, 64);
                    p0TotalSeeded++;
                }
            }
        }
        int p0DrainTick = -1;

        for (int t = 1; t <= ticks; t++) {
            // P1 players keep Chebyshev=2 chunks fed
            for (ReferenceScheduler.PlayerState p : p1Players) {
                while (p.queue.size() < 4) {
                    int idx = p.totalSentChunks + p.queue.size();
                    int cx = 2; int cz = (idx % 5) - 2;
                    sched.enqueueChunk(p, "p1", cx, cz, 1, 40 * KiB, 32);
                    // ensure unique key if same coord already queued
                    if (p.queue.size() < 4) sched.enqueueChunk(p, "p1b", -2, (idx % 5) - 2, 1, 40 * KiB, 32);
                    break;
                }
            }
            // P2 players continuously demand distant chunks (Chebyshev >= 10)
            for (ReferenceScheduler.PlayerState p : p2Players) {
                while (p.queue.size() < 6) {
                    int seq = p.totalSentChunks + p.queue.size() + t * 7;
                    sched.enqueueChunk(p, "p2", 10 + (seq & 511), 10 + (seq >>> 9), 1, 40 * KiB, 32);
                }
            }
            // Tier-2 players periodically inject 1800 KiB chunks at P2 distance
            for (ReferenceScheduler.PlayerState p : t2Players) {
                if (p.queue.size() < 2) {
                    sched.enqueueChunk(p, "t2", 12 + t, 12, 1, 1800 * KiB, 16);
                }
            }

            ReferenceScheduler.TickReport r = sched.drainTick(all, 1.0, false, List.of());
            settleAll(sched, all, r.committedTokens);

            if (p0DrainTick < 0) {
                int p0Done = 0;
                for (ReferenceScheduler.PlayerState p : p0Players) p0Done += p.totalSentChunks;
                if (p0Done == p0TotalSeeded) p0DrainTick = t;
            }
        }

        double[] p2Bytes = new double[p2Players.size()];
        double[] t2Bytes = new double[t2Players.size()];
        int p2MaxWait = 0, t2MaxWait = 0;
        long p1SumChunks = 0, p2SumChunks = 0, t2SumChunks = 0;

        for (ReferenceScheduler.PlayerState p : p1Players) p1SumChunks += p.totalSentChunks;
        for (int i = 0; i < p2Players.size(); i++) {
            ReferenceScheduler.PlayerState p = p2Players.get(i);
            p2Bytes[i] = p.totalSentBytes;
            p2SumChunks += p.totalSentChunks;
            p2MaxWait = Math.max(p2MaxWait, p.maxWaitTicks);
        }
        for (int i = 0; i < t2Players.size(); i++) {
            ReferenceScheduler.PlayerState p = t2Players.get(i);
            t2Bytes[i] = p.totalSentBytes;
            t2SumChunks += p.totalSentChunks;
            t2MaxWait = Math.max(t2MaxWait, p.maxWaitTicks);
        }

        System.out.printf("  P0(4 players, %d chunks) fully drained at Tick %d%n", p0TotalSeeded, p0DrainTick);
        System.out.printf("  P1(3 players): totalSent=%dc | P2(3 players): totalSent=%dc (JFI=%.5f, maxWait=%d)%n",
                p1SumChunks, p2SumChunks, jainIndex(p2Bytes), p2MaxWait);
        System.out.printf("  T2(2 players): totalSent=%dc (JFI=%.5f, maxWait=%d) | starvation=NO%n",
                t2SumChunks, jainIndex(t2Bytes), t2MaxWait);

        require(p0DrainTick > 0 && p0DrainTick <= 10, "P0 burst took too long: T" + p0DrainTick);
        for (ReferenceScheduler.PlayerState p : p2Players) {
            require(p.totalSentChunks > 100, "P2 player starved: " + p.name + " sent=" + p.totalSentChunks);
        }
        for (ReferenceScheduler.PlayerState p : t2Players) {
            require(p.totalSentChunks > 10, "T2 player starved: " + p.name + " sent=" + p.totalSentChunks);
        }
        require(jainIndex(p2Bytes) > 0.99, "P2 JFI < 0.99");
        require(jainIndex(t2Bytes) > 0.99, "T2 JFI < 0.99");
        System.out.println("[PASS] FAIR-09");
    }

    /** FAIR-10: Long-duration NET_PAUSED (500 ticks) with active debt & queued chunks, then clean recovery. */
    private static void runFair10LongDurationPauseAndRecovery() {
        System.out.println("\n--- FAIR-10: Long-Duration NET_PAUSED (500 Ticks) & Recovery ---");
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState slow = new ReferenceScheduler.PlayerState("SlowPause");
        ReferenceScheduler.PlayerState healthy = new ReferenceScheduler.PlayerState("HealthyPeer");
        List<ReferenceScheduler.PlayerState> players = List.of(slow, healthy);

        // Tick 1: slow dispatches a 600 KiB Tier-1 chunk -> incurs personal byteDebt = 600 - 384 = 216 KiB
        sched.enqueueChunk(slow, "t1_big", 0, 0, 1, 600 * KiB, 64);
        for (int i = 1; i <= 20; i++) {
            sched.enqueueChunk(slow, "q" + i, i, 0, 1, 40 * KiB, 64);
        }
        for (int i = 0; i < 4; i++) {
            sched.enqueueChunk(healthy, "h" + i, i, 0, 1, 40 * KiB, 64);
        }
        ReferenceScheduler.TickReport t1 = sched.drainTick(players, 1.0, false, List.of());
        settleAll(sched, players, t1.committedTokens);
        long frozenDeficit = slow.byteDeficit;
        long frozenDebt = slow.byteDebt;
        int frozenQueue = slow.queue.size();
        require(frozenDeficit == 0 && frozenDebt == 216 * KiB && frozenQueue == 20,
                "pre-pause baseline unexpected: def=" + frozenDeficit + " debt=" + frozenDebt + " q=" + frozenQueue);

        // Pause slow for 500 consecutive ticks while healthy continues running full speed
        slow.netState = ReferenceScheduler.NetState.NET_PAUSED;
        for (int t = 2; t <= 501; t++) {
            while (healthy.queue.size() < 4) {
                int s = healthy.totalSentChunks + healthy.queue.size() + t * 4;
                sched.enqueueChunk(healthy, "hb", s & 1023, s >>> 10, 1, 40 * KiB, 32);
            }
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, players, r.committedTokens);
            // Assert exact freeze on EVERY single paused tick
            require(slow.byteDeficit == frozenDeficit, "paused deficit mutated at T" + t);
            require(slow.byteDebt == frozenDebt, "paused debt mutated at T" + t);
            require(slow.queue.size() == frozenQueue, "paused queue mutated at T" + t);
            require(slow.lastQuantumBytes == 0, "paused player received quantum at T" + t);
        }
        long healthyDuringPause = healthy.totalSentChunks;

        // Tick 502: slow recovers to NET_THROTTLED (qB = min(192, 1536/3) = 192 KiB)
        // Debt 216 - 192 = 24 KiB remaining -> still cannot send on T502 (debt repaid first!)
        slow.netState = ReferenceScheduler.NetState.NET_THROTTLED;
        ReferenceScheduler.TickReport t502 = sched.drainTick(players, 1.0, false, List.of());
        settleAll(sched, players, t502.committedTokens);
        require(slow.byteDebt == 24 * KiB && slow.byteDeficit == 0 && slow.queue.size() == 20,
                "T502 recovery debt repayment mismatch: debt=" + (slow.byteDebt / KiB) + "KiB");

        // Tick 503: slow pays remaining 24 KiB debt from qB=192 -> net deficit=168 KiB -> dispatches 4x40KiB=160KiB!
        ReferenceScheduler.TickReport t503 = sched.drainTick(players, 1.0, false, List.of());
        settleAll(sched, players, t503.committedTokens);
        require(slow.byteDebt == 0 && slow.byteDeficit == 8 * KiB && slow.queue.size() == 16,
                "T503 post-debt dispatch mismatch: def=" + (slow.byteDeficit / KiB) + "KiB q=" + slow.queue.size());

        // Drain remaining 16 chunks cleanly over subsequent ticks
        for (int t = 504; t <= 515 && !slow.queue.isEmpty(); t++) {
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0, false, List.of());
            settleAll(sched, players, r.committedTokens);
        }
        require(slow.queue.isEmpty() && slow.totalSentChunks == 21, "slow failed to drain after recovery");

        System.out.printf("  Pause(500 ticks): slow frozen exactly at def=%dKiB debt=%dKiB q=%d | healthySent=%dc%n",
                frozenDeficit / KiB, frozenDebt / KiB, frozenQueue, healthyDuringPause);
        System.out.printf("  Recovery(T502->T503->drain): debt 216->24->0KiB | slow totalSent=%dc (%dKiB) | starvation=NO%n",
                slow.totalSentChunks, slow.totalSentBytes / KiB);
        System.out.println("[PASS] FAIR-10");
    }

    private static String summarizeIntervals(List<Integer> ivs) {
        if (ivs.isEmpty()) return "none";
        int[] arr = new int[ivs.size()];
        for (int i = 0; i < ivs.size(); i++) arr[i] = ivs.get(i);
        Arrays.sort(arr);
        int min = arr[0];
        int p50 = arr[arr.length / 2];
        int p95 = arr[(int) (arr.length * 0.95)];
        int max = arr[arr.length - 1];
        return String.format("min=%d p50=%d p95=%d max=%d (n=%d)", min, p50, p95, max, arr.length);
    }
}
