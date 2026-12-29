package com.teleportnetopt.forge;

import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bootstrap.ForgeAdapterBootstrap;
import com.teleportnetopt.forge.bridge.ForgeLifecycleBridge;
import com.teleportnetopt.forge.chunk.ForgeChunkTaskFactory;
import com.teleportnetopt.forge.fakes.FakeChunkDeliveryPort;
import com.teleportnetopt.forge.fakes.FakeForgeChunkSource;
import com.teleportnetopt.forge.fakes.FakeForgeThreadExecutor;
import com.teleportnetopt.forge.fakes.FakePacketFactory;
import com.teleportnetopt.forge.fakes.FakePlayerSession;
import com.teleportnetopt.forge.fakes.FakeVanillaStateBridge;
import com.teleportnetopt.forge.network.DefaultForgeDispatchCoordinator;
import com.teleportnetopt.forge.network.DefaultForgeFallbackController;
import com.teleportnetopt.forge.network.ForgeFallbackController;

/** FORGE-FALLBACK-01 .. FORGE-FALLBACK-08: Failure model, safe fallback & explicit BLOCKED guardrails. */
public final class ForgeFallbackSafetyTest {
    private static final long KiB = 1024L;
    private static int passed = 0;

    private static final class Harness {
        final FakeForgeThreadExecutor exec = new FakeForgeThreadExecutor();
        final FakeForgeChunkSource source = new FakeForgeChunkSource(exec);
        final FakePacketFactory packetFactory = new FakePacketFactory(exec, source);
        final FakeVanillaStateBridge vanilla = new FakeVanillaStateBridge(exec, source);
        final FakeChunkDeliveryPort delivery = new FakeChunkDeliveryPort();
        final DefaultForgeFallbackController fallback = new DefaultForgeFallbackController(exec, 3);
        final DefaultForgeDispatchCoordinator coord;

        Harness(int maxQueued) {
            this.coord = new DefaultForgeDispatchCoordinator(
                    FairChunkScheduler.Config.defaultsKiB(), maxQueued, exec, source,
                    ForgeChunkTaskFactory.defaultFactory(), packetFactory, vanilla, delivery, fallback);
        }

        FakePlayerSession join(String name) {
            PlayerSessionKey key = PlayerSessionKey.fromSeed(name, 1L);
            FakePlayerSession s = new FakePlayerSession(key, name, "minecraft:overworld", 0, 0, 8);
            delivery.openChannel(key);
            coord.onPlayerJoin(s);
            return s;
        }
    }

    private static void req(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FORGE-FALLBACK FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    public static int runAll() {
        passed = 0;
        test01CoreInitFailureSafeDisabledPassthrough();
        test02CoreSchedulerExceptionBypassesOnlyUnsubmittedQueued();
        test03NettyUnavailableDegradedBypassAndControlledRecovery();
        test04QueueFullPreCaptureSafeVanillaBypassZeroHole();
        test05RepeatedAsyncPromiseFailuresEscalateToSinglePlayerDisconnect();
        test06SyncWriteExceptionIsolatesAndDisconnectsOnlyFaultyPlayer();
        test07UnprovenAutomaticFallbacksExplicitlyBlocked();
        test08ClosedChannelDetectedOnTickTeardownWithoutVanillaWrite();
        System.out.println("FORGE FALLBACK SAFETY SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void test01CoreInitFailureSafeDisabledPassthrough() {
        FakeForgeThreadExecutor exec = new FakeForgeThreadExecutor();
        FakeForgeChunkSource src = new FakeForgeChunkSource(exec);
        var boot = ForgeAdapterBootstrap.initialize(
                () -> { throw new IllegalStateException("Corrupt config"); },
                64, 3, exec, src, ForgeChunkTaskFactory.defaultFactory(),
                new FakePacketFactory(exec, src), new FakeVanillaStateBridge(exec, src), new FakeChunkDeliveryPort());

        req(!boot.initialized() && boot.coordinator() == null, "bootstrap cleanly aborted");
        req(boot.fallbackController().mode() == ForgeFallbackController.OperatingMode.DISABLED_PASSTHROUGH,
                "must enter DISABLED_PASSTHROUGH on Core init failure");
        req(!boot.fallbackController().tryRecoverToActive(0), "fatal DISABLED_PASSTHROUGH must not silently re-enable");
        pass("FORGE-FALLBACK-01", "Core init failure safely entered DISABLED_PASSTHROUGH with 0 captured state");
    }

    private static void test02CoreSchedulerExceptionBypassesOnlyUnsubmittedQueued() {
        Harness h = new Harness(64);
        FakePlayerSession p = h.join("FB2");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);

        // Tick 1: submit (0,0) -> IN_FLIGHT
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.coord.taskRegistry().inFlightCount() == 1, "(0,0) IN_FLIGHT");

        // Enqueue (1,0) -> QUEUED, then inject scheduler fault on Tick 2!
        h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);
        h.coord.injectNextTickSchedulerFault(() -> { throw new RuntimeException("Simulated DRR bug"); });
        h.coord.onServerTick(1.0);

