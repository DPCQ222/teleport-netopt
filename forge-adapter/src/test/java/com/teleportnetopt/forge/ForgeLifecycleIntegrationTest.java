package com.teleportnetopt.forge;

import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeLifecycleBridge;
import com.teleportnetopt.forge.chunk.ForgeChunkTaskFactory;
import com.teleportnetopt.forge.fakes.FakeChunkDeliveryPort;
import com.teleportnetopt.forge.fakes.FakeForgeChunkSource;
import com.teleportnetopt.forge.fakes.FakeForgeThreadExecutor;
import com.teleportnetopt.forge.fakes.FakePacketFactory;
import com.teleportnetopt.forge.fakes.FakePlayerSession;
import com.teleportnetopt.forge.fakes.FakeVanillaStateBridge;
import com.teleportnetopt.forge.lifecycle.ForgeChunkLifecycleState;
import com.teleportnetopt.forge.network.DefaultForgeDispatchCoordinator;
import com.teleportnetopt.forge.network.DefaultForgeFallbackController;

import java.util.UUID;

/** FORGE-LIFECYCLE-01 .. FORGE-LIFECYCLE-10: End-to-end 12-stage chunk task lifecycle tests. */
public final class ForgeLifecycleIntegrationTest {
    private static final long KiB = 1024L;
    private static int passed = 0;

    private static final class Harness {
        final FakeForgeThreadExecutor exec = new FakeForgeThreadExecutor();
        final FakeForgeChunkSource source = new FakeForgeChunkSource(exec);
        final FakePacketFactory packetFactory = new FakePacketFactory(exec, source);
        final FakeVanillaStateBridge vanilla = new FakeVanillaStateBridge(exec, source);
        final FakeChunkDeliveryPort delivery = new FakeChunkDeliveryPort();
        final DefaultForgeFallbackController fallback = new DefaultForgeFallbackController(exec, 3);
        final DefaultForgeDispatchCoordinator coord = new DefaultForgeDispatchCoordinator(
                FairChunkScheduler.Config.defaultsKiB(), 64, exec, source,
                ForgeChunkTaskFactory.defaultFactory(), packetFactory, vanilla, delivery, fallback);

        FakePlayerSession join(UUID uuid, long epoch, String name, String dim) {
            PlayerSessionKey key = new PlayerSessionKey(uuid, epoch);
            FakePlayerSession s = new FakePlayerSession(key, name, dim, 0, 0, 8);
            delivery.openChannel(key);
            coord.onPlayerJoin(s);
            return s;
        }
    }

    private static void req(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FORGE-LIFECYCLE FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    public static int runAll() {
        passed = 0;
        test01HappyPathDistinctStages();
        test02AsyncPromiseFailureNoAutoReEnqueue();
        test03ChunkUnloadedBeforeDispatchPrunedCleanly();
        test04DimensionSwitchExpiresOldGenAndIsolatesNewDim();
        test05RespawnClearsOldGenOnSameConnection();
        test06DisconnectCleansAllQueuesInFlightAndRegistry();
        test07SameUuidReconnectIsolatesLateEpoch1Callbacks();
        test08DuplicateAndConflictingCallbacksIdempotent();
        test09BackpressurePauseZeroChargeAndRecovery();
        test10ServerStopSettlesEverythingAndRejectsLatePosts();
        System.out.println("FORGE LIFECYCLE INTEGRATION SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void test01HappyPathDistinctStages() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L1".getBytes()), 1L, "L1", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);

        var enq = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        long tok = enq.dispatchToken();
        req(h.coord.taskRegistry().getActive(tok).state() == ForgeChunkLifecycleState.ENQUEUED, "L1 ENQUEUED");

        h.coord.onServerTick(1.0); // Committed + Netty ACCEPTED, promise NOT yet completed!
        req(h.coord.taskRegistry().getActive(tok).state() == ForgeChunkLifecycleState.SUBMITTED_IN_FLIGHT, "L2/L3 IN_FLIGHT");
        req(h.coord.coreTracker().stateOf(tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "Core IN_FLIGHT");
        req(h.delivery.pendingCount() == 1, "Netty promise still pending");

        // Promise succeeds -> enters inbox -> next tick settles!
        h.delivery.pollPending().callback().onSuccess();
        req(h.coord.coreTracker().pendingInboxSize() == 1, "queued in inbox");
        h.coord.onServerTick(1.0);
        req(h.coord.coreTracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "L4 PROMISE_SUCCEEDED");
        req(h.coord.taskRegistry().activeCount() == 0 && h.coord.coreTracker().inFlightCount() == 0, "fully settled");
        pass("FORGE-LIFECYCLE-01", "Distinct L1(ENQUEUED) -> L2/L3(IN_FLIGHT) -> L4(PROMISE_SUCCEEDED) verified");
    }

    private static void test02AsyncPromiseFailureNoAutoReEnqueue() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L2".getBytes()), 1L, "L2", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        long tok = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1).dispatchToken();
        h.coord.onServerTick(1.0);
        h.delivery.pollPending().callback().onFailure("IOException: broken pipe");
        h.coord.onServerTick(1.0);

        req(h.coord.coreTracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "FUTURE_FAILED");
        req(h.coord.taskRegistry().activeCount() == 0 && h.coord.coreTracker().inFlightCount() == 0, "0 in-flight leak");
        req(h.delivery.deliveredPackets.size() == 1, "MUST NOT auto re-enqueue or re-send after async failure");
        pass("FORGE-LIFECYCLE-02", "Async Promise failure transitioned to FUTURE_FAILED with 0 re-enqueue & 0 leak");
    }

