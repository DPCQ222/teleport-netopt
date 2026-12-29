package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Mandatory Gate 2 fairness verification suite: FAIR-01 through FAIR-05.
 *
 * Outputs full fairness metrics per scenario:
 * - Per-player cumulative sent bytes & chunks
 * - Max wait ticks per player
 * - Max byteDeficit & max personal byteDebt per player
 * - Jain's Fairness Index (JFI)
 * - Starvation check
 * - Per-state (HEALTHY vs THROTTLED) resource allocation breakdown
 */
public final class FairnessSuite {

    public static void main(String[] args) {
        runFair01_DualSustainedTier2();
        runFair02_SustainedTier2WithNormalTraffic();
        runFair03_TenNormalAndTwoTier2();
        runFair04_DynamicJoinLeaveAndPause();
        runFair05_HealthyVsThrottledMixed();
        System.out.println("\n=== ALL 5 MANDATORY FAIRNESS SUITES (FAIR-01 .. FAIR-05) PASSED ===");
    }

    private static void runFair01_DualSustainedTier2() {
        System.out.println("\n=== FAIR-01: Dual Players Sustained Tier-2 Competition (100 ticks, 1800 KiB each) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> players = List.of(
                new ReferenceScheduler.PlayerState("T2_A"),
                new ReferenceScheduler.PlayerState("T2_B"));
        for (ReferenceScheduler.PlayerState p : players) {
            for (int i = 0; i < 60; i++) {
                sched.enqueueChunk(p, p.name + "_" + i, 4 + i, 0, 1, 1800L * 1024L, 1024);
            }
        }
        runTicks(sched, players, 100);
        printFairnessReport("FAIR-01", players, players);

        double jfi = jainIndexBytes(players);
        if (jfi < 0.99) throw new AssertionError("FAIR-01 JFI too low: " + jfi);
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 10) throw new AssertionError("FAIR-01 starvation for " + p.name);
            if (p.maxWaitTicks > 10) throw new AssertionError("FAIR-01 unbounded wait for " + p.name + ": " + p.maxWaitTicks);
        }
        System.out.println("PASS: FAIR-01 (Alternating Tier-2 service, JFI=" + String.format("%.4f", jfi) + ", bounded wait)");
    }

    private static void runFair02_SustainedTier2WithNormalTraffic() {
        System.out.println("\n=== FAIR-02: Sustained Tier-2 Arrivals vs Normal Players (100 ticks) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        ReferenceScheduler.PlayerState t2a = new ReferenceScheduler.PlayerState("T2_A");
        ReferenceScheduler.PlayerState t2b = new ReferenceScheduler.PlayerState("T2_B");
        ReferenceScheduler.PlayerState n1 = new ReferenceScheduler.PlayerState("Norm_1");
        ReferenceScheduler.PlayerState n2 = new ReferenceScheduler.PlayerState("Norm_2");
        List<ReferenceScheduler.PlayerState> players = List.of(t2a, t2b, n1, n2);

        for (ReferenceScheduler.PlayerState p : List.of(t2a, t2b)) {
            for (int i = 0; i < 60; i++) {
                sched.enqueueChunk(p, p.name + "_" + i, 4 + i, 0, 1, 1800L * 1024L, 1024);
            }
        }
        for (ReferenceScheduler.PlayerState p : List.of(n1, n2)) {
            for (int i = 0; i < 1000; i++) {
                sched.enqueueChunk(p, p.name + "_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
            }
        }
        runTicks(sched, players, 100);
        printFairnessReport("FAIR-02", players, List.of(n1, n2));

        for (ReferenceScheduler.PlayerState p : List.of(n1, n2)) {
            if (p.totalSentChunks < 200) throw new AssertionError("FAIR-02 normal player starved: " + p.name);
            if (p.maxWaitTicks > 2) throw new AssertionError("FAIR-02 normal player waited >2 ticks: " + p.maxWaitTicks);
        }
        double normJfi = jainIndexBytes(List.of(n1, n2));
        if (normJfi < 0.99) throw new AssertionError("FAIR-02 normal JFI too low: " + normJfi);
        System.out.println("PASS: FAIR-02 (Normal traffic never starved; maxWait<=2 ticks, normal JFI=" + String.format("%.4f", normJfi) + ")");
    }

    private static void runFair03_TenNormalAndTwoTier2() {
        System.out.println("\n=== FAIR-03: 10 Normal Players + 2 Tier-2 Players (100 ticks) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> all = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> normals = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> tier2s = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("N" + i);
            for (int k = 0; k < 400; k++) {
                sched.enqueueChunk(p, p.name + "_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
            }
            all.add(p);
            normals.add(p);
        }
        for (int i = 0; i < 2; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("T2_" + i);
            for (int k = 0; k < 40; k++) {
                sched.enqueueChunk(p, p.name + "_" + k, 4 + k, 0, 1, 1800L * 1024L, 1024);
            }
            all.add(p);
            tier2s.add(p);
        }

        runTicks(sched, all, 100);
        printFairnessReport("FAIR-03 (All 12)", all, normals);

        double normJfi = jainIndexBytes(normals);
        double allJfi = jainIndexBytes(all);
        if (normJfi < 0.99) throw new AssertionError("FAIR-03 normal JFI too low: " + normJfi);
        for (ReferenceScheduler.PlayerState p : all) {
            if (p.totalSentChunks == 0) throw new AssertionError("FAIR-03 starvation detected for " + p.name);
        }
        System.out.printf("PASS: FAIR-03 (Normal JFI=%.4f, All-12 JFI=%.4f, zero starvation)%n", normJfi, allJfi);
    }

    private static void runFair04_DynamicJoinLeaveAndPause() {
        System.out.println("\n=== FAIR-04: Dynamic Player Join, Leave & Pause (80 ticks) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> activeRoster = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> steadyPlayers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Steady_" + i);
            for (int k = 0; k < 500; k++) {
                sched.enqueueChunk(p, p.name + "_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
            }
            activeRoster.add(p);
            steadyPlayers.add(p);
        }

        List<ReferenceScheduler.PlayerState> allEverSeen = new ArrayList<>(steadyPlayers);
        for (int t = 1; t <= 80; t++) {
            // Dynamic joins at T10, T20, T30, T40
            if (t == 10 || t == 20 || t == 30 || t == 40) {
                ReferenceScheduler.PlayerState dyn = new ReferenceScheduler.PlayerState("Dyn_" + t);
                for (int k = 0; k < 300; k++) {
                    sched.enqueueChunk(dyn, dyn.name + "_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
                }
                activeRoster.add(dyn);
                allEverSeen.add(dyn);
            }
            // Dynamic pause/unpause on Steady_1 during T25..T34
            if (t == 25) steadyPlayers.get(1).netState = ReferenceScheduler.NetState.NET_PAUSED;
            if (t == 35) steadyPlayers.get(1).netState = ReferenceScheduler.NetState.NET_HEALTHY;
            // Dynamic leave at T50 (remove Dyn_10 and Dyn_20)
            if (t == 50) {
                activeRoster.removeIf(p -> {
                    if (p.name.equals("Dyn_10") || p.name.equals("Dyn_20")) {
                        sched.onPlayerDisconnect(p);
                        return true;
                    }
                    return false;
                });
            }
            ReferenceScheduler.TickReport r = sched.drainTick(activeRoster, 1.0);
            for (long tok : r.committedTokens) {
                CaseA.settleOwner(sched, activeRoster, tok);
            }
        }

        // Compare the 3 continuously-healthy steady players (Steady_0, Steady_2, Steady_3)
        List<ReferenceScheduler.PlayerState> continuousHealthy = List.of(
                steadyPlayers.get(0), steadyPlayers.get(2), steadyPlayers.get(3));
        printFairnessReport("FAIR-04", allEverSeen, continuousHealthy);

        double jfi = jainIndexBytes(continuousHealthy);
        if (jfi < 0.995) throw new AssertionError("FAIR-04 steady players JFI degraded under churn: " + jfi);
        System.out.printf("PASS: FAIR-04 (Stable RR rings preserved JFI=%.4f across dynamic joins/leaves/pauses)%n", jfi);
    }

    private static void runFair05_HealthyVsThrottledMixed() {
        System.out.println("\n=== FAIR-05: HEALTHY vs THROTTLED Mixed Competition (100 ticks, 2:1 Weight Spec) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> all = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> healthy = new ArrayList<>();
        List<ReferenceScheduler.PlayerState> throttled = new ArrayList<>();

        // 4 HEALTHY (weight 2 each) + 4 THROTTLED (weight 1 each) -> totalWeight = 12
        // Expected per-tick quantum: HEALTHY = 256 KiB/tick, THROTTLED = 128 KiB/tick -> exact 2.0 : 1.0 ratio
        for (int i = 0; i < 4; i++) {
            ReferenceScheduler.PlayerState h = new ReferenceScheduler.PlayerState("H" + i);
            h.netState = ReferenceScheduler.NetState.NET_HEALTHY;
            for (int k = 0; k < 800; k++) {
                sched.enqueueChunk(h, h.name + "_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
            }
            all.add(h);
            healthy.add(h);

            ReferenceScheduler.PlayerState th = new ReferenceScheduler.PlayerState("TH" + i);
            th.netState = ReferenceScheduler.NetState.NET_THROTTLED;
            for (int k = 0; k < 800; k++) {
                sched.enqueueChunk(th, th.name + "_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
            }
            all.add(th);
            throttled.add(th);
        }

        runTicks(sched, all, 100);
        printFairnessReport("FAIR-05", all, healthy);

        double avgHealthy = healthy.stream().mapToLong(p -> p.totalSentBytes).average().orElse(0);
        double avgThrottled = throttled.stream().mapToLong(p -> p.totalSentBytes).average().orElse(0);
        double ratio = avgHealthy / avgThrottled;
        double hJfi = jainIndexBytes(healthy);
        double thJfi = jainIndexBytes(throttled);
        System.out.printf("    State Allocation: avgHealthy=%.1f KiB | avgThrottled=%.1f KiB | ratio=%.3f (spec=2.000) | JFI(H)=%.4f JFI(TH)=%.4f%n",
                avgHealthy / 1024.0, avgThrottled / 1024.0, ratio, hJfi, thJfi);
        if (Math.abs(ratio - 2.0) > 0.05) {
            throw new AssertionError("FAIR-05 weight ratio drifted from 2.0: " + ratio);
        }
        if (hJfi < 0.995 || thJfi < 0.995) {
            throw new AssertionError("FAIR-05 intra-class JFI too low");
        }
        System.out.println("PASS: FAIR-05 (HEALTHY:THROTTLED throughput ratio=" + String.format("%.3f", ratio) + " matches 2:1 spec)");
    }

    private static void runTicks(ReferenceScheduler sched, List<ReferenceScheduler.PlayerState> players, int ticks) {
        for (int t = 1; t <= ticks; t++) {
            ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0);
            for (long tok : r.committedTokens) {
                CaseA.settleOwner(sched, players, tok);
            }
        }
    }

    private static double jainIndexBytes(List<ReferenceScheduler.PlayerState> group) {
        double sum = 0.0;
        double sumSq = 0.0;
        for (ReferenceScheduler.PlayerState p : group) {
            double x = p.totalSentBytes;
            sum += x;
            sumSq += x * x;
        }
        if (sumSq == 0.0) return 1.0;
        return (sum * sum) / (group.size() * sumSq);
    }

    private static void printFairnessReport(String title,
                                            List<ReferenceScheduler.PlayerState> all,
                                            List<ReferenceScheduler.PlayerState> primaryGroup) {
        boolean anyStarved = all.stream().anyMatch(p -> p.activeTicks > 0 && p.totalSentChunks == 0);
        System.out.printf("  [%s Fairness Report] JFI(all)=%.4f | JFI(primaryGroup)=%.4f | Starvation=%s%n",
                title, jainIndexBytes(all), jainIndexBytes(primaryGroup), anyStarved ? "YES" : "NO");
        System.out.printf("  %-10s %-10s %10s %8s %8s %10s %10s%n",
                "Player", "State", "SentKiB", "Chunks", "MaxWait", "MaxDefKiB", "MaxDebtKiB");
        for (ReferenceScheduler.PlayerState p : all) {
            System.out.printf("  %-10s %-10s %10d %8d %8d %10d %10d%n",
                    p.name, p.netState.name().replace("NET_", ""),
                    p.totalSentBytes / 1024, p.totalSentChunks,
                    p.maxWaitTicks, p.maxByteDeficitSeen / 1024, p.maxByteDebtSeen / 1024);
        }
    }
}
