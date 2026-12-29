package com.teleportnetopt.core;

import java.util.List;
import java.util.UUID;

/**
 * Pure Java 17 standalone Core self-test (executed by `gradlew -p core check --offline`).
 * Zero external test framework dependencies (no JUnit / Forge / Netty).
 */
public final class CoreSelfTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== Teleport NetOpt Core (Java 17 Standalone) Self-Test ===");
        testSessionIdentityReconnect();
        testForgetAndReenqueueSameCoordinate();
        testTwoPhaseReservationRollbackOnUnwritable();
        testTier1AndTier2DebtAccounting();
        System.out.println("CORE SELF-TEST: ALL " + passed + " TESTS PASSED.");
        CoreShutdownAndBoundaryTest.runAll();
        CoreTransactionSafetyTest.runAll();
        CoreMetricsSnapshotTest.runAll();
        CoreQueueFifoTest.runAll();
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("CORE TEST FAILED: " + msg);
    }

    private static FairChunkScheduler.DispatchTransport healthyTransport() {
        return new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
                return FairChunkScheduler.DispatchOutcome.ACCEPTED;
            }
        };
    }

    private static void testSessionIdentityReconnect() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        UUID uuid = UUID.nameUUIDFromBytes("CoreSteve".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        FairChunkScheduler.PlayerState oldConn = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuid, 1L), "Steve");
        long tOld = sched.enqueueChunk(oldConn, "c0", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(oldConn), 1.0, List.of());
        sched.onPlayerDisconnect(oldConn);

        FairChunkScheduler.PlayerState newConn = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuid, 2L), "Steve");
        long tNew = sched.enqueueChunk(newConn, "c0", 0, 0, 1, 60 * KiB, 64);
        sched.drainTick(List.of(newConn), 1.0, List.of());
        // Late callback from old epoch must not disturb newConn
        sched.tracker().postFutureFailure(oldConn.sessionKey, tOld, "late-old");
        sched.tracker().postFutureFailure(oldConn.sessionKey, tNew, "mismatched-epoch");
        sched.drainTick(List.of(newConn), 1.0, List.of());
        require(newConn.inFlightChunkBytes == 60 * KiB && newConn.asyncWriteFailures == 0,
                "new session corrupted by old session callback");
        passed++;
        System.out.println("[PASS] CORE-01: PlayerSessionKey (UUID, connectionEpoch) reconnect isolation");
    }

    private static void testForgetAndReenqueueSameCoordinate() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("F", 1L), "F");
        long t1 = sched.enqueueChunk(p, "c1", 2, 2, 1, 40 * KiB, 64);
        require(sched.onForgetChunk(p, 2, 2) == t1, "forget should cancel t1");
        long t2 = sched.enqueueChunk(p, "c2", 2, 2, 1, 40 * KiB, 64);
        require(t2 > t1, "new token must advance");
        CoreTickSnapshot.TickSnapshot snap = sched.drainTick(List.of(p), 1.0, List.of("forget+reenqueue"));
        require(snap.committedTokensInOrder().equals(List.of(t2)), "t2 must dispatch cleanly");
        passed++;
        System.out.println("[PASS] CORE-02: Token-scoped Forget -> Re-enqueue -> Dispatch");
    }

    private static void testTwoPhaseReservationRollbackOnUnwritable() {
        FairChunkScheduler.DispatchTransport unwritable = new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
                return FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
            }
        };
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), unwritable);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("U", 1L), "U");
        long tok = sched.enqueueChunk(p, "u", 0, 0, 1, 40 * KiB, 64);
        CoreTickSnapshot.TickSnapshot snap = sched.drainTick(List.of(p), 1.0, List.of());
        require(p.netState == FairChunkScheduler.NetState.NET_PAUSED, "must pause");
        require(p.queue.size() == 1 && snap.bytesLeft() == 1536 * KiB, "reservation must roll back fully");
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.QUEUED, "token must revert to QUEUED");
        passed++;
        System.out.println("[PASS] CORE-03: 2-phase reservation rollback on CHANNEL_UNWRITABLE");
    }

    private static void testTier1AndTier2DebtAccounting() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState a = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("A", 1L), "A");
        sched.enqueueChunk(a, "t2", 0, 0, 1, 1800 * KiB, 64);
        CoreTickSnapshot.TickSnapshot s1 = sched.drainTick(List.of(a), 1.0, List.of());
        require(s1.tier2Committed() && s1.globalDebtAfter() == 264 * KiB, "Tier-2 global debt mismatch");
        require(a.byteDebt == 1416 * KiB && a.byteDeficit == 0, "Tier-2 personal debt mismatch");
        passed++;
        System.out.println("[PASS] CORE-04: Tier-2 global & personal debt accounting");
    }
}
