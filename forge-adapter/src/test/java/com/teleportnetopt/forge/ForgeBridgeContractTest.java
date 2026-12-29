package com.teleportnetopt.forge;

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
import com.teleportnetopt.forge.network.DefaultForgeDispatchCoordinator;
import com.teleportnetopt.forge.network.DefaultForgeFallbackController;

/** FORGE-BRIDGE-01 .. FORGE-BRIDGE-10: Interface contract & VanillaStateBridge tests. */
public final class ForgeBridgeContractTest {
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

        FakePlayerSession joinPlayer(String name, String dim, int cx, int cz, int vd) {
            PlayerSessionKey key = PlayerSessionKey.fromSeed(name, 1L);
            FakePlayerSession s = new FakePlayerSession(key, name, dim, cx, cz, vd);
            delivery.openChannel(key);
            coord.onPlayerJoin(s);
            return s;
        }
    }

    private static void req(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FORGE-BRIDGE FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    public static int runAll() {
        passed = 0;
        test01NormalCreateAndEnqueue();
        test02LazyPacketConstructionCapturesLatestMutation();
        test03SameCoordOverwriteRetiresOldTask();
        test04ForgetQueuedCancelsWithoutNetworkOrRedundantForget();
        test05ForgetCommittedPassesVanillaForgetInOrder();
        test06ForgetThenReEnqueueGeneratesNewTokenAndDelivers();
        test07OutOfViewRangeWatchIgnored();
        test08UnloadedAndClosedDimensionRejected();
        test09PositionUpdateReordersPriorityAroundNewFeet();
        test10ZeroDuplicateCommitsAcrossMixedOps();
        System.out.println("FORGE BRIDGE CONTRACT SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void test01NormalCreateAndEnqueue() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B1", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 1, 0, 48 * KiB);

        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        var r2 = h.coord.onChunkWatchRequested(p.sessionKey(), 1, 0, 1);
        req(r1.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED && r1.dispatchToken() == 1L, "r1 enqueue");
        req(r2.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED && r2.dispatchToken() == 2L, "r2 enqueue");
        req(h.coord.taskRegistry().activeCount() == 2 && h.coord.taskRegistry().queuedCount() == 2, "registry=2");
        req(h.packetFactory.builtPackets.isEmpty(), "packet MUST NOT be constructed eagerly at enqueue time");
        pass("FORGE-BRIDGE-01", "Task creation & enqueue assigned monotonic tokens 1, 2 with 0 eager packet builds");
    }

    private static void test02LazyPacketConstructionCapturesLatestMutation() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B2", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        // Chunk mutates twice WHILE waiting in Core queue!
        h.source.mutateChunkData("minecraft:overworld", 0, 0);
        h.source.mutateChunkData("minecraft:overworld", 0, 0);
        req(h.packetFactory.builtPackets.isEmpty(), "still no packet built before tick");

        h.coord.onServerTick(1.0);
        req(h.packetFactory.builtPackets.size() == 1, "exactly 1 packet built lazily on dispatch");
        FakePacketFactory.SnapshotPayload snap = (FakePacketFactory.SnapshotPayload) h.packetFactory.builtPackets.get(0).opaquePayload();
        req(snap.versionAtBuild() == 3, "lazy build must capture latest version=3, got " + snap.versionAtBuild());
        pass("FORGE-BRIDGE-02", "Lazy dispatch-time packet build captured latest mutated chunk version=3");
    }

    private static void test03SameCoordOverwriteRetiresOldTask() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B3", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 2, 2, 40 * KiB);
        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 2, 2, 1);
        var r2 = h.coord.onChunkWatchRequested(p.sessionKey(), 2, 2, 1);
        req(r2.dispatchToken() > r1.dispatchToken(), "new token assigned on overwrite");
        req(h.coord.taskRegistry().activeCount() == 1 && h.coord.taskRegistry().getActive(r1.dispatchToken()) == null,
                "old token retired cleanly from registry");
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.delivery.deliveredPackets.get(0).dispatchToken() == r2.dispatchToken(),
                "only replacement token delivered");
        pass("FORGE-BRIDGE-03", "Same-coord overwrite retired token " + r1.dispatchToken() + " and delivered token " + r2.dispatchToken());
    }

    private static void test04ForgetQueuedCancelsWithoutNetworkOrRedundantForget() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B4", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 3, 3, 40 * KiB);
        var r = h.coord.onChunkWatchRequested(p.sessionKey(), 3, 3, 1);
        var f = h.coord.onChunkForgetRequested(p.sessionKey(), 3, 3);
        req(f.kind() == ForgeLifecycleBridge.ActionKind.CANCELLED_QUEUED && f.dispatchToken() == r.dispatchToken(), "cancelled queued");
        req(h.vanilla.vanillaPassedForgets.isEmpty(), "never-sent queued chunk needs no redundant Forget");
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.isEmpty() && h.coord.taskRegistry().activeCount() == 0, "0 packets sent");
        pass("FORGE-BRIDGE-04", "Forget cancelled queued token " + r.dispatchToken() + " with 0 network sends");
    }

    private static void test05ForgetCommittedPassesVanillaForgetInOrder() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B5", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0); // now committed & IN_FLIGHT!
        req(h.delivery.deliveredPackets.size() == 1, "chunk committed to network");

        var f = h.coord.onChunkForgetRequested(p.sessionKey(), 0, 0);
        req(f.kind() == ForgeLifecycleBridge.ActionKind.FORGET_PASSED_THROUGH, "must pass Forget through after send");
        req(h.vanilla.vanillaPassedForgets.size() == 1 && h.vanilla.vanillaPassedForgets.get(0).contains("0,0"),
                "vanilla Forget emitted strictly AFTER chunk packet");
        pass("FORGE-BRIDGE-05", "Forget on IN_FLIGHT chunk passed through strictly after chunk packet");
    }

    private static void test06ForgetThenReEnqueueGeneratesNewTokenAndDelivers() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B6", "minecraft:overworld", 0, 0, 8);
        h.source.loadChunk("minecraft:overworld", 1, 1, 40 * KiB);
        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 1, 1, 1);
        h.coord.onChunkForgetRequested(p.sessionKey(), 1, 1);
        var r2 = h.coord.onChunkWatchRequested(p.sessionKey(), 1, 1, 1);
        req(r2.kind() == ForgeLifecycleBridge.ActionKind.ENQUEUED && r2.dispatchToken() != r1.dispatchToken(), "new token");
        h.delivery.setAutoCompleteImmediately(true);
        h.coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.delivery.deliveredPackets.get(0).dispatchToken() == r2.dispatchToken(),
                "new token delivered after prior Forget");
        pass("FORGE-BRIDGE-06", "Forget -> Re-enqueue generated fresh token " + r2.dispatchToken() + " and delivered cleanly");
    }

    private static void test07OutOfViewRangeWatchIgnored() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B7", "minecraft:overworld", 0, 0, 4);
        h.source.loadChunk("minecraft:overworld", 50, 50, 40 * KiB);
        var r = h.coord.onChunkWatchRequested(p.sessionKey(), 50, 50, 1);
        req(r.kind() == ForgeLifecycleBridge.ActionKind.IGNORED_STALE, "out-of-range chunk ignored");
        req(h.coord.taskRegistry().activeCount() == 0, "registry empty");
        pass("FORGE-BRIDGE-07", "Out-of-view-range chunk request ignored cleanly");
    }

    private static void test08UnloadedAndClosedDimensionRejected() {
        Harness h = new Harness();
        FakePlayerSession p = h.joinPlayer("B8", "minecraft:the_nether", 0, 0, 8);
        var r1 = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        req(r1.kind() == ForgeLifecycleBridge.ActionKind.IGNORED_STALE, "unloaded chunk ignored");
        h.source.loadChunk("minecraft:the_nether", 0, 0, 40 * KiB);
        h.source.closeDimension("minecraft:the_nether");
        var r2 = h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        req(r2.kind() == ForgeLifecycleBridge.ActionKind.IGNORED_STALE, "closed dimension ignored");
        pass("FORGE-BRIDGE-08", "Unloaded chunk and closed dimension cleanly rejected without enqueue");
    }

    private static void test09PositionUpdateReordersPriorityAroundNewFeet() {
        Harness h = new Harness();
        // Low single-player byte budget (40 KiB) so exactly 1 chunk dispatches per tick
        DefaultForgeDispatchCoordinator coord = new DefaultForgeDispatchCoordinator(
                new FairChunkScheduler.Config(40 * KiB, 1, 40 * KiB, 1, 1, 3, 6, 80, 90, true, 64),
                64, h.exec, h.source, ForgeChunkTaskFactory.defaultFactory(),
                h.packetFactory, h.vanilla, h.delivery, h.fallback);
        PlayerSessionKey key = PlayerSessionKey.fromSeed("B9", 1L);
        FakePlayerSession p = new FakePlayerSession(key, "B9", "minecraft:overworld", 0, 0, 12);
        h.delivery.openChannel(key);
        h.delivery.setAutoCompleteImmediately(true);
        coord.onPlayerJoin(p);

        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.source.loadChunk("minecraft:overworld", 10, 0, 40 * KiB);
        coord.onChunkWatchRequested(key, 0, 0, 1);
        coord.onChunkWatchRequested(key, 10, 0, 1);
        // Move player right onto (10, 0) BEFORE tick!
        coord.onPlayerPositionUpdated(key, 10, 0);
        coord.onServerTick(1.0);
        req(h.delivery.deliveredPackets.size() == 1 && h.delivery.deliveredPackets.get(0).cx() == 10,
                "expected new-feet chunk (10,0) first, got cx=" + h.delivery.deliveredPackets.get(0).cx());
        pass("FORGE-BRIDGE-09", "Position update dynamically reprioritized new-feet chunk (10,0) ahead of old (0,0)");
    }

    private static void test10ZeroDuplicateCommitsAcrossMixedOps() {
        Harness h = new Harness();
        h.delivery.setAutoCompleteImmediately(true);
        FakePlayerSession p = h.joinPlayer("B10", "minecraft:overworld", 0, 0, 8);
        for (int x = -2; x <= 2; x++) {
            h.source.loadChunk("minecraft:overworld", x, 0, 40 * KiB);
            h.coord.onChunkWatchRequested(p.sessionKey(), x, 0, 1);
        }
        // Cancel one, overwrite one, tick to drain
        h.coord.onChunkForgetRequested(p.sessionKey(), -2, 0);
        h.coord.onChunkWatchRequested(p.sessionKey(), 2, 0, 1);
        h.coord.onServerTick(1.0);
        var diag = h.coord.snapshotDiagnostics();
        req(h.delivery.deliveredPackets.size() == 4 && diag.totalCommitted() == 4, "4 unique chunks delivered");
        req(diag.activeRegistryTasks() == 0 && diag.coreTrackerInFlight() == 0, "all tasks settled cleanly");
        pass("FORGE-BRIDGE-10", "Mixed enqueue/forget/overwrite/commit delivered 4 unique chunks with 0 duplicates");
    }
}
