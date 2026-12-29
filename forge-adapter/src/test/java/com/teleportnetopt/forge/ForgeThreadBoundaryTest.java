package com.teleportnetopt.forge;

import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.chunk.ForgeChunkTask;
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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** FORGE-THREAD-01 .. FORGE-THREAD-08: Strict Server-Thread ownership & concurrent EventLoop boundary tests. */
public final class ForgeThreadBoundaryTest {
    private static final long KiB = 1024L;
    private static int passed = 0;

    private static final class Harness {
        final FakeForgeThreadExecutor exec = new FakeForgeThreadExecutor();
        final FakeForgeChunkSource source = new FakeForgeChunkSource(exec);
        final FakePacketFactory packetFactory = new FakePacketFactory(exec, source);
        final FakeVanillaStateBridge vanilla = new FakeVanillaStateBridge(exec, source);
        final FakeChunkDeliveryPort delivery = new FakeChunkDeliveryPort();
        final DefaultForgeFallbackController fallback = new DefaultForgeFallbackController(exec, 50);
        final DefaultForgeDispatchCoordinator coord = new DefaultForgeDispatchCoordinator(
                FairChunkScheduler.Config.defaultsKiB(), 128, exec, source,
                ForgeChunkTaskFactory.defaultFactory(), packetFactory, vanilla, delivery, fallback);

        FakePlayerSession join(String name) {
            PlayerSessionKey key = PlayerSessionKey.fromSeed(name, 1L);
            FakePlayerSession s = new FakePlayerSession(key, name, "minecraft:overworld", 0, 0, 12);
            delivery.openChannel(key);
            coord.onPlayerJoin(s);
            return s;
        }
    }

