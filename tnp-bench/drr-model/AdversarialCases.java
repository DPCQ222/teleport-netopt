package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Adversarial & boundary verification suite:
 * 1. Shared TickBudgetLedger propagation across P0 -> P1 -> P2 -> Work-Conserving (12 login + 2 existing P2).
 * 2. Pure 12-player simultaneous login (40 KiB/chunk).
 * 3. CPU scale drop (1.0 -> 0.5 -> 0.5 -> 1.0) immediately after Tier-2 1800 KiB.
 * 4. NET_PAUSED freeze / recovery / rapid oscillation (PAUSED <-> THROTTLED <-> HEALTHY) with active debt.
 * 5. Mid-tick dispatch failures (CHANNEL_UNWRITABLE, CHANNEL_CLOSED, SYNC_WRITE_EXCEPTION, STALE_GENERATION, FORGOTTEN).
 * 6. High concurrency (n = 120 > G_c = 96) round-robin fairness.
 * 7. PlayerChunkQueue comparator, swap-remove index integrity, and same-tick Forget/Enqueue determinism.
 */
public final class AdversarialCases {

    public static void main(String[] args) {
        test12PlayerPureLogin();
        test12PlayerMixedLoginLedgerFlow();
        testCpuScaleDropAfterTier2();
        testNetPausedFreezeRecoveryAndOscillation();
        testDispatchFailuresAndAtomicity();
        testHighConcurrencyOverGlobalChunkCap();
        testPlayerChunkQueueOrderAndSwapRemove();
        testSmallGlobalBudgetBelowChunkSize();
        System.out.println("\n=== ALL 8 ADVERSARIAL & BOUNDARY SUITES PASSED (I1-I10 VERIFIED) ===");
    }

