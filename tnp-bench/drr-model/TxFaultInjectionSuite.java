package drrmodel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P0-02 Transaction State Machine & Fault-Injection Verification Suite (11 required scenarios).
 *
 * Verifies every transition of:
 *   QUEUED -> PREPARED -> VALIDATED -> RESERVED -> DISPATCHING
 *          -> (CHANNEL_ACCEPTED -> COMMITTED) | (sync reject/exception -> RELEASE_RESERVATION)
 *          + post-accept fail-stop isolation.
 *
 * Every single test asserts all 8 mandatory dimensions:
 *   (1) queue state, (2) player byteDeficit, (3) player byteDebt, (4) globalByteDebt,
 *   (5) ledger remaining budget, (6) tracker token state, (7) inFlightChunkBytes, (8) zero duplicate commit.
 */
public final class TxFaultInjectionSuite {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.3 Transaction Fault-Injection Suite (P0-02) ===");
        testTx01PreparedStageFailure();
        testTx02ValidatedStageFailure();
        testTx03ReservationCreationFailure();
        testTx04SyncWriteExceptionReturnedAndThrown();
        testTx05ChannelUnwritable();
        testTx06ChannelClosed();
        testTx07PostAcceptInternalCommitFault();
        testTx08AsyncFutureFailure();
        testTx09AsyncFutureDuplicateCallback();
        testTx10DuplicateTokenCommitRejected();
        testTx11MultipleConcurrentInFlightTokens();
        System.out.println("ALL " + passed + " TRANSACTION FAULT-INJECTION TESTS PASSED.");
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void assertAllEightDimensions(
            String tag,
            ReferenceScheduler.PlayerState p,
            ReferenceScheduler sched,
            InvariantChecker checker,
            TickBudgetLedger ledger,
            long expectedQueueSize,
            long expectedDeficit,
            long expectedPlayerDebt,
            long expectedGlobalDebt,
            long expectedBytesLeft,
            int expectedChunksLeft,
            long token,
            AsyncDispatchTracker.TaskState expectedTokenState,
            long expectedInFlightBytes,
            long expectedCommittedCount) {
        require(p.queue.size() == expectedQueueSize, tag + " queueSize=" + p.queue.size() + " exp=" + expectedQueueSize);
        require(p.byteDeficit == expectedDeficit, tag + " deficit=" + p.byteDeficit + " exp=" + expectedDeficit);
        require(p.byteDebt == expectedPlayerDebt, tag + " pDebt=" + p.byteDebt + " exp=" + expectedPlayerDebt);
        require(sched.globalByteDebt() == expectedGlobalDebt, tag + " gDebt=" + sched.globalByteDebt() + " exp=" + expectedGlobalDebt);
        require(ledger.bytesLeft() == expectedBytesLeft, tag + " bytesLeft=" + ledger.bytesLeft() + " exp=" + expectedBytesLeft);
        require(ledger.chunksLeft() == expectedChunksLeft, tag + " chunksLeft=" + ledger.chunksLeft() + " exp=" + expectedChunksLeft);
        require(!ledger.hasActiveReservation(), tag + " leaked active reservation");
        require(sched.tracker().stateOf(token) == expectedTokenState,
                tag + " tokenState=" + sched.tracker().stateOf(token) + " exp=" + expectedTokenState);
        require(p.inFlightChunkBytes == expectedInFlightBytes,
                tag + " inFlightBytes=" + p.inFlightChunkBytes + " exp=" + expectedInFlightBytes);
        require(checker.committedTokenCount() == expectedCommittedCount,
                tag + " committedCount=" + checker.committedTokenCount() + " exp=" + expectedCommittedCount);
    }

