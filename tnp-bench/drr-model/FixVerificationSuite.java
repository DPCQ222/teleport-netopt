package drrmodel;

import java.util.List;

/**
 * Mandatory Gate 1 & Gate 3 verification suite: FIX-01 through FIX-08 (updated for v2.2.3 single-thread ownership).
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
            sched.attemptDuplicateCommitForTest(tok, p.sessionKey);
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

        long tok1 = sched.enqueueChunk(p, "c_2_3_load1", 2, 3, 1, 40L * 1024L, 1024);
        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-03 load1 committed", List.of(tok1), r1.committedTokens);
        sched.tracker().postFutureSuccess(p.sessionKey, tok1);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        sched.onForgetChunk(p, 2, 3);
        long tok2 = sched.enqueueChunk(p, "c_2_3_load2", 2, 3, 1, 48L * 1024L, 1024);
        assertTrue("FIX-03 distinct token", tok2 != tok1);
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-03 load2 committed", List.of(tok2), r2.committedTokens);
        sched.tracker().postFutureSuccess(p.sessionKey, tok2);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-03 total committed tokens", 2L, checker.committedTokenCount());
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

        sched.tracker().postFutureSuccess(p.sessionKey, tok);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-04 state FUTURE_SUCCEEDED", AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, sched.tracker().stateOf(tok));
        assertEq("FIX-04 inFlight released to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-04 asyncSuccessCount", 1L, sched.tracker().asyncSuccessCount());
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-04 (Simulated async success event drained on main thread once; inFlight=0)");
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
        long debtBefore = p.byteDebt;
        assertEq("FIX-05 personal debt after L2", 216L * 1024L, debtBefore);
        assertEq("FIX-05 inFlight after L2", 600L * 1024L, p.inFlightChunkBytes);

        sched.tracker().postFutureFailure(p.sessionKey, tok, "Connection reset by peer");
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-05 state FUTURE_FAILED", AsyncDispatchTracker.TaskState.FUTURE_FAILED, sched.tracker().stateOf(tok));
        assertEq("FIX-05 NOT re-enqueued", 0, p.queue.size());
        assertEq("FIX-05 ledger NOT rolled back", ledgerConsumedBefore, r.ledger.bytesConsumed());
        assertEq("FIX-05 personal debt NOT rolled back or double-charged", debtBefore, p.byteDebt);
        assertEq("FIX-05 inFlight released to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-05 asyncWriteFailures incremented", 1L, p.asyncWriteFailures);
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-05 (Simulated async failure: no re-enqueue, no rollback, no double charge)");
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

        sched.tracker().postFutureSuccess(p.sessionKey, tok1);
        sched.tracker().postFutureSuccess(p.sessionKey, tok1);
        sched.tracker().postFutureFailure(p.sessionKey, tok1, "dup");
        sched.tracker().postFutureFailure(p.sessionKey, tok2, "err");
        sched.tracker().postFutureFailure(p.sessionKey, tok2, "err2");
        sched.tracker().postFutureSuccess(p.sessionKey, tok2);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);

        assertEq("FIX-06 tok1 state unchanged", AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, sched.tracker().stateOf(tok1));
        assertEq("FIX-06 tok2 state unchanged", AsyncDispatchTracker.TaskState.FUTURE_FAILED, sched.tracker().stateOf(tok2));
        assertEq("FIX-06 inFlight zero", 0L, p.inFlightChunkBytes);
        assertEq("FIX-06 lateOrDuplicateCallbackIgnoredCount", 4L, sched.tracker().lateOrDuplicateCallbackIgnoredCount());
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-06 (Duplicate/conflicting callbacks idempotently ignored)");
    }

    private static void testFix07_DisconnectVsLateFutureCallbackRace() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40L * 1024L, 1024);
        long tok2 = sched.enqueueChunk(p, "c2", 1, 0, 1, 40L * 1024L, 1024);
        sched.drainTick(List.of(p), 1.0);

        sched.tracker().postFutureSuccess(p.sessionKey, tok1);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-07 inFlight 40KiB", 40L * 1024L, p.inFlightChunkBytes);

        sched.onPlayerDisconnect(p);
        assertEq("FIX-07 inFlight cleared to 0", 0L, p.inFlightChunkBytes);
        assertEq("FIX-07 tok2 settled on disconnect",
                AsyncDispatchTracker.TaskState.SETTLED_ON_DISCONNECT, sched.tracker().stateOf(tok2));

        sched.tracker().postFutureFailure(p.sessionKey, tok2, "ClosedChannelException");
        sched.tracker().postFutureSuccess(p.sessionKey, tok2);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-07 inFlight remains 0", 0L, p.inFlightChunkBytes);
        checker.checkPlayerInvariants(p);
        checker.checkInFlightConsistency(p, sched.tracker());
        System.out.println("PASS: FIX-07 (Player disconnect racing with late callbacks stayed consistent)");
    }

    private static void testFix08_ForgetVsInFlightAndReEnqueueRace() {
        ReferenceScheduler.Config cfg = ReferenceScheduler.Config.defaultsKiB();
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(cfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("P1");

        long tok1 = sched.enqueueChunk(p, "c_0_0_old", 0, 0, 1, 40L * 1024L, 1024);
        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-08 tok1 dispatched", List.of(tok1), r1.committedTokens);

        long cancelled = sched.onForgetChunk(p, 0, 0);
        assertEq("FIX-08 no queued chunk to cancel", -1L, cancelled);
        assertEq("FIX-08 forgetWhileInFlight recorded", 1L, sched.tracker().forgetWhileInFlightCount());

        long tok2 = sched.enqueueChunk(p, "c_0_0_new", 0, 0, 1, 48L * 1024L, 1024);
        assertTrue("FIX-08 tok2 != tok1", tok2 > tok1);

        sched.tracker().postFutureFailure(p.sessionKey, tok1, "stale-write-err");
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        assertEq("FIX-08 tok2 still QUEUED", AsyncDispatchTracker.TaskState.QUEUED, sched.tracker().stateOf(tok2));
        assertEq("FIX-08 queue still holds tok2", 1, p.queue.size());
        assertEq("FIX-08 inFlight back to 0", 0L, p.inFlightChunkBytes);

        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        assertEq("FIX-08 tok2 dispatched", List.of(tok2), r2.committedTokens);
        sched.tracker().postFutureSuccess(p.sessionKey, tok2);
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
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
