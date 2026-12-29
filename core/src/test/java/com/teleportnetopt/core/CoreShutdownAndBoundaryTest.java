package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P1-01 (Linearizable Shutdown Race) & P1-03 (Strict Read Thread Boundaries) verification
 * directly on com.teleportnetopt.core.AsyncDispatchTracker & FairChunkScheduler.
 *
 * NOTE: Simulated multi-threaded Java ExecutorService test (NOT real Netty EventLoop I/O).
 */
public final class CoreShutdownAndBoundaryTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static int runAll() throws Exception {
        passed = 0;
        System.out.println("=== Core P1-01 Shutdown Race & P1-03 Thread-Boundary Suite ===");
        testShutdownRace01ProducerPausedAfterGateBeforeOffer();
        testShutdownRace02MultiThreadConcurrentPostVsStop();
        testShutdownRace03SustainedLatePostsAfterStop();
        testShutdownRace04AllPreStopAcceptedEventsSettled();
        testShutdownRace05HighConcurrencyShutdownStress();
        testThreadRead01NonAtomicGettersRejectedOffMainThread();
        testThreadRead02ImmutableSnapshotReadableFromWorkerThreads();
        System.out.println("CORE SHUTDOWN & BOUNDARY SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("CORE SHUTDOWN/BOUNDARY FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static FairChunkScheduler.DispatchTransport healthyTransport() {
        return new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(
                    FairChunkScheduler.PlayerState p, PlayerChunkQueue.ChunkTask t) {
                return FairChunkScheduler.DispatchOutcome.ACCEPTED;
            }
        };
    }

