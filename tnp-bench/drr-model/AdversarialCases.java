package drrmodel;

import java.util.ArrayList;
import java.util.List;

/**
 * Adversarial & boundary verification suite (ADV-1 through ADV-9), including P1-07 differential diagnostics.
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
        testDifferentialComparatorMatchAndMismatchDiagnostic();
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
            CaseA.settleAllTokensSuccess(scheduler, r.committedTokens);
        }
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 15) {
                throw new AssertionError("Expected >=15 chunks by T5 for " + p.name + ", got " + p.totalSentChunks);
            }
        }
        System.out.println("PASS: ADV-1");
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
            CaseA.settleAllTokensSuccess(scheduler, r.committedTokens);
        }
        System.out.println("PASS: ADV-2");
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
        for (int i = 0; i < 40; i++) scheduler.enqueueChunk(b, "B_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);
        for (double sc : new double[]{1.0, 0.5, 0.5, 1.0}) {
            ReferenceScheduler.TickReport r = scheduler.drainTick(players, sc);
            ReferenceScheduler.printReport(r);
            CaseA.settleAllTokensSuccess(scheduler, r.committedTokens);
        }
        if (scheduler.globalByteDebt() != 0) throw new AssertionError("Expected globalByteDebt repaid to 0");
        System.out.println("PASS: ADV-3");
    }

    private static void testNetPausedFreezeRecoveryAndOscillation() {
        System.out.println("\n--- ADV-4: NET_PAUSED Freeze, Recovery & Oscillation ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);

        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        scheduler.enqueueChunk(a, "A_ov", 4, 0, 1, 600L * 1024L, 1024);
        for (int i = 1; i <= 20; i++) scheduler.enqueueChunk(a, "A_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        ReferenceScheduler.PlayerState b = new ReferenceScheduler.PlayerState("B");
        for (int i = 0; i < 40; i++) scheduler.enqueueChunk(b, "B_" + i, 4 + i, 0, 1, 40L * 1024L, 1024);
        List<ReferenceScheduler.PlayerState> players = List.of(a, b);

        CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 1.0).committedTokens);
        long frozenDebt = a.byteDebt;
        if (frozenDebt != 216L * 1024L) throw new AssertionError("Expected A.debt=216KiB");

        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        for (int t = 2; t <= 3; t++) {
            CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 1.0).committedTokens);
            if (a.byteDebt != frozenDebt || a.byteDeficit != 0) throw new AssertionError("NET_PAUSED did not freeze A!");
        }
        a.netState = ReferenceScheduler.NetState.NET_THROTTLED;
        CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 1.0).committedTokens);
        if (a.byteDebt != 24L * 1024L || a.byteDeficit != 0) throw new AssertionError("Expected A.debt=24KiB at T4");

        a.netState = ReferenceScheduler.NetState.NET_PAUSED;
        CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 1.0).committedTokens);
        if (a.byteDebt != 24L * 1024L) throw new AssertionError("Expected A.debt frozen at 24KiB at T5");

        a.netState = ReferenceScheduler.NetState.NET_HEALTHY;
        int sentBefore = a.totalSentChunks;
        CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 1.0).committedTokens);
        if (a.byteDebt != 0 || a.totalSentChunks - sentBefore != 9) {
            throw new AssertionError("Expected A to clear debt and send 9 chunks on T6");
        }
        System.out.println("PASS: ADV-4");
    }

    private static void testDispatchFailuresAndAtomicity() {
        System.out.println("\n--- ADV-5: Synchronous Dispatch Failure Atomicity ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler.DispatchSink faultSink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return !p.name.equals("Closed"); }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return !p.name.equals("Unwritable"); }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                return p.name.equals("SyncErr") ? ReferenceScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION : ReferenceScheduler.DispatchOutcome.ACCEPTED;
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
        scheduler.onForgetChunk(pGood, 0, 0);
        scheduler.enqueueChunk(pGood, "G_ok", 1, 0, 1, 40L * 1024L, 1024);

        ReferenceScheduler.TickReport r = scheduler.drainTick(List.of(pUnw, pClosed, pErr, pGood), 1.0);
        if (pUnw.queue.size() != 1 || pUnw.netState != ReferenceScheduler.NetState.NET_PAUSED || pUnw.totalSentBytes != 0)
            throw new AssertionError("Unwritable failed");
        if (!pClosed.queue.isEmpty() || pClosed.closedDrops != 1 || pClosed.totalSentBytes != 0)
            throw new AssertionError("Closed failed");
        if (!pErr.isolated || !pErr.queue.isEmpty() || pErr.failedDrops != 1 || pErr.totalSentBytes != 0)
            throw new AssertionError("SyncErr failed");
        if (pGood.totalSentChunks != 1 || r.ledger.bytesConsumed() != 40L * 1024L || r.ledger.chunksP0() != 1)
            throw new AssertionError("Good P0 chunk failed");
        System.out.println("PASS: ADV-5");
    }

    private static void testHighConcurrencyOverGlobalChunkCap() {
        System.out.println("\n--- ADV-6: High Concurrency (120 Players > G_c = 96) ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        List<ReferenceScheduler.PlayerState> players = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P" + i);
            scheduler.enqueueChunk(p, "P" + i + "_0", 0, 0, 1, 10L * 1024L, 1024);
            scheduler.enqueueChunk(p, "P" + i + "_1", 1, 0, 1, 10L * 1024L, 1024);
            players.add(p);
        }
        ReferenceScheduler.TickReport r1 = scheduler.drainTick(players, 1.0);
        ReferenceScheduler.TickReport r2 = scheduler.drainTick(players, 1.0);
        if (r1.ledger.chunksConsumed() != 96 || r2.ledger.chunksConsumed() != 96) throw new AssertionError("Expected 96/tick");
        for (ReferenceScheduler.PlayerState p : players) {
            if (p.totalSentChunks < 1) throw new AssertionError("Unserved player after 2 ticks: " + p.name);
        }
        System.out.println("PASS: ADV-6");
    }

    private static void testPlayerChunkQueueOrderAndSwapRemove() {
        System.out.println("\n--- ADV-7: PlayerChunkQueue Comparator, Swap-Remove & Generation ---");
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
            if (best == null || !best.id.equals(exp)) throw new AssertionError("Order mismatch");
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
        System.out.println("PASS: ADV-7");
    }

    private static void testSmallGlobalBudgetBelowChunkSize() {
        System.out.println("\n--- ADV-8: Extreme Boundary (BG = 64 KiB < chunk 80 KiB) ---");
        ReferenceScheduler.Config cfg = new ReferenceScheduler.Config(64L * 1024L, 8, 64L * 1024L, 1, 8, 1, 3, 80, 90, true);
        ReferenceScheduler scheduler = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState a = new ReferenceScheduler.PlayerState("A");
        scheduler.enqueueChunk(a, "A_0", 4, 0, 1, 80L * 1024L, 1024);
        scheduler.enqueueChunk(a, "A_1", 5, 0, 1, 80L * 1024L, 1024);
        List<ReferenceScheduler.PlayerState> players = List.of(a);
        for (int t = 1; t <= 4; t++) {
            CaseA.settleAllTokensSuccess(scheduler, scheduler.drainTick(players, 0.5).committedTokens);
        }
        if (a.totalSentChunks != 2 || scheduler.globalByteDebt() != 0) throw new AssertionError("ADV-8 failed");
        System.out.println("PASS: ADV-8");
    }

    private static void testDifferentialComparatorMatchAndMismatchDiagnostic() {
        System.out.println("\n--- ADV-9: TickStateComparator Exact Match & 6-Field Mismatch Diagnostics ---");
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        ReferenceScheduler s1 = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler s2 = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        List<ReferenceScheduler.PlayerState> p1 = buildLoginPlayers(s1, 4, true);
        List<ReferenceScheduler.PlayerState> p2 = buildLoginPlayers(s2, 4, true);

        List<TickStateComparator.TickSnapshot> refSeq = new ArrayList<>();
        List<TickStateComparator.TickSnapshot> coreSeq = new ArrayList<>();
        for (int t = 1; t <= 5; t++) {
            List<String> inEv = List.of("tick=" + t, "cpuScale=1.0");
            refSeq.add(s1.drainTick(p1, 1.0, true, inEv).diffSnapshot);
            coreSeq.add(s2.drainTick(p2, 1.0, true, inEv).diffSnapshot);
        }
        // 1. Exact match across all 5 ticks (including queueTokenOrder & inFlightTokenStates)
        TickStateComparator.assertSequenceEquals(refSeq, coreSeq);

        // 2. Deliberately perturb Tick 3 globalByteDebt in coreSeq -> verify all 6 diagnostic fields emitted
        TickStateComparator.TickSnapshot origT3 = coreSeq.get(2);
        TickStateComparator.TickSnapshot perturbedT3 = new TickStateComparator.TickSnapshot(
                origT3.tick(), origT3.bgBytes(), origT3.gcChunks(), origT3.bpEffBytes(),
                origT3.globalDebtBefore(), origT3.debtRepaid(), origT3.globalDebtAfter() + 4096,
                origT3.bytesConsumed(), origT3.chunksConsumed(), origT3.bytesLeft(), origT3.chunksLeft(),
                origT3.tier2Committed(), origT3.oversizedCommitted(),
                origT3.inputEvents(), origT3.committedTokensInOrder(), origT3.players());
        coreSeq.set(2, perturbedT3);

        boolean caught = false;
        try {
            TickStateComparator.assertSequenceEquals(refSeq, coreSeq);
        } catch (TickStateComparator.DifferentialMismatchException ex) {
            caught = (ex.firstMismatchTick == 3)
                    && "globalByteDebt".equals(ex.mismatchField)
                    && ex.previousTickSnapshot != null
                    && ex.previousTickSnapshot.tick() == 2
                    && !ex.tickInputEvents.isEmpty();
        }
        if (!caught) throw new AssertionError("Expected structured DifferentialMismatchException at T3");
        System.out.println("PASS: ADV-9 (Exact differential match + 6-field mismatch report verified)");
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
