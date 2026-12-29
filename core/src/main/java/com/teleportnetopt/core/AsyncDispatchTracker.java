package com.teleportnetopt.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-thread state-ownership async dispatch tracker with lock-free EventLoop inbox
 * and bounded diagnostic history ring. Pure Java 17 — zero external dependencies.
 */
public final class AsyncDispatchTracker {

    public static final int DEFAULT_HISTORY_CAPACITY = 16_384;

    public enum TaskState {
        QUEUED,
        RESERVED,
        CANCELLED_FORGET,
        DROPPED_QUEUE,
        SKIPPED_STALE,
        IN_FLIGHT,
        FUTURE_SUCCEEDED,
        FUTURE_FAILED,
        SETTLED_ON_DISCONNECT,
        SETTLED_ON_SHUTDOWN,
        SETTLED_ON_POST_ACCEPT_FAULT
    }

    public enum AsyncEventKind {
        FUTURE_SUCCEEDED,
        FUTURE_FAILED
    }

    public record AsyncEvent(
            AsyncEventKind kind,
            PlayerSessionKey sessionKey,
            long dispatchToken,
            String cause
    ) {}

    public static final class TokenRecord {
        public final long dispatchToken;
        public final PlayerSessionKey sessionKey;
        public final long chunkKey;
        public final long estimatedPayloadBytes;
        public TaskState state;

        TokenRecord(long dispatchToken, PlayerSessionKey sessionKey, long chunkKey, long estimatedPayloadBytes) {
            this.dispatchToken = dispatchToken;
            this.sessionKey = sessionKey;
            this.chunkKey = chunkKey;
            this.estimatedPayloadBytes = estimatedPayloadBytes;
            this.state = TaskState.QUEUED;
        }
    }

    public record CompletedEntry(long dispatchToken, PlayerSessionKey sessionKey, TaskState terminalState) {}

    private final Thread mainThread;
    private final int historyCapacity;

    private final ConcurrentLinkedQueue<AsyncEvent> eventInbox = new ConcurrentLinkedQueue<>();
    private volatile boolean serverStopped;
    private final AtomicLong droppedEventsAfterStop = new AtomicLong();

    private final Map<PlayerSessionKey, FairChunkScheduler.PlayerState> activeSessions = new HashMap<>();
    private final Map<Long, TokenRecord> queuedRecords = new HashMap<>();
    private final Map<Long, TokenRecord> inFlightRecords = new HashMap<>();
    private final Map<PlayerSessionKey, Long> inFlightBytesBySession = new HashMap<>();
    private final Deque<CompletedEntry> historyRing;
    private final Map<Long, TaskState> historyLookup;

    private long totalCommittedInFlight;
    private long asyncSuccessCount;
    private long asyncFailureCount;
    private long lateOrDuplicateCallbackIgnoredCount;
    private long historyEvictedCount;

    public AsyncDispatchTracker() {
        this(Thread.currentThread(), DEFAULT_HISTORY_CAPACITY);
    }

    public AsyncDispatchTracker(Thread mainThread, int historyCapacity) {
        if (historyCapacity < 16) throw new IllegalArgumentException("historyCapacity must be >= 16");
        this.mainThread = mainThread;
        this.historyCapacity = historyCapacity;
        this.historyRing = new ArrayDeque<>(Math.min(historyCapacity, 1024));
        this.historyLookup = new HashMap<>(Math.min(historyCapacity, 1024));
    }

    private void assertMainThread() {
        if (Thread.currentThread() != mainThread) {
            throw new IllegalStateException("Thread ownership violation: " + Thread.currentThread().getName());
        }
    }

    public boolean postFutureSuccess(PlayerSessionKey sessionKey, long dispatchToken) {
        if (serverStopped) {
            droppedEventsAfterStop.incrementAndGet();
            return false;
        }
        eventInbox.offer(new AsyncEvent(AsyncEventKind.FUTURE_SUCCEEDED, sessionKey, dispatchToken, null));
        return true;
    }

    public boolean postFutureFailure(PlayerSessionKey sessionKey, long dispatchToken, String cause) {
        if (serverStopped) {
            droppedEventsAfterStop.incrementAndGet();
            return false;
        }
        eventInbox.offer(new AsyncEvent(AsyncEventKind.FUTURE_FAILED, sessionKey, dispatchToken, cause));
        return true;
    }

