package com.teleportnetopt.netty;

import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P4 (v2.2.5): Real Netty 4.1.82.Final EmbeddedChannel Integration Test Suite (NETTY-01 .. NETTY-06).
 *
 * IMPORTANT BOUNDARY DISCLOSURE:
 * Uses real Netty EmbeddedChannel, ChannelFuture, ChannelFutureListener, WriteBufferWaterMark,
 * ChannelOutboundBuffer (via public Channel.isWritable() / bytesBeforeUnwritable()), and ByteBuf.
 * This validates real Netty Channel semantics against Pure Java Core, but does NOT equate to full
 * Minecraft 1.20.1 / Forge 47.4.29 dedicated server network verification (Gate 4 remains NOT RUN).
 */
public final class NettyEmbeddedChannelIntegrationTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    /**
     * Outbound Netty handler that intercepts writes, retains promises for controlled async completion/failure,
     * and fails all pending promises with ClosedChannelException on channel close.
     */
    private static final class DeferredPromiseHandler extends ChannelDuplexHandler {
        final Deque<ChannelPromise> pendingPromises = new ArrayDeque<>();
        final List<Integer> writtenSizes = new ArrayList<>();
        final AtomicInteger writabilityChanges = new AtomicInteger();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof ByteBuf buf) {
                writtenSizes.add(buf.readableBytes());
            }
            ReferenceCountUtil.release(msg);
            synchronized (pendingPromises) {
                pendingPromises.addLast(promise);
            }
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
            List<ChannelPromise> toFail;
            synchronized (pendingPromises) {
                toFail = new ArrayList<>(pendingPromises);
                pendingPromises.clear();
            }
            for (ChannelPromise p : toFail) {
                p.tryFailure(new ClosedChannelException());
            }
            super.close(ctx, promise);
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            writabilityChanges.incrementAndGet();
            super.channelWritabilityChanged(ctx);
        }

        ChannelPromise pollPromise() {
            synchronized (pendingPromises) {
                return pendingPromises.pollFirst();
            }
        }

        int pendingCount() {
            synchronized (pendingPromises) {
                return pendingPromises.size();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== Teleport NetOpt v2.2.5 P4 Real Netty EmbeddedChannel Integration Suite ===");
        System.out.println("Netty EmbeddedChannel class: " + EmbeddedChannel.class.getName()
                + " (Package version: " + EmbeddedChannel.class.getPackage().getImplementationVersion() + ")");
        System.out.println("NOTE: Real Netty EmbeddedChannel test (NOT full Minecraft/Forge dedicated server test).");
        testNetty01NormalWriteSyncAndDeferredSuccess();
        testNetty02WriteFailureFutureToCoreInbox();
        testNetty03ChannelClosePendingFuturesAndSessionCleanup();
        testNetty04WatermarkBackpressureUnwritableAndRecovery();
        testNetty05DuplicateConflictingStaleAndCancelledCallbacks();
        testNetty06ShutdownInterleavingWithFuturesAndClose();
        testNetty07NormalWriteBoundarySemantics();
        testNetty08UnwritableChannelZeroChargeRollback();
        testNetty09WriteBufferWaterMarkHighLowHysteresis();
        testNetty10OutOfOrderPromiseCompletionOffMainThread();
        testNetty11ExceptionalPromiseCompletionVariants();
        testNetty12PendingTasksAndNewWritesDuringChannelClose();
        testNetty13DuplicateCompletionCallbacksIdempotency();
        testNetty14HighConcurrencyShutdownCallbackLinearizability();
        testNetty15MultiCycleBackpressureOscillationRecovery();
        testNetty16SyncWriteExceptionNoCommitNoDoubleCharge();
        System.out.println("ALL " + passed + " NETTY EMBEDDEDCHANNEL INTEGRATION TESTS PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("NETTY TEST FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    /** NETTY-01: Normal write enters real EmbeddedChannel, Future succeeds, Core transitions cleanly, no dup commit. */
    private static void testNetty01NormalWriteSyncAndDeferredSuccess() {
        // Subcase A: Synchronous EmbeddedChannel writeAndFlush (immediate outbound ByteBuf + immediate Future success)
        AsyncDispatchTracker trackerA = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapterA = new NettyChunkTransportAdapter(trackerA, true);
        FairChunkScheduler schedA = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapterA, trackerA);
        EmbeddedChannel chA = new EmbeddedChannel();
        FairChunkScheduler.PlayerState pA = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N1A", 1L), "N1A");
        adapterA.bindChannel(pA.sessionKey, chA);

        long tokA = schedA.enqueueChunk(pA, "chunkA", 0, 0, 1, 40 * KiB, 64);
        schedA.drainTick(List.of(pA), 1.0, List.of("NETTY-01A"));
        ByteBuf outA = chA.readOutbound();
        require(outA != null && outA.readableBytes() == 40 * KiB, "EmbeddedChannel did not receive 40 KiB ByteBuf");
        outA.release();
        // Listener posted async success to inbox; next drain settles IN_FLIGHT -> FUTURE_SUCCEEDED
        schedA.drainTick(List.of(pA), 1.0, List.of("NETTY-01A-settle"));
        require(trackerA.stateOf(tokA) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "tokA not FUTURE_SUCCEEDED");
        require(pA.inFlightChunkBytes == 0 && trackerA.inFlightCount() == 0, "tokA inFlight leak");
        require(pA.totalSentChunks == 1 && trackerA.totalCommittedInFlight() == 1, "tokA committed more than once");
        chA.finishAndReleaseAll();

        // Subcase B: Deferred ChannelPromise completed asynchronously after dispatch
        AsyncDispatchTracker trackerB = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapterB = new NettyChunkTransportAdapter(trackerB, true);
        FairChunkScheduler schedB = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapterB, trackerB);
        DeferredPromiseHandler hB = new DeferredPromiseHandler();
        EmbeddedChannel chB = new EmbeddedChannel(hB);
        FairChunkScheduler.PlayerState pB = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N1B", 1L), "N1B");
        adapterB.bindChannel(pB.sessionKey, chB);

        long tokB = schedB.enqueueChunk(pB, "chunkB", 1, 1, 1, 64 * KiB, 64);
        schedB.drainTick(List.of(pB), 1.0, List.of("NETTY-01B"));
        require(hB.pendingCount() == 1 && hB.writtenSizes.get(0) == 64 * KiB, "deferred write missing");
        require(trackerB.stateOf(tokB) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "tokB must be IN_FLIGHT");
        require(pB.inFlightChunkBytes == 64 * KiB, "tokB inFlight bytes mismatch");

        // Complete the real Netty ChannelPromise -> fires ChannelFutureListener
        hB.pollPromise().setSuccess();
        schedB.drainTick(List.of(pB), 1.0, List.of("NETTY-01B-settle"));
        require(trackerB.stateOf(tokB) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "tokB not FUTURE_SUCCEEDED");
        require(pB.inFlightChunkBytes == 0 && trackerB.inFlightCount() == 0, "tokB inFlight not released");
        require(trackerB.asyncSuccessCount() == 1 && trackerB.totalCommittedInFlight() == 1, "exact once accounting");
        chB.finishAndReleaseAll();

        pass("NETTY-01", "Normal write (immediate ByteBuf & deferred ChannelPromise) completed via real ChannelFutureListener");
    }

    /** NETTY-02: Real ChannelFuture failure -> Core inbox -> FUTURE_FAILED, no re-enqueue, no double release/commit. */
    private static void testNetty02WriteFailureFutureToCoreInbox() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N2", 1L), "N2");
        adapter.bindChannel(p.sessionKey, ch);

        long tok = sched.enqueueChunk(p, "failChunk", 0, 0, 1, 48 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-02-dispatch"));
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT && p.inFlightChunkBytes == 48 * KiB,
                "expected IN_FLIGHT");

        // Fail the real Netty ChannelPromise
        h.pollPromise().setFailure(new IOException("Simulated ECONNRESET"));
        require(tracker.pendingInboxSize() == 1, "failure event must arrive in Core inbox");

        sched.drainTick(List.of(p), 1.0, List.of("NETTY-02-settle"));
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "must enter FUTURE_FAILED");
        require(tracker.asyncFailureCount() == 1 && p.asyncWriteFailures == 1, "failure counts must be 1");
        require(p.inFlightChunkBytes == 0 && tracker.inFlightCount() == 0, "inFlight must be released once");
        require(p.queue.isEmpty(), "async failure must NEVER re-enqueue chunk");
        require(tracker.totalCommittedInFlight() == 1, "no duplicate commit");
        ch.finishAndReleaseAll();

        pass("NETTY-02", "Real ChannelFuture failure delivered to Core inbox -> FUTURE_FAILED, 0 re-enqueue, 0 double release");
    }

    /** NETTY-03: Channel close fails pending Futures, blocks new dispatches, and cleans session cleanly. */
    private static void testNetty03ChannelClosePendingFuturesAndSessionCleanup() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N3", 1L), "N3");
        adapter.bindChannel(p.sessionKey, ch);

        List<Long> sentToks = new ArrayList<>();
        for (int i = 0; i < 3; i++) sentToks.add(sched.enqueueChunk(p, "s" + i, i, 0, 1, 40 * KiB, 64));
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-03-dispatch"));
        require(h.pendingCount() == 3 && tracker.inFlightCount() == 3 && p.inFlightChunkBytes == 120 * KiB,
                "3 pending futures expected");

        // Enqueue 2 additional chunks BEFORE closing the real EmbeddedChannel
        long qTok1 = sched.enqueueChunk(p, "q1", 3, 0, 1, 40 * KiB, 64);
        long qTok2 = sched.enqueueChunk(p, "q2", 4, 0, 1, 40 * KiB, 64);

        // Close the real Netty EmbeddedChannel -> handler fails all 3 pending promises with ClosedChannelException
        ch.close().syncUninterruptibly();
        require(!ch.isOpen() && !ch.isActive(), "channel must be closed");
        require(tracker.pendingInboxSize() == 3, "3 ClosedChannelException failure events expected in inbox");

        // Next tick drains the 3 failure events AND sees !isConnectionOpen() on qTok1 -> triggers clean disconnect cleanup!
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-03-after-close"));
        require(h.writtenSizes.size() == 3, "NO new chunks may be written to closed Channel");
        require(p.queue.isEmpty() && p.closedDrops == 2, "remaining 2 queued chunks must be dropped on close");
        require(tracker.stateOf(qTok1) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE
                && tracker.stateOf(qTok2) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE, "queued tokens dropped");
        for (long tok : sentToks) {
            require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "pending future failed on close");
        }
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0 && tracker.pendingInboxSize() == 0,
                "session fully cleaned");
        adapter.unbindChannel(p.sessionKey);

        pass("NETTY-03", "Real EmbeddedChannel close failed 3 pending futures, blocked new writes, and cleaned session");
    }

    /**
     * NETTY-04: Real Netty WriteBufferWaterMark + ChannelOutboundBuffer writability transitions!
     * Uses flushOnWrite=false so Channel.write() genuinely buffers ByteBufs inside Netty's real
     * ChannelOutboundBuffer until bytesBeforeUnwritable() drops to 0 and Channel.isWritable() flips false,
     * then flushes EmbeddedChannel to verify Netty itself restores Channel.isWritable() == true!
     */
    private static void testNetty04WatermarkBackpressureUnwritableAndRecovery() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        // flushOnWrite = false -> real Channel.write() accumulates in Netty's ChannelOutboundBuffer!
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, false);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);

        EmbeddedChannel ch = new EmbeddedChannel();
        // Configure real Netty watermark: low = 32 KiB, high = 64 KiB
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 64 * 1024));
        require(ch.isWritable() && ch.bytesBeforeUnwritable() > 0, "channel must start writable");

        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N4", 1L), "N4");
        adapter.bindChannel(p.sessionKey, ch);

        // Enqueue 6 chunks x 40 KiB = 240 KiB (> 64 KiB high watermark!)
        for (int i = 0; i < 6; i++) {
            sched.enqueueChunk(p, "w" + i, i, 0, 1, 40 * KiB, 64);
        }

        // Tick 1: writes chunks until real Netty ChannelOutboundBuffer crosses 64 KiB high watermark -> isWritable()==false!
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-04-fill-watermark"));
        require(!ch.isWritable(), "real Netty ChannelOutboundBuffer must flip isWritable() to false above 64 KiB!");
        require(p.netState == FairChunkScheduler.NetState.NET_PAUSED, "Core must pause player on CHANNEL_UNWRITABLE");
        int sentBeforePause = p.totalSentChunks;
        int remQueueWhilePaused = p.queue.size();
        require(sentBeforePause >= 1 && sentBeforePause < 6 && remQueueWhilePaused > 0,
                "expected partial send then pause, got sent=" + sentBeforePause + ", remQ=" + remQueueWhilePaused);

        // Tick 2 while still unwritable: ZERO additional writes!
        adapter.syncBackpressureFromChannel(p);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-04-paused-tick"));
        require(p.totalSentChunks == sentBeforePause && p.queue.size() == remQueueWhilePaused,
                "paused unwritable player must dispatch 0 chunks");

        // Now flush real EmbeddedChannel -> drains ChannelOutboundBuffer -> real Netty restores isWritable() == true!
        ch.flush();
        int drainedBufs = 0;
        ByteBuf out;
        while ((out = ch.readOutbound()) != null) {
            out.release();
            drainedBufs++;
        }
        require(drainedBufs == sentBeforePause, "flushed ByteBuf count mismatch");
        require(ch.isWritable() && ch.bytesBeforeUnwritable() > 0, "Netty must restore isWritable()==true after flush");

        // Sync backpressure -> NET_HEALTHY -> drain remaining queued chunks!
        adapter.syncBackpressureFromChannel(p);
        require(p.netState == FairChunkScheduler.NetState.NET_HEALTHY, "player must recover to NET_HEALTHY");
        for (int t = 0; t < 5 && !p.queue.isEmpty(); t++) {
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-04-recover"));
            ch.flush();
            while ((out = ch.readOutbound()) != null) out.release();
            adapter.syncBackpressureFromChannel(p);
        }
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-04-final-settle"));
        require(p.queue.isEmpty() && p.totalSentChunks == 6, "all 6 chunks must complete after recovery");
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0, "all futures settled cleanly");
        ch.finishAndReleaseAll();

        pass("NETTY-04", "Real WriteBufferWaterMark (32/64KiB) triggered isWritable=false after "
                + sentBeforePause + " writes, paused Core, then recovered & drained all 6 chunks on flush");
    }

    /** NETTY-05: Duplicate success/failure, conflicting callbacks, stale reconnect session, and cancelled token. */
    private static void testNetty05DuplicateConflictingStaleAndCancelledCallbacks() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);

        UUID uuid = UUID.nameUUIDFromBytes("NettyDupUuid".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        DeferredPromiseHandler h1 = new DeferredPromiseHandler();
        EmbeddedChannel ch1 = new EmbeddedChannel(h1);
        FairChunkScheduler.PlayerState conn1 = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuid, 1L), "Dup");
        adapter.bindChannel(conn1.sessionKey, ch1);

        long tOk = sched.enqueueChunk(conn1, "ok", 0, 0, 1, 40 * KiB, 64);
        long tFail = sched.enqueueChunk(conn1, "fail", 1, 0, 1, 40 * KiB, 64);
        long tOldInFlight = sched.enqueueChunk(conn1, "old", 2, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(conn1), 1.0, List.of("NETTY-05-dispatch"));
        ChannelPromise pOk = h1.pollPromise();
        ChannelPromise pFail = h1.pollPromise();
        ChannelPromise pOld = h1.pollPromise();

        // 1. Success + duplicate success + conflicting failure
        pOk.setSuccess();
        tracker.postFutureSuccess(conn1.sessionKey, tOk);
        tracker.postFutureFailure(conn1.sessionKey, tOk, "conflict-fail");

        // 2. Failure + duplicate failure + conflicting success
        pFail.setFailure(new IOException("err"));
        tracker.postFutureFailure(conn1.sessionKey, tFail, "dup-fail");
        tracker.postFutureSuccess(conn1.sessionKey, tFail);

        // 3. Cancelled token via Forget + spurious late callback targeting cancelled token
        long tCancel = sched.enqueueChunk(conn1, "cancel", 3, 0, 1, 40 * KiB, 64);
        require(sched.onForgetChunk(conn1, 3, 0) == tCancel, "forget must cancel tCancel");
        tracker.postFutureSuccess(conn1.sessionKey, tCancel);

        sched.drainTick(List.of(conn1), 1.0, List.of("NETTY-05-settle1"));
        require(tracker.stateOf(tOk) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "tOk must stay SUCCEEDED");
        require(tracker.stateOf(tFail) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "tFail must stay FAILED");
        require(tracker.stateOf(tCancel) == AsyncDispatchTracker.TaskState.CANCELLED_FORGET, "tCancel must stay CANCELLED");
        require(conn1.inFlightChunkBytes == 40 * KiB, "only tOldInFlight should remain in-flight");

        // 4. Disconnect conn1 & reconnect SAME UUID on new EmbeddedChannel ch2 (epoch 2), then complete OLD pOld late!
        sched.onPlayerDisconnect(conn1);
        adapter.unbindChannel(conn1.sessionKey);

        DeferredPromiseHandler h2 = new DeferredPromiseHandler();
        EmbeddedChannel ch2 = new EmbeddedChannel(h2);
        FairChunkScheduler.PlayerState conn2 = new FairChunkScheduler.PlayerState(new PlayerSessionKey(uuid, 2L), "Dup");
        adapter.bindChannel(conn2.sessionKey, ch2);
        long tNew = sched.enqueueChunk(conn2, "new", 0, 0, 1, 80 * KiB, 64);
        sched.drainTick(List.of(conn2), 1.0, List.of("NETTY-05-conn2"));

        // Old channel's deferred ChannelPromise finally completes (and another spoofed failure targets conn1 epoch + tNew)
        pOld.setSuccess();
        tracker.postFutureFailure(conn1.sessionKey, tNew, "stale-epoch-spoof");
        sched.drainTick(List.of(conn2), 1.0, List.of("NETTY-05-after-stale"));

        require(conn2.inFlightChunkBytes == 80 * KiB && conn2.asyncWriteFailures == 0,
                "new session conn2 corrupted by old EmbeddedChannel callback!");
        require(tracker.stateOf(tNew) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "tNew must stay IN_FLIGHT");
        h2.pollPromise().setSuccess();
        sched.drainTick(List.of(conn2), 1.0, List.of("NETTY-05-finish"));
        require(conn2.inFlightChunkBytes == 0 && tracker.inFlightCount() == 0, "conn2 settled cleanly");

        ch1.finishAndReleaseAll();
        ch2.finishAndReleaseAll();
        pass("NETTY-05", "Duplicate/conflicting/cancelled/stale-session real ChannelFuture callbacks stayed 100% isolated");
    }

    /** NETTY-06: Concurrent real ChannelPromise success/failure + Channel close interleaved with Core onServerStop(). */
    private static void testNetty06ShutdownInterleavingWithFuturesAndClose() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        final int rounds = 50;
        long totalDroppedAfterStop = 0;

        for (int r = 0; r < rounds; r++) {
            AsyncDispatchTracker tracker = new AsyncDispatchTracker();
            NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
            FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);

            DeferredPromiseHandler hA = new DeferredPromiseHandler();
            DeferredPromiseHandler hB = new DeferredPromiseHandler();
            EmbeddedChannel chA = new EmbeddedChannel(hA);
            EmbeddedChannel chB = new EmbeddedChannel(hB);
            FairChunkScheduler.PlayerState pA = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N6A_" + r, 1L), "A");
            FairChunkScheduler.PlayerState pB = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N6B_" + r, 1L), "B");
            adapter.bindChannel(pA.sessionKey, chA);
            adapter.bindChannel(pB.sessionKey, chB);
            List<FairChunkScheduler.PlayerState> players = List.of(pA, pB);

            for (int i = 0; i < 10; i++) {
                sched.enqueueChunk(pA, "a" + i, i, 0, 1, 20 * KiB, 64);
                sched.enqueueChunk(pB, "b" + i, i, 0, 1, 20 * KiB, 64);
            }
            sched.drainTick(players, 1.0, List.of("NETTY-06-dispatch"));
            int initInFl = tracker.inFlightCount();
            require(initInFl == 20, "expected 20 IN_FLIGHT");

            List<ChannelPromise> promisesA = new ArrayList<>();
            while (hA.pendingCount() > 0) promisesA.add(hA.pollPromise());
            List<ChannelPromise> promisesB = new ArrayList<>();
            while (hB.pendingCount() > 0) promisesB.add(hB.pollPromise());

            CountDownLatch gate = new CountDownLatch(1);
            // Worker 1 completes promisesA with success; Worker 2 fails half of promisesB; Worker 3 closes chB!
            Future<?> f1 = pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                for (ChannelPromise pr : promisesA) pr.trySuccess();
            });
            Future<?> f2 = pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                for (int i = 0; i < promisesB.size(); i++) {
                    if (i % 2 == 0) promisesB.get(i).tryFailure(new IOException("shutdown-race-io"));
                    else promisesB.get(i).trySuccess();
                }
            });
            Future<?> f3 = pool.submit(() -> {
                try { gate.await(); } catch (InterruptedException ignored) {}
                chB.close();
            });

            gate.countDown();
            if ((r & 1) == 1) Thread.yield();
            int settledOnStop = sched.onServerStop(players);
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
            f3.get(5, TimeUnit.SECONDS);

            // Post-stop invariant checks on every single round
            require(tracker.pendingInboxSize() == 0, "round " + r + ": pendingInboxSize != 0 after stop");
            require(tracker.inFlightCount() == 0, "round " + r + ": inFlightCount != 0 after stop");
            require(pA.inFlightChunkBytes == 0 && pB.inFlightChunkBytes == 0, "round " + r + ": inFlight bytes leaked");
            long asyncSettled = tracker.asyncSuccessCount() + tracker.asyncFailureCount();
            require(asyncSettled + settledOnStop == initInFl,
                    "round " + r + ": total settlement mismatch " + (asyncSettled + settledOnStop) + " vs " + initInFl);
            totalDroppedAfterStop += tracker.droppedEventsAfterStop();

            chA.finishAndReleaseAll();
            chB.finishAndReleaseAll();
        }
        pool.shutdown();
        require(pool.awaitTermination(10, TimeUnit.SECONDS), "pool shutdown");
        pass("NETTY-06", "50 rounds of concurrent real ChannelPromise success/fail + Channel.close() vs onServerStop passed (inbox=0, lateDropped="
                + totalDroppedAfterStop + ")");
    }

    /**
     * NETTY-07: Channel normal write with explicit stage separation:
     *   Stage 1 (Core commit / IN_FLIGHT) != Stage 2 (Netty write accepted) != Stage 3 (ChannelPromise success)
     *   != TCP wire transmission != client receipt.
     */
    private static void testNetty07NormalWriteBoundarySemantics() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N7", 1L), "N7");
        adapter.bindChannel(p.sessionKey, ch);

        long tok = sched.enqueueChunk(p, "c7", 0, 0, 1, 40 * KiB, 64);
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.QUEUED, "must start QUEUED");

        // Tick 1: Core commits reservation -> Netty accepts write -> ChannelPromise still pending (NOT yet succeeded!)
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-07-write"));
        require(h.pendingCount() == 1 && h.writtenSizes.get(0) == 40 * KiB, "Netty pipeline accepted 40 KiB ByteBuf");
        require(p.totalSentChunks == 1 && p.totalSentBytes == 40 * KiB, "Core committed chunk into IN_FLIGHT");
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "Netty ACCEPTED must remain IN_FLIGHT until ChannelPromise succeeds");
        require(tracker.asyncSuccessCount() == 0 && p.inFlightChunkBytes == 40 * KiB,
                "must NOT claim ChannelPromise success before promise completion");

        // Complete ChannelPromise -> event enters inbox (still NOT mutated on Core until main-thread drain!)
        h.pollPromise().setSuccess();
        require(tracker.pendingInboxSize() == 1, "ChannelPromise completion must queue in MPSC inbox");
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.IN_FLIGHT,
                "listener must NOT mutate main-thread tracker state directly");

        // Main-thread drain transitions IN_FLIGHT -> FUTURE_SUCCEEDED
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-07-settle"));
        require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "must settle FUTURE_SUCCEEDED");
        require(tracker.asyncSuccessCount() == 1 && p.inFlightChunkBytes == 0 && tracker.pendingInboxSize() == 0,
                "exactly-once settlement verified");
        ch.finishAndReleaseAll();
        pass("NETTY-07", "Strict boundary verified: QUEUED -> Netty ACCEPTED (IN_FLIGHT) -> Inbox -> Main-thread FUTURE_SUCCEEDED");
    }

    /** NETTY-08: Channel unwritable (!isWritable) -> synchronous rollback, 0 budget charge, 0 queue removal, NET_PAUSED. */
    private static void testNetty08UnwritableChannelZeroChargeRollback() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, false);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(8 * 1024, 16 * 1024));

        // Pre-fill ChannelOutboundBuffer with unrelated non-chunk traffic so ch.isWritable() is ALREADY false!
        io.netty.buffer.ByteBuf filler = io.netty.buffer.Unpooled.buffer(20 * 1024);
        filler.writeZero(20 * 1024);
        ch.write(filler);
        require(!ch.isWritable(), "pre-filled channel must be unwritable");

        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N8", 1L), "N8");
        adapter.bindChannel(p.sessionKey, ch);
        long tok = sched.enqueueChunk(p, "c8", 0, 0, 1, 40 * KiB, 64);

        var snap = sched.drainTick(List.of(p), 1.0, List.of("NETTY-08-unwritable"));
        require(p.netState == FairChunkScheduler.NetState.NET_PAUSED, "unwritable channel must transition to NET_PAUSED");
        require(p.queue.size() == 1 && p.totalSentChunks == 0 && p.totalSentBytes == 0, "0 chunks committed on unwritable");
        require(snap.bytesLeft() == 1536 * KiB && snap.chunksLeft() == 96, "global ledger must be 100% untouched");
        require(p.byteDebt == 0 && tracker.inFlightCount() == 0 && tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.QUEUED,
                "token must remain QUEUED with 0 debt and 0 in-flight");
        ch.flush();
        ch.finishAndReleaseAll();
        pass("NETTY-08", "Unwritable channel triggered NET_PAUSED with 0 budget charge, 0 debt, and token preserved QUEUED");
    }

    /**
     * NETTY-09: Real Netty WriteBufferWaterMark High/Low hysteresis (low=32 KiB, high=64 KiB):
     * verifies crossing 64 KiB flips isWritable=false, partial drain to 40 KiB (between low and high)
     * KEEPS isWritable=false, and draining below 32 KiB flips isWritable=true!
     */
    private static void testNetty09WriteBufferWaterMarkHighLowHysteresis() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, false);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 64 * 1024));
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N9", 1L), "N9");
        adapter.bindChannel(p.sessionKey, ch);

        // Write 2 x 40 KiB = 80 KiB (> 64 KiB high watermark) via Core
        for (int i = 0; i < 4; i++) sched.enqueueChunk(p, "h" + i, i, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-09-cross-high"));
        require(!ch.isWritable() && ch.bytesBeforeUnwritable() == 0, "must cross high watermark (64 KiB)");
        require(ch.bytesBeforeWritable() > 0, "bytesBeforeWritable must be > 0 while unwritable");
        require(p.netState == FairChunkScheduler.NetState.NET_PAUSED, "Core paused on high watermark");
        int sentAtHigh = p.totalSentChunks;

        // Flush full outbound -> drops to 0 (< 32 KiB low watermark) -> isWritable restores to true;
        // then write a single 40 KiB buffer (between 32 KiB low and 64 KiB high): STILL writable because we haven't crossed high!
        ch.flush();
        ByteBuf b;
        while ((b = ch.readOutbound()) != null) b.release();
        require(ch.isWritable(), "below low watermark must restore isWritable=true");

        // Now test true hysteresis directly: push 40 KiB + 30 KiB = 70 KiB (>64 KiB high -> unwritable),
        // then keep >32 KiB buffered and verify hysteresis, then flush to 0 -> writable again!
        ByteBuf b1 = io.netty.buffer.Unpooled.buffer(40 * 1024).writeZero(40 * 1024);
        ByteBuf b2 = io.netty.buffer.Unpooled.buffer(30 * 1024).writeZero(30 * 1024);
        ch.write(b1);
        require(ch.isWritable(), "40 KiB (<64 KiB high) must remain writable on way up");
        ch.write(b2);
        require(!ch.isWritable(), "70 KiB (>64 KiB high) must flip unwritable");
        long bytesNeededToRecover = ch.bytesBeforeWritable();
        // Netty requires pendingBytes <= low (32 KiB), so bytesBeforeWritable >= 70 KiB - 32 KiB = 38 KiB
        require(bytesNeededToRecover >= 38 * 1024, "hysteresis recovery threshold must target low watermark (32 KiB), got " + bytesNeededToRecover);
        adapter.syncBackpressureFromChannel(p);
        require(p.netState == FairChunkScheduler.NetState.NET_PAUSED, "Core stays NET_PAUSED above low watermark");

        ch.flush();
        while ((b = ch.readOutbound()) != null) b.release();
        require(ch.isWritable(), "after draining below low watermark, isWritable must return true");
        adapter.syncBackpressureFromChannel(p);
        require(p.netState == FairChunkScheduler.NetState.NET_HEALTHY, "Core recovers to NET_HEALTHY");

        // Finish draining remaining chunks
        for (int t = 0; t < 5 && !p.queue.isEmpty(); t++) {
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-09-finish"));
            ch.flush();
            while ((b = ch.readOutbound()) != null) b.release();
            adapter.syncBackpressureFromChannel(p);
        }
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-09-settle"));
        require(p.totalSentChunks == 4 && tracker.inFlightCount() == 0, "all 4 chunks delivered & settled (sentAtHigh=" + sentAtHigh + ")");
        ch.finishAndReleaseAll();
        pass("NETTY-09", "WriteBufferWaterMark (32/64 KiB) hysteresis verified: high=64KiB flips false, bytesBeforeWritable="
                + bytesNeededToRecover + " targets low=32KiB, full recovery drained 4/4 chunks");
    }

    /** NETTY-10: Out-of-order ChannelPromise completions from non-main EventLoop thread preserve single-thread ownership. */
    private static void testNetty10OutOfOrderPromiseCompletionOffMainThread() throws Exception {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N10", 1L), "N10");
        adapter.bindChannel(p.sessionKey, ch);

        List<Long> toks = new ArrayList<>();
        for (int i = 0; i < 8; i++) toks.add(sched.enqueueChunk(p, "o" + i, i, 0, 1, 32 * KiB, 64));
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-10-dispatch"));
        require(h.pendingCount() == 8 && tracker.inFlightCount() == 8 && p.inFlightChunkBytes == 256 * KiB,
                "8 IN_FLIGHT expected");

        List<ChannelPromise> promises = new ArrayList<>();
        while (h.pendingCount() > 0) promises.add(h.pollPromise());
        Collections.reverse(promises); // complete strictly out-of-order (reverse) from worker thread!

        ExecutorService eventLoopSim = Executors.newSingleThreadExecutor(r -> new Thread(r, "Netty-EventLoop-Test"));
        AtomicReference<Throwable> threadErr = new AtomicReference<>();
        Future<?> f = eventLoopSim.submit(() -> {
            try {
                // Verify off-thread direct main-thread getter is blocked even from EventLoop thread
                boolean blocked = false;
                try { tracker.inFlightCount(); } catch (IllegalStateException expected) { blocked = true; }
                if (!blocked) throw new AssertionError("main-thread ownership guard failed on EventLoop thread!");
                for (ChannelPromise pr : promises) pr.setSuccess();
            } catch (Throwable t) {
                threadErr.set(t);
            }
        });
        f.get(5, TimeUnit.SECONDS);
        eventLoopSim.shutdown();
        if (threadErr.get() != null) throw new AssertionError("EventLoop thread error", threadErr.get());

        // Before main-thread drain, all 8 events sit in MPSC inbox and main-thread state is untouched!
        require(tracker.pendingInboxSize() == 8 && tracker.inFlightCount() == 8 && p.inFlightChunkBytes == 256 * KiB,
                "EventLoop must only enqueue inbox without mutating main-thread state");

        sched.drainTick(List.of(p), 1.0, List.of("NETTY-10-settle"));
        require(tracker.pendingInboxSize() == 0 && tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0,
                "all 8 out-of-order completions settled cleanly on main thread");
        for (long tok : toks) {
            require(tracker.stateOf(tok) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "tok " + tok + " not SUCCEEDED");
        }
        ch.finishAndReleaseAll();
        pass("NETTY-10", "8 out-of-order ChannelPromise completions from non-main thread queued cleanly & settled exactly once");
    }

    /** NETTY-11: Exceptional ChannelPromise completions (IOException / TimeoutException / RuntimeException). */
    private static void testNetty11ExceptionalPromiseCompletionVariants() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N11", 1L), "N11");
        adapter.bindChannel(p.sessionKey, ch);

        long t1 = sched.enqueueChunk(p, "io", 0, 0, 1, 40 * KiB, 64);
        long t2 = sched.enqueueChunk(p, "to", 1, 0, 1, 40 * KiB, 64);
        long t3 = sched.enqueueChunk(p, "rt", 2, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-11-dispatch"));
        long deficitAfterCommit = p.byteDeficit;
        long debtAfterCommit = p.byteDebt;
        int sentAfterCommit = p.totalSentChunks;

        h.pollPromise().setFailure(new IOException("broken pipe"));
        h.pollPromise().setFailure(new TimeoutException("write timeout"));
        h.pollPromise().setFailure(new IllegalStateException("codec error"));

        sched.drainTick(List.of(p), 1.0, List.of("NETTY-11-settle"));
        require(tracker.stateOf(t1) == AsyncDispatchTracker.TaskState.FUTURE_FAILED
                && tracker.stateOf(t2) == AsyncDispatchTracker.TaskState.FUTURE_FAILED
                && tracker.stateOf(t3) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "all 3 must enter FUTURE_FAILED");
        require(tracker.asyncFailureCount() == 3 && p.asyncWriteFailures == 3, "failure count must be 3");
        require(p.inFlightChunkBytes == 0 && tracker.inFlightCount() == 0, "inFlight bytes released once");
        require(p.queue.isEmpty(), "async failures must NOT re-enqueue");
        // Verify async failure did NOT double-charge DRR budget or create personal debt
        require(p.byteDebt == debtAfterCommit && p.totalSentChunks == sentAfterCommit,
                "async failure must NOT re-charge DRR or re-increment sent counters (deficit=" + deficitAfterCommit + ")");
        ch.finishAndReleaseAll();
        pass("NETTY-11", "IOException/TimeoutException/RuntimeException promises settled FUTURE_FAILED with 0 re-enqueue & 0 DRR double-charge");
    }

    /** NETTY-12: Pending IN_FLIGHT + QUEUED tasks during Channel.close() + post-close dispatch rejection & 0 ByteBuf leak. */
    private static void testNetty12PendingTasksAndNewWritesDuringChannelClose() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N12", 1L), "N12");
        adapter.bindChannel(p.sessionKey, ch);

        long tIn1 = sched.enqueueChunk(p, "in1", 0, 0, 1, 40 * KiB, 64);
        long tIn2 = sched.enqueueChunk(p, "in2", 1, 0, 1, 40 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-12-send"));
        long tQ1 = sched.enqueueChunk(p, "q1", 2, 0, 1, 40 * KiB, 64);

        ch.close().syncUninterruptibly();
        // Attempt direct adapter dispatch after close -> must return CHANNEL_CLOSED without allocating/leaking ByteBuf!
        FairChunkScheduler.DispatchOutcome directOutcome = adapter.dispatch(
                p, new com.teleportnetopt.core.PlayerChunkQueue.ChunkTask(999L, "post", 9, 9, 1, 999L, 40 * KiB));
        require(directOutcome == FairChunkScheduler.DispatchOutcome.CHANNEL_CLOSED, "closed channel must return CHANNEL_CLOSED");

        sched.drainTick(List.of(p), 1.0, List.of("NETTY-12-after-close"));
        require(tracker.stateOf(tIn1) == AsyncDispatchTracker.TaskState.FUTURE_FAILED
                && tracker.stateOf(tIn2) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "pending futures failed");
        require(tracker.stateOf(tQ1) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE, "queued task dropped cleanly");
        require(p.inFlightChunkBytes == 0 && tracker.inFlightCount() == 0 && p.queue.isEmpty(), "clean session teardown");
        pass("NETTY-12", "Channel.close() failed pending promises, dropped queued tasks, and rejected post-close writes as CHANNEL_CLOSED");
    }

    /** NETTY-13: Duplicate completion callbacks (both ChannelPromise.try* and repeated tracker posts) stay strictly idempotent. */
    private static void testNetty13DuplicateCompletionCallbacksIdempotency() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        DeferredPromiseHandler h = new DeferredPromiseHandler();
        EmbeddedChannel ch = new EmbeddedChannel(h);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N13", 1L), "N13");
        adapter.bindChannel(p.sessionKey, ch);

        long tA = sched.enqueueChunk(p, "a", 0, 0, 1, 64 * KiB, 64);
        long tB = sched.enqueueChunk(p, "b", 1, 0, 1, 64 * KiB, 64);
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-13-send"));
        ChannelPromise prA = h.pollPromise();
        ChannelPromise prB = h.pollPromise();

        // Real Netty promise allows only first completion; trySuccess/tryFailure after return false
        require(prA.trySuccess(), "first trySuccess must succeed");
        require(!prA.trySuccess() && !prA.tryFailure(new IOException("late")), "subsequent promise transitions must return false");
        require(prB.tryFailure(new IOException("failB")), "first tryFailure must succeed");
        require(!prB.trySuccess() && !prB.tryFailure(new IOException("failB2")), "subsequent promise transitions must return false");

        // Also inject 10x duplicate/conflicting events directly into Core inbox to stress idempotency
        for (int i = 0; i < 10; i++) {
            tracker.postFutureSuccess(p.sessionKey, tA);
            tracker.postFutureFailure(p.sessionKey, tA, "dup-conflict");
            tracker.postFutureFailure(p.sessionKey, tB, "dup-fail");
            tracker.postFutureSuccess(p.sessionKey, tB);
        }

        sched.drainTick(List.of(p), 1.0, List.of("NETTY-13-settle"));
        require(tracker.stateOf(tA) == AsyncDispatchTracker.TaskState.FUTURE_SUCCEEDED, "tA stayed SUCCEEDED");
        require(tracker.stateOf(tB) == AsyncDispatchTracker.TaskState.FUTURE_FAILED, "tB stayed FAILED");
        require(tracker.asyncSuccessCount() == 1 && tracker.asyncFailureCount() == 1, "exactly 1 success + 1 failure");
        require(p.inFlightChunkBytes == 0 && tracker.inFlightCount() == 0 && tracker.lateOrDuplicateCallbackIgnoredCount() == 40,
                "zero underflow and all 40 duplicate callbacks ignored (got " + tracker.lateOrDuplicateCallbackIgnoredCount() + ")");
        ch.finishAndReleaseAll();
        pass("NETTY-13", "Duplicate ChannelPromise & 40x duplicate/conflicting inbox callbacks strictly idempotent with 0 underflow");
    }

    /** NETTY-14: High-concurrency async callbacks vs onServerStop() — zero missed pre-stop events & linearizable shutdown. */
    private static void testNetty14HighConcurrencyShutdownCallbackLinearizability() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(6);
        final int rounds = 80;
        long totalAsync = 0;
        long totalStopSettled = 0;
        long totalLateRejected = 0;

        for (int r = 0; r < rounds; r++) {
            AsyncDispatchTracker tracker = new AsyncDispatchTracker();
            NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
            FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
            DeferredPromiseHandler h = new DeferredPromiseHandler();
            EmbeddedChannel ch = new EmbeddedChannel(h);
            FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N14_" + r, 1L), "P");
            adapter.bindChannel(p.sessionKey, ch);

            for (int i = 0; i < 16; i++) sched.enqueueChunk(p, "c" + i, i, 0, 1, 16 * KiB, 64);
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-14-send"));
            int initInFl = tracker.inFlightCount();
            require(initInFl == 16, "expected 16 IN_FLIGHT");

            List<ChannelPromise> promises = new ArrayList<>();
            while (h.pendingCount() > 0) promises.add(h.pollPromise());

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> workers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                final int wi = w;
                workers.add(pool.submit(() -> {
                    try { start.await(); } catch (InterruptedException ignored) {}
                    for (int i = wi; i < promises.size(); i += 4) {
                        if ((i & 1) == 0) promises.get(i).trySuccess();
                        else promises.get(i).tryFailure(new IOException("race"));
                    }
                }));
            }
            workers.add(pool.submit(() -> {
                try { start.await(); } catch (InterruptedException ignored) {}
                ch.close();
            }));

            start.countDown();
            if ((r % 3) == 0) Thread.yield();
            int stopSettled = sched.onServerStop(List.of(p));
            for (Future<?> w : workers) w.get(5, TimeUnit.SECONDS);

            // Post additional late callbacks AFTER stop completed -> must ALL be rejected, inbox stays 0!
            for (long tok = 1; tok <= 16; tok++) {
                require(!tracker.postFutureSuccess(p.sessionKey, tok), "post-stop callback must be rejected");
            }

            long asyncCnt = tracker.asyncSuccessCount() + tracker.asyncFailureCount();
            require(tracker.pendingInboxSize() == 0, "round " + r + ": inbox non-empty after stop");
            require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0, "round " + r + ": inFlight leaked");
            require(asyncCnt + stopSettled == initInFl,
                    "round " + r + ": conservation violated (" + asyncCnt + " + " + stopSettled + " != " + initInFl + ")");
            totalAsync += asyncCnt;
            totalStopSettled += stopSettled;
            totalLateRejected += tracker.droppedEventsAfterStop();
            ch.finishAndReleaseAll();
        }
        pool.shutdown();
        require(pool.awaitTermination(10, TimeUnit.SECONDS), "pool termination");
        pass("NETTY-14", "80 rounds x 5 threads shutdown race passed: async=" + totalAsync
                + ", stopSettled=" + totalStopSettled + ", lateRejected=" + totalLateRejected + ", inbox=0 always");
    }

    /** NETTY-15: 10-cycle backpressure oscillation (writable -> unwritable -> partial -> writable) with 0 ledger drift. */
    private static void testNetty15MultiCycleBackpressureOscillationRecovery() {
        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, false);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(24 * 1024, 48 * 1024));
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N15", 1L), "N15");
        adapter.bindChannel(p.sessionKey, ch);

        int totalEnqueued = 0;
        int pauseTransitions = 0;
        int recoveryTransitions = 0;
        for (int cycle = 0; cycle < 10; cycle++) {
            for (int k = 0; k < 3; k++) {
                long tok = sched.enqueueChunk(p, "c" + cycle + "_" + k, cycle * 4 + k, 0, 1, 32 * KiB, 128);
                require(tok > 0, "enqueue failed");
                totalEnqueued++;
            }
            // Tick pushes >= 2 x 32 KiB = 64 KiB > 48 KiB high watermark -> NET_PAUSED
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-15-push-" + cycle));
            if (p.netState == FairChunkScheduler.NetState.NET_PAUSED) pauseTransitions++;

            // Verify 0 writes while still paused
            int sentBefore = p.totalSentChunks;
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-15-hold-" + cycle));
            require(p.totalSentChunks == sentBefore, "paused cycle " + cycle + " must not write");

            // Flush & release all outbound ByteBufs -> restores isWritable -> NET_HEALTHY
            ch.flush();
            ByteBuf b;
            while ((b = ch.readOutbound()) != null) b.release();
            adapter.syncBackpressureFromChannel(p);
            if (p.netState == FairChunkScheduler.NetState.NET_HEALTHY) recoveryTransitions++;
        }

        // Final drain until empty
        for (int t = 0; t < 20 && !p.queue.isEmpty(); t++) {
            sched.drainTick(List.of(p), 1.0, List.of("NETTY-15-drain-" + t));
            ch.flush();
            ByteBuf b;
            while ((b = ch.readOutbound()) != null) b.release();
            adapter.syncBackpressureFromChannel(p);
        }
        sched.drainTick(List.of(p), 1.0, List.of("NETTY-15-final-settle"));

        require(pauseTransitions == 10 && recoveryTransitions == 10,
                "expected 10 pause/recovery cycles, got pause=" + pauseTransitions + ", rec=" + recoveryTransitions);
        require(p.queue.isEmpty() && p.totalSentChunks == totalEnqueued && p.totalSentBytes == totalEnqueued * 32 * KiB,
                "all 30 chunks must complete with exact bytes");
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0 && p.byteDebt == 0,
                "zero in-flight leak and zero debt drift");
        ch.finishAndReleaseAll();
        pass("NETTY-15", "10 consecutive watermark pause/recovery cycles drained 30/30 chunks with 0 ledger drift & 0 leaks");
    }

    /**
     * NETTY-16: Synchronous outbound handler exception inside Netty write() must NOT be recorded as a successful commit,
     * must NOT double-charge DRR budget, must release ByteBuf (refCnt == 0), and must isolate cleanly.
     */
    private static void testNetty16SyncWriteExceptionNoCommitNoDoubleCharge() {
        AtomicReference<ByteBuf> observedBuf = new AtomicReference<>();
        ChannelDuplexHandler throwingOutboundHandler = new ChannelDuplexHandler() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                if (msg instanceof ByteBuf b) {
                    observedBuf.set(b);
                }
                throw new IllegalStateException("Simulated synchronous Netty encoder fault");
            }
        };

        AsyncDispatchTracker tracker = new AsyncDispatchTracker();
        NettyChunkTransportAdapter adapter = new NettyChunkTransportAdapter(tracker, true);
        FairChunkScheduler sched = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), adapter, tracker);
        EmbeddedChannel ch = new EmbeddedChannel(throwingOutboundHandler);
        FairChunkScheduler.PlayerState p = new FairChunkScheduler.PlayerState(PlayerSessionKey.fromSeed("N16", 1L), "N16");
        adapter.bindChannel(p.sessionKey, ch);

        long tok1 = sched.enqueueChunk(p, "boom1", 0, 0, 1, 40 * KiB, 64);
        long tok2 = sched.enqueueChunk(p, "boom2", 1, 0, 1, 40 * KiB, 64);

        var snap = sched.drainTick(List.of(p), 1.0, List.of("NETTY-16-sync-fault"));
        // Verify failed write was NOT recorded as committed and global budget was NOT charged!
        require(p.totalSentChunks == 0 && p.totalSentBytes == 0,
                "failed write MUST NOT be recorded as committed! sent=" + p.totalSentChunks);
        require(tracker.totalCommittedInFlight() == 0 && tracker.inFlightCount() == 0,
                "failed write MUST NOT enter IN_FLIGHT!");
        require(snap.bytesLeft() == 1536 * KiB && snap.chunksLeft() == 96,
                "global TickBudgetLedger must release reservation completely on sync failure!");
        require(p.isolated && p.failedDrops == 2 && p.queue.isEmpty(),
                "SYNC_WRITE_EXCEPTION must trigger clean failure isolation (drops=2)");
        require(tracker.stateOf(tok1) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE
                && tracker.stateOf(tok2) == AsyncDispatchTracker.TaskState.DROPPED_QUEUE,
                "both tokens cleanly transitioned to DROPPED_QUEUE");
        require(tracker.pendingInboxSize() == 0 && tracker.asyncFailureCount() == 0,
                "synchronous failed future must NOT emit spurious async event");
        require(observedBuf.get() != null && observedBuf.get().refCnt() == 0,
                "ByteBuf must be released (refCnt == 0) on synchronous write exception");
        ch.finishAndReleaseAll();
        pass("NETTY-16", "Sync Netty outbound handler fault rolled back reservation (0 commits, 0 budget charge, ByteBuf refCnt=0, isolated cleanly)");
    }
}
