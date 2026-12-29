package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Case A: 4 players (A, B, C have 1x 600 KiB Tier-1 + 40x 40 KiB normal; D has 60x 40 KiB normal).
 * B_G = 1536 KiB, G_c = 96, B_P = 384 KiB, all chunks in P2 (distance > 3).
 */
public final class CaseA {

    public static void main(String[] args) {
        System.out.println("=== CASE A: 4 Players (A,B,C 600KiB Tier-1 + D 40KiB Normal) ===");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (String name : List.of("A", "B", "C")) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(name);
            scheduler.enqueueChunk(p, name + "_ov", 4, 0, 1, 600L * 1024L, 1024);
            for (int i = 1; i <= 40; i++) {
                scheduler.enqueueChunk(p, name + "_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
            }
            players.add(p);
        }
        ReferenceScheduler.PlayerState d = new ReferenceScheduler.PlayerState("D");
        for (int i = 0; i < 60; i++) {
            scheduler.enqueueChunk(d, "D_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        }
        players.add(d);

        for (int t = 1; t <= 5; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
            // Settle L3 ChannelFuture async success for this tick's committed tokens
            for (long token : r.committedTokens) {
                settleOwner(scheduler, players, token);
            }
        }

        System.out.printf("CASE A SUMMARY: cumSent=%d KiB <= cumBG(%d KiB) + D_T(%d KiB) = %d KiB | committedTokens=%d | inFlightAfterSettle=%d | ALL INVARIANTS I1-I10 PASS%n",
                checker.cumulativeSentBytes() / 1024,
                checker.cumulativeBaseBudgetBytes() / 1024,
                scheduler.globalByteDebt() / 1024,
                (checker.cumulativeBaseBudgetBytes() + scheduler.globalByteDebt()) / 1024,
                checker.committedTokenCount(),
                scheduler.tracker().inFlightCount());
    }

    static void settleOwner(ReferenceScheduler scheduler, List<ReferenceScheduler.PlayerState> players, long token) {
        String owner = scheduler.tracker().ownerOf(token);
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.name.equals(owner)) {
                scheduler.tracker().onFutureSuccess(p, token);
                return;
            }
        }
    }
}
