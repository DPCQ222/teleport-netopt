package drrmodel;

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
 * P1-01 (Shutdown Race) & P1-03 (Read Thread Boundary) verification suite on ReferenceScheduler / AsyncDispatchTracker.
 *
 * NOTE: Uses real Java multi-threaded ExecutorService (simulated EventLoop threads), NOT real Netty I/O.
 */
public final class ShutdownRaceAndBoundarySuite {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== Teleport NetOpt v2.2.4 Reference Shutdown Race & Read-Boundary Suite ===");
        System.out.println("NOTE: Simulated multi-threaded ExecutorService test (NOT real Netty EventLoop I/O).");
        testShutdownRace01();
        testShutdownRace02();
        testShutdownRace03();
        testShutdownRace04();
        testShutdownRace05();
        testThreadBoundaryReads();
        System.out.println("ALL " + passed + " REFERENCE SHUTDOWN-RACE & BOUNDARY TESTS PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void pass(String id, String msg) {
        passed++;
        System.out.println("[PASS] " + id + ": " + msg);
    }

    private static void testShutdownRace01() throws Exception {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefSR1");
        long t1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40 * KiB, 64);
        long t2 = sched.enqueueChunk(p, "c2", 1, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicBoolean sawStopped = new AtomicBoolean();
        sched.tracker().setPostGateBeforeOfferHookForTest(() -> {
            entered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!sched.tracker().isServerStopped() && System.nanoTime() < deadline) Thread.onSpinWait();
            sawStopped.set(sched.tracker().isServerStopped());
            try { resume.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicBoolean ok = new AtomicBoolean();
        Future<?> prod = pool.submit(() -> ok.set(sched.tracker().postFutureSuccess(p.sessionKey, t1)));
        require(entered.await(5, TimeUnit.SECONDS), "producer entered hook");
        Future<?> rel = pool.submit(() -> {
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
            resume.countDown();
        });

        int settled = sched.onServerStop(List.of(p));
        prod.get(5, TimeUnit.SECONDS);
        rel.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "shutdown");

        require(sawStopped.get() && ok.get(), "pre-stop producer linearized cleanly");
        require(sched.tracker().pendingInboxSize() == 0 && sched.tracker().inFlightCount() == 0, "clean stop");
        require(p.inFlightChunkBytes == 0 && settled == 1, "exact settlement");
        require(sched.tracker().stateOf(t1) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "t1 SUCCEEDED");
        require(sched.tracker().stateOf(t2) == AsyncDispatchTracker.TaskState.SETTLED_ON_SHUTDOWN, "t2 SHUTDOWN");
        pass("REF-SHUTDOWN-RACE-01", "Deterministic paused producer waited out; inbox=0, t1 SUCCEEDED, t2 SHUTDOWN");
    }

    private static void testShutdownRace02() throws Exception {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefSR2");
        List<Long> toks = new ArrayList<>();
        for (int i = 0; i < 48; i++) toks.add(sched.enqueueChunk(p, "c" + i, i % 8, i / 8, 1, 16 * KiB, 128));
        for (int t = 0; t < 4 && !p.queue.isEmpty(); t++) sched.drainTick(List.of(p), 1.0);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger acc = new AtomicInteger(), rej = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (long tok : toks) {
            jobs.add(pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                if (sched.tracker().postFutureSuccess(p.sessionKey, tok)) acc.incrementAndGet();
                else rej.incrementAndGet();
            }));
        }
        gate.countDown();
        int settled = sched.onServerStop(List.of(p));
        for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool");

