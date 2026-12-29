package drrmodel;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-thread state-ownership async dispatch tracker with bounded diagnostic history.
 *
 * Fixes:
 * - P0-01 (Concurrency & Ownership):
 *     * Simulated Netty EventLoop threads ONLY enqueue immutable AsyncEvent objects into a lock-free
 *       ConcurrentLinkedQueue (postFutureSuccess / postFutureFailure). They NEVER touch mutable Maps
 *       or PlayerState fields directly.
 *     * The server main thread exclusively owns all mutable maps (queuedRecords, inFlightRecords,
 *       activeSessions, recentHistory) and processes async events via drainAsyncEvents().
 *     * assertMainThread() rejects accidental cross-thread direct mutations.
 * - P0-02 (2-Phase Reservation): Supports QUEUED -> RESERVED -> IN_FLIGHT and RESERVED -> QUEUED rollback.
 * - P1 (Session Identity): Keyed strictly by PlayerSessionKey = (UUID, connectionEpoch), never playerName.
 * - P1 (Bounded Memory):
 *     * Active maps contain ONLY live queued/reserved and live IN_FLIGHT tokens (IN_FLIGHT never evicted).
 *     * Terminal tokens move into a bounded FIFO diagnostic ring (historyCapacity) and never grow unbounded.
 *     * Late/duplicate callbacks remain 100% idempotent even after history eviction because tokens are
 *       never reused and inFlightRecords is the sole authority for active async completions.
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

    public record CompletedEntry(
            long dispatchToken,
            PlayerSessionKey sessionKey,
            TaskState terminalState
    ) {}

    private final Thread mainThread;
    private final int historyCapacity;

    // Cross-thread lock-free inbox: Netty EventLoop producers -> Server Main Thread single consumer
    private final ConcurrentLinkedQueue<AsyncEvent> eventInbox = new ConcurrentLinkedQueue<>();
    private volatile boolean serverStopped;
    private final AtomicLong droppedEventsAfterStop = new AtomicLong();

    // Main-thread exclusively owned state (zero lock contention on tick hot path)
    private final Map<PlayerSessionKey, ReferenceScheduler.PlayerState> activeSessions = new HashMap<>();
    private final Map<Long, TokenRecord> queuedRecords = new HashMap<>();
    private final Map<Long, TokenRecord> inFlightRecords = new HashMap<>();
    private final Map<PlayerSessionKey, Long> inFlightBytesBySession = new HashMap<>();
    private final Deque<CompletedEntry> historyRing;
    private final Map<Long, TaskState> historyLookup;

    // Monotonic cumulative counters (O(1) memory, never require retaining old TokenRecords)
    private long totalRegistered;
    private long totalCommittedInFlight;
    private long asyncSuccessCount;
    private long asyncFailureCount;
    private long lateOrDuplicateCallbackIgnoredCount;
    private long disconnectRaceSettledCount;
    private long shutdownSettledCount;
    private long forgetWhileInFlightCount;
    private long historyEvictedCount;

    public AsyncDispatchTracker() {
        this(Thread.currentThread(), DEFAULT_HISTORY_CAPACITY);
    }

    public AsyncDispatchTracker(Thread mainThread, int historyCapacity) {
        if (historyCapacity < 16) {
            throw new IllegalArgumentException("historyCapacity must be >= 16");
        }
        this.mainThread = mainThread;
        this.historyCapacity = historyCapacity;
        this.historyRing = new ArrayDeque<>(Math.min(historyCapacity, 1024));
        this.historyLookup = new HashMap<>(Math.min(historyCapacity, 1024));
    }

    private void assertMainThread() {
        if (Thread.currentThread() != mainThread) {
            throw new IllegalStateException(
                    "Thread ownership violation: mutable state accessed from " + Thread.currentThread().getName()
                            + ", expected main thread " + mainThread.getName());
        }
    }

    // ==================== Cross-Thread EventLoop Entrypoints (Thread-Safe, Lock-Free) ====================

    /**
     * Thread-safe entrypoint callable from any Netty EventLoop / worker thread.
     * Posts a ChannelFuture success event to the main-thread inbox; never mutates player/tracker maps directly.
     *
     * @return true if accepted into inbox; false if rejected because server is already stopped.
     */
    public boolean postFutureSuccess(PlayerSessionKey sessionKey, long dispatchToken) {
        if (serverStopped) {
            droppedEventsAfterStop.incrementAndGet();
            return false;
        }
        eventInbox.offer(new AsyncEvent(AsyncEventKind.FUTURE_SUCCEEDED, sessionKey, dispatchToken, null));
        return true;
    }

    /**
     * Thread-safe entrypoint callable from any Netty EventLoop / worker thread.
     * Posts a ChannelFuture failure event to the main-thread inbox; never mutates player/tracker maps directly.
     *
     * @return true if accepted into inbox; false if rejected because server is already stopped.
     */
    public boolean postFutureFailure(PlayerSessionKey sessionKey, long dispatchToken, String cause) {
        if (serverStopped) {
            droppedEventsAfterStop.incrementAndGet();
            return false;
        }
        eventInbox.offer(new AsyncEvent(AsyncEventKind.FUTURE_FAILED, sessionKey, dispatchToken, cause));
        return true;
    }

    // ==================== Server Main Thread Exclusive Methods ====================

    public void registerSession(ReferenceScheduler.PlayerState player) {
        assertMainThread();
        if (serverStopped) {
            return;
        }
        activeSessions.put(player.sessionKey, player);
    }

    /**
     * Drains queued async ChannelFuture events on the server main thread and applies state transitions.
     *
     * @param maxEvents maximum events to process this call (Integer.MAX_VALUE for full drain)
     * @return number of inbox events consumed
     */
    public int drainAsyncEvents(int maxEvents) {
        assertMainThread();
        int processed = 0;
        while (processed < maxEvents) {
            AsyncEvent ev = eventInbox.poll();
            if (ev == null) {
                break;
            }
            applyAsyncEventOnMainThread(ev);
            processed++;
        }
        return processed;
    }

    private void applyAsyncEventOnMainThread(AsyncEvent ev) {
        // Check active in-flight map FIRST: sole authority for live async completions
        TokenRecord rec = inFlightRecords.get(ev.dispatchToken());
        if (rec == null) {
            // Token already completed, settled on disconnect/shutdown, or evicted from history -> idempotent ignore
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        // Session identity guard: old/mismatched PlayerSessionKey can never mutate another session
        if (!rec.sessionKey.equals(ev.sessionKey())) {
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        ReferenceScheduler.PlayerState owner = activeSessions.get(rec.sessionKey);
        if (owner == null) {
            // Session already destroyed; retire token cleanly without touching any new session for same UUID
            inFlightRecords.remove(ev.dispatchToken());
            subInFlightSessionBytes(rec.sessionKey, rec.estimatedPayloadBytes);
            recordTerminal(rec, TaskState.SETTLED_ON_DISCONNECT);
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }

        inFlightRecords.remove(ev.dispatchToken());
        subInFlightSessionBytes(rec.sessionKey, rec.estimatedPayloadBytes);
        releaseInFlightBytes(owner, rec.estimatedPayloadBytes);
        if (ev.kind() == AsyncEventKind.FUTURE_SUCCEEDED) {
            recordTerminal(rec, TaskState.FUTURE_SUCCEEDED);
            asyncSuccessCount++;
        } else {
            // CRITICAL: Async failure NEVER re-enqueues and NEVER rolls back TickBudgetLedger/deficit/debt
            recordTerminal(rec, TaskState.FUTURE_FAILED);
            owner.asyncWriteFailures++;
            asyncFailureCount++;
        }
    }

    public void registerQueued(ReferenceScheduler.PlayerState player, long dispatchToken, long chunkKey, long bytes) {
        assertMainThread();
        if (serverStopped) {
            throw new IllegalStateException("Cannot register queued token after server stop");
        }
        activeSessions.putIfAbsent(player.sessionKey, player);
        if (queuedRecords.containsKey(dispatchToken) || inFlightRecords.containsKey(dispatchToken)) {
            throw new IllegalStateException("Duplicate active dispatchToken: " + dispatchToken);
        }
        queuedRecords.put(dispatchToken, new TokenRecord(dispatchToken, player.sessionKey, chunkKey, bytes));
        totalRegistered++;
    }

    public boolean canReserve(long dispatchToken, PlayerSessionKey expectedSession) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        return rec != null
                && rec.state == TaskState.QUEUED
                && rec.sessionKey.equals(expectedSession)
                && !inFlightRecords.containsKey(dispatchToken);
    }

    /** Phase 1 (RESERVED): Marks a QUEUED token as RESERVED prior to sink.dispatch(). */
    public void markReserved(long dispatchToken, PlayerSessionKey expectedSession) {
        assertMainThread();
        if (!canReserve(dispatchToken, expectedSession)) {
            throw new IllegalStateException("I10b violation: cannot reserve token=" + dispatchToken);
        }
        queuedRecords.get(dispatchToken).state = TaskState.RESERVED;
    }

    /** Phase 2a (RELEASE_RESERVATION): Reverts RESERVED -> QUEUED on sync unwritable/reject. */
    public void releaseReservationToQueued(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.RESERVED) {
            throw new IllegalStateException("Cannot release reservation for token=" + dispatchToken);
        }
        rec.state = TaskState.QUEUED;
    }

    /** Phase 2b (COMMITTED -> IN_FLIGHT): Infallible promotion after CHANNEL_ACCEPTED. */
    public void finalizeReservedToInFlight(ReferenceScheduler.PlayerState player, long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.RESERVED || !rec.sessionKey.equals(player.sessionKey)) {
            throw new IllegalStateException("I10b violation: token=" + dispatchToken + " not RESERVED for commit");
        }
        rec.state = TaskState.IN_FLIGHT;
        inFlightRecords.put(dispatchToken, rec);
        inFlightBytesBySession.merge(rec.sessionKey, rec.estimatedPayloadBytes, Long::sum);
        player.inFlightChunkBytes += rec.estimatedPayloadBytes;
        totalCommittedInFlight++;
    }

    /** Fail-stop path if an unrecoverable internal fault hits after CHANNEL_ACCEPTED. */
    public void settleReservedOnPostAcceptFault(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec != null) {
            recordTerminal(rec, TaskState.SETTLED_ON_POST_ACCEPT_FAULT);
        }
    }

    public void markCancelledForget(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot cancel non-QUEUED token=" + dispatchToken);
        }
        recordTerminal(rec, TaskState.CANCELLED_FORGET);
    }

    public void markDroppedQueue(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || (rec.state != TaskState.QUEUED && rec.state != TaskState.RESERVED)) {
            throw new IllegalStateException("I10b violation: cannot drop token=" + dispatchToken);
        }
        recordTerminal(rec, TaskState.DROPPED_QUEUE);
    }

    public void markSkippedStale(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.remove(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot skip non-QUEUED token=" + dispatchToken);
        }
        recordTerminal(rec, TaskState.SKIPPED_STALE);
    }

    /**
     * Settles all IN_FLIGHT tokens belonging strictly to player.sessionKey (UUID + connectionEpoch)
     * and unregisters that session. Never touches any other session for the same UUID.
     */
    public int settleSessionOnDisconnect(ReferenceScheduler.PlayerState player) {
        assertMainThread();
        // Drain any already-enqueued inbox events first so chronological ordering is preserved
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
                disconnectRaceSettledCount++;
            }
        }
        inFlightBytesBySession.remove(player.sessionKey);
        player.inFlightChunkBytes = 0;
        return settled;
    }

    /**
     * Graceful server shutdown: rejects subsequent async posts, drains pending inbox events,
     * and settles any remaining IN_FLIGHT tokens without leaking memory or throwing to EventLoop.
     */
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
            shutdownSettledCount++;
        }
        for (ReferenceScheduler.PlayerState p : activeSessions.values()) {
            p.inFlightChunkBytes = 0;
        }
        for (TokenRecord q : queuedRecords.values()) {
            recordTerminal(q, TaskState.SETTLED_ON_SHUTDOWN);
        }
        queuedRecords.clear();
        inFlightBytesBySession.clear();
        activeSessions.clear();
        return settled;
    }

    public boolean hasInFlightForCoordinate(PlayerSessionKey sessionKey, long chunkKey) {
        assertMainThread();
        for (TokenRecord rec : inFlightRecords.values()) {
            if (rec.sessionKey.equals(sessionKey) && rec.chunkKey == chunkKey) {
                forgetWhileInFlightCount++;
                return true;
            }
        }
        return false;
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

    private void releaseInFlightBytes(ReferenceScheduler.PlayerState player, long bytes) {
        if (player.inFlightChunkBytes < bytes) {
            throw new AssertionError("I10c violation: inFlightChunkBytes underflow for " + player.sessionKey
                    + " (current=" + player.inFlightChunkBytes + ", release=" + bytes + ")");
        }
        player.inFlightChunkBytes -= bytes;
    }

    // ==================== Main-Thread Queries & Diagnostics ====================

    public TaskState stateOf(long dispatchToken) {
        assertMainThread();
        TokenRecord q = queuedRecords.get(dispatchToken);
        if (q != null) return q.state;
        TokenRecord f = inFlightRecords.get(dispatchToken);
        if (f != null) return f.state;
        return historyLookup.get(dispatchToken); // null if evicted from bounded history
    }

    public PlayerSessionKey sessionOfInFlight(long dispatchToken) {
        assertMainThread();
        TokenRecord f = inFlightRecords.get(dispatchToken);
        return f == null ? null : f.sessionKey;
    }

    public Map<Long, TaskState> inFlightStatesFor(PlayerSessionKey sessionKey) {
        assertMainThread();
        Map<Long, TaskState> out = new LinkedHashMap<>();
        for (TokenRecord rec : inFlightRecords.values()) {
            if (rec.sessionKey.equals(sessionKey)) {
                out.put(rec.dispatchToken, rec.state);
            }
        }
        return out;
    }

    private void subInFlightSessionBytes(PlayerSessionKey sessionKey, long bytes) {
        long cur = inFlightBytesBySession.getOrDefault(sessionKey, 0L);
        long next = cur - bytes;
        if (next <= 0L) {
            inFlightBytesBySession.remove(sessionKey);
        } else {
            inFlightBytesBySession.put(sessionKey, next);
        }
    }

    public long expectedInFlightBytesFor(PlayerSessionKey sessionKey) {
        assertMainThread();
        return inFlightBytesBySession.getOrDefault(sessionKey, 0L);
    }

    public int queuedRecordCount() { assertMainThread(); return queuedRecords.size(); }
    public int inFlightCount() { assertMainThread(); return inFlightRecords.size(); }
    public int historySize() { assertMainThread(); return historyRing.size(); }
    public int historyCapacity() { return historyCapacity; }
    public int pendingInboxSize() { return eventInbox.size(); }
    public boolean isServerStopped() { return serverStopped; }

    public long totalRegistered() { return totalRegistered; }
    public long totalCommittedInFlight() { return totalCommittedInFlight; }
    public long asyncSuccessCount() { return asyncSuccessCount; }
    public long asyncFailureCount() { return asyncFailureCount; }
    public long lateOrDuplicateCallbackIgnoredCount() { return lateOrDuplicateCallbackIgnoredCount; }
    public long disconnectRaceSettledCount() { return disconnectRaceSettledCount; }
    public long shutdownSettledCount() { return shutdownSettledCount; }
    public long forgetWhileInFlightCount() { return forgetWhileInFlightCount; }
    public long historyEvictedCount() { return historyEvictedCount; }
    public long droppedEventsAfterStop() { return droppedEventsAfterStop.get(); }
}