    public void registerSession(FairChunkScheduler.PlayerState player) {
        assertMainThread();
        if (!serverStopped) activeSessions.put(player.sessionKey, player);
    }

    public int drainAsyncEvents(int maxEvents) {
        assertMainThread();
        int processed = 0;
        while (processed < maxEvents) {
            AsyncEvent ev = eventInbox.poll();
            if (ev == null) break;
            applyAsyncEventOnMainThread(ev);
            processed++;
        }
        return processed;
    }

    private void applyAsyncEventOnMainThread(AsyncEvent ev) {
        TokenRecord rec = inFlightRecords.get(ev.dispatchToken());
        if (rec == null || !rec.sessionKey.equals(ev.sessionKey())) {
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        FairChunkScheduler.PlayerState owner = activeSessions.get(rec.sessionKey);
        inFlightRecords.remove(ev.dispatchToken());
        subInFlightSessionBytes(rec.sessionKey, rec.estimatedPayloadBytes);
        if (owner == null) {
            recordTerminal(rec, TaskState.SETTLED_ON_DISCONNECT);
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        if (owner.inFlightChunkBytes < rec.estimatedPayloadBytes) {
            throw new AssertionError("inFlightChunkBytes underflow for " + owner.sessionKey);
        }
        owner.inFlightChunkBytes -= rec.estimatedPayloadBytes;
        if (ev.kind() == AsyncEventKind.FUTURE_SUCCEEDED) {
            recordTerminal(rec, TaskState.FUTURE_SUCCEEDED);
            asyncSuccessCount++;
        } else {
            recordTerminal(rec, TaskState.FUTURE_FAILED);
            owner.asyncWriteFailures++;
            asyncFailureCount++;
        }
    }

    public void registerQueued(FairChunkScheduler.PlayerState player, long dispatchToken, long chunkKey, long bytes) {
        assertMainThread();
        if (serverStopped) throw new IllegalStateException("Server stopped");
        activeSessions.putIfAbsent(player.sessionKey, player);
        if (queuedRecords.containsKey(dispatchToken) || inFlightRecords.containsKey(dispatchToken)) {
            throw new IllegalStateException("Duplicate dispatchToken: " + dispatchToken);
        }
        queuedRecords.put(dispatchToken, new TokenRecord(dispatchToken, player.sessionKey, chunkKey, bytes));
    }

    public boolean canReserve(long dispatchToken, PlayerSessionKey expectedSession) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        return rec != null && rec.state == TaskState.QUEUED
                && rec.sessionKey.equals(expectedSession)
                && !inFlightRecords.containsKey(dispatchToken);
    }

    public void markReserved(long dispatchToken, PlayerSessionKey expectedSession) {
        assertMainThread();
        if (!canReserve(dispatchToken, expectedSession)) {
            throw new IllegalStateException("Cannot reserve token=" + dispatchToken);
        }
        queuedRecords.get(dispatchToken).state = TaskState.RESERVED;
    }

    public void releaseReservationToQueued(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.RESERVED) {
            throw new IllegalStateException("Cannot release token=" + dispatchToken);
        }
        rec.state = TaskState.QUEUED;
    }

