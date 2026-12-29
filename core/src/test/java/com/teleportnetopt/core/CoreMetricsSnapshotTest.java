package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * P2 (v2.2.5): Metrics Snapshot Consistency Semantics Suite (METRICS-01 .. METRICS-05).
 *
 * NOTE: Does NOT use java.lang.reflect in Core main source; test checks record immutability without reflection!
 */
public final class CoreMetricsSnapshotTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static int runAll() throws Exception {
        passed = 0;
        System.out.println("=== Core P2 Metrics Snapshot Semantics Suite (METRICS-01 .. 05) ===");
        testMetrics01CrossThreadWeakAndLastPublishedRead();
        testMetrics02ConcurrentPublishAsyncEventsAndMonitoring();
        testMetrics03PreAndPostShutdownSnapshotSemantics();
        testMetrics04SnapshotDeepImmutability();
        testMetrics05WeakSnapshotNonAtomicSkewIsExplicitAndHonest();
        System.out.println("CORE METRICS SNAPSHOT SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("METRICS TEST FAILED: " + msg);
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

    /** METRICS-01: Cross-thread weak & lastPublished reads succeed; main-thread consistent snapshot rejects off-thread. */
    private static void testMetrics01CrossThreadWeakAndLastPublishedRead() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("M1", 1L), "M1");
        sched.enqueueChunk(p, "c0", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        AsyncDispatchTracker.TrackerMetricsSnapshot mt = sched.tracker().snapshotMainThreadConsistent();
        require(mt.consistency() == AsyncDispatchTracker.SnapshotConsistency.MAIN_THREAD_CONSISTENT, "expected MAIN_THREAD_CONSISTENT");
        require(mt.inFlightCount() == 1 && mt.totalCommittedInFlight() == 1, "main-thread counts mismatch");

        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Boolean> ok = worker.submit(() -> {
            AsyncDispatchTracker.TrackerMetricsSnapshot weak = sched.tracker().snapshotWeaklyConsistent();
            AsyncDispatchTracker.TrackerMetricsSnapshot alias = sched.tracker().snapshotMetrics();
            AsyncDispatchTracker.TrackerMetricsSnapshot lastPub = sched.tracker().lastPublishedMainThreadSnapshot();

            boolean mainThreadRejected = false;
            try {
                sched.tracker().snapshotMainThreadConsistent();
            } catch (IllegalStateException expected) {
                mainThreadRejected = true;
            }
            return weak.consistency() == AsyncDispatchTracker.SnapshotConsistency.WEAKLY_CONSISTENT
                    && alias.consistency() == AsyncDispatchTracker.SnapshotConsistency.WEAKLY_CONSISTENT
                    && lastPub.consistency() == AsyncDispatchTracker.SnapshotConsistency.MAIN_THREAD_CONSISTENT
                    && weak.inFlightCount() == 1
                    && lastPub.publishEpoch() == mt.publishEpoch()
                    && mainThreadRejected;
        });
        require(ok.get(5, TimeUnit.SECONDS), "cross-thread snapshot semantics check failed");
        worker.shutdown();
        require(worker.awaitTermination(5, TimeUnit.SECONDS), "worker shutdown");
        pass("METRICS-01", "Cross-thread weak/lastPublished reads succeeded; snapshotMainThreadConsistent rejected off-thread");
    }

