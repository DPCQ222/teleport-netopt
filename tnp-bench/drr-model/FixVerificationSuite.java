package drrmodel;

import java.util.List;

/**
 * Mandatory Gate 1 & Gate 3 verification suite: FIX-01 through FIX-08.
 *
 * - FIX-01: Same coordinate Forget -> Re-enqueue -> Dispatch succeeds with new dispatchToken.
 * - FIX-02: Duplicate commit of the same dispatchToken is strictly rejected (I7).
 * - FIX-03: New dispatchToken using the same (cx, cz) coordinate commits normally (chunk reload).
 * - FIX-04: ChannelFuture async success completes task state once and releases inFlightChunkBytes cleanly.
 * - FIX-05: ChannelFuture async failure does NOT re-enqueue, does NOT roll back ledger/deficit/debt,
 *           does NOT double-charge, and releases inFlightChunkBytes once.
 * - FIX-06: Duplicate ChannelFuture callbacks (double success, success-then-failure, double failure) are idempotent.
 * - FIX-07: Player disconnect racing with late async ChannelFuture callback keeps ledger/queue/inFlight consistent.
 * - FIX-08: Forget racing with in-flight token + re-enqueue of same coordinate + late old-token callback
 *           never deletes or corrupts the new task.
 */
public final class FixVerificationSuite {

    public static void main(String[] args) {
        testFix01_ForgetThenReEnqueueDispatchesNewToken();
        testFix02_DuplicateTokenCommitRejected();
        testFix03_NewTokenSameCoordinateCommitsNormally();
        testFix04_ChannelFutureAsyncSuccessCompletesOnce();
        testFix05_ChannelFutureAsyncFailureNoRollbackNoDoubleCharge();
        testFix06_DuplicateChannelFutureCallbacksIdempotent();
        testFix07_DisconnectVsLateFutureCallbackRace();
        testFix08_ForgetVsInFlightAndReEnqueueRace();
        System.out.println("\n=== ALL 8 MANDATORY FIX TESTS (FIX-01 .. FIX-08) PASSED ===");
    }

    private static void testFix01_ForgetThenReEnqueueDispatchesNewToken() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok1 = sched.enqueueChunk(p, "chunk_0_0_v1", 0, 0, 1, 40L * 1024L, 1024);
        long cancelled = sched.onForgetChunk(p, 0, 0);
        assertEq("FIX-01 cancelled token", tok1, cancelled);
        assertEq("FIX-01 state after forget", AsyncDispatchTracker.TaskState.CANCELLED_FORGET, sched.tracker().stateOf(tok1));
        assertEq("FIX-01 queue empty after forget", 0, p.queue.size());