    public void finalizeReservedToInFlight(FairChunkScheduler.PlayerState player, long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.RESERVED || !rec.sessionKey.equals(player.sessionKey)) {
            throw new IllegalStateException("Token not RESERVED for commit: " + dispatchToken);
        }
        rec.state = TaskState.IN_FLIGHT;
        inFlightRecords.put(dispatchToken, rec);
        inFlightBytesBySession.merge(rec.sessionKey, rec.estimatedPayloadBytes, Long::sum);
        player.inFlightChunkBytes += rec.estimatedPayloadBytes;
        totalCommittedInFlight++;
    }

    public void settleReservedOnPostAcceptFault(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec != null) recordTerminal(rec, TaskState.SETTLED_ON_POST_ACCEPT_FAULT);
    }

    public void markCancelledForget(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) throw new IllegalStateException("Not QUEUED");
        recordTerminal(rec, TaskState.CANCELLED_FORGET);
    }

    public void markDroppedQueue(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || (rec.state != TaskState.QUEUED && rec.state != TaskState.RESERVED)) {
            throw new IllegalStateException("Cannot drop token=" + dispatchToken);
        }
        recordTerminal(rec, TaskState.DROPPED_QUEUE);
    }

    public void markSkippedStale(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) throw new IllegalStateException("Not QUEUED");
        recordTerminal(rec, TaskState.SKIPPED_STALE);
    }

    public int settleSessionOnDisconnect(FairChunkScheduler.PlayerState player) {
        assertMainThread();
        drainAsyncEvents(Integer.MAX_VALUE);
        activeSessions.remove(player.sessionKey);
        int settled = 0;
        Iterator<Map.Entry<Long, TokenRecord>> it = inFlightRecords.entrySet().iterator();
        while (it.hasNext()) {
            TokenRecord rec = it.next().getValue();
            if (rec.sessionKey.equals(player.sessionKey)) {
                it.remove();
                recordTerminal(rec, TaskState.SETTLED_ON_DISCONNECT);
                settled++;
            }
        }
        inFlightBytesBySession.remove(player.sessionKey);
        player.inFlightChunkBytes = 0;
        return settled;
    }

    public int onServerStop() {
        assertMainThread();
        serverStopped = true;
        drainAsyncEvents(Integer.MAX_VALUE);
        int settled = 0;
        Iterator<Map.Entry<Long, TokenRecord>> it = inFlightRecords.entrySet().iterator();
        while (it.hasNext()) {
            TokenRecord rec = it.next().getValue();
            it.remove();
            recordTerminal(rec, TaskState.SETTLED_ON_SHUTDOWN);
            settled++;
        }
        for (FairChunkScheduler.PlayerState p : activeSessions.values()) p.inFlightChunkBytes = 0;
        for (TokenRecord q : queuedRecords.values()) recordTerminal(q, TaskState.SETTLED_ON_SHUTDOWN);
        queuedRecords.clear();
        inFlightBytesBySession.clear();
        activeSessions.clear();
        return settled;
    }

    private void recordTerminal(TokenRecord rec, TaskState terminal) {
        rec.state = terminal;
        if (historyRing.size() >= historyCapacity) {
            CompletedEntry oldest = historyRing.pollFirst();
            if (oldest != null) {
                historyLookup.remove(oldest.dispatchToken());
                historyEvictedCount++;
            }
        }
        historyRing.addLast(new CompletedEntry(rec.dispatchToken, rec.sessionKey, terminal));
        historyLookup.put(rec.dispatchToken, terminal);
    }

    private void subInFlightSessionBytes(PlayerSessionKey sessionKey, long bytes) {
        long next = inFlightBytesBySession.getOrDefault(sessionKey, 0L) - bytes;
        if (next <= 0L) inFlightBytesBySession.remove(sessionKey);
        else inFlightBytesBySession.put(sessionKey, next);
    }

    public TaskState stateOf(long dispatchToken) {
        assertMainThread();
        TokenRecord q = queuedRecords.get(dispatchToken);
        if (q != null) return q.state;
        TokenRecord f = inFlightRecords.get(dispatchToken);
        if (f != null) return f.state;
        return historyLookup.get(dispatchToken);
    }

    public Map<Long, TaskState> inFlightStatesFor(PlayerSessionKey sessionKey) {
        assertMainThread();
        Map<Long, TaskState> out = new LinkedHashMap<>();
        for (TokenRecord rec : inFlightRecords.values()) {
            if (rec.sessionKey.equals(sessionKey)) out.put(rec.dispatchToken, rec.state);
        }
        return out;
    }

    public long expectedInFlightBytesFor(PlayerSessionKey sessionKey) {
        assertMainThread();
        return inFlightBytesBySession.getOrDefault(sessionKey, 0L);
    }

    public int inFlightCount() { assertMainThread(); return inFlightRecords.size(); }
    public int historySize() { assertMainThread(); return historyRing.size(); }
    public long totalCommittedInFlight() { return totalCommittedInFlight; }
    public long asyncSuccessCount() { return asyncSuccessCount; }
    public long asyncFailureCount() { return asyncFailureCount; }
    public long lateOrDuplicateCallbackIgnoredCount() { return lateOrDuplicateCallbackIgnoredCount; }
    public long historyEvictedCount() { return historyEvictedCount; }
    public long droppedEventsAfterStop() { return droppedEventsAfterStop.get(); }
}