        req(h.fallback.mode() == ForgeFallbackController.OperatingMode.DISABLED_PASSTHROUGH, "disabled after fatal fault");
        // CRITICAL: ONLY unsubmitted (1,0) bypassed to vanilla; already-IN_FLIGHT (0,0) MUST NOT be duplicated!
        req(h.vanilla.vanillaBypassedChunks.size() == 1 && h.vanilla.vanillaBypassedChunks.get(0).contains("1,0"),
                "only unsubmitted (1,0) bypassed, got " + h.vanilla.vanillaBypassedChunks);
        req(h.coord.taskRegistry().queuedCount() == 0 && h.coord.taskRegistry().inFlightCount() == 1,
                "queued drained while IN_FLIGHT waits for settlement");
        // Settle the earlier IN_FLIGHT promise even while DISABLED_PASSTHROUGH!
        h.delivery.pollPending().callback().onSuccess();
        h.coord.onServerTick(1.0);
        req(h.coord.taskRegistry().activeCount() == 0 && h.coord.coreTracker().inFlightCount() == 0, "IN_FLIGHT settled cleanly");
        pass("FORGE-FALLBACK-02", "Scheduler fault bypassed ONLY unsubmitted (1,0), never duplicated IN_FLIGHT (0,0), settled cleanly");
    }

    private static void test03NettyUnavailableDegradedBypassAndControlledRecovery() {
        Harness h = new Harness(64);
        FakePlayerSession p = h.join("FB3");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        // Queue (0,0), then mark DeliveryPort unavailable and request (0,0) + (1,0)
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.delivery.setAvailable(false);
        var r0 = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1); // dedups queued (0,0) before bypass!
        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);

        req(h.fallback.mode() == ForgeFallbackController.OperatingMode.DEGRADED_BYPASS_NEW, "DEGRADED_BYPASS_NEW");
        req(r0.kind() == ForgeLifecycleBridge.ActionKind.BYPASSED_VANILLA
                && r1.kind() == ForgeLifecycleBridge.ActionKind.BYPASSED_VANILLA, "both bypassed safely");
        req(h.coord.taskRegistry().queuedCount() == 0, "prior queued (0,0) cancelled before bypass (BLOCKED-FB-03 guard)");

        // Controlled recovery fails if activeTasks > 0, succeeds when activeTasks == 0!
        req(!h.fallback.tryRecoverToActive(1), "recovery must refuse when activeTasks > 0");
        h.delivery.setAvailable(true);
        req(h.fallback.tryRecoverToActive(h.coord.taskRegistry().activeCount()), "recovery succeeds at activeTasks == 0");
        req(h.fallback.mode() == ForgeFallbackController.OperatingMode.ACTIVE, "restored to ACTIVE");
        pass("FORGE-FALLBACK-03", "Netty unavailable degraded safely with pre-bypass dedup and zero-task controlled recovery");
    }

    private static void test04QueueFullPreCaptureSafeVanillaBypassZeroHole() {
        Harness h = new Harness(2); // tiny maxQueued = 2
        FakePlayerSession p = h.join("FB4");
        for (int i = 0; i < 3; i++) h.source.loadChunk("minecraft:overworld", i, 0, 40 * KiB);

        var r0 = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);
        var r2 = h.coord.onChunkWatchRequested(p.sessionKey(), 2, 0, 1); // exceeds maxQueued=2!

        req(r0.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED
                && r1.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED, "first 2 queued");
        req(r2.kind() == ForgeLifecycleBridge.ActionKind.BYPASSED_VANILLA, "3rd safely bypassed to vanilla (0 chunk hole!)");
        req(h.vanilla.vanillaBypassedChunks.size() == 1 && h.vanilla.vanillaBypassedChunks.get(0).contains("2,0"),
                "(2,0) delivered via vanilla pass-through");
        pass("FORGE-FALLBACK-04", "Queue-full chunk (2,0) safely bypassed pre-capture to vanilla with 0 chunk hole");
    }

    private static void test05RepeatedAsyncPromiseFailuresEscalateToSinglePlayerDisconnect() {
        Harness h = new Harness(64);
        FakePlayerSession bad = h.join("FB5_BAD");
        FakePlayerSession good = h.join("FB5_GOOD");
        for (int i = 0; i < 3; i++) {
            h.source.loadChunk("minecraft:overworld", i, 0, 40 * KiB);
            h.coord.onChunkWatchRequested(bad.sessionKey(), i, 0, 1);
        }
        h.coord.onChunkWatchRequested(good.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0);

        for (var d : h.delivery.drainAllPending()) {
            if (d.sessionKey().equals(bad.sessionKey())) d.callback().onFailure("IOException: reset");
            else d.callback().onSuccess();
        }
        h.coord.onServerTick(1.0);

        req(!bad.isConnectionOpen() && !bad.disconnectReasons.isEmpty(), "bad session escalated to safe disconnect after 3 async failures");
        req(good.isConnectionOpen() && good.disconnectReasons.isEmpty(), "healthy sibling player completely unaffected");
        req(h.coord.sessionRegistry().activeSessionCount() == 1 && h.coord.taskRegistry().activeCount() == 0, "clean state");
        pass("FORGE-FALLBACK-05", "3 consecutive async Promise failures escalated to single-player disconnect; healthy player unaffected");
    }

    private static void test06SyncWriteExceptionIsolatesAndDisconnectsOnlyFaultyPlayer() {
        Harness h = new Harness(64);
        FakePlayerSession faulty = h.join("FB6_FAULTY");
        FakePlayerSession healthy = h.join("FB6_OK");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(faulty.sessionKey(), 0, 0, 1);
        h.coord.onChunkWatchRequested(faulty.sessionKey(), 1, 0, 1);
        h.coord.onChunkWatchRequested(healthy.sessionKey(), 0, 0, 1);

        h.delivery.failNextSyncWriteFor(faulty.sessionKey());
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);

        req(!faulty.isConnectionOpen() && !faulty.disconnectReasons.isEmpty(), "faulty player isolated & disconnected");
        req(healthy.isConnectionOpen() && h.delivery.deliveredPackets.size() == 1
                && h.delivery.deliveredPackets.get(0).sessionKey().equals(healthy.sessionKey()),
                "healthy player delivered cleanly while faulty player rolled back with 0 commits");
        pass("FORGE-FALLBACK-06", "Sync write fault rolled back & disconnected only faulty player; healthy player unaffected");
    }

    private static void test07UnprovenAutomaticFallbacksExplicitlyBlocked() {
        Harness h = new Harness(64);
        FakePlayerSession p = h.join("FB7");

        var d1 = h.coord.evaluateFallback(
                ForgeFallbackController.FallbackTrigger.PROMISE_FAILURE_RETRY_REQUESTED, p.sessionKey(), "retry?");
        var d2 = h.coord.evaluateFallback(
                ForgeFallbackController.FallbackTrigger.POST_ACCEPT_COMMIT_FAULT, p.sessionKey(), "commit-fault");
        var d3 = h.coord.evaluateFallback(
                ForgeFallbackController.FallbackTrigger.TOKEN_STATE_INCONSISTENCY, p.sessionKey(), "desync");

        req(d1.isBlocked() && d2.isBlocked() && d3.isBlocked(), "all 3 unsafe auto-fallbacks MUST return BLOCKED");
        req(h.fallback.totalBlockedFallbackAttempts() == 3, "blocked count == 3");
        pass("FORGE-FALLBACK-07", "All 3 unproven auto-fallback paths explicitly returned BLOCKED_UNSAFE_FALLBACK");
    }

    private static void test08ClosedChannelDetectedOnTickTeardownWithoutVanillaWrite() {
        Harness h = new Harness(64);
        FakePlayerSession p = h.join("FB8");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);

        // Channel closes underneath before next tick!
        h.delivery.closeChannel(p.sessionKey());
        h.coord.onServerTick(1.0);

        req(h.coord.sessionRegistry().activeSessionCount() == 0 && h.coord.taskRegistry().activeCount() == 0,
                "closed channel session cleanly torn down");
        req(h.vanilla.vanillaBypassedChunks.isEmpty() && h.delivery.deliveredPackets.isEmpty(),
                "zero writes attempted on closed channel");
        pass("FORGE-FALLBACK-08", "Closed channel detected on tick triggered clean teardown with 0 writes to dead channel");
    }
}
