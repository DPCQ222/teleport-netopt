package drrmodel;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P0-01 & P1 (Session Identity) Concurrency & Thread-Ownership Verification Suite.
 *
 * IMPORTANT SCOPE DISCLOSURE:
 * These tests use a real multi-threaded Java ExecutorService to simulate concurrent Netty EventLoop
 * threads posting async ChannelFuture completion callbacks while the server main thread runs
 * ReferenceScheduler / AsyncDispatchTracker. They prove single-thread state ownership, lock-free
 * inbox delivery, idempotency, and PlayerSessionKey isolation in pure Java 17; they are NOT real
 * Netty I/O or Forge 47.4.29 EventLoop verification (Gate 4 remains NOT RUN).
 *
 * Scenarios covered:
 * - CONC-01: Multiple concurrent Futures succeeding from worker pool
 * - CONC-02: Multiple concurrent Futures failing from worker pool
 * - CONC-03: Success followed by concurrent duplicate failure callbacks
 * - CONC-04: Failure followed by concurrent duplicate success callbacks
 * - CONC-05: Concurrent Future callbacks interleaved with Disconnect
 * - CONC-06: Concurrent Future callbacks interleaved with Forget
 * - CONC-07: Concurrent Future callbacks interleaved with Dimension Switch
 * - CONC-08: Same-UUID Disconnect + Reconnect (new connectionEpoch) while old callbacks arrive late
 * - CONC-09: Server Stop while IN_FLIGHT Futures remain + late posts after stop
 * - CONC-10: Cross-thread direct mutation guard (assertMainThread rejects EventLoop direct access)
 */
public final class ConcurrencyAsyncSuite {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== Teleport NetOpt v2.2.3 Concurrency & Session Ownership Suite ===");
        System.out.println("NOTE: Simulated multi-threaded ExecutorService concurrency test (NOT real Netty I/O).");
        testConc01MultipleConcurrentSuccess();
        testConc02MultipleConcurrentFailure();
        testConc03SuccessThenDuplicateFailure();
        testConc04FailureThenDuplicateSuccess();
        testConc05FutureInterleavedWithDisconnect();
        testConc06FutureInterleavedWithForget();
        testConc07FutureInterleavedWithDimensionSwitch();
        testConc08SameUuidReconnectLateOldCallback();
        testConc09ServerStopWithInFlightFutures();
        testConc10CrossThreadDirectMutationRejected();
        System.out.println("ALL " + passed + " CONCURRENCY & SESSION TESTS PASSED.");
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void awaitAll(ExecutorService pool, List<Future<?>> futures) throws Exception {
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();
        require(pool.awaitTermination(10, TimeUnit.SECONDS), "executor did not terminate");
    }

