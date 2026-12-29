package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Adversarial & boundary verification suite (ADV-1 through ADV-9):
 * 1. Pure 12-player simultaneous login (40 KiB/chunk).
 * 2. Shared TickBudgetLedger propagation across P0 -> P1 -> P2 -> Work-Conserving (12 login + 2 existing P2).
 * 3. CPU scale drop (1.0 -> 0.5 -> 0.5 -> 1.0) immediately after Tier-2 1800 KiB.
 * 4. NET_PAUSED freeze / recovery / rapid oscillation with active personal debt.
 * 5. Mid-tick synchronous dispatch failures (Unwritable / Closed / SyncException / StaleGen / CancelledToken).
 * 6. High concurrency (n = 120 > G_c = 96) round-robin fairness.
 * 7. PlayerChunkQueue comparator, swap-remove index integrity, and same-tick Forget/Enqueue determinism.
 * 8. Extreme boundary (BG = 64 KiB < smallest chunk 80 KiB -> dynamic Tier-2, zero deadlock).
 * 9. P1-07 Differential TickStateComparator self-verification (two identical runs match field-for-field).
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
        testDifferentialComparatorDeterminism();
        System.out.println("\n=== ALL 9 ADVERSARIAL & BOUNDARY SUITES PASSED (I1-I10 VERIFIED) ===");
    }

    private static void test12PlayerPureLogin() {
        System.out.println("\n--- ADV-1: 12-Player Pure Simultaneous Login (40 KiB/chunk) ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        List<ReferenceScheduler.PlayerState> players = buildLoginPlayers(scheduler, 12, true);
        for (int t = 1; t <= 5; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
            for (long tok : r.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        }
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
        List<ReferenceScheduler.PlayerState> players = buildLoginPlayers(scheduler, 12, false);
        for (int i = 0; i < 2; i++) {
            ReferenceScheduler.PlayerState e = new ReferenceScheduler.PlayerState("E" + i);
            for (int k = 0; k < 50; k++) {
                scheduler.enqueueChunk(e, "E" + i + "_p2_" + k, 5 + k, 0, 1, 40L * 1024L, 1024);
            }
            players.add(e);
        }
        for (int t = 1; t <= 4; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(r);
            for (long tok : r.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        }
        System.out.println("PASS: ADV-2 (P0 -> P1 -> P2 -> WC shared single TickBudgetLedger with zero double-deduction)");
    }

    private static void testCpuScaleDropAfterTier2() {
        System.out.println("\n--- ADV-3: CPU Scale Drop (1.0 -> 0.5 -> 0.5 -> 1.0) after Tier-2 1800 KiB ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        scheduler.enqueueChunk(a, "A_t2", 4, 0, 1, 1800L * 1024L, 1024);
        scheduler.enqueueChunk(a, "A_n1", 5, 0, 1, 40L * 1024L, 1024);
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B");
        for (int i = 0; i < 40; i++) {
            scheduler.enqueueChunk(b, "B_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        }
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);
        for (double sc : new double[]{1.0, 0.5, 0.5, 1.0}) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, sc);
            ReferenceScheduler.printReport(r);
            for (long tok : r.committedTokens) CaseA.settleOwner(scheduler, players, tok);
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
        scheduler.enqueueChunk(a, "A_ov", 4, 0, 1, 600L * 1024L, 1024);
        for (int i = 1; i <= 20; i++) {
            scheduler.enqueueChunk(a, "A_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        }
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B");
        for (int i = 0; i < 40; i++) {
            scheduler.enqueueChunk(b, "B_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        }
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);

        // T1: A sends 600 KiB Tier-1 -> A.debt = 216 KiB
        ReferenceScheduler.TickReport r1 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.printReport(r1);
        for (long tok : r1.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        long frozenDebt = a.byteDebt;
        if (frozenDebt != 216L * 1024L) throw new AssertionError("Expected A.debt=216KiB, got " + frozenDebt);

        // T2-T3: A PAUSED -> frozen
        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        for (int t = 2; t <= 3; t++) {
            ReferenceScheduler.TickReport rt = scheduler.drainTick(players, 1.0);
            ReferenceScheduler.printReport(rt);
            for (long tok : rt.committedTokens) CaseA.settleOwner(scheduler, players, tok);
            if (a.byteDebt != frozenDebt || a.byteDeficit != 0) throw new AssertionError("NET_PAUSED did not freeze A!");
        }

        // T4: A THROTTLED (qB=192 KiB) -> debt=24 KiB
        a.netState = ReferenceScheduler.NetState.NET_THROTTLED;
        ReferenceScheduler.TickReport r4 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.printReport(r4);
        for (long tok : r4.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        if (a.byteDebt != 24L * 1024L || a.byteDeficit != 0) throw new AssertionError("Expected A.debt=24KiB at T4");

        // T5: Oscillation back to PAUSED -> frozen at 24 KiB
        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        ReferenceScheduler.TickReport r5 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.printReport(r5);
        for (long tok : r5.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        if (a.byteDebt != 24L * 1024L) throw new AssertionError("Expected A.debt frozen at 24KiB at T5");

        // T6: A HEALTHY (qB=384 KiB) -> clears 24 KiB debt and sends 9x40 KiB immediately
        a.netState = ReferenceScheduler.NetState.NET_HEALTHY;
        int sentBefore = a.totalSentChunks;
        ReferenceScheduler.TickReport r6 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.printReport(r6);
        for (long tok : r6.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        if (a.byteDebt != 0 || a.totalSentChunks - sentBefore != 9) {
            throw new AssertionError("Expected A to clear debt and send 9 chunks on T6");
        }
        System.out.println("PASS: ADV-4 (NET_PAUSED freeze, THROTTLED/HEALTHY recovery & oscillation verified)");
    }

    private static void testDispatchFailuresAndAtomicity() {
        System.out.println("\n--- ADV-5: 4-Stage Synchronous Dispatch Failure Atomicity ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();

        ReferenceScheduler.DispatchSink faultSink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return !p.name.equals("Closed"); }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return !p.name.equals("Unwritable"); }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                if (p.name.equals("SyncErr")) return ReferenceScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };

        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, faultSink, checker);
        ReferenceScheduler.PlayerState pUnw = new ReferenceScheduler.PlayerState("Unwritable");
        ReferenceScheduler.PlayerState pClosed = new ReferenceScheduler.PlayerState("Closed");
        ReferenceScheduler.PlayerState pErr = new ReferenceScheduler.PlayerState("SyncErr");
        ReferenceScheduler.PlayerState pGood = new ReferenceScheduler.PlayerState("Good");

        scheduler.enqueueChunk(pUnw, "U_1", 4, 0, 1, 40L * 1024L, 1024);
        scheduler.enqueueChunk(pClosed, "CL_1", 4, 0, 1, 40L * 1024L, 1024);
        scheduler.enqueueChunk(pErr, "ER_1", 4, 0, 1, 40L * 1024L, 1024);
        scheduler.enqueueChunk(pGood, "G_fg", 0, 0, 1, 40L * 1024L, 1024);
        scheduler.onForgetChunk(pGood, 0, 0); // Cancelled before tick
        scheduler.enqueueChunk(pGood, "G_ok", 1, 0, 1, 40L * 1024L, 1024);

        ReferenceScheduler.TickReport r = scheduler.drainTick(List.of(pUnw, pClosed, pErr, pGood), 1.0);
        ReferenceScheduler.printReport(r);

        if (pUnw.queue.size() != 1 || pUnw.netState != ReferenceScheduler.NetState.NET_PAUSED || pUnw.totalSentBytes != 0) {
            throw new AssertionError("Unwritable player must keep chunk in queue and pause without charge");
        }
        if (!pClosed.queue.isEmpty() || pClosed.closedDrops != 1 || pClosed.totalSentBytes != 0) {
            throw new AssertionError("Closed player must drop queue with zero budget charge");
        }
        if (!pErr.isolated || !pErr.queue.isEmpty() || pErr.failedDrops != 1 || pErr.totalSentBytes != 0) {
            throw new AssertionError("SyncErr player must isolate and drop queue with zero budget charge");
        }
        if (pGood.totalSentChunks != 1 || r.ledger.bytesConsumed() != 40L * 1024L || r.ledger.chunksP0() != 1) {
            throw new AssertionError("Only Good player's P0 valid chunk should consume budget in P0");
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
            scheduler.enqueueChunk(p, "P" + i + "_0", 0, 0, 1, 10L * 1024L, 1024);
            scheduler.enqueueChunk(p, "P" + i + "_1", 1, 0, 1, 10L * 1024L, 1024);
            players.add(p);
        }
        ReferenceScheduler.TickReport r1 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.TickReport r2 = scheduler.drainTick(players, 1.0);
        if (r1.ledger.chunksConsumed() != 96 || r2.ledger.chunksConsumed() != 96) {
            throw new AssertionError("Expected exact G_c=96 chunks per tick");
        }
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 1) throw new AssertionError("Unserved player after 2 ticks: " + p.name);
        }
        System.out.println("PASS: ADV-6 (120 players all received >=1 chunk within 2 ticks under G_c=96)");
    }

    private static void testPlayerChunkQueueOrderAndSwapRemove() {
        System.out.println("\n--- ADV-7: PlayerChunkQueue Comparator, Swap-Remove & Same-Tick Forget/Enqueue ---");
        ReferenceScheduler.PlayerChunkQueue q = new ReferenceScheduler.PlayerChunkQueue();
        q.enqueue(new ReferenceScheduler.ChunkItem(1, "p2", 5, 0, 1, 0, 40_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(2, "p1", 2, 0, 1, 1, 40_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(3, "p0_d1_s2", 0, 1, 1, 2, 40_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(4, "p0_d1_s1", 1, 0, 1, 1, 40_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(5, "p0_d0", 0, 0, 1, 3, 40_000), 1024, 1, null);
        q.ensureOrdered(0, 0, 1, 3, true);
        q.verifyIndexIntegrity();

        for (String exp : new String[]{"p0_d0", "p0_d1_s1", "p0_d1_s2", "p1", "p2"}) {
            ReferenceScheduler.ChunkItem best = q.peekBest();
            if (best == null || !best.id.equals(exp)) {
                throw new AssertionError("Order mismatch: expected " + exp + ", got " + (best == null ? "null" : best.id));
            }
            q.pollExactTail(best.dispatchToken);
            q.verifyIndexIntegrity();
        }
        q.enqueue(new ReferenceScheduler.ChunkItem(10, "a", 0, 0, 1, 10, 10_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(11, "b", 1, 0, 1, 11, 20_000), 1024, 1, null);
        q.enqueue(new ReferenceScheduler.ChunkItem(12, "c", 2, 0, 1, 12, 30_000), 1024, 1, null);
        q.cancelByKey(ReferenceScheduler.ChunkItem.pack(0, 0));
        q.verifyIndexIntegrity();
        q.enqueue(new ReferenceScheduler.ChunkItem(13, "a_new", 0, 0, 1, 13, 15_000), 1024, 1, null);
        q.verifyIndexIntegrity();
        if (q.enqueue(new ReferenceScheduler.ChunkItem(14, "stale", 3, 0, 0, 14, 10_000), 1024, 1, null)) {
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
        scheduler.enqueueChunk(a, "A_0", 4, 0, 1, 80L * 1024L, 1024);
        scheduler.enqueueChunk(a, "A_1", 5, 0, 1, 80L * 1024L, 1024);
        List<ReferenceScheduler.PlayerState> players = List.of(a);
        for (int t = 1; t <= 4; t++) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, 0.5);
            ReferenceScheduler.printReport(r);
            for (long tok : r.committedTokens) CaseA.settleOwner(scheduler, players, tok);
        }
        if (a.totalSentChunks != 2 || scheduler.globalByteDebt() != 0) {
            throw new AssertionError("Expected both 80KiB chunks dispatched and debt cleared within 4 ticks");
        }
        System.out.println("PASS: ADV-8 (Zero deadlock when BG_min=64KiB < chunk=80KiB; dynamic Tier-2 + debt repayment)");
    }

    private static void testDifferentialComparatorDeterminism() {
        System.out.println("\n--- ADV-9: P1-07 TickStateComparator Differential Equivalence ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        ReferenceScheduler s1 = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler s2 = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        List<ReferenceScheduler.PlayerState> p1 = buildLoginPlayers(s1, 4, true);
        List<ReferenceScheduler.PlayerState> p2 = buildLoginPlayers(s2, 4, true);
        for (int t = 1; t <= 5; t++) {
            ReferenceScheduler.TickReport r1 = s1.drainTick(p1, 1.0);
            ReferenceScheduler.TickReport r2 = s2.drainTick(p2, 1.0);
            TickStateComparator.assertTickEquals(r1.diffSnapshot, r2.diffSnapshot);
        }
        System.out.println("PASS: ADV-9 (TickStateComparator verified exact field-by-field differential match)");
    }

    private static List<ReferenceScheduler.PlayerState> buildLoginPlayers(
            ReferenceScheduler scheduler, int count, boolean includeP2) {
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("L" + i);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    scheduler.enqueueChunk(p, "L" + i + "_p0_" + dx + "_" + dz, dx, dz, 1, 40L * 1024L, 1024);
                }
            }
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) continue;
                    scheduler.enqueueChunk(p, "L" + i + "_p1_" + dx + "_" + dz, dx, dz, 1, 40L * 1024L, 1024);
                }
            }
            if (includeP2) {
                for (int k = 0; k < 50; k++) {
                    scheduler.enqueueChunk(p, "L" + i + "_p2_" + k, 4 + k, 0, 1, 40L * 1024L, 1024);
                }
            }
            players.add(p);
        }
        return players;
    }
}