    private static void test03ChunkUnloadedBeforeDispatchPrunedCleanly() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L3".getBytes()), 1L, "L3", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);
        // Unload (0, 0) BEFORE tick!
        h.source.unloadChunk("minecraft:overworld", 0, 0);
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);

        req(h.delivery.deliveredPackets.size() == 1 && h.delivery.deliveredPackets.get(0).cx() == 1,
                "unloaded chunk skipped while healthy chunk (1,0) delivered cleanly");
        req(p.isConnectionOpen() && p.disconnectReasons.isEmpty(), "healthy player MUST NOT be falsely isolated");
        pass("FORGE-LIFECYCLE-03", "Unloaded chunk pruned pre-dispatch without false isolation; sibling chunk sent");
    }

    private static void test04DimensionSwitchExpiresOldGenAndIsolatesNewDim() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L4".getBytes()), 1L, "L4", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);

        // Switch dimension BEFORE tick (at ClientboundRespawnPacket point!)
        h.coord.onDimensionSwitchOrRespawn(p.sessionKey(), "minecraft:the_nether", 5, 5);
        req(p.currentGeneration() == 2 && h.coord.taskRegistry().queuedCount() == 0, "old dim tasks cleared");

        // Stale gen=1 request must be rejected!
        var stale = h.coord.onChunkWatchRequested(p.sessionKey(), 5, 5, 1);
        req(stale.kind() == ForgeLifecycleBridge.ActionKind.IGNORED_STALE, "stale gen rejected");

        // New dim gen=2 chunk delivers cleanly!
        h.source.loadChunk("minecraft:the_nether", 5, 5, 40 * KiB);
        var fresh = h.coord.onChunkWatchRequested(p.sessionKey(), 5, 5, 2);
        req(fresh.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED, "gen=2 enqueued");
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1
                && "minecraft:the_nether".equals(h.delivery.deliveredPackets.get(0).dimensionId()),
                "zero old-dimension leakage after dimension switch");
        pass("FORGE-LIFECYCLE-04", "Dimension switch expired old gen=1 tasks and delivered only gen=2 Nether chunk");
    }

    private static void test05RespawnClearsOldGenOnSameConnection() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L5".getBytes()), 1L, "L5", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);

        // Respawn in same dimension at spawn (20, 20) on same connection -> generation increments!
        h.coord.onDimensionSwitchOrRespawn(p.sessionKey(), "minecraft:overworld", 20, 20);
        req(p.currentGeneration() == 2 && h.coord.taskRegistry().activeCount() == 0, "respawn cleared gen=1");
        h.source.loadChunk("minecraft:overworld", 20, 20, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 20, 20, 2);
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.delivery.deliveredPackets.get(0).cx() == 20,
                "only post-respawn chunk sent");
        pass("FORGE-LIFECYCLE-05", "Respawn on same connection incremented generation and cleared pre-respawn tasks");
    }

    private static void test06DisconnectCleansAllQueuesInFlightAndRegistry() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L6".getBytes()), 1L, "L6", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0); // (0,0) now IN_FLIGHT
        h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1); // (1,0) QUEUED

        h.coord.onPlayerDisconnect(p.sessionKey(), "QUIT");
        req(h.coord.sessionRegistry().activeSessionCount() == 0, "session removed");
        req(h.coord.taskRegistry().activeCount() == 0, "registry empty");
        req(h.coord.coreTracker().inFlightCount() == 0, "Core tracker inFlight settled");
        pass("FORGE-LIFECYCLE-06", "Disconnect cleanly cleared queued, in-flight, session, and registry state");
    }

    private static void test07SameUuidReconnectIsolatesLateEpoch1Callbacks() {
        Harness h = new Harness();
        UUID sharedUuid = UUID.nameUUIDFromBytes("L7_RECONNECT".getBytes());
        FakePlayerSession conn1 = h.join(sharedUuid, 1L, "L7", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(conn1.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0);
        var oldPending = h.delivery.pollPending();

        // Disconnect epoch 1 & reconnect same UUID on epoch 2
        h.coord.onPlayerDisconnect(conn1.sessionKey(), "TIMEOUT");
        h.delivery.closeChannel(conn1.sessionKey());
        FakePlayerSession conn2 = h.join(sharedUuid, 2L, "L7", "minecraft:overworld");
        long tok2 = h.coord.onChunkWatchRequested(conn2.sessionKey(), 0, 0, 1).dispatchToken();
        h.coord.onServerTick(1.0);

        // Late epoch-1 callback fires!
        oldPending.callback().onFailure("late-epoch1-reset");
        h.coord.onServerTick(1.0);
        req(h.coord.coreTracker().stateOf(tok2) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "epoch 2 IN_FLIGHT token must be untouched by late epoch 1 failure");
        req(conn2.isConnectionOpen() && conn2.disconnectReasons.isEmpty(), "epoch 2 healthy");
        pass("FORGE-LIFECYCLE-07", "Same-UUID reconnect (epoch 1 -> 2) 100% isolated from late epoch-1 failure");
    }

    private static void test08DuplicateAndConflictingCallbacksIdempotent() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L8".getBytes()), 1L, "L8", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        long tok = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1).dispatchToken();
        h.coord.onServerTick(1.0);
        var pending = h.delivery.pollPending();
        pending.callback().onSuccess();
        pending.callback().onSuccess();
        pending.callback().onSuccess();
        pending.callback().onFailure("late-conflict");
        pending.callback().onFailure("late-conflict-2");

        h.coord.onServerTick(1.0);
        req(h.coord.coreTracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "first wins");
        req(h.coord.coreTracker().lateOrDuplicateCallbackIgnoredCount() == 4, "all 4 dups ignored");
        req(h.coord.coreTracker().inFlightCount() == 0 && h.coord.taskRegistry().activeCount() == 0, "0 underflow");
        pass("FORGE-LIFECYCLE-08", "Duplicate & conflicting callbacks stayed strictly idempotent (4 ignored, 0 underflow)");
    }

    private static void test09BackpressurePauseZeroChargeAndRecovery() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L9".getBytes()), 1L, "L9", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.delivery.setWritable(p.sessionKey(), false);
        long tok = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1).dispatchToken();

        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.isEmpty() && h.coord.taskRegistry().queuedCount() == 1,
                "unwritable channel must pause without consuming or dropping task");
        req(h.coord.coreTracker().stateOf(tok) == AsyncDispatchTracker.TaskState.QUEUED, "still QUEUED");

        h.delivery.setWritable(p.sessionKey(), true);
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.coord.taskRegistry().activeCount() == 0, "recovered & drained");
        pass("FORGE-LIFECYCLE-09", "Unwritable backpressure paused with 0 drops and recovered cleanly once writable");
    }

    private static void test10ServerStopSettlesEverythingAndRejectsLatePosts() {
        Harness h = new Harness();
        FakePlayerSession p = h.join(UUID.nameUUIDFromBytes("L10".getBytes()), 1L, "L10", "minecraft:overworld");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0); // (0,0) IN_FLIGHT
        h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1); // (1,0) QUEUED
        var pending = h.delivery.pollPending();

        int settled = h.coord.onServerStopping();
        req(settled == 1, "1 IN_FLIGHT token settled on stop");
        req(h.coord.sessionRegistry().activeSessionCount() == 0, "0 active sessions");
        req(h.coord.taskRegistry().activeCount() == 0, "0 active tasks");
        req(h.coord.coreTracker().inFlightCount() == 0 && h.coord.coreTracker().pendingInboxSize() == 0, "inbox & inFlight 0");

        // Late callback after stop MUST be rejected cleanly without polluting inbox!
        pending.callback().onSuccess();
        req(h.coord.coreTracker().pendingInboxSize() == 0 && h.coord.coreTracker().droppedEventsAfterStop() == 1,
                "post-stop callback cleanly rejected");
        pass("FORGE-LIFECYCLE-10", "Server stop settled 1 IN_FLIGHT + 1 QUEUED cleanly and rejected post-stop callback");
    }
}