    /** CONC-01: 4 EventLoop worker threads simultaneously complete 64 IN_FLIGHT tokens with success. */
    private static void testConc01MultipleConcurrentSuccess() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ConcP1");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        List<Long> tokens = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            long tok = sched.enqueueChunk(p, "c" + i, i % 8, i / 8, 1, 20 * KiB, 256);
            require(tok > 0, "enqueue failed");
            tokens.add(tok);
        }
        for (int t = 0; t < 5 && !p.queue.isEmpty(); t++) {
            sched.drainTick(players, 1.0);
        }
        require(p.queue.isEmpty() && sched.tracker().inFlightCount() == 64,
                "expected 64 IN_FLIGHT tokens, got " + sched.tracker().inFlightCount());
        require(p.inFlightChunkBytes == 64 * 20 * KiB, "expected 1280 KiB in-flight");

        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (long tok : tokens) {
            jobs.add(eventLoops.submit(() -> {
                try { startGate.await(); } catch (InterruptedException ignored) {}
                sched.tracker().postFutureSuccess(p.sessionKey, tok);
            }));
        }
        startGate.countDown();
        awaitAll(eventLoops, jobs);

        // Main thread drains inbox on next tick
        ReferenceScheduler.TickReport r = sched.drainTick(players, 1.0);
        require(r.asyncEventsDrained == 64, "expected 64 drained events, got " + r.asyncEventsDrained);
        require(sched.tracker().inFlightCount() == 0, "all tokens must settle");
        require(p.inFlightChunkBytes == 0, "inFlightChunkBytes must return to 0");
        require(sched.tracker().asyncSuccessCount() == 64, "asyncSuccessCount must be 64");
        for (long tok : tokens) {
            require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED,
                    "token " + tok + " should be FUTURE_SUCCEEDED");
        }
        pass("CONC-01", "64 concurrent EventLoop successes drained cleanly on main thread (inFlight=0, 0 races)");
    }

    /** CONC-02: 4 EventLoop worker threads simultaneously fail 48 IN_FLIGHT tokens (no re-enqueue, no refund). */
    private static void testConc02MultipleConcurrentFailure() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ConcP2");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        List<Long> tokens = new ArrayList<>();
        for (int i = 0; i < 48; i++) {
            tokens.add(sched.enqueueChunk(p, "f" + i, i % 8, i / 8, 1, 20 * KiB, 256));
        }
        for (int t = 0; t < 5 && !p.queue.isEmpty(); t++) {
            sched.drainTick(players, 1.0);
        }
        long sentBefore = p.totalSentBytes;
        require(sched.tracker().inFlightCount() == 48, "expected 48 IN_FLIGHT");

        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (long tok : tokens) {
            jobs.add(eventLoops.submit(() -> {
                try { startGate.await(); } catch (InterruptedException ignored) {}
                sched.tracker().postFutureFailure(p.sessionKey, tok, "Connection reset by peer");
            }));
        }
        startGate.countDown();
        awaitAll(eventLoops, jobs);

        sched.drainTick(players, 1.0);
        require(sched.tracker().inFlightCount() == 0, "inFlight must be 0");
        require(p.inFlightChunkBytes == 0, "inFlightChunkBytes must be 0");
        require(p.queue.isEmpty(), "async failure must NEVER blindly re-enqueue");
        require(p.totalSentBytes == sentBefore, "totalSentBytes must remain unchanged");
        require(p.asyncWriteFailures == 48, "asyncWriteFailures must be 48");
        require(sched.tracker().asyncFailureCount() == 48, "tracker asyncFailureCount must be 48");
        pass("CONC-02", "48 concurrent EventLoop failures settled with 0 re-enqueue & exact failure accounting");
    }

    /** CONC-03: Success followed by concurrent duplicate failure callbacks -> terminal state remains SUCCEEDED. */
    private static void testConc03SuccessThenDuplicateFailure() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ConcP3");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        long tok = sched.enqueueChunk(p, "dup1", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "must be IN_FLIGHT");

        // Post success and drain on main thread first
        sched.tracker().postFutureSuccess(p.sessionKey, tok);
        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "must be SUCCEEDED");

        // Now blast 16 concurrent duplicate failure & success callbacks from 4 worker threads
        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            final boolean fail = (i % 2 == 0);
            jobs.add(eventLoops.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                if (fail) sched.tracker().postFutureFailure(p.sessionKey, tok, "late-dup-fail");
                else sched.tracker().postFutureSuccess(p.sessionKey, tok);
            }));
        }
        gate.countDown();
        awaitAll(eventLoops, jobs);

        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED,
                "terminal state must remain FUTURE_SUCCEEDED");
        require(p.inFlightChunkBytes == 0, "no double-decrement underflow");
        require(p.asyncWriteFailures == 0, "late duplicate failure must not increment asyncWriteFailures");
        require(sched.tracker().lateOrDuplicateCallbackIgnoredCount() == 16,
                "expected 16 ignored duplicates, got " + sched.tracker().lateOrDuplicateCallbackIgnoredCount());
        pass("CONC-03", "Success followed by 16 concurrent duplicate failure/success callbacks stayed idempotent");
    }

    /** CONC-04: Failure followed by concurrent duplicate success callbacks -> terminal state remains FAILED. */
    private static void testConc04FailureThenDuplicateSuccess() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ConcP4");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        long tok = sched.enqueueChunk(p, "dup2", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(players, 1.0);
        sched.tracker().postFutureFailure(p.sessionKey, tok, "Broken pipe");
        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "must be FAILED");

        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            jobs.add(eventLoops.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                sched.tracker().postFutureSuccess(p.sessionKey, tok);
            }));
        }
        gate.countDown();
        awaitAll(eventLoops, jobs);

        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_FAILED,
                "terminal state must remain FUTURE_FAILED");
        require(sched.tracker().asyncSuccessCount() == 0, "late duplicate success must not increment successCount");
        require(sched.tracker().asyncFailureCount() == 1, "failureCount must stay 1");
        require(sched.tracker().lateOrDuplicateCallbackIgnoredCount() == 12, "all 12 late successes ignored");
        pass("CONC-04", "Failure followed by 12 concurrent duplicate success callbacks stayed idempotent");
    }

    /** CONC-05: Concurrent Future callbacks interleaved with Disconnect across 30 rounds. */
    private static void testConc05FutureInterleavedWithDisconnect() throws Exception {
        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        int rounds = 30;
        for (int r = 0; r < rounds; r++) {
            InvariantChecker checker = new InvariantChecker();
            ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                    ReferenceScheduler.healthySink(), checker);
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(
                    PlayerSessionKey.of("DiscPlayer", r + 1L), "DiscPlayer");
            List<ReferenceScheduler.PlayerState> players = new ArrayList<>(List.of(p));

            List<Long> tokens = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tokens.add(sched.enqueueChunk(p, "c" + i, i, 0, 1, 32 * KiB, 64));
            }
            sched.drainTick(players, 1.0);

            CountDownLatch gate = new CountDownLatch(1);
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < tokens.size(); i++) {
                final long tok = tokens.get(i);
                final boolean fail = (i % 3 == 0);
                jobs.add(eventLoops.submit(() -> {
                    try { gate.await(); } catch (InterruptedException ignored) {}
                    if (fail) sched.tracker().postFutureFailure(p.sessionKey, tok, "io-err");
                    else sched.tracker().postFutureSuccess(p.sessionKey, tok);
                }));
            }
            gate.countDown();
            // Interleave main-thread disconnect concurrently with worker callback posts
            sched.onPlayerDisconnect(p);
            players.clear();
            for (Future<?> f : jobs) f.get(5, TimeUnit.SECONDS);

            // Drain any callbacks that arrived AFTER onPlayerDisconnect
            sched.drainTick(players, 1.0);
            require(sched.tracker().inFlightCount() == 0, "round " + r + ": leaked IN_FLIGHT after disconnect");
            require(p.inFlightChunkBytes == 0, "round " + r + ": non-zero inFlightChunkBytes");
            require(p.queue.isEmpty(), "round " + r + ": queue not cleared");
        }
        eventLoops.shutdown();
        require(eventLoops.awaitTermination(10, TimeUnit.SECONDS), "pool shutdown");
        pass("CONC-05", "30 interleaved Future vs Disconnect race rounds completed with 0 leaks/underflows");
    }

    /** CONC-06: Concurrent Future callbacks interleaved with Forget + same-coordinate re-enqueue. */
    private static void testConc06FutureInterleavedWithForget() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ForgetRaceP");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        long tok1 = sched.enqueueChunk(p, "c00_v1", 0, 0, 1, 40 * KiB, 64);
        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok1) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "tok1 must be IN_FLIGHT");

        ExecutorService eventLoops = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        Future<?> f1 = eventLoops.submit(() -> {
            try { gate.await(); } catch (InterruptedException ignored) {}
            sched.tracker().postFutureSuccess(p.sessionKey, tok1);
        });

        // Main thread concurrently processes Forget(0,0) and re-enqueues (0,0) with new token tok2
        gate.countDown();
        sched.onForgetChunk(p, 0, 0);
        long tok2 = sched.enqueueChunk(p, "c00_v2", 0, 0, 1, 40 * KiB, 64);
        require(tok2 > tok1, "tok2 must be strictly newer");
        f1.get(5, TimeUnit.SECONDS);
        eventLoops.shutdown();
        require(eventLoops.awaitTermination(5, TimeUnit.SECONDS), "pool shutdown");

        sched.drainTick(players, 1.0);
        require(sched.tracker().stateOf(tok1) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED,
                "old tok1 must settle cleanly");
        require(sched.tracker().stateOf(tok2) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "new tok2 must be dispatched IN_FLIGHT unaffected by old tok1 callback");
        require(p.inFlightChunkBytes == 40 * KiB, "only tok2 should remain in-flight");
        sched.tracker().postFutureSuccess(p.sessionKey, tok2);
        sched.drainTick(players, 1.0);
        require(p.inFlightChunkBytes == 0 && sched.tracker().inFlightCount() == 0, "tok2 settled cleanly");
        pass("CONC-06", "Concurrent Future(tok1) interleaved with Forget + re-enqueue(tok2) kept both tokens isolated");
    }

    /** CONC-07: Concurrent Future callbacks interleaved with Dimension Switch (gen 1 -> gen 2). */
    private static void testConc07FutureInterleavedWithDimensionSwitch() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("DimSwitchP");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        List<Long> gen1InFlight = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            gen1InFlight.add(sched.enqueueChunk(p, "g1_" + i, i, 0, 1, 40 * KiB, 64));
        }
        sched.drainTick(players, 1.0);
        // Enqueue 4 more gen-1 chunks still sitting in queue
        List<Long> gen1Queued = new ArrayList<>();
        for (int i = 6; i < 10; i++) {
            gen1Queued.add(sched.enqueueChunk(p, "g1_" + i, i, 0, 1, 40 * KiB, 64));
        }

        ExecutorService eventLoops = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (long tok : gen1InFlight) {
            jobs.add(eventLoops.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                sched.tracker().postFutureSuccess(p.sessionKey, tok);
            }));
        }

        gate.countDown();
        sched.onDimensionSwitch(p); // gen -> 2, drops gen1Queued
        long gen2Tok = sched.enqueueChunk(p, "g2_0", 0, 0, 2, 40 * KiB, 64);
        awaitAll(eventLoops, jobs);

        sched.drainTick(players, 1.0);
        for (long q : gen1Queued) {
            require(sched.tracker().stateOf(q) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE,
                    "gen1 queued token must be DROPPED_QUEUE");
        }
        for (long f : gen1InFlight) {
            require(sched.tracker().stateOf(f) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED,
                    "gen1 in-flight token must settle cleanly without disrupting gen2");
        }
        require(sched.tracker().stateOf(gen2Tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "gen2 token must dispatch IN_FLIGHT");
        require(p.inFlightChunkBytes == 40 * KiB, "only gen2 token remains in-flight");
        pass("CONC-07", "Concurrent gen1 Future completions interleaved with Dimension Switch preserved gen2 integrity");
    }

    /**
     * CONC-08 (P1 Session Identity):
     * Same player UUID disconnects (connectionEpoch=1) and reconnects (connectionEpoch=2).
     * New session already has IN_FLIGHT tasks when old session's late Future callbacks arrive concurrently.
     */
    private static void testConc08SameUuidReconnectLateOldCallback() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);

        UUID sharedUuid = UUID.nameUUIDFromBytes("Steve-Same-UUID".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        PlayerSessionKey oldKey = new PlayerSessionKey(sharedUuid, 1L);
        PlayerSessionKey newKey = new PlayerSessionKey(sharedUuid, 2L);

        ReferenceScheduler.PlayerState oldConn = new ReferenceScheduler.PlayerState(oldKey, "Steve");
        List<ReferenceScheduler.PlayerState> roster = new ArrayList<>(List.of(oldConn));

        long oldTok1 = sched.enqueueChunk(oldConn, "old1", 0, 0, 1, 60 * KiB, 64);
        long oldTok2 = sched.enqueueChunk(oldConn, "old2", 1, 0, 1, 60 * KiB, 64);
        sched.drainTick(roster, 1.0);
        require(oldConn.inFlightChunkBytes == 120 * KiB, "old connection must have 120 KiB in-flight");

        // Old connection disconnects
        sched.onPlayerDisconnect(oldConn);
        roster.remove(oldConn);
        require(oldConn.inFlightChunkBytes == 0, "old connection cleared");
        require(sched.tracker().stateOf(oldTok1) == AsyncDispatchTracker.TaskState.SETTLED_ON_DISCONNECT,
                "oldTok1 settled on disconnect");

        // Same UUID reconnects with connectionEpoch = 2 and dispatches new chunks
        ReferenceScheduler.PlayerState newConn = new ReferenceScheduler.PlayerState(newKey, "Steve");
        roster.add(newConn);
        long newTok1 = sched.enqueueChunk(newConn, "new1", 0, 0, 1, 80 * KiB, 64);
        long newTok2 = sched.enqueueChunk(newConn, "new2", 1, 0, 1, 80 * KiB, 64);
        sched.drainTick(roster, 1.0);
        require(newConn.inFlightChunkBytes == 160 * KiB, "new connection must have 160 KiB in-flight");

        // Late callbacks from OLD connection (both oldKey+oldTok AND mismatched oldKey+newTok!) arrive from EventLoops
        ExecutorService eventLoops = Executors.newFixedThreadPool(3);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        jobs.add(eventLoops.submit(() -> {
            try { gate.await(); } catch (InterruptedException ignored) {}
            sched.tracker().postFutureSuccess(oldKey, oldTok1);
        }));
        jobs.add(eventLoops.submit(() -> {
            try { gate.await(); } catch (InterruptedException ignored) {}
            sched.tracker().postFutureFailure(oldKey, oldTok2, "old-conn-reset");
        }));
        jobs.add(eventLoops.submit(() -> {
            try { gate.await(); } catch (InterruptedException ignored) {}
            // Adversarial cross-session spoofing attempt: old connectionEpoch referencing newTok1
            sched.tracker().postFutureFailure(oldKey, newTok1, "spoofed-old-epoch");
        }));
        gate.countDown();
        awaitAll(eventLoops, jobs);

        sched.drainTick(roster, 1.0);
        // New connection MUST be 100% untouched!
        require(newConn.inFlightChunkBytes == 160 * KiB,
                "new connection inFlightChunkBytes corrupted: " + newConn.inFlightChunkBytes);
        require(newConn.asyncWriteFailures == 0, "new connection must have 0 asyncWriteFailures");
        require(sched.tracker().stateOf(newTok1) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "newTok1 must remain IN_FLIGHT");
        require(sched.tracker().stateOf(newTok2) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "newTok2 must remain IN_FLIGHT");
        require(sched.tracker().lateOrDuplicateCallbackIgnoredCount() == 3,
                "all 3 stale/mismatched old-epoch callbacks must be ignored");

        // Cleanly complete new session tokens
        sched.tracker().postFutureSuccess(newKey, newTok1);
        sched.tracker().postFutureSuccess(newKey, newTok2);
        sched.drainTick(roster, 1.0);
        require(newConn.inFlightChunkBytes == 0 && sched.tracker().inFlightCount() == 0, "new session settled");
        pass("CONC-08", "Same-UUID reconnect (epoch 1 -> 2) completely isolated from late/mismatched old callbacks");
    }

    /** CONC-09: Server stops while IN_FLIGHT Futures remain; late EventLoop posts rejected cleanly without throw. */
    private static void testConc09ServerStopWithInFlightFutures() throws Exception {
        InvariantChecker checker = new InvariantChecker();
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), checker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("ShutdownP");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        List<Long> tokens = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tokens.add(sched.enqueueChunk(p, "s" + i, i, 0, 1, 30 * KiB, 64));
        }
        sched.drainTick(players, 1.0);
        require(sched.tracker().inFlightCount() == 10, "10 tokens IN_FLIGHT before stop");

        int settledOnStop = sched.onServerStop(players);
        require(settledOnStop == 10, "all 10 IN_FLIGHT tokens settled on stop");
        require(sched.tracker().inFlightCount() == 0, "inFlightCount must be 0 after stop");
        require(p.inFlightChunkBytes == 0, "inFlightChunkBytes must be 0 after stop");
        require(sched.tracker().isServerStopped(), "tracker must be marked stopped");

        // Late EventLoop threads post callbacks AFTER server shutdown
        ExecutorService eventLoops = Executors.newFixedThreadPool(4);
        AtomicInteger acceptedAfterStop = new AtomicInteger();
        List<Future<?>> jobs = new ArrayList<>();
        for (long tok : tokens) {
            jobs.add(eventLoops.submit(() -> {
                if (sched.tracker().postFutureSuccess(p.sessionKey, tok)) {
                    acceptedAfterStop.incrementAndGet();
                }
            }));
        }
        awaitAll(eventLoops, jobs);

        require(acceptedAfterStop.get() == 0, "no callbacks may be accepted after stop");
        require(sched.tracker().droppedEventsAfterStop() == 10, "expected 10 dropped events after stop");
        require(sched.tracker().pendingInboxSize() == 0, "inbox must remain empty after stop");
        pass("CONC-09", "Server stop settled 10 IN_FLIGHT tokens cleanly and rejected 10 late EventLoop posts");
    }

    /** CONC-10: Worker thread attempting direct main-thread state mutation is rejected by assertMainThread(). */
    private static void testConc10CrossThreadDirectMutationRejected() throws Exception {
        ReferenceScheduler sched = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("GuardP");
        sched.enqueueChunk(p, "g0", 0, 0, 1, 20 * KiB, 64);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicReference<Throwable> caught = new AtomicReference<>();
        Future<?> f = worker.submit(() -> {
            try {
                sched.tracker().drainAsyncEvents(10);
            } catch (Throwable t) {
                caught.set(t);
            }
        });
        f.get(5, TimeUnit.SECONDS);
        worker.shutdown();
        require(worker.awaitTermination(5, TimeUnit.SECONDS), "worker shutdown");
        require(caught.get() instanceof IllegalStateException,
                "expected IllegalStateException on cross-thread direct call, got: " + caught.get());
        pass("CONC-10", "Direct cross-thread access to main-thread tracker state blocked by assertMainThread()");
    }
}