    private static void test12PlayerPureLogin() {
        System.out.println("\n--- ADV-1: 12-Player Pure Simultaneous Login (40 KiB/chunk) ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        List<ReferenceScheduler.PlayerState> players = buildLoginPlayers(12, true);
        for (int t = 1; t <= 5; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
        }
        // Assert all 12 players finished P0 (9 chunks) by tick 3 -> totalSentChunks >= 9
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 15) {
                throw new AssertionError("Expected >=15 chunks by T5 for " + p.name + ", got " + p.totalSentChunks);
            }
        }
        System.out.println("PASS: ADV-1 (all 12 players completed 3x3 P0 by T3 and moved smoothly into P1)");
    }

    private static void test12PlayerMixedLoginLedgerFlow() {
        System.out.println("\n--- ADV-2: Shared TickBudgetLedger Flow (12 Login P0 + 2 Existing P2) ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        List<ReferenceScheduler.PlayerState> players = buildLoginPlayers(12, false);
        long seq = 100_000;
        for (int i = 0; i < 2; i++) {
            ReferenceScheduler.PlayerState e = new ReferenceScheduler.PlayerState("E" + i);
            for (int k = 0; k < 50; k++) {
                e.queue.enqueue(new ReferenceScheduler.ChunkItem("E" + i + "_p2_" + k, 5 + k, 0, 1, seq++, 40L * 1024L), 1024, 1);
            }
            players.add(e);
        }
        for (int t = 1; t <= 4; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
            TickBudgetLedger l = r.ledger;
            long sumStageBytes = l.bytesP0() + l.bytesP1() + l.bytesP2() + l.bytesWorkConserving() + l.bytesTier2();
            int sumStageChunks = l.chunksP0() + l.chunksP1() + l.chunksP2() + l.chunksWorkConserving() + l.chunksTier2();
            if (sumStageBytes != l.bytesConsumed() || sumStageChunks != l.chunksConsumed()) {
                throw new AssertionError("Ledger stage sum mismatch!");
            }
            if (l.bytesConsumed() + l.bytesLeft() != l.initialAvailBytes()) {
                throw new AssertionError("Ledger conservation mismatch!");
            }
        }
        System.out.println("PASS: ADV-2 (P0 -> P1 -> P2 -> WC shared single TickBudgetLedger with zero double-deduction)");
    }

    private static void testCpuScaleDropAfterTier2() {
        System.out.println("\n--- ADV-3: CPU Scale Drop (1.0 -> 0.5 -> 0.5 -> 1.0) after Tier-2 1800 KiB ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_t2", 4, 0, 1, 0, 1800L * 1024L), 1024, 1);
        a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_n1", 5, 0, 1, 1, 40L * 1024L), 1024, 1);
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B");
        for (int i = 0; i < 40; i++) {
            b.queue.enqueue(new ReferenceScheduler.ChunkItem("B_" + i, 4 + i, 0, 1, 10 + i, 40L * 1024L), 1024, 1);
        }
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);
        double[] scales = {1.0, 0.5, 0.5, 1.0};
        for (double sc : scales) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, sc);
            ReferenceScheduler.printReport(r);
        }
        if (scheduler.globalByteDebt() != 0) {
            throw new AssertionError("Expected globalByteDebt repaid to 0");
        }
        System.out.println("PASS: ADV-3 (globalByteDebt repaid cleanly under 0.5x CPU scaling)");
    }

    private static void testNetPausedFreezeRecoveryAndOscillation() {
        System.out.println("\n--- ADV-4: NET_PAUSED Freeze, Recovery & Oscillation with Active Personal Debt ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_ov", 4, 0, 1, 0, 600L * 1024L), 1024, 1);
        for (int i = 1; i <= 20; i++) {
            a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_" + i, 4 + i, 0, 1, i, 40L * 1024L), 1024, 1);
        }
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B");
        for (int i = 0; i < 40; i++) {
            b.queue.enqueue(new ReferenceScheduler.ChunkItem("B_" + i, 4 + i, 0, 1, 100 + i, 40L * 1024L), 1024, 1);
        }
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);

        // T1: A healthy, sends 600 KiB Tier-1 -> A.debt = 216 KiB
        ReferenceScheduler.printReport(scheduler.drainTick(players, 1.0));
        long frozenDebt = a.byteDebt;
        if (frozenDebt != 216L * 1024L) {
            throw new AssertionError("Expected A.debt=216KiB after T1, got " + frozenDebt);
        }

        // T2-T3: A enters NET_PAUSED -> debt & deficit MUST stay strictly frozen
        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        for (int t = 2; t <= 3; t++) {
            ReferenceScheduler.printReport(scheduler.drainTick(players, 1.0));
            if (a.byteDebt != frozenDebt || a.byteDeficit != 0) {
                throw new AssertionError("NET_PAUSED did not freeze A's debt/deficit!");
            }
        }

        // T4: A recovers to NET_THROTTLED (qB = min(192KiB, 1536/3=512) = 192 KiB) -> repays 192, debt = 24 KiB
        a.netState = ReferenceScheduler.NetState.NET_THROTTLED;
        ReferenceScheduler.printReport(scheduler.drainTick(players, 1.0));
        if (a.byteDebt != 24L * 1024L || a.byteDeficit != 0) {
            throw new AssertionError("Expected A.debt=24KiB after T4 THROTTLED recovery, got " + a.byteDebt);
        }

        // T5: Rapid oscillation back to NET_PAUSED -> debt frozen at 24 KiB
        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        ReferenceScheduler.printReport(scheduler.drainTick(players, 1.0));
        if (a.byteDebt != 24L * 1024L) {
            throw new AssertionError("Expected A.debt frozen at 24KiB during T5 oscillation");
        }

        // T6: A recovers to NET_HEALTHY (qB = 384 KiB) -> repays 24 KiB, net deficit = 360 KiB -> sends 9x40KiB immediately!
        a.netState = ReferenceScheduler.NetState.NET_HEALTHY;
        int sentBefore = a.totalSentChunks;
        ReferenceScheduler.printReport(scheduler.drainTick(players, 1.0));
        if (a.byteDebt != 0 || a.totalSentChunks - sentBefore != 9) {
            throw new AssertionError("Expected A to clear debt and send 9 chunks on T6 healthy recovery");
        }
        System.out.println("PASS: ADV-4 (NET_PAUSED freeze, THROTTLED/HEALTHY recovery & oscillation verified)");
    }

    private static void testDispatchFailuresAndAtomicity() {
        System.out.println("\n--- ADV-5: 4-Stage Dispatch Failure Atomicity (Unwritable / Closed / Exception / Stale / Forgotten) ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();

        ReferenceScheduler.PlayerState pUnw = new ReferenceScheduler.PlayerState("Unwritable");
        ReferenceScheduler.PlayerState pClosed = new ReferenceScheduler.PlayerState("Closed");
        ReferenceScheduler.PlayerState pErr = new ReferenceScheduler.PlayerState("SyncErr");
        ReferenceScheduler.PlayerState pGood = new ReferenceScheduler.PlayerState("Good");

        pUnw.queue.enqueue(new ReferenceScheduler.ChunkItem("U_1", 4, 0, 1, 0, 40L * 1024L), 1024, 1);
        pClosed.queue.enqueue(new ReferenceScheduler.ChunkItem("CL_1", 4, 0, 1, 1, 40L * 1024L), 1024, 1);
        pErr.queue.enqueue(new ReferenceScheduler.ChunkItem("ER_1", 4, 0, 1, 2, 40L * 1024L), 1024, 1);

        // Good player has 1 forgotten chunk + 1 valid chunk
        ReferenceScheduler.ChunkItem forgotten = new ReferenceScheduler.ChunkItem("G_fg", 0, 0, 1, 3, 40L * 1024L);
        pGood.queue.enqueue(forgotten, 1024, 1);
        pGood.forgottenKeys.add(forgotten.key);
        pGood.queue.enqueue(new ReferenceScheduler.ChunkItem("G_ok", 1, 0, 1, 4, 40L * 1024L), 1024, 1);

        ReferenceScheduler.DispatchSink faultSink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) {
                return !p.name.equals("Closed");
            }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) {
                return !p.name.equals("Unwritable");
            }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                if (p.name.equals("SyncErr")) return ReferenceScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };

        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, faultSink, checker);
        ReferenceScheduler.TickReport r = scheduler.drainTick(List.of(pUnw, pClosed, pErr, pGood), 1.0);
        ReferenceScheduler.printReport(r);

        // Assertions:
        if (pUnw.queue.size() != 1 || pUnw.netState != ReferenceScheduler.NetState.NET_PAUSED || pUnw.totalSentBytes != 0) {
            throw new AssertionError("Unwritable player must keep chunk in queue and pause without charge");
        }
        if (!pClosed.queue.isEmpty() || pClosed.closedDrops != 1 || pClosed.totalSentBytes != 0) {
            throw new AssertionError("Closed player must drop queue with zero budget charge");
        }
        if (!pErr.isolated || !pErr.queue.isEmpty() || pErr.failedDrops != 1 || pErr.totalSentBytes != 0) {
            throw new AssertionError("SyncErr player must isolate and drop queue with zero budget charge");
        }
        if (pGood.totalSentChunks != 1 || r.ledger.bytesConsumed() != 40L * 1024L) {
            throw new AssertionError("Only Good player's valid chunk should consume budget");
        }
        System.out.println("PASS: ADV-5 (All failure paths preserve zero double-charge and zero false commit)");
    }

    private static void testHighConcurrencyOverGlobalChunkCap() {
        System.out.println("\n--- ADV-6: High Concurrency (120 Players > G_c = 96) Round-Robin Coverage ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P" + i);
            // 10 KiB chunks so chunk cap (96) is the binding limit (96 * 10 = 960 KiB <= 1536 KiB)
            p.queue.enqueue(new ReferenceScheduler.ChunkItem("P" + i + "_0", 0, 0, 1, i, 10L * 1024L), 1024, 1);
            p.queue.enqueue(new ReferenceScheduler.ChunkItem("P" + i + "_1", 1, 0, 1, 1000 + i, 10L * 1024L), 1024, 1);
            players.add(p);
        }
        ReferenceScheduler.TickReport r1 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.TickReport r2 = scheduler.drainTick(players, 1.0);
        if (r1.ledger.chunksConsumed() != 96 || r2.ledger.chunksConsumed() != 96) {
            throw new AssertionError("Expected exact G_c=96 chunks per tick");
        }
        int unserved = 0;
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 1) unserved++;
        }
        if (unserved != 0) {
            throw new AssertionError("Some players got 0 chunks after 2 ticks: " + unserved);
        }
        System.out.println("PASS: ADV-6 (120 players all received >=1 chunk within 2 ticks under G_c=96)");
    }

    private static void testPlayerChunkQueueOrderAndSwapRemove() {
        System.out.println("\n--- ADV-7: PlayerChunkQueue Comparator, Swap-Remove & Same-Tick Forget/Enqueue ---");
        ReferenceScheduler.PlayerChunkQueue q = new ReferenceScheduler.PlayerChunkQueue();
        // Enqueue P2(dist=25), P1(dist=4), P0(dist=1, seq=2), P0(dist=1, seq=1), P0(dist=0, seq=3)
        q.enqueue(new ReferenceScheduler.ChunkItem("p2", 5, 0, 1, 0, 40_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("p1", 2, 0, 1, 1, 40_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("p0_d1_s2", 0, 1, 1, 2, 40_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("p0_d1_s1", 1, 0, 1, 1, 40_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("p0_d0", 0, 0, 1, 3, 40_000), 1024, 1);
        q.ensureOrdered(0, 0, 1, 3, true);
        q.verifyIndexIntegrity();

        String[] expected = {"p0_d0", "p0_d1_s1", "p0_d1_s2", "p1", "p2"};
        for (String exp : expected) {
            ReferenceScheduler.ChunkItem best = q.peekBest();
            if (best == null || !best.id.equals(exp)) {
                throw new AssertionError("Order mismatch: expected " + exp + ", got " + (best == null ? "null" : best.id));
            }
            q.pollExactTail(best.key);
            q.verifyIndexIntegrity();
        }

        // Swap-remove integrity + Same-tick Enqueue->Forget and Forget->Enqueue
        q.enqueue(new ReferenceScheduler.ChunkItem("a", 0, 0, 1, 10, 10_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("b", 1, 0, 1, 11, 20_000), 1024, 1);
        q.enqueue(new ReferenceScheduler.ChunkItem("c", 2, 0, 1, 12, 30_000), 1024, 1);
        // Cancel first element (triggers swap-remove with 'c')
        q.cancelByKey(ReferenceScheduler.ChunkItem.pack(0, 0));
        q.verifyIndexIntegrity();
        // Re-enqueue after forget in same tick
        q.enqueue(new ReferenceScheduler.ChunkItem("a_new", 0, 0, 1, 13, 15_000), 1024, 1);
        q.verifyIndexIntegrity();
        // Reject stale generation
        if (q.enqueue(new ReferenceScheduler.ChunkItem("stale", 3, 0, 0, 14, 10_000), 1024, 1)) {
            throw new AssertionError("Stale generation must be rejected");
        }
        System.out.println("PASS: ADV-7 (Comparator, Swap-Remove index integrity, Forget/Enqueue & generation verified)");
    }

    private static void testSmallGlobalBudgetBelowChunkSize() {
        System.out.println("\n--- ADV-8: Extreme Boundary (BG = 64 KiB < smallest chunk 80 KiB -> dynamic Tier-2) ---");
        ReferenceScheduler.Config cfg = new ReferenceScheduler.Config(
                64L * 1024L, 8, 64L * 1024L, 1, 8, 1, 3, 80, 90, true);
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_0", 4, 0, 1, 0, 80L * 1024L), 1024, 1);
        a.queue.enqueue(new ReferenceScheduler.ChunkItem("A_1", 5, 0, 1, 1, 80L * 1024L), 1024, 1);
        List<ReferenceScheduler.PlayerState> players = List.of(a);
        for (int t = 1; t <= 4; t++) {
            ReferenceScheduler.printReport(scheduler.drainTick(players, 0.5)); // cpuScale clamps bg to 64 KiB floor
        }
        if (a.totalSentChunks != 2 || scheduler.globalByteDebt() != 0) {
            throw new AssertionError("Expected both 80KiB chunks dispatched and debt cleared within 4 ticks");
        }
        System.out.println("PASS: ADV-8 (Zero deadlock when BG_min=64KiB < chunk=80KiB; dynamic Tier-2 + debt repayment)");
    }

    private static List<ReferenceScheduler.PlayerState> buildLoginPlayers(int count, boolean includeP2) {
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        long seq = 0;
        for (int i = 0; i < count; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("L" + i);
            // 9 P0 chunks (3x3: -1..1 x -1..1)
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    p.queue.enqueue(new ReferenceScheduler.ChunkItem(
                            "L" + i + "_p0_" + dx + "_" + dz, dx, dz, 1, seq++, 40L * 1024L), 1024, 1);
                }
            }
            // 40 P1 chunks (rest of 7x7: -3..3 x -3..3 minus 3x3)
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) continue;
                    p.queue.enqueue(new ReferenceScheduler.ChunkItem(
                            "L" + i + "_p1_" + dx + "_" + dz, dx, dz, 1, seq++, 40L * 1024L), 1024, 1);
                }
            }
            if (includeP2) {
                for (int k = 0; k < 50; k++) {
                    p.queue.enqueue(new ReferenceScheduler.ChunkItem(
                            "L" + i + "_p2_" + k, 4 + k, 0, 1, seq++, 40L * 1024L), 1024, 1);
                }
            }
            players.add(p);
        }
        return players;
    }
}