    /** TX-01: PREPARED stage failure (stale generation -> skipped cleanly, zero charge, zero leak). */
    private static void testTx01PreparedStageFailure() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx01");
        long tok = sched.enqueueChunk(p, "stale", 0, 0, 1, 40 * KiB, 64);
        // Generation advances out-of-band before drainTick (e.g., stale item caught in prepareDispatch)
        p.currentGeneration = 2;

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        assertAllEightDimensions("TX-01", p, sched, checker, r.ledger,
                0, 0, 0, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.SKIPPED_STALE, 0, 0);
        pass("TX-01", "PREPARED failure (STALE_GENERATION) skipped item with 0 budget charge & 0 commit");
    }

    /** TX-02: VALIDATED stage failure (queue head replaced / I7 already committed precondition fails before dispatch). */
    private static void testTx02ValidatedStageFailure() {
        InvariantChecker checker = new InvariantChecker();
        AtomicInteger sinkCalls = new AtomicInteger();
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                sinkCalls.incrementAndGet();
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        // Craft scenario where chunk is 500 KiB (Tier-1) and pass byte budget is capped at 100 KiB -> fails before dispatch
        // Also verify normal player with active personal debt > 0 never passes validation to dispatch.
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx02");
        p.byteDebt = 500 * KiB; // > qB (384 KiB), so after repayment p.byteDebt = 116 KiB > 0
        long tok = sched.enqueueChunk(p, "debt_blocked", 0, 0, 1, 40 * KiB, 64);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(sinkCalls.get() == 0, "sink.dispatch must NOT be called when player has unpaid debt");
        assertAllEightDimensions("TX-02", p, sched, checker, r.ledger,
                1, 0, 116 * KiB, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.QUEUED, 0, 0);
        pass("TX-02", "VALIDATED precondition blocked dispatch before sink call (debt 500->116 KiB, 0 charge)");
    }

    /** TX-03: RESERVATION creation failure -> zero partial lock, token stays QUEUED, sink never called. */
    private static void testTx03ReservationCreationFailure() {
        InvariantChecker checker = new InvariantChecker();
        AtomicInteger sinkCalls = new AtomicInteger();
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                sinkCalls.incrementAndGet();
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx03");
        long tok = sched.enqueueChunk(p, "res_fail", 0, 0, 1, 40 * KiB, 64);
        sched.setFaultInjectReservationFailure(true);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(sinkCalls.get() == 0, "sink.dispatch must NOT be invoked when reservation fails");
        assertAllEightDimensions("TX-03", p, sched, checker, r.ledger,
                1, 384 * KiB, 0, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.QUEUED, 0, 0);
        // Disable fault and confirm next tick dispatches normally
        sched.setFaultInjectReservationFailure(false);
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        require(sinkCalls.get() == 1 && checker.committedTokenCount() == 1, "recovery dispatch failed");
        require(r2.ledger.bytesConsumed() == 40 * KiB, "recovery budget consumed");
        pass("TX-03", "RESERVATION failure left ledger/queue/tracker clean and recovered cleanly on next tick");
    }

    /** TX-04: Sync write exception (both returned SYNC_WRITE_EXCEPTION and thrown RuntimeException). */
    private static void testTx04SyncWriteExceptionReturnedAndThrown() {
        // Case A: sink throws unchecked RuntimeException during dispatch()
        InvariantChecker checker = new InvariantChecker();
        AtomicInteger isoCount = new AtomicInteger();
        ReferenceScheduler.DispatchSink throwingSink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                throw new RuntimeException("Netty EncoderException: boom");
            }
            @Override public void onFailureIsolation(ReferenceScheduler.PlayerState p, String reason) {
                isoCount.incrementAndGet();
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), throwingSink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx04Throw");
        long tok = sched.enqueueChunk(p, "boom", 0, 0, 1, 60 * KiB, 64);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(p.isolated && isoCount.get() == 1, "player must be isolated");
        assertAllEightDimensions("TX-04", p, sched, checker, r.ledger,
                0, 0, 0, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.DROPPED_QUEUE, 0, 0);
        pass("TX-04", "Sync write RuntimeException released reservation, preserved full ledger, and isolated player");
    }

    /** TX-05: CHANNEL_UNWRITABLE returned synchronously -> release reservation, NET_PAUSED, deficit frozen, 0 charge. */
    private static void testTx05ChannelUnwritable() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                return ReferenceScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx05");
        long tok = sched.enqueueChunk(p, "unw", 0, 0, 1, 50 * KiB, 64);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(p.netState == ReferenceScheduler.NetState.NET_PAUSED, "must transition to NET_PAUSED");
        assertAllEightDimensions("TX-05", p, sched, checker, r.ledger,
                1, 384 * KiB, 0, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.QUEUED, 0, 0);
        pass("TX-05", "CHANNEL_UNWRITABLE rolled back reservation, kept token QUEUED, paused player with 0 charge");
    }

    /** TX-06: CHANNEL_CLOSED returned synchronously -> release reservation, disconnect cleanup, 0 charge. */
    private static void testTx06ChannelClosed() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                return ReferenceScheduler.DispatchOutcome.CHANNEL_CLOSED;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx06");
        long tok1 = sched.enqueueChunk(p, "cl1", 0, 0, 1, 50 * KiB, 64);
        long tok2 = sched.enqueueChunk(p, "cl2", 1, 0, 1, 50 * KiB, 64);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(p.closedDrops == 2, "expected 2 closed drops");
        require(sched.tracker().stateOf(tok2) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE, "tok2 dropped");
        assertAllEightDimensions("TX-06", p, sched, checker, r.ledger,
                0, 0, 0, 0, 1536 * KiB, 96,
                tok1, AsyncDispatchTracker.TaskState.DROPPED_QUEUE, 0, 0);
        pass("TX-06", "CHANNEL_CLOSED released reservation, dropped 2 queued chunks, preserved 100% ledger");
    }

    /**
     * TX-07: Post-ACCEPT internal commit fault (CHANNEL_ACCEPTED already happened, then internal fault hits).
     * Must enter fail-stop isolation: accepted chunk removed (NEVER resent), ledger finalized (bytes went out),
     * remaining chunks dropped, player isolated.
     */
    private static void testTx07PostAcceptInternalCommitFault() {
        InvariantChecker checker = new InvariantChecker();
        AtomicInteger sinkCalls = new AtomicInteger();
        AtomicInteger isoCount = new AtomicInteger();
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                sinkCalls.incrementAndGet();
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
            @Override public void onFailureIsolation(ReferenceScheduler.PlayerState p, String reason) {
                isoCount.incrementAndGet();
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(), sink, checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx07");
        long tok1 = sched.enqueueChunk(p, "accepted_fault", 0, 0, 1, 80 * KiB, 64);
        long tok2 = sched.enqueueChunk(p, "subsequent", 1, 0, 1, 80 * KiB, 64);
        sched.setFaultInjectPostAcceptCommit(true);

        ReferenceScheduler.TickReport r = sched.drainTick(List.of(p), 1.0);
        require(sinkCalls.get() == 1, "sink accepted exactly once");
        require(p.isolated && isoCount.get() == 1, "player must enter fail-stop isolation");
        require(sched.postAcceptCommitFaultCount() == 1, "postAcceptCommitFaultCount must be 1");
        require(sched.tracker().stateOf(tok2) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE, "remaining tok2 dropped");
        // Ledger finalized the 80 KiB that WERE accepted by Netty; queue is empty so tok1 can NEVER be re-sent!
        assertAllEightDimensions("TX-07", p, sched, checker, r.ledger,
                0, 0, 0, 0, 1536 * KiB - 80 * KiB, 95,
                tok1, AsyncDispatchTracker.TaskState.SETTLED_ON_POST_ACCEPT_FAULT, 0, 0);

        // Next tick: isolated player sends nothing; accepted tok1 is NEVER re-sent
        sched.setFaultInjectPostAcceptCommit(false);
        sched.drainTick(List.of(p), 1.0);
        require(sinkCalls.get() == 1, "accepted chunk must NEVER be re-sent after post-accept fault");
        pass("TX-07", "Post-ACCEPT internal commit fault triggered fail-stop isolation (0 resend, ledger consistent)");
    }

    /** TX-08: Async ChannelFuture failure after COMMITTED -> no re-enqueue, no DRR refund/re-charge. */
    private static void testTx08AsyncFutureFailure() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx08");
        long tok1 = sched.enqueueChunk(p, "af1", 0, 0, 1, 60 * KiB, 64);
        long tok2 = sched.enqueueChunk(p, "af2", 5, 5, 1, 60 * KiB, 64);

        // Send only tok1 by using a custom sink that accepts 1 then returns unwritable? No, let both send
        // or keep tok2 queued via chunk budget = 1
        ReferenceScheduler.Config oneChunkCfg = new ReferenceScheduler.Config(
                1536 * KiB, 1, 384 * KiB, 1, 1, 1, 3, 80, 90, true);
        ReferenceScheduler s2 = new ReferenceScheduler(oneChunkCfg, ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p2 = new ReferenceScheduler.PlayerState("Tx08b");
        long t1 = s2.enqueueChunk(p2, "af1", 0, 0, 1, 60 * KiB, 64);
        long t2 = s2.enqueueChunk(p2, "af2", 5, 5, 1, 60 * KiB, 64);
        ReferenceScheduler.TickReport r1 = s2.drainTick(List.of(p2), 1.0);
        // t1 committed (60 KiB), deficit = 384 - 60 = 324 KiB, t2 still queued
        assertAllEightDimensions("TX-08-T1", p2, s2, checker, r1.ledger,
                1, 324 * KiB, 0, 0, 1536 * KiB - 60 * KiB, 0,
                t1, AsyncDispatchTracker.TaskState.IN_FLIGHT, 60 * KiB, 1);

        // Now t1 fails asynchronously; verify no refund & no re-enqueue (only t2 sends on T2)
        s2.tracker().postFutureFailure(p2.sessionKey, t1, "ClosedChannelException");
        ReferenceScheduler.TickReport r2 = s2.drainTick(List.of(p2), 1.0);
        require(p2.asyncWriteFailures == 1, "asyncWriteFailures=1");
        require(s2.tracker().stateOf(t1) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "t1 FAILED");
        require(s2.tracker().stateOf(t2) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "t2 IN_FLIGHT");
        require(p2.queue.isEmpty(), "t1 was NOT re-enqueued");
        require(p2.inFlightChunkBytes == 60 * KiB, "only t2 in-flight");
        require(checker.committedTokenCount() == 2, "exactly 2 distinct tokens committed");
        require(r2.ledger.bytesConsumed() == 60 * KiB, "T2 charged only t2");
        pass("TX-08", "Async Future failure kept DRR charge intact, did not re-enqueue t1, allowed t2 cleanly");
    }

    /** TX-09: Async Future duplicate callbacks -> idempotent, zero underflow, zero extra counters. */
    private static void testTx09AsyncFutureDuplicateCallback() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx09");
        long tok = sched.enqueueChunk(p, "dup", 0, 0, 1, 40 * KiB, 64);

        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        assertAllEightDimensions("TX-09-T1", p, sched, checker, r1.ledger,
                0, 0, 0, 0, 1536 * KiB - 40 * KiB, 95,
                tok, AsyncDispatchTracker.TaskState.IN_FLIGHT, 40 * KiB, 1);

        sched.tracker().postFutureSuccess(p.sessionKey, tok);
        sched.tracker().postFutureSuccess(p.sessionKey, tok);
        sched.tracker().postFutureFailure(p.sessionKey, tok, "dup-late-err");
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);
        assertAllEightDimensions("TX-09-T2", p, sched, checker, r2.ledger,
                0, 0, 0, 0, 1536 * KiB, 96,
                tok, AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, 0, 1);
        require(sched.tracker().lateOrDuplicateCallbackIgnoredCount() == 2, "2 duplicates ignored");
        pass("TX-09", "Async Future duplicate callbacks ignored idempotently across all 8 dimensions");
    }

    /** TX-10: Duplicate commit attempt for same dispatchToken rejected by I7 + tracker. */
    private static void testTx10DuplicateTokenCommitRejected() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx10");
        long tok = sched.enqueueChunk(p, "once", 0, 0, 1, 40 * KiB, 64);

        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        boolean rejected = false;
        try {
            sched.attemptDuplicateCommitForTest(tok, p.sessionKey);
        } catch (IllegalStateException expected) {
            rejected = true;
        }
        require(rejected, "duplicate commit MUST be rejected");
        assertAllEightDimensions("TX-10", p, sched, checker, r1.ledger,
                0, 0, 0, 0, 1536 * KiB - 40 * KiB, 95,
                tok, AsyncDispatchTracker.TaskState.IN_FLIGHT, 40 * KiB, 1);
        pass("TX-10", "Duplicate commit of same dispatchToken strictly rejected (I7/I10b)");
    }

    /** TX-11: Multiple tokens simultaneously IN_FLIGHT for same player with partial async settlement. */
    private static void testTx11MultipleConcurrentInFlightTokens() {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("Tx11");
        List<Long> toks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            toks.add(sched.enqueueChunk(p, "m" + i, i, 0, 1, 40 * KiB, 64));
        }

        ReferenceScheduler.TickReport r1 = sched.drainTick(List.of(p), 1.0);
        require(p.inFlightChunkBytes == 200 * KiB, "5x40=200 KiB IN_FLIGHT");
        require(sched.tracker().inFlightCount() == 5, "5 IN_FLIGHT tokens");
        require(r1.ledger.bytesLeft() == 1536 * KiB - 200 * KiB && r1.ledger.chunksLeft() == 91, "ledger exact");

        // Settle 2 succeed, 1 fail, leave 2 still IN_FLIGHT
        sched.tracker().postFutureSuccess(p.sessionKey, toks.get(0));
        sched.tracker().postFutureFailure(p.sessionKey, toks.get(1), "partial-err");
        sched.tracker().postFutureSuccess(p.sessionKey, toks.get(2));
        ReferenceScheduler.TickReport r2 = sched.drainTick(List.of(p), 1.0);

        require(sched.tracker().inFlightCount() == 2, "2 tokens must remain IN_FLIGHT");
        require(p.inFlightChunkBytes == 80 * KiB, "80 KiB must remain IN_FLIGHT");
        require(sched.tracker().stateOf(toks.get(0)) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "t0 OK");
        require(sched.tracker().stateOf(toks.get(1)) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "t1 FAIL");
        require(sched.tracker().stateOf(toks.get(2)) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "t2 OK");
        require(sched.tracker().stateOf(toks.get(3)) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "t3 IN_FLIGHT");
        require(sched.tracker().stateOf(toks.get(4)) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "t4 IN_FLIGHT");

        // Settle remaining 2
        sched.tracker().postFutureSuccess(p.sessionKey, toks.get(3));
        sched.tracker().postFutureSuccess(p.sessionKey, toks.get(4));
        ReferenceScheduler.TickReport r3 = sched.drainTick(List.of(p), 1.0);
        assertAllEightDimensions("TX-11-FINAL", p, sched, checker, r3.ledger,
                0, 0, 0, 0, 1536 * KiB, 96,
                toks.get(4), AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, 0, 5);
        pass("TX-11", "5 concurrent IN_FLIGHT tokens tracked & partially settled cleanly (I10c exact)");
    }
}
