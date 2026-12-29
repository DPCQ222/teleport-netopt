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
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
}