    private static void req(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FORGE-THREAD FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static boolean expectsIllegalStateOffThread(Runnable action) throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor(r -> new Thread(r, "Netty-EventLoop-Sim"));
        try {
            return single.submit(() -> {
                try {
                    action.run();
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            }).get(5, TimeUnit.SECONDS);
        } finally {
            single.shutdown();
        }
    }

    public static int runAll() throws Exception {
        passed = 0;
        test01OffThreadLifecycleBridgeRejected();
        test02OffThreadChunkSourceAndPacketFactoryRejected();
        test03OffThreadRegistriesAndVanillaBridgeRejected();
        test04OffThreadFallbackMutationRejectedVolatileReadAllowed();
        test05EventLoopCallbackEntersInboxWithoutMutatingMainState();
        test06MultiThreadEventLoopStormInterleavedWithServerTicks();
        test07ConcurrentCallbacksRacingWithServerStopLinearizable();
        test08ThreadExecutorCrossThreadQueueAndShutdownRejection();
        System.out.println("FORGE THREAD BOUNDARY SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void test01OffThreadLifecycleBridgeRejected() throws Exception {
        Harness h = new Harness();
        FakePlayerSession p = h.join("T1");
        req(expectsIllegalStateOffThread(() -> h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1)), "watch off-thread");
        req(expectsIllegalStateOffThread(() -> h.coord.onChunkForgetRequested(p.sessionKey(), 0, 0)), "forget off-thread");
        req(expectsIllegalStateOffThread(() -> h.coord.onServerTick(1.0)), "tick off-thread");
        req(expectsIllegalStateOffThread(() -> h.coord.onDimensionSwitchOrRespawn(p.sessionKey(), "minecraft:the_end", 0, 0)), "dim off-thread");
        pass("FORGE-THREAD-01", "All 4 ForgeLifecycleBridge entrypoints blocked off Server Thread with IllegalStateException");
    }

    private static void test02OffThreadChunkSourceAndPacketFactoryRejected() throws Exception {
        Harness h = new Harness();
        FakePlayerSession p = h.join("T2");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        ForgeChunkTask task = new ForgeChunkTask(p.sessionKey(), "minecraft:overworld", 0, 0, 1, 40 * KiB, 0L);
        task.bindDispatchToken(1L);

        req(expectsIllegalStateOffThread(() -> h.source.checkAvailability("minecraft:overworld", 0, 0)), "chunkSource off-thread");
        req(expectsIllegalStateOffThread(() -> h.packetFactory.buildPacket(p, task)), "packetFactory off-thread");
        pass("FORGE-THREAD-02", "Cross-thread LevelChunk/ChunkSource & PacketFactory access strictly blocked");
    }

    private static void test03OffThreadRegistriesAndVanillaBridgeRejected() throws Exception {
        Harness h = new Harness();
        FakePlayerSession p = h.join("T3");
        req(expectsIllegalStateOffThread(() -> h.coord.taskRegistry().activeCount()), "taskRegistry off-thread");
        req(expectsIllegalStateOffThread(() -> h.coord.sessionRegistry().activeSessionCount()), "sessionRegistry off-thread");
        req(expectsIllegalStateOffThread(() -> h.vanilla.isChunkInVanillaViewRange(p, 0, 0)), "vanillaBridge off-thread");
        req(expectsIllegalStateOffThread(() -> h.coord.snapshotDiagnostics()), "diagnostics off-thread");
        pass("FORGE-THREAD-03", "Registries, VanillaStateBridge, and Diagnostics strictly blocked off Server Thread");
    }

    private static void test04OffThreadFallbackMutationRejectedVolatileReadAllowed() throws Exception {
        Harness h = new Harness();
        req(expectsIllegalStateOffThread(() -> h.fallback.handleFailure(
                ForgeFallbackController.FallbackTrigger.NETTY_ADAPTER_UNAVAILABLE, null, "bad-thread")),
                "fallback mutation must fail off-thread");

        ExecutorService single = Executors.newSingleThreadExecutor(r -> new Thread(r, "Monitor-Thread"));
        try {
            ForgeFallbackController.OperatingMode m = single.submit(h.fallback::mode).get(5, TimeUnit.SECONDS);
            req(m == ForgeFallbackController.OperatingMode.ACTIVE, "volatile mode() read must succeed off-thread");
        } finally {
            single.shutdown();
        }
        pass("FORGE-THREAD-04", "FallbackController mutation blocked off-thread while volatile mode() read succeeded");
    }

    private static void test05EventLoopCallbackEntersInboxWithoutMutatingMainState() throws Exception {
        Harness h = new Harness();
        FakePlayerSession p = h.join("T5");
        h.source.loadChunk("minecraft:overworld", 0, 0, 40 * KiB);
        h.coord.onChunkWatchRequested(p.sessionKey(), 0, 0, 1);
        h.coord.onServerTick(1.0);
        var pending = h.delivery.pollPending();

        ExecutorService el = Executors.newSingleThreadExecutor(r -> new Thread(r, "Netty-EventLoop-5"));
        try {
            el.submit(() -> pending.callback().onSuccess()).get(5, TimeUnit.SECONDS);
        } finally {
            el.shutdown();
        }
        // Before Server Thread drains: inbox == 1, taskRegistry still has 1 IN_FLIGHT (untouched off-thread!)
        req(h.coord.coreTracker().pendingInboxSize() == 1 && h.coord.taskRegistry().inFlightCount() == 1,
                "EventLoop must only enqueue MPSC inbox");
        h.coord.onServerTick(1.0);
        req(h.coord.coreTracker().pendingInboxSize() == 0 && h.coord.taskRegistry().activeCount() == 0,
                "Server Thread settled event cleanly");
        pass("FORGE-THREAD-05", "Off-thread EventLoop callback queued into MPSC inbox and settled strictly on Server Thread");
    }

    private static void test06MultiThreadEventLoopStormInterleavedWithServerTicks() throws Exception {
        Harness h = new Harness();
        FakePlayerSession p = h.join("T6");
        for (int i = 0; i < 60; i++) {
            h.source.loadChunk("minecraft:overworld", i & 7, i >>> 3, 20 * KiB);
            h.coord.onChunkWatchRequested(p.sessionKey(), i & 7, i >>> 3, 1);
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> futures = new ArrayList<>();
        for (int tick = 0; tick < 10; tick++) {
            h.coord.onServerTick(1.0);
            List<FakeChunkDeliveryPort.PendingDelivery> batch = h.delivery.drainAllPending();
            for (var d : batch) {
                futures.add(pool.submit(() -> {
                    d.callback().onSuccess();
                    d.callback().onSuccess(); // duplicate storm!
                }));
            }
        }
        for (Future<?> f : futures) f.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        h.coord.onServerTick(1.0);

        req(h.coord.taskRegistry().activeCount() == 0 && h.coord.coreTracker().inFlightCount() == 0,
                "all 60 tasks settled cleanly under 4-thread duplicate storm");
        req(h.coord.coreTracker().asyncSuccessCount() == 60, "exactly 60 successes");
        req(h.coord.coreTracker().lateOrDuplicateCallbackIgnoredCount() == 60, "exactly 60 duplicates ignored");
        pass("FORGE-THREAD-06", "4-thread EventLoop storm (60 ok + 60 dups) interleaved with Server ticks: 0 leaks/deadlocks");
    }

    private static void test07ConcurrentCallbacksRacingWithServerStopLinearizable() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        long totalAsync = 0;
        long totalStop = 0;
        for (int r = 0; r < 40; r++) {
            Harness h = new Harness();
            FakePlayerSession p = h.join("T7_" + r);
            for (int i = 0; i < 16; i++) {
                h.source.loadChunk("minecraft:overworld", i & 3, i >>> 2, 16 * KiB);
                h.coord.onChunkWatchRequested(p.sessionKey(), i & 3, i >>> 2, 1);
            }
            h.coord.onServerTick(1.0);
            List<FakeChunkDeliveryPort.PendingDelivery> batch = h.delivery.drainAllPending();
            req(batch.size() == 16, "expected 16 IN_FLIGHT");

            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> workers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                final int wi = w;
                workers.add(pool.submit(() -> {
                    try { go.await(); } catch (InterruptedException ignored) {}
                    for (int i = wi; i < batch.size(); i += 4) {
                        if ((i & 1) == 0) batch.get(i).callback().onSuccess();
                        else batch.get(i).callback().onFailure("race-io");
                    }
                }));
            }
            go.countDown();
            if ((r & 1) == 1) Thread.yield();
            int stopSettled = h.coord.onServerStopping();
            for (Future<?> f : workers) f.get(5, TimeUnit.SECONDS);

            long asyncSettled = h.coord.coreTracker().asyncSuccessCount() + h.coord.coreTracker().asyncFailureCount();
            req(h.coord.coreTracker().pendingInboxSize() == 0, "inbox must be 0 after stop");
            req(h.coord.coreTracker().inFlightCount() == 0 && h.coord.taskRegistry().activeCount() == 0, "0 leaks");
            req(asyncSettled + stopSettled == 16, "conservation mismatch: " + asyncSettled + "+" + stopSettled);
            totalAsync += asyncSettled;
            totalStop += stopSettled;
        }
        pool.shutdown();
        pass("FORGE-THREAD-07", "40 rounds concurrent EventLoop vs onServerStopping linearizable (async="
                + totalAsync + ", stopSettled=" + totalStop + ", inbox=0 always)");
    }

    private static void test08ThreadExecutorCrossThreadQueueAndShutdownRejection() throws Exception {
        FakeForgeThreadExecutor exec = new FakeForgeThreadExecutor();
        AtomicInteger ranOnServer = new AtomicInteger();
        ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "Worker-8"));
        try {
            boolean accepted = worker.submit(() -> exec.executeOnServerThread(() -> {
                exec.assertServerThread("queued-task");
                ranOnServer.incrementAndGet();
            })).get(5, TimeUnit.SECONDS);
            req(accepted, "pre-shutdown submit accepted");
            req(exec.drainPendingOnServerThread() == 1 && ranOnServer.get() == 1, "drained on Server Thread");

            exec.markShutdown();
            boolean postStopAccepted = worker.submit(() -> exec.executeOnServerThread(ranOnServer::incrementAndGet))
                    .get(5, TimeUnit.SECONDS);
            req(!postStopAccepted && ranOnServer.get() == 1, "post-shutdown submit rejected");
        } finally {
            worker.shutdown();
        }
        pass("FORGE-THREAD-08", "ForgeThreadExecutor drained cross-thread task on Server Thread and rejected post-stop submits");
    }
}
