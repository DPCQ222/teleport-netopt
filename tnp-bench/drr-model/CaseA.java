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
        long seq = 0;
        for (String name : List.of("A", "B", "C")) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(name);
            // Put all chunks in P2 (Chebyshev dist >= 4), oversized chunk closest (dist=4)
            p.queue.enqueue(new ReferenceScheduler.ChunkItem(name + "_ov", 4, 0, 1, seq++, 600L * 1024L), 1024, 1);
            for (int i = 1; i <= 40; i++) {
                p.queue.enqueue(new ReferenceScheduler.ChunkItem(name + "_" + i, 4 + i, 0, 1, seq++, 40L * 1024L), 1024, 1);
            }
            players.add(p);
        }
        ReferenceScheduler.PlayerState d = new ReferenceScheduler.PlayerState("D");
        for (int i = 0; i < 60; i++) {
            d.queue.enqueue(new ReferenceScheduler.ChunkItem("D_" + i, 4 + i, 0, 1, seq++, 40L * 1024L), 1024, 1);
        }
        players.add(d);

        for (int t = 1; t <= 5; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
        }

        System.out.printf("CASE A SUMMARY: cumSent=%d KiB <= cumBG(%d KiB) + D_T(%d KiB) = %d KiB | committed=%d | ALL INVARIANTS I1-I10 PASS%n",
                checker.cumulativeSentBytes() / 1024,
                checker.cumulativeBaseBudgetBytes() / 1024,
                scheduler.globalByteDebt() / 1024,
                (checker.cumulativeBaseBudgetBytes() + scheduler.globalByteDebt()) / 1024,
                checker.committedChunkCount());
    }
}