    /**
     * SHUTDOWN-RACE-01:
     * Producer thread deterministically pauses AFTER passing the STOP_BIT CAS gate and BEFORE eventInbox.offer().
     * Main thread invokes onServerStop() while producer is paused -> MUST wait for producer to finish offer()
     * before final drain, leaving pendingInboxSize == 0 and that event settled as FUTURE_SUCCEEDED (not lost!).
     */
    private static void testShutdownRace01ProducerPausedAfterGateBeforeOffer() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("SR1", 1L), "SR1");
        long tok1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40 * KiB, 64);
        long tok2 = sched.enqueueChunk(p, "c2", 1, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());
        require(sched.tracker().inFlightCount() == 2 && p.inFlightChunkBytes == 80 * KiB, "expected 2 IN_FLIGHT");

        CountDownLatch producerEnteredHook = new CountDownLatch(1);
        CountDownLatch releaseProducer = new CountDownLatch(1);
        AtomicBoolean observedStoppingBeforeOffer = new AtomicBoolean(false);

        sched.tracker().setPostGateBeforeOfferHookForTest(() -> {
            producerEnteredHook.countDown();
            // Wait until main thread has set STOP_BIT and entered onServerStop() quiescence wait
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!sched.tracker().isServerStopped() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            observedStoppingBeforeOffer.set(sched.tracker().isServerStopped());
            try { releaseProducer.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicBoolean postReturnedTrue = new AtomicBoolean(false);
        Future<?> producerFuture = pool.submit(() -> {
            postReturnedTrue.set(sched.tracker().postFutureSuccess(p.sessionKey, tok1));
        });

        // Wait until producer has PASSED the CAS gate and paused BEFORE offer()
        require(producerEnteredHook.await(5, TimeUnit.SECONDS), "producer never reached hook");

        // Release producer 20ms after main thread starts onServerStop()
        Future<?> releaser = pool.submit(() -> {
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
            releaseProducer.countDown();
        });

        // Main thread calls onServerStop() right now while producer is paused before offer()!
        int settledOnShutdown = sched.onServerStop(List.of(p));

        producerFuture.get(5, TimeUnit.SECONDS);
        releaser.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool shutdown");

        require(observedStoppingBeforeOffer.get(), "producer must observe STOP_BIT set while paused before offer()");
        require(postReturnedTrue.get(), "pre-stop producer must return true");
        require(sched.tracker().pendingInboxSize() == 0, "pendingInboxSize MUST be 0 after onServerStop");
        require(sched.tracker().inFlightCount() == 0, "no unsettled IN_FLIGHT allowed");
        require(p.inFlightChunkBytes == 0, "inFlightChunkBytes must be 0 (no underflow)");
        require(sched.tracker().stateOf(tok1) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED,
                "tok1 accepted before stop MUST be settled as FUTURE_SUCCEEDED, not lost!");
        require(sched.tracker().stateOf(tok2) == AsyncDispatchTracker.TaskState.SETTLED_ON_SHUTDOWN,
                "tok2 with no pre-stop event must be SETTLED_ON_SHUTDOWN");
        require(settledOnShutdown == 1, "exactly 1 remaining token (tok2) settled on shutdown");
        require(sched.tracker().asyncSuccessCount() == 1, "asyncSuccessCount must be 1");
        pass("SHUTDOWN-RACE-01", "Paused producer waited out by quiescence barrier; tok1 settled SUCCEEDED, tok2 SHUTDOWN, inbox=0");
    }

    /** SHUTDOWN-RACE-02: Multiple threads post concurrently while main thread executes onServerStop(). */
    private static void testShutdownRace02MultiThreadConcurrentPostVsStop() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("SR2", 1L), "SR2");
        List<Long> tokens = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            tokens.add(sched.enqueueChunk(p, "c" + i, i % 8, i / 8, 1, 16 * KiB, 128));
        }
        for (int t = 0; t < 4 && !p.queue.isEmpty(); t++) sched.drainTick(List.of(p), 1.0, List.of());
        require(sched.tracker().inFlightCount() == 64, "64 IN_FLIGHT expected");

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            final long tok = tokens.get(i);
            final boolean fail = (i % 3 == 0);
            jobs.add(pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                boolean ok = fail
                        ? sched.tracker().postFutureFailure(p.sessionKey, tok, "io")
                        : sched.tracker().postFutureSuccess(p.sessionKey, tok);
                if (ok) accepted.incrementAndGet();
                else rejected.incrementAndGet();
            }));
        }

        gate.countDown();
        int settledByShutdown = sched.onServerStop(List.of(p));
        for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool shutdown");

        long processedAsync = sched.tracker().asyncSuccessCount() + sched.tracker().asyncFailureCount();
        require(sched.tracker().pendingInboxSize() == 0, "pendingInboxSize MUST be 0");
        require(sched.tracker().inFlightCount() == 0, "inFlightCount MUST be 0");
        require(p.inFlightChunkBytes == 0, "inFlightChunkBytes MUST be 0");
        require(processedAsync == accepted.get(), "every accepted event must be settled: " + processedAsync + " vs " + accepted.get());
        require(processedAsync + settledByShutdown == 64, "total settled must equal 64 (no double settle, no loss)");
        require(sched.tracker().droppedEventsAfterStop() == rejected.get(), "dropped counter matches rejected");
        pass("SHUTDOWN-RACE-02", "4 concurrent threads vs stop: accepted=" + accepted.get()
                + " settledOnStop=" + settledByShutdown + " rejected=" + rejected.get() + " inbox=0");
    }

    /** SHUTDOWN-RACE-03: Sustained late event posts after onServerStop() are all rejected with inbox remaining 0. */
    private static void testShutdownRace03SustainedLatePostsAfterStop() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("SR3", 1L), "SR3");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 32 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());
        sched.onServerStop(List.of(p));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger acceptedAfterStop = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            jobs.add(pool.submit(() -> {
                for (int i = 0; i < 2_500; i++) {
                    if (sched.tracker().postFutureSuccess(p.sessionKey, tok)) acceptedAfterStop.incrementAndGet();
                    if (sched.tracker().postFutureFailure(p.sessionKey, tok, "late")) acceptedAfterStop.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : jobs) f.get(10, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool shutdown");

        require(acceptedAfterStop.get() == 0, "ZERO events may be accepted after stop");
        require(sched.tracker().pendingInboxSize() == 0, "pendingInboxSize must remain 0");
        require(sched.tracker().droppedEventsAfterStop() == 20_000, "all 20,000 late posts counted as dropped");
        pass("SHUTDOWN-RACE-03", "20,000 concurrent post-stop events rejected (accepted=0, inbox=0)");
    }

    /** SHUTDOWN-RACE-04: All events accepted before stop (without prior tick drain) are 100% settled during stop. */
    private static void testShutdownRace04AllPreStopAcceptedEventsSettled() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("SR4", 1L), "SR4");
        List<Long> toks = new ArrayList<>();
        for (int i = 0; i < 30; i++) toks.add(sched.enqueueChunk(p, "c" + i, i, 0, 1, 20 * KiB, 64));
        for (int t = 0; t < 4 && !p.queue.isEmpty(); t++) sched.drainTick(List.of(p), 1.0, List.of());
        require(sched.tracker().inFlightCount() == 30, "30 IN_FLIGHT");

        // Post 20 successes and 10 failures BEFORE stop, without calling drainTick()
        for (int i = 0; i < 20; i++) require(sched.tracker().postFutureSuccess(p.sessionKey, toks.get(i)), "pre-stop ok");
        for (int i = 20; i < 30; i++) require(sched.tracker().postFutureFailure(p.sessionKey, toks.get(i), "err"), "pre-stop fail");

        int remainingSettled = sched.onServerStop(List.of(p));
        require(remainingSettled == 0, "all 30 should already settle via pre-stop events, got " + remainingSettled);
        require(sched.tracker().pendingInboxSize() == 0, "inbox empty");
        require(sched.tracker().asyncSuccessCount() == 20 && sched.tracker().asyncFailureCount() == 10,
                "all 30 pre-stop events settled cleanly");
        require(p.inFlightChunkBytes == 0 && p.asyncWriteFailures == 10, "exact byte & failure accounting");
        pass("SHUTDOWN-RACE-04", "All 30 pre-stop accepted events (20 ok, 10 fail) settled cleanly with 0 loss");
    }

    /** SHUTDOWN-RACE-05: 200-round high-concurrency shutdown stress test (8 producer threads vs main-thread stop). */
    private static void testShutdownRace05HighConcurrencyShutdownStress() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        final int rounds = 200;
        long totalAccepted = 0;
        long totalRejected = 0;
        long totalShutdownSettled = 0;

        for (int r = 0; r < rounds; r++) {
            FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(
                    PlayerSessionKey.fromSeed("Stress" + r, 1L), "Stress" + r);
            List<Long> toks = new ArrayList<>(32);
            for (int i = 0; i < 32; i++) toks.add(sched.enqueueChunk(p, "s" + i, i % 8, i / 8, 1, 12 * KiB, 64));
            sched.drainTick(List.of(p), 1.0, List.of());
            int inFlightInitial = sched.tracker().inFlightCount();

            CountDownLatch gate = new CountDownLatch(1);
            AtomicLong roundAccepted = new AtomicLong();
            AtomicLong roundRejected = new AtomicLong();
            List<Future<?>> jobs = new ArrayList<>(8);
            for (int w = 0; w < 8; w++) {
                final int workerId = w;
                jobs.add(pool.submit(() -> {
                    try { gate.await(); } catch (InterruptedException ignored) {}
                    // Each worker posts both distinct and duplicate callbacks to stress idempotency + shutdown
                    for (int k = 0; k < 8; k++) {
                        long tok = toks.get((workerId * 4 + k) % toks.size());
                        boolean ok = (k % 2 == 0)
                                ? sched.tracker().postFutureSuccess(p.sessionKey, tok)
                                : sched.tracker().postFutureFailure(p.sessionKey, tok, "stress-err");
                        if (ok) roundAccepted.incrementAndGet();
                        else roundRejected.incrementAndGet();
                    }
                }));
            }
            gate.countDown();
            if ((r & 1) == 1) Thread.yield();
            int settledOnStop = sched.onServerStop(List.of(p));
            for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);

            // Hard assertions on EVERY single one of the 200 stress rounds
            require(sched.tracker().pendingInboxSize() == 0, "round " + r + ": pendingInboxSize != 0");
            require(sched.tracker().inFlightCount() == 0, "round " + r + ": leaked IN_FLIGHT");
            require(p.inFlightChunkBytes == 0, "round " + r + ": non-zero inFlightChunkBytes");
            long terminalFromAsync = sched.tracker().asyncSuccessCount() + sched.tracker().asyncFailureCount();
            long duplicatesIgnored = sched.tracker().lateOrDuplicateCallbackIgnoredCount();
            require(terminalFromAsync + duplicatesIgnored == roundAccepted.get(),
                    "round " + r + ": accepted event accounting mismatch ("
                            + (terminalFromAsync + duplicatesIgnored) + " vs " + roundAccepted.get() + ")");
            require(terminalFromAsync + settledOnStop == inFlightInitial,
                    "round " + r + ": unique token settlement mismatch ("
                            + (terminalFromAsync + settledOnStop) + " vs " + inFlightInitial + ")");
            require(sched.tracker().droppedEventsAfterStop() == roundRejected.get(),
                    "round " + r + ": dropped counter mismatch");

            totalAccepted += roundAccepted.get();
            totalRejected += roundRejected.get();
            totalShutdownSettled += settledOnStop;
        }
        pool.shutdown();
        require(pool.awaitTermination(10, TimeUnit.SECONDS), "stress pool shutdown");
        pass("SHUTDOWN-RACE-05", "200 rounds x 8 threads stress passed: accepted=" + totalAccepted
                + ", rejected=" + totalRejected + ", settledOnStop=" + totalShutdownSettled + ", inbox=0 always");
    }

    /** THREAD-READ-01 (P1-03): Every non-atomic mutable getter MUST throw IllegalStateException off main thread. */
    private static void testThreadRead01NonAtomicGettersRejectedOffMainThread() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("TR1", 1L), "TR1");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        List<Runnable> mainThreadOnlyReads = List.of(
                () -> sched.tracker().queuedRecordCount(),
                () -> sched.tracker().inFlightCount(),
                () -> sched.tracker().historySize(),
                () -> sched.tracker().totalRegistered(),
                () -> sched.tracker().totalCommittedInFlight(),
                () -> sched.tracker().asyncSuccessCount(),
                () -> sched.tracker().asyncFailureCount(),
                () -> sched.tracker().lateOrDuplicateCallbackIgnoredCount(),
                () -> sched.tracker().disconnectRaceSettledCount(),
                () -> sched.tracker().shutdownSettledCount(),
                () -> sched.tracker().historyEvictedCount(),
                () -> sched.tracker().stateOf(tok),
                () -> sched.tracker().inFlightStatesFor(p.sessionKey),
                () -> sched.tracker().expectedInFlightBytesFor(p.sessionKey)
        );

        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Integer> blockedCount = worker.submit(() -> {
            int blocked = 0;
            for (Runnable r : mainThreadOnlyReads) {
                try {
                    r.run();
                } catch (IllegalStateException expected) {
                    blocked++;
                }
            }
            return blocked;
        });
        int blocked = blockedCount.get(5, TimeUnit.SECONDS);
        worker.shutdown();
        require(worker.awaitTermination(5, TimeUnit.SECONDS), "worker shutdown");
        require(blocked == mainThreadOnlyReads.size(),
                "expected all " + mainThreadOnlyReads.size() + " off-thread reads blocked, got " + blocked);
        pass("THREAD-READ-01", "All " + blocked + "/" + mainThreadOnlyReads.size() + " non-atomic getters rejected off main thread");
    }

    /** THREAD-READ-02 (P1-03): Cross-thread monitoring safely reads immutable TrackerMetricsSnapshot. */
    private static void testThreadRead02ImmutableSnapshotReadableFromWorkerThreads() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("TR2", 1L), "TR2");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        ExecutorService monitorPool = Executors.newFixedThreadPool(2);
        Future<AsyncDispatchTracker.TrackerMetricsSnapshot> snap1 = monitorPool.submit(() -> sched.tracker().snapshotMetrics());
        AsyncDispatchTracker.TrackerMetricsSnapshot s1 = snap1.get(5, TimeUnit.SECONDS);
        require(!s1.serverStopped() && s1.inFlightCount() == 1 && s1.totalCommittedInFlight() == 1,
                "snapshot 1 mismatch: " + s1);

        sched.tracker().postFutureSuccess(p.sessionKey, tok);
        sched.drainTick(List.of(p), 1.0, List.of());
        Future<AsyncDispatchTracker.TrackerMetricsSnapshot> snap2 = monitorPool.submit(() -> sched.tracker().snapshotMetrics());
        AsyncDispatchTracker.TrackerMetricsSnapshot s2 = snap2.get(5, TimeUnit.SECONDS);
        require(s2.inFlightCount() == 0 && s2.asyncSuccessCount() == 1 && s2.acceptedEventsBeforeStop() == 1,
                "snapshot 2 mismatch: " + s2);

        monitorPool.shutdown();
        require(monitorPool.awaitTermination(5, TimeUnit.SECONDS), "monitor pool shutdown");
        pass("THREAD-READ-02", "Cross-thread monitoring safely observed immutable TrackerMetricsSnapshot transitions");
    }
}
