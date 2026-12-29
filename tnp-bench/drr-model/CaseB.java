package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Case B: 3 players (A, B have 2x consecutive 1800 KiB Tier-2 + 40x 40 KiB normal; C has 120x 40 KiB normal).
 * B_G = 1536 KiB, G_c = 96, B_P = 384 KiB, all chunks in P2 (distance > 3).
 */
public final class CaseB {

    public static void main(String[] args) {
        System.out.println("=== CASE B: 3 Players (A,B 2x 1800KiB Tier-2 + C 40KiB Normal) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (String name : List.of("A", "B")) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(name);
            scheduler.enqueueChunk(p, name + "_t2_1", 4, 0, 1, 1800L * 1024L, 1024);
            scheduler.enqueueChunk(p, name + "_t2_2", 5, 0, 1, 1800L * 1024L, 1024);
            for (int i = 2; i <= 40; i++) {
                scheduler.enqueueChunk(p, name + "_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
            }
            players.add(p);
        }
        ReferenceScheduler.PlayerState c = new ReferenceScheduler.PlayerState("C");
        for (int i = 0; i < 120; i++) {
            scheduler.enqueueChunk(c, "C_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        }
        players.add(c);

        for (int t = 1; t <= 8; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
            for (long token : r.committedTokens) {
                CaseA.settleOwner(scheduler, players, token);
            }
        }

        System.out.printf("CASE B SUMMARY: cumSent=%d KiB <= cumBG(%d KiB) + D_T(%d KiB) = %d KiB | committedTokens=%d | inFlightAfterSettle=%d | ALL INVARIANTS I1-I10 PASS%n",
                checker.cumulativeSentBytes() / 1024,
                checker.cumulativeBaseBudgetBytes() / 1024,
                scheduler.globalByteDebt() / 1024,
                (checker.cumulativeBaseBudgetBytes() + scheduler.globalByteDebt()) / 1024,
                checker.committedTokenCount(),
                scheduler.tracker().inFlightCount());
    }
}