    /** METRICS-02: Concurrent snapshot publication, async producer posts, and multi-thread monitoring reads. */
    private static void testMetrics02ConcurrentPublishAsyncEventsAndMonitoring() throws Exception {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("M2", 1L), "M2");
        List<Long> tokens = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            tokens.add(sched.enqueueChunk(p, "c" + i, i % 10, i / 10, 1, 16 * KiB, 128));
        }
        for (int t = 0; t < 4 && !p.queue.isEmpty(); t++) sched.drainTick(List.of(p), 1.0, List.of());
        require(sched.tracker().inFlightCount() == 80, "expected 80 IN_FLIGHT");

        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch gate = new CountDownLatch(1);

        // 2 monitor threads continuously reading both weak & lastPublished snapshots
        List<Future<Integer>> monitors = new ArrayList<>();
        for (int m = 0; m < 2; m++) {
            monitors.add(pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                long prevEpoch = 0L;
                long prevSuccess = 0L;
                int reads = 0;
                while (running.get()) {
                    AsyncDispatchTracker.TrackerMetricsSnapshot weak = sched.tracker().snapshotWeaklyConsistent();
                    AsyncDispatchTracker.TrackerMetricsSnapshot pub = sched.tracker().lastPublishedMainThreadSnapshot();
                    require(weak.consistency() == AsyncDispatchTracker.SnapshotConsistency.WEAKLY_CONSISTENT, "weak tag");
                    require(pub.consistency() == AsyncDispatchTracker.SnapshotConsistency.MAIN_THREAD_CONSISTENT, "pub tag");
                    require(pub.publishEpoch() >= prevEpoch, "publishEpoch regressed");
                    require(pub.asyncSuccessCount() >= prevSuccess, "asyncSuccessCount regressed");
                    require(weak.inFlightCount() >= 0 && weak.pendingInboxSize() >= 0, "negative gauge");
                    prevEpoch = pub.publishEpoch();
                    prevSuccess = pub.asyncSuccessCount();
                    reads++;
                }
                return reads;
            }));
        }

        // 2 producer threads posting async completions concurrently
        List<Future<?>> producers = new ArrayList<>();
        for (int w = 0; w < 2; w++) {
            final int start = w * 40;
            producers.add(pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                for (int i = start; i < start + 40; i++) {
                    sched.tracker().postFutureSuccess(p.sessionKey, tokens.get(i));
                }
            }));
        }

        gate.countDown();
        for (int t = 0; t < 20; t++) {
            sched.drainTick(List.of(p), 1.0, List.of());
            if (sched.tracker().inFlightCount() == 0) break;
            Thread.sleep(2);
        }
        for (Future<?> f : producers) f.get(5, TimeUnit.SECONDS);
        sched.drainTick(List.of(p), 1.0, List.of());
        running.set(false);
        int totalMonitorReads = 0;
        for (Future<Integer> mf : monitors) totalMonitorReads += mf.get(5, TimeUnit.SECONDS);
        pool.shutdown();
        require(pool.awaitTermination(5, TimeUnit.SECONDS), "pool shutdown");

        AsyncDispatchTracker.TrackerMetricsSnapshot fin = sched.tracker().snapshotMainThreadConsistent();
        require(fin.inFlightCount() == 0 && fin.asyncSuccessCount() == 80 && fin.pendingInboxSize() == 0,
                "final state mismatch: " + fin);
        require(totalMonitorReads > 0, "monitors must have executed reads");
        pass("METRICS-02", "Concurrent publish + async posts + " + totalMonitorReads + " monitor reads stayed monotonic & race-free");
    }

    /** METRICS-03: Pre-stop vs post-stop snapshot semantics (quiescence & post-stop late drop visibility). */
    private static void testMetrics03PreAndPostShutdownSnapshotSemantics() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("M3", 1L), "M3");
        long t1 = sched.enqueueChunk(p, "a", 0, 0, 1, 40 * KiB, 64);
        long t2 = sched.enqueueChunk(p, "b", 1, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        AsyncDispatchTracker.TrackerMetricsSnapshot pre = sched.tracker().snapshotMainThreadConsistent();
        require(!pre.serverStopped() && pre.inFlightCount() == 2 && pre.shutdownSettledCount() == 0, "pre-stop mismatch");

        sched.tracker().postFutureSuccess(p.sessionKey, t1);
        sched.onServerStop(List.of(p));

        AsyncDispatchTracker.TrackerMetricsSnapshot postMt = sched.tracker().snapshotMainThreadConsistent();
        require(postMt.serverStopped(), "post-stop must report serverStopped=true");
        require(postMt.inFlightCount() == 0 && postMt.queuedRecordCount() == 0 && postMt.pendingInboxSize() == 0,
                "post-stop active counts must be 0");
        require(postMt.asyncSuccessCount() == 1 && postMt.shutdownSettledCount() == 1,
                "t1 SUCCEEDED + t2 SHUTDOWN expected: " + postMt);

        // Late post after stop: weak snapshot reflects live droppedEventsAfterStop while main-thread settled counts stay frozen
        require(!sched.tracker().postFutureFailure(p.sessionKey, t2, "late"), "post after stop must return false");
        AsyncDispatchTracker.TrackerMetricsSnapshot postWeak = sched.tracker().snapshotWeaklyConsistent();
        require(postWeak.serverStopped() && postWeak.droppedEventsAfterStop() == 1
                && postWeak.pendingInboxSize() == 0 && postWeak.shutdownSettledCount() == 1,
                "post-stop weak snapshot mismatch: " + postWeak);
        pass("METRICS-03", "Pre-stop / post-stop snapshot semantics & late-drop visibility verified");
    }

    /** METRICS-04: Snapshot deep immutability — earlier captured snapshot never mutates when tracker evolves. */
    private static void testMetrics04SnapshotDeepImmutability() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("M4", 1L), "M4");
        long t1 = sched.enqueueChunk(p, "c1", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        AsyncDispatchTracker.TrackerMetricsSnapshot s1Mt = sched.tracker().snapshotMainThreadConsistent();
        AsyncDispatchTracker.TrackerMetricsSnapshot s1Weak = sched.tracker().snapshotWeaklyConsistent();
        require(AsyncDispatchTracker.TrackerMetricsSnapshot.class.isRecord(), "TrackerMetricsSnapshot must be a Java record");

        // Mutate tracker heavily after capturing s1
        sched.tracker().postFutureSuccess(p.sessionKey, t1);
        sched.drainTick(List.of(p), 1.0, List.of());
        sched.onServerStop(List.of(p));

        // Previously captured snapshots MUST remain bit-for-bit unchanged
        require(!s1Mt.serverStopped() && s1Mt.inFlightCount() == 1 && s1Mt.asyncSuccessCount() == 0
                && s1Mt.shutdownSettledCount() == 0, "earlier MAIN_THREAD_CONSISTENT snapshot mutated!");
        require(!s1Weak.serverStopped() && s1Weak.inFlightCount() == 1 && s1Weak.asyncSuccessCount() == 0,
                "earlier WEAKLY_CONSISTENT snapshot mutated!");
        pass("METRICS-04", "TrackerMetricsSnapshot is deeply immutable (Java record of primitives/enums)");
    }

    /**
     * METRICS-05: Explicitly demonstrates & verifies non-atomic skew in WEAKLY_CONSISTENT snapshot,
     * confirming neither API nor docs falsely claim cross-field atomicity for weak snapshots.
     */
    private static void testMetrics05WeakSnapshotNonAtomicSkewIsExplicitAndHonest() {
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyTransport());
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("M5", 1L), "M5");
        long tok = sched.enqueueChunk(p, "c", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of());

        // Producer posts completion, but main thread has NOT drained yet!
        require(sched.tracker().postFutureSuccess(p.sessionKey, tok), "post ok");

        // Weak snapshot observes live accepted=1 & pendingInbox=1 alongside published inFlight=1 & asyncSuccess=0
        AsyncDispatchTracker.TrackerMetricsSnapshot weak = sched.tracker().snapshotWeaklyConsistent();
        require(weak.consistency() == AsyncDispatchTracker.SnapshotConsistency.WEAKLY_CONSISTENT,
                "skewed cross-thread snapshot MUST be tagged WEAKLY_CONSISTENT");
        require(weak.acceptedEventsBeforeStop() == 1 && weak.pendingInboxSize() == 1,
                "live producer gauges must be visible immediately");
        require(weak.inFlightCount() == 1 && weak.asyncSuccessCount() == 0,
                "published main-thread counts intentionally lag until drain (not claimed atomic across groups)");

        // Meanwhile lastPublishedMainThreadSnapshot() reflects pure pre-post main-thread publication (no mixed live fields)
        AsyncDispatchTracker.TrackerMetricsSnapshot lastPub = sched.tracker().lastPublishedMainThreadSnapshot();
        require(lastPub.consistency() == AsyncDispatchTracker.SnapshotConsistency.MAIN_THREAD_CONSISTENT, "tag");
        require(lastPub.acceptedEventsBeforeStop() == 0 && lastPub.pendingInboxSize() == 0 && lastPub.inFlightCount() == 1,
                "lastPublished snapshot should remain pure main-thread boundary view");

        // After main thread drains, snapshotMainThreadConsistent() reconciles both sides cleanly
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        AsyncDispatchTracker.TrackerMetricsSnapshot after = sched.tracker().snapshotMainThreadConsistent();
        require(after.consistency() == AsyncDispatchTracker.SnapshotConsistency.MAIN_THREAD_CONSISTENT, "tag");
        require(after.inFlightCount() == 0 && after.asyncSuccessCount() == 1 && after.pendingInboxSize() == 0
                && after.acceptedEventsBeforeStop() == 1, "reconciled main-thread snapshot mismatch: " + after);
        pass("METRICS-05", "Weak-snapshot cross-group skew explicitly tagged WEAKLY_CONSISTENT & reconciled on drain");
    }
}