        require(sched.tracker().pendingInboxSize() == 0 && sched.tracker().inFlightCount() == 0, "clean");
        require(sched.tracker().asyncSuccessCount() == acc.get(), "all accepted settled");
        require(acc.get() + settled == 48 && sched.tracker().droppedEventsAfterStop() == rej.get(), "exact sum");
        pass("REF-SHUTDOWN-RACE-02", "Concurrent 4-thread post vs stop: acc=" + acc.get() + " stop=" + settled + " rej=" + rej.get());
    }

    private static void testShutdownRace03() throws Exception {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefSR3");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0);
        sched.onServerStop(List.of(p));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger lateOk = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            jobs.add(pool.submit(() -> {
                for (int i = 0; i < 1000; i++) {
                    if (sched.tracker().postFutureSuccess(p.sessionKey, tok)) lateOk.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool");
        require(lateOk.get() == 0 && sched.tracker().pendingInboxSize() == 0 && sched.tracker().droppedEventsAfterStop() == 4000,
                "post-stop rejection failed");
        pass("REF-SHUTDOWN-RACE-03", "4,000 post-stop events rejected with inbox=0");
    }

    private static void testShutdownRace04() {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefSR4");
        List<Long> toks = new ArrayList<>();
        for (int i = 0; i < 20; i++) toks.add(sched.enqueueChunk(p, "c" + i, i, 0, 1, 20 * KiB, 64));
        for (int t = 0; t < 4 && !p.queue.isEmpty(); t++) sched.drainTick(List.of(p), 1.0);
        for (long tok : toks) require(sched.tracker().postFutureSuccess(p.sessionKey, tok), "pre-stop accepted");
        int settled = sched.onServerStop(List.of(p));
        require(settled == 0 && sched.tracker().asyncSuccessCount() == 20 && sched.tracker().pendingInboxSize() == 0,
                "all 20 pre-stop events settled cleanly");
        pass("REF-SHUTDOWN-RACE-04", "All 20 pre-stop accepted events drained & settled during stop");
    }

    private static void testShutdownRace05() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicLong totalAcc = new AtomicLong(), totalRej = new AtomicLong();
        for (int r = 0; r < 100; r++) {
            ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                    ReferenceScheduler.healthySink(), new InvariantChecker());
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefStr" + r);
            List<Long> toks = new ArrayList<>();
            for (int i = 0; i < 24; i++) toks.add(sched.enqueueChunk(p, "s" + i, i % 6, i / 6, 1, 16 * KiB, 64));
            sched.drainTick(List.of(p), 1.0);
            int initInFl = sched.tracker().inFlightCount();

            CountDownLatch gate = new CountDownLatch(1);
            AtomicLong rAcc = new AtomicLong(), rRej = new AtomicLong();
            List<Future<?>> jobs = new ArrayList<>();
            for (int w = 0; w < 8; w++) {
                final int wid = w;
                jobs.add(pool.submit(() -> {
                    try { gate.await(); } catch (InterruptedException ignored) {}
                    for (int k = 0; k < 6; k++) {
                        long tok = toks.get((wid * 3 + k) % toks.size());
                        if (sched.tracker().postFutureSuccess(p.sessionKey, tok)) rAcc.incrementAndGet();
                        else rRej.incrementAndGet();
                    }
                }));
            }
            gate.countDown();
            int settled = sched.onServerStop(List.of(p));
            for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);

            require(sched.tracker().pendingInboxSize() == 0 && sched.tracker().inFlightCount() == 0, "clean");
            require(p.inFlightChunkBytes == 0, "zero inFlight bytes");
            long done = sched.tracker().asyncSuccessCount() + sched.tracker().asyncFailureCount();
            require(done + sched.tracker().lateOrDuplicateCallbackIgnoredCount() == rAcc.get(), "acc exact");
            require(done + settled == initInFl, "unique settlement exact");
            totalAcc.addAndGet(rAcc.get());
            totalRej.addAndGet(rRej.get());
        }
        pool.shutdown();
        require(pool.awaitTermination(10, TimeUnit.SECONDS), "pool");
        pass("REF-SHUTDOWN-RACE-05", "100 rounds x 8 threads passed (acc=" + totalAcc.get() + ", rej=" + totalRej.get() + ", inbox=0)");
    }

    private static void testThreadBoundaryReads() throws Exception {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("RefTB");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0);

        List<Runnable> disallowed = List.of(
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
                () -> sched.tracker().forgetWhileInFlightCount(),
                () -> sched.tracker().historyEvictedCount(),
                () -> sched.tracker().stateOf(tok),
                () -> sched.tracker().sessionOfInFlight(tok),
                () -> sched.tracker().inFlightStatesFor(p.sessionKey),
                () -> sched.tracker().expectedInFlightBytesFor(p.sessionKey)
        );

        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Boolean> ok = worker.submit(() -> {
            for (Runnable r : disallowed) {
                try {
                    r.run();
                    return false;
                } catch (IllegalStateException expected) {
                    // blocked as required
                }
            }
            AsyncDispatchTracker.TrackerMetricsSnapshot snap = sched.tracker().snapshotMetrics();
            return !snap.serverStopped() && snap.inFlightCount() == 1 && snap.totalCommittedInFlight() == 1;
        });
        require(ok.get(5, TimeUnit.SECONDS), "thread read boundary check failed");
        worker.shutdown();
        require(worker.awaitTermination(5, TimeUnit.SECONDS), "worker");
        pass("REF-THREAD-READ", "All 16 non-atomic getters blocked off main thread; immutable snapshotMetrics() succeeded");
    }
}