        // Re-enter view at the exact same coordinate (0, 0)
        long tok2 = sched.enqueueChunk(p, "chunk_0_0_v2", 0, 0, 1, 40L * 1024L, 1024);
        assertTrue("FIX-01 new token must differ from old token", tok2 > tok1);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-01 committed tokens", List.of(tok2), r.committedTokens);
        assertEq("FIX-01 tok2 state", AsyncDispatchTracker.TaskState.IN_FLIGHT, sched.tracker().stateOf(tok2));
        assertEq("FIX-01 tok1 remains CANCELLED_FORGET", AsyncDispatchTracker.TaskState.CANCELLED_FORGET, sched.tracker().stateOf(tok1));
        System.out.println("PASS: FIX-01 (Forget -> Re-enqueue -> Dispatch succeeds with fresh token=" + tok2 + ")");
    }

    private static void testFix02_DuplicateTokenCommitRejected() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok = sched.enqueueChunk(p, "chunk_1_1", 1, 1, 1, 40L * 1024L, 1024);
        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-02 initial commit", List.of(tok), r.committedTokens);

        boolean rejected = false;
        try {
            sched.attemptDuplicateCommitForTest(tok);
        } catch (IllegalStateException ex) {
            rejected = true;
        }
        assertTrue("FIX-02 duplicate commit of same token MUST be rejected", rejected);
        System.out.println("PASS: FIX-02 (Duplicate commit of dispatchToken=" + tok + " rejected by I7/I10b)");
    }

    private static void testFix03_NewTokenSameCoordinateCommitsNormally() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        // Load #1 at (2, 3)
        long tok1 = sched.enqueueChunk(p, "c_2_3_load1", 2, 3, 1, 40L * 1024L, 1024);
        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-03 load1 committed", List.of(tok1), r1.committedTokens);
        assertTrue("FIX-03 load1 async success", sched.tracker().onFutureSuccess(p, tok1));

        // Unload & Reload #2 at exact same coordinate (2, 3)
        sched.onForgetChunk(p, 2, 3);
        long tok2 = sched.enqueueChunk(p, "c_2_3_load2", 2, 3, 1, 48L * 1024L, 1024);
        assertTrue("FIX-03 distinct token", tok2 != tok1);
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-03 load2 committed", List.of(tok2), r2.committedTokens);
        assertTrue("FIX-03 load2 async success", sched.tracker().onFutureSuccess(p, tok2));
        assertEq("FIX-03 total committed tokens", 2, checker.committedTokenCount());
        assertEq("FIX-03 inFlight zero", 0L, p.inFlightChunkBytes);
        System.out.println("PASS: FIX-03 (Reload at same coordinate (2,3) committed with new token=" + tok2 + ")");
    }

    private static void testFix04_ChannelFutureAsyncSuccessCompletesOnce() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok = sched.enqueueChunk(p, "c_0_0", 0, 0, 1, 64L * 1024L, 1024);
        sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-04 inFlight after L2 commit", 64L * 1024L, p.inFlightChunkBytes);
        assertEq("FIX-04 state IN_FLIGHT", AsyncDispatchTracker.TaskState.IN_FLIGHT, sched.tracker().stateOf(tok));

        boolean first = sched.tracker().onFutureSuccess(p, tok);
        assertTrue("FIX-04 first success transitions state", first);
        assertEq("FIX-04 state FUTURE_SUCCEEDED", AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, sched.tracker().stateOf(tok));
        assertEq("FIX-04 inFlight released to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-04 asyncSuccessCount", 1L, sched.tracker().asyncSuccessCount());
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-04 (ChannelFuture async success completed once; inFlight=0)");
    }

    private static void testFix05_ChannelFutureAsyncFailureNoRollbackNoDoubleCharge() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok = sched.enqueueChunk(p, "c_fail_async", 4, 0, 1, 600L * 1024L, 1024);
        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-05 L2 committed", List.of(tok), r.committedTokens);
        long ledgerConsumedBefore = r.ledger.bytesConsumed();
        long debtBefore = p.byteDebt; // 600 - 384 = 216 KiB
        assertEq("FIX-05 personal debt after L2", 216L * 1024L, debtBefore);
        assertEq("FIX-05 inFlight after L2", 600L * 1024L, p.inFlightChunkBytes);

        // L3 async failure fires on EventLoop
        boolean handled = sched.tracker().onFutureFailure(p, tok, "Connection reset by peer");
        assertTrue("FIX-05 async failure handled", handled);
        assertEq("FIX-05 state FUTURE_FAILED", AsyncDispatchTracker.TaskState.FUTURE_FAILED, sched.tracker().stateOf(tok));
        assertEq("FIX-05 NOT re-enqueued", 0, p.queue.size());
        assertEq("FIX-05 ledger NOT rolled back", ledgerConsumedBefore, r.ledger.bytesConsumed());
        assertEq("FIX-05 personal debt NOT rolled back or double-charged", debtBefore, p.byteDebt);
        assertEq("FIX-05 inFlight released to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-05 asyncWriteFailures incremented", 1L, p.asyncWriteFailures);
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-05 (ChannelFuture async failure: no re-enqueue, no rollback, no double charge)");
    }

    private static void testFix06_DuplicateChannelFutureCallbacksIdempotent() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40L * 1024L, 1024);
        long tok2 = sched.enqueueChunk(p, "c2", 1, 0, 1, 40L * 1024L, 1024);
        sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-06 inFlight initial", 80L * 1024L, p.inFlightChunkBytes);

        // tok1: success -> duplicate success -> spurious failure
        assertTrue("FIX-06 tok1 1st success", sched.tracker().onFutureSuccess(p, tok1));
        assertTrue("FIX-06 tok1 2nd success ignored", !sched.tracker().onFutureSuccess(p, tok1));
        assertTrue("FIX-06 tok1 late failure ignored", !sched.tracker().onFutureFailure(p, tok1, "dup"));
        assertEq("FIX-06 tok1 state unchanged", AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, sched.tracker().stateOf(tok1));
        assertEq("FIX-06 inFlight after tok1", 40L * 1024L, p.inFlightChunkBytes);

        // tok2: failure -> duplicate failure -> spurious success
        assertTrue("FIX-06 tok2 1st failure", sched.tracker().onFutureFailure(p, tok2, "err"));
        assertTrue("FIX-06 tok2 2nd failure ignored", !sched.tracker().onFutureFailure(p, tok2, "err2"));
        assertTrue("FIX-06 tok2 late success ignored", !sched.tracker().onFutureSuccess(p, tok2));
        assertEq("FIX-06 tok2 state unchanged", AsyncDispatchTracker.TaskState.FUTURE_FAILED, sched.tracker().stateOf(tok2));
        assertEq("FIX-06 inFlight zero", 0L, p.inFlightChunkBytes);
        assertEq("FIX-06 duplicateCallbackIgnoredCount", 4L, sched.tracker().duplicateCallbackIgnoredCount());
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-06 (Duplicate/conflicting ChannelFuture callbacks idempotently ignored)");
    }

    private static void testFix07_DisconnectVsLateFutureCallbackRace() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40L * 1024L, 1024);
        long tok2 = sched.enqueueChunk(p, "c2", 1, 0, 1, 40L * 1024L, 1024);
        sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-07 inFlight before disconnect", 80L * 1024L, p.inFlightChunkBytes);

        // Case A: tok1 callback arrives BEFORE disconnect; tok2 callback arrives AFTER disconnect
        assertTrue("FIX-07 tok1 pre-disconnect success", sched.tracker().onFutureSuccess(p, tok1));
        assertEq("FIX-07 inFlight 40KiB", 40L * 1024L, p.inFlightChunkBytes);

        // Player disconnects while tok2 is still IN_FLIGHT
        sched.onPlayerDisconnect(p);
        assertEq("FIX-07 inFlight cleared to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-07 tok2 settled on disconnect",
                AsyncDispatchTracker.TaskState.SETTLED_ON_DISCONNECT, sched.tracker().stateOf(tok2));

        // Late Netty EventLoop callbacks arrive for tok2 after disconnect
        assertTrue("FIX-07 late failure ignored", !sched.tracker().onFutureFailure(p, tok2, "ClosedChannelException"));
        assertTrue("FIX-07 late success ignored", !sched.tracker().onFutureSuccess(p, tok2));
        assertEq("FIX-07 inFlight remains 0 (no underflow)", 0L, p.inFlightChunkBytes);
        checker.checkPlayerInvariants(p);
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-07 (Player disconnect racing with late ChannelFuture callbacks stayed consistent)");
    }

    private static void testFix08_ForgetVsInFlightAndReEnqueueRace() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        // 1. Enqueue & L2-dispatch tok1 at (0, 0) -> tok1 is now IN_FLIGHT
        long tok1 = sched.enqueueChunk(p, "c_0_0_old", 0, 0, 1, 40L * 1024L, 1024);
        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-08 tok1 dispatched", List.of(tok1), r1.committedTokens);
        assertEq("FIX-08 tok1 IN_FLIGHT", AsyncDispatchTracker.TaskState.IN_FLIGHT, sched.tracker().stateOf(tok1));

        // 2. While tok1 is still IN_FLIGHT, Forget(0, 0) arrives -> must NOT delete tok1 or poison (0,0)
        long cancelled = sched.onForgetChunk(p, 0, 0);
        assertEq("FIX-08 no queued chunk to cancel", -1L, cancelled);
        assertEq("FIX-08 forgetWhileInFlight recorded", 1L, sched.tracker().forgetWhileInFlightCount());
        assertEq("FIX-08 tok1 still IN_FLIGHT", AsyncDispatchTracker.TaskState.IN_FLIGHT, sched.tracker().stateOf(tok1));

        // 3. Player re-enters (0, 0) -> new tok2 enqueued while tok1 is STILL IN_FLIGHT
        long tok2 = sched.enqueueChunk(p, "c_0_0_new", 0, 0, 1, 48L * 1024L, 1024);
        assertTrue("FIX-08 tok2 != tok1", tok2 > tok1);

        // 4. Late tok1 failure callback arrives -> MUST NOT cancel/remove queued tok2!
        assertTrue("FIX-08 tok1 late failure", sched.tracker().onFutureFailure(p, tok1, "stale-write-err"));
        assertEq("FIX-08 tok2 still QUEUED", AsyncDispatchTracker.TaskState.QUEUED, sched.tracker().stateOf(tok2));
        assertEq("FIX-08 queue still holds tok2", 1, p.queue.size());
        assertEq("FIX-08 inFlight back to 0", 0L, p.inFlightChunkBytes);

        // 5. Next tick dispatches tok2 normally and completes cleanly
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-08 tok2 dispatched", List.of(tok2), r2.committedTokens);
        assertTrue("FIX-08 tok2 async success", sched.tracker().onFutureSuccess(p, tok2));
        assertEq("FIX-08 inFlight 0", 0L, p.inFlightChunkBytes);
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-08 (Forget vs in-flight + re-enqueue + late callback never harmed new task)");
    }

    private static void assertTrue(String msg, boolean cond) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void assertEq(String msg, Object exp, Object act) {
        if (!java.util.Objects.equals(exp, act)) {
            throw new AssertionError(msg + ": expected=" + exp + ", actual=" + act);
        }
    }
}
