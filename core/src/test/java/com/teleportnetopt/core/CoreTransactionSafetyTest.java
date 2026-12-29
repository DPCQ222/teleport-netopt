package com.teleportnetopt.core;

import java.util.List;
import java.util.UUID;

/**
 * P1 (v2.2.5): Transaction Commit Exception-Safety Suite (TOKEN-INVALID-01 .. TOKEN-INVALID-07).
 *
 * Verifies that invalid or faulted state transitions on com.teleportnetopt.core.AsyncDispatchTracker
 * NEVER corrupt existing TokenRecord, Session, queue index, inFlight counters, or task states.
 */
public final class CoreTransactionSafetyTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static int runAll() {
        passed = 0;
        System.out.println("=== Core P1 Transaction Exception-Safety Suite (TOKEN-INVALID-01 .. 07) ===");
        testTokenInvalid01NonExistentToken();
        testTokenInvalid02WrongSession();
        testTokenInvalid03WrongState();
        testTokenInvalid04DuplicateFinalize();
        testTokenInvalid05StatePreservedAfterInvalidCalls();
        testTokenInvalid06ValidFinalizeSucceedsAfterInvalidCalls();
        testTokenInvalid07MidTransitionExceptionRollback();
        System.out.println("CORE TRANSACTION SAFETY SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("TOKEN-SAFETY FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static void expectThrows(Class<? extends Throwable> expected, Runnable action, String ctx) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) return;
            throw new AssertionError(ctx + ": expected " + expected.getSimpleName() + ", got " + t, t);
        }
        throw new AssertionError(ctx + ": expected " + expected.getSimpleName() + " but nothing was thrown");
    }

    private static FairChunkScheduler.PlayerState newPlayer(String seed, long epoch) {
        return new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed(seed, epoch), seed);
    }

    /** TOKEN-INVALID-01: Non-existent token rejected without disturbing existing queued/reserved records. */
    private static void testTokenInvalid01NonExistentToken() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState p = newPlayer("Inv1", 1L);
        tracker.registerQueued(p, 10L, PlayerChunkQueue.ChunkTask.pack(0, 0), 40 * KiB);
        tracker.markReserved(10L, p.sessionKey);

        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(p, 999L), "non-existent finalize");
        expectThrows(IllegalStateException.class,
                () -> tracker.markCancelledForget(999L), "non-existent cancel");
        expectThrows(IllegalStateException.class,
                () -> tracker.markDroppedQueue(999L), "non-existent drop");
        expectThrows(IllegalStateException.class,
                () -> tracker.markSkippedStale(999L), "non-existent skip");

        require(tracker.queuedRecordCount() == 1, "existing queuedRecord must remain");
        require(tracker.inFlightCount() == 0, "inFlight must remain 0");
        require(tracker.stateOf(10L) == AsyncDispatchTracker.TaskState.RESERVED, "token 10 must stay RESERVED");
        require(p.inFlightChunkBytes == 0 && tracker.totalCommittedInFlight() == 0, "counters unchanged");
        pass("TOKEN-INVALID-01", "Non-existent token calls rejected with existing RESERVED record untouched");
    }

    /** TOKEN-INVALID-02: Wrong Session (other UUID & same UUID with different epoch) preserves RESERVED record. */
    private static void testTokenInvalid02WrongSession() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        UUID sharedUuid = UUID.nameUUIDFromBytes("SharedInv2".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        FairChunkScheduler.PlayerState owner = new FairChunkScheduler.PlayerState(new PlayerSessionKey(sharedUuid, 1L), "Owner");
        FairChunkScheduler.PlayerState sameUuidNewEpoch = new FairChunkScheduler.PlayerState(new PlayerSessionKey(sharedUuid, 2L), "Owner");
        FairChunkScheduler.PlayerState otherPlayer = newPlayer("Other", 1L);

        tracker.registerQueued(owner, 20L, PlayerChunkQueue.ChunkTask.pack(1, 2), 60 * KiB);
        tracker.markReserved(20L, owner.sessionKey);

        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(otherPlayer, 20L), "other player finalize");
        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(sameUuidNewEpoch, 20L), "wrong epoch finalize");
        expectThrows(IllegalArgumentException.class,
                () -> tracker.finalizeReservedToInFlight(null, 20L), "null player finalize");

        // CRITICAL: record MUST NOT have been removed from queuedRecords!
        require(tracker.queuedRecordCount() == 1, "token 20 was wrongly deleted on wrong-session failure");
        require(tracker.stateOf(20L) == AsyncDispatchTracker.TaskState.RESERVED, "token 20 must remain RESERVED");
        require(tracker.inFlightCount() == 0, "inFlight must remain 0");
        require(owner.inFlightChunkBytes == 0 && otherPlayer.inFlightChunkBytes == 0
                && sameUuidNewEpoch.inFlightChunkBytes == 0, "all inFlight bytes must stay 0");
        require(tracker.expectedInFlightBytesFor(owner.sessionKey) == 0, "expectedInFlightBytes must stay 0");
        require(tracker.totalCommittedInFlight() == 0, "totalCommittedInFlight must stay 0");
        pass("TOKEN-INVALID-02", "Wrong UUID / wrong epoch / null player rejected with RESERVED record fully intact");
    }

    /** TOKEN-INVALID-03: Wrong state (QUEUED on finalize, RESERVED on cancel/skip) preserves original record & state. */
    private static void testTokenInvalid03WrongState() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState p = newPlayer("Inv3", 1L);
        tracker.registerQueued(p, 30L, PlayerChunkQueue.ChunkTask.pack(0, 0), 40 * KiB); // QUEUED
        tracker.registerQueued(p, 31L, PlayerChunkQueue.ChunkTask.pack(0, 1), 40 * KiB);
        tracker.markReserved(31L, p.sessionKey); // RESERVED

        // Attempt finalize on QUEUED token 30
        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(p, 30L), "finalize on QUEUED");
        require(tracker.stateOf(30L) == AsyncDispatchTracker.TaskState.QUEUED, "token 30 must remain QUEUED");

        // Attempt cancel & skip on RESERVED token 31
        expectThrows(IllegalStateException.class,
                () -> tracker.markCancelledForget(31L), "cancel on RESERVED");
        expectThrows(IllegalStateException.class,
                () -> tracker.markSkippedStale(31L), "skip on RESERVED");
        require(tracker.stateOf(31L) == AsyncDispatchTracker.TaskState.RESERVED, "token 31 must remain RESERVED");

        require(tracker.queuedRecordCount() == 2, "both records must remain intact in queuedRecords");
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0, "no in-flight mutation");
        pass("TOKEN-INVALID-03", "Wrong-state finalize/cancel/skip rejected with original QUEUED & RESERVED states intact");
    }

    /** TOKEN-INVALID-04: Duplicate finalize on already IN_FLIGHT or terminal token fails cleanly without double charge. */
    private static void testTokenInvalid04DuplicateFinalize() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState p = newPlayer("Inv4", 1L);
        tracker.registerQueued(p, 40L, PlayerChunkQueue.ChunkTask.pack(2, 2), 80 * KiB);
        tracker.markReserved(40L, p.sessionKey);
        tracker.finalizeReservedToInFlight(p, 40L);

        // Duplicate finalize while IN_FLIGHT
        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(p, 40L), "duplicate finalize while IN_FLIGHT");
        require(tracker.stateOf(40L) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "must remain IN_FLIGHT");
        require(tracker.inFlightCount() == 1 && p.inFlightChunkBytes == 80 * KiB, "no double byte charge");
        require(tracker.expectedInFlightBytesFor(p.sessionKey) == 80 * KiB, "tracker sum exact");
        require(tracker.totalCommittedInFlight() == 1, "totalCommittedInFlight must stay 1");

        // Complete token and try duplicate finalize after terminal state
        tracker.postFutureSuccess(p.sessionKey, 40L);
        tracker.drainAsyncEvents(Integer.MAX_VALUE);
        expectThrows(IllegalStateException.class,
                () -> tracker.finalizeReservedToInFlight(p, 40L), "duplicate finalize after SUCCEEDED");
        require(tracker.stateOf(40L) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "must stay FUTURE_SUCCEEDED");
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0 && tracker.totalCommittedInFlight() == 1,
                "post-terminal state strictly unchanged");
        pass("TOKEN-INVALID-04", "Duplicate finalize while IN_FLIGHT and after SUCCEEDED rejected with 0 double charge");
    }

    /** TOKEN-INVALID-05: Queue + Tracker + Session full consistency preserved across barrage of invalid calls. */
    private static void testTokenInvalid05StatePreservedAfterInvalidCalls() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState owner = newPlayer("Inv5Owner", 1L);
        FairChunkScheduler.PlayerState intruder = newPlayer("Inv5Intruder", 1L);

        PlayerChunkQueue.ChunkTask task = new PlayerChunkQueue.ChunkTask(50L, "c50", 3, 4, 1, 1L, 120 * KiB);
        require(owner.queue.enqueue(task, 64, 1, null), "enqueue failed");
        tracker.registerQueued(owner, 50L, task.key, task.estimatedPayloadBytes);
        tracker.markReserved(50L, owner.sessionKey);

        // Snapshot pre-call state
        int preQueueSize = owner.queue.size();
        long preQueueBytes = owner.queue.totalEstimatedBytes();
        List<Long> preQueueOrder = owner.queue.snapshotTokenOrderBestFirst();
        int preQueuedRecords = tracker.queuedRecordCount();
        int preInFlight = tracker.inFlightCount();
        long preCommitted = tracker.totalCommittedInFlight();

        // Execute 5 distinct invalid calls
        expectThrows(IllegalStateException.class, () -> tracker.finalizeReservedToInFlight(intruder, 50L), "intruder");
        expectThrows(IllegalStateException.class, () -> tracker.finalizeReservedToInFlight(owner, 51L), "missing");
        expectThrows(IllegalStateException.class, () -> tracker.markCancelledForget(50L), "cancel reserved");
        expectThrows(IllegalStateException.class, () -> tracker.markSkippedStale(50L), "skip reserved");
        expectThrows(IllegalStateException.class, () -> tracker.markReserved(50L, owner.sessionKey), "re-reserve");

        // Assert exact equality of EVERY queue, session, and tracker invariant
        require(owner.queue.size() == preQueueSize, "queue size drifted");
        require(owner.queue.totalEstimatedBytes() == preQueueBytes, "queue estimated bytes drifted");
        require(owner.queue.snapshotTokenOrderBestFirst().equals(preQueueOrder), "queue token order drifted");
        require(owner.queue.peekBest().dispatchToken == 50L, "queue head changed");
        require(tracker.queuedRecordCount() == preQueuedRecords, "queuedRecordCount drifted");
        require(tracker.inFlightCount() == preInFlight, "inFlightCount drifted");
        require(tracker.totalCommittedInFlight() == preCommitted, "totalCommittedInFlight drifted");
        require(tracker.stateOf(50L) == AsyncDispatchTracker.TaskState.RESERVED, "token 50 state corrupted");
        require(owner.inFlightChunkBytes == 0 && intruder.inFlightChunkBytes == 0, "inFlightChunkBytes corrupted");
        pass("TOKEN-INVALID-05", "All queue, session, index, and tracker states 100% preserved after 5 invalid calls");
    }

    /** TOKEN-INVALID-06: After invalid calls fail, subsequent legitimate finalize + async completion succeeds cleanly. */
    private static void testTokenInvalid06ValidFinalizeSucceedsAfterInvalidCalls() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState owner = newPlayer("Inv6Owner", 1L);
        FairChunkScheduler.PlayerState wrong = newPlayer("Inv6Wrong", 1L);

        // Token 60: QUEUED -> invalid finalize -> legitimate reserve -> invalid wrong-session finalize -> valid finalize
        tracker.registerQueued(owner, 60L, PlayerChunkQueue.ChunkTask.pack(1, 1), 64 * KiB);
        expectThrows(IllegalStateException.class, () -> tracker.finalizeReservedToInFlight(owner, 60L), "finalize QUEUED");
        tracker.markReserved(60L, owner.sessionKey);
        expectThrows(IllegalStateException.class, () -> tracker.finalizeReservedToInFlight(wrong, 60L), "wrong session");

        // Now legitimate finalize MUST succeed!
        tracker.finalizeReservedToInFlight(owner, 60L);
        require(tracker.queuedRecordCount() == 0 && tracker.inFlightCount() == 1, "legitimate transition failed");
        require(tracker.stateOf(60L) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "must be IN_FLIGHT");
        require(owner.inFlightChunkBytes == 64 * KiB && tracker.expectedInFlightBytesFor(owner.sessionKey) == 64 * KiB,
                "inFlight bytes mismatch");

        // Complete asynchronously and confirm full lifecycle
        require(tracker.postFutureSuccess(owner.sessionKey, 60L), "post success failed");
        tracker.drainAsyncEvents(Integer.MAX_VALUE);
        require(tracker.inFlightCount() == 0 && owner.inFlightChunkBytes == 0, "async settle failed");
        require(tracker.stateOf(60L) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "must be SUCCEEDED");
        pass("TOKEN-INVALID-06", "Legitimate finalize & async completion succeeded cleanly after prior invalid calls");
    }

    /** TOKEN-INVALID-07: Mid-transition runtime exception triggers full rollback; retry finalize then succeeds. */
    private static void testTokenInvalid07MidTransitionExceptionRollback() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        FairChunkScheduler.PlayerState p = newPlayer("Inv7", 1L);
        tracker.registerQueued(p, 70L, PlayerChunkQueue.ChunkTask.pack(5, 5), 100 * KiB);
        tracker.markReserved(70L, p.sessionKey);

        // Inject RuntimeException AFTER inFlightRecords/bytes/counters were updated, BEFORE queuedRecords.remove()
        tracker.setMidTransitionFaultHookForTest(() -> {
            throw new RuntimeException("Simulated mid-transition fault");
        });

        expectThrows(RuntimeException.class,
                () -> tracker.finalizeReservedToInFlight(p, 70L), "injected mid-transition fault");

        // Strong exception-safety assertion: EVERY field rolled back to exact pre-call RESERVED state!
        require(tracker.stateOf(70L) == AsyncDispatchTracker.TaskState.RESERVED, "state not rolled back to RESERVED");
        require(tracker.queuedRecordCount() == 1, "queuedRecords not preserved");
        require(tracker.inFlightCount() == 0, "inFlightRecords not rolled back");
        require(tracker.expectedInFlightBytesFor(p.sessionKey) == 0, "inFlightBytesBySession not rolled back");
        require(p.inFlightChunkBytes == 0, "player.inFlightChunkBytes not rolled back");
        require(tracker.totalCommittedInFlight() == 0, "totalCommittedInFlight not rolled back");

        // Clear fault hook and verify retry succeeds cleanly
        tracker.setMidTransitionFaultHookForTest(null);
        tracker.finalizeReservedToInFlight(p, 70L);
        require(tracker.stateOf(70L) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "retry finalize failed");
        require(tracker.queuedRecordCount() == 0 && tracker.inFlightCount() == 1, "retry map counts wrong");
        require(p.inFlightChunkBytes == 100 * KiB && tracker.totalCommittedInFlight() == 1, "retry accounting wrong");
        pass("TOKEN-INVALID-07", "Mid-transition fault rolled back all 6 state fields cleanly; subsequent retry succeeded");
    }
}
