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
 * Single-thread state-ownership async dispatch tracker (v2.2.4) aligned 1-to-1 with core.AsyncDispatchTracker.
 *
 * Fixes:
 * - P0-01 (v2.2.3): Single-thread state ownership + lock-free ConcurrentLinkedQueue inbox + assertMainThread().
 * - P1-01 (v2.2.4): Linearizable lock-free shutdown protocol via 64-bit packed AtomicLong lifecycleState
 *   (STOP_BIT | activeProducerCount) + quiescence wait before final drain -> guaranteed pendingInboxSize == 0
 *   and zero lost pre-stop accepted events.
 * - P1-03 (v2.2.4): Strict read-thread boundaries on ALL non-atomic mutable getters; cross-thread monitoring
 *   exclusively reads immutable TrackerMetricsSnapshot via snapshotMetrics().
 */
public final class AsyncDispatchTracker {

    public static final int DEFAULT_HISTORY_CAPACITY = 16_384;

    private static final long STOP_BIT = Long.MIN_VALUE;
    private static final long ACTIVE_PRODUCER_MASK = Long.MAX_VALUE;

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

    public enum SnapshotConsistency {
        WEAKLY_CONSISTENT,
        MAIN_THREAD_CONSISTENT
    }

    public record TrackerMetricsSnapshot(
            SnapshotConsistency consistency,
            long publishEpoch,
            boolean serverStopped,
            int queuedRecordCount,
            int inFlightCount,
            int historySize,
            int historyCapacity,
            long totalRegistered,
            long totalCommittedInFlight,
            long asyncSuccessCount,
            long asyncFailureCount,
            long lateOrDuplicateCallbackIgnoredCount,
            long disconnectRaceSettledCount,
            long shutdownSettledCount,
            long forgetWhileInFlightCount,
            long historyEvictedCount,
            long acceptedEventsBeforeStop,
            long droppedEventsAfterStop,
            int pendingInboxSize
    ) {}

    private final Thread mainThread;
    private final int historyCapacity;

    // Cross-thread lock-free shutdown & inbox primitives
    private final AtomicLong lifecycleState = new AtomicLong(0L);
    private final Object shutdownWaitMonitor = new Object();
    private final ConcurrentLinkedQueue<AsyncEvent> eventInbox = new ConcurrentLinkedQueue<>();
    private final AtomicLong acceptedEventsBeforeStop = new AtomicLong();
    private final AtomicLong droppedEventsAfterStop = new AtomicLong();

    // Test-only deterministic race/fault-injection hooks (null in normal execution)
    private volatile Runnable postGateBeforeOfferHook;
    private Runnable midTransitionFaultHook;

    // Main-thread exclusively owned mutable state
    private final Map<PlayerSessionKey, ReferenceScheduler.PlayerState> activeSessions = new HashMap<>();
    private final Map<Long, TokenRecord> queuedRecords = new HashMap<>();
    private final Map<Long, TokenRecord> inFlightRecords = new HashMap<>();
    private final Map<PlayerSessionKey, Long> inFlightBytesBySession = new HashMap<>();
    private final Deque<CompletedEntry> historyRing;
    private final Map<Long, TaskState> historyLookup;

    // Main-thread exclusively owned counters (all getters enforce assertMainThread)
    private long totalRegistered;
    private long totalCommittedInFlight;
    private long asyncSuccessCount;
    private long asyncFailureCount;
    private long lateOrDuplicateCallbackIgnoredCount;
    private long disconnectRaceSettledCount;
    private long shutdownSettledCount;
    private long forgetWhileInFlightCount;
    private long historyEvictedCount;
    private long publishEpoch;

    private volatile TrackerMetricsSnapshot publishedSnapshot;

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
        this.publishedSnapshot = buildSnapshot();
    }

    private void assertMainThread() {
        if (Thread.currentThread() != mainThread) {
            throw new IllegalStateException(
                    "Thread ownership violation: mutable state accessed from " + Thread.currentThread().getName()
                            + ", expected main thread " + mainThread.getName());
        }
    }

    public void setPostGateBeforeOfferHookForTest(Runnable hook) {
        assertMainThread();
        this.postGateBeforeOfferHook = hook;
    }

    public void setMidTransitionFaultHookForTest(Runnable hook) {
        assertMainThread();
        this.midTransitionFaultHook = hook;
    }

    // ==================== Cross-Thread Producer Entrypoints (Lock-Free Hot Path) ====================

    public boolean postFutureSuccess(PlayerSessionKey sessionKey, long dispatchToken) {
        return postEvent(new AsyncEvent(AsyncEventKind.FUTURE_SUCCEEDED, sessionKey, dispatchToken, null));
    }

    public boolean postFutureFailure(PlayerSessionKey sessionKey, long dispatchToken, String cause) {
        return postEvent(new AsyncEvent(AsyncEventKind.FUTURE_FAILED, sessionKey, dispatchToken, cause));
    }

    private boolean postEvent(AsyncEvent ev) {
        while (true) {
            long s = lifecycleState.get();
            if ((s & STOP_BIT) != 0L) {
                droppedEventsAfterStop.incrementAndGet();
                return false;
            }
            if (lifecycleState.compareAndSet(s, s + 1L)) {
                break;
            }
        }
        try {
            Runnable hook = postGateBeforeOfferHook;
            if (hook != null) {
                hook.run();
            }
            eventInbox.offer(ev);
            acceptedEventsBeforeStop.incrementAndGet();
            return true;
        } finally {
            long after = lifecycleState.decrementAndGet();
            if (after == STOP_BIT) {
                synchronized (shutdownWaitMonitor) {
                    shutdownWaitMonitor.notifyAll();
                }
            }
        }
    }

    // ==================== Thread-Safe Read-Only Monitoring APIs ====================

    public TrackerMetricsSnapshot snapshotMetrics() {
        return snapshotWeaklyConsistent();
    }

    public TrackerMetricsSnapshot snapshotWeaklyConsistent() {
        TrackerMetricsSnapshot base = publishedSnapshot;
        return new TrackerMetricsSnapshot(
                SnapshotConsistency.WEAKLY_CONSISTENT,
                base.publishEpoch(),
                isServerStopped(),
                base.queuedRecordCount(),
                base.inFlightCount(),
                base.historySize(),
                base.historyCapacity(),
                base.totalRegistered(),
                base.totalCommittedInFlight(),
                base.asyncSuccessCount(),
                base.asyncFailureCount(),
                base.lateOrDuplicateCallbackIgnoredCount(),
                base.disconnectRaceSettledCount(),
                base.shutdownSettledCount(),
                base.forgetWhileInFlightCount(),
                base.historyEvictedCount(),
                acceptedEventsBeforeStop.get(),
                droppedEventsAfterStop.get(),
                eventInbox.size()
        );
    }

    public TrackerMetricsSnapshot lastPublishedMainThreadSnapshot() {
        return publishedSnapshot;
    }

    public boolean isServerStopped() { return (lifecycleState.get() & STOP_BIT) != 0L; }
    public int pendingInboxSize() { return eventInbox.size(); }
    public int historyCapacity() { return historyCapacity; }
    public long acceptedEventsBeforeStop() { return acceptedEventsBeforeStop.get(); }
    public long droppedEventsAfterStop() { return droppedEventsAfterStop.get(); }

    // ==================== Server Main Thread Exclusive Methods ====================

    public TrackerMetricsSnapshot snapshotMainThreadConsistent() {
        assertMainThread();
        TrackerMetricsSnapshot snap = buildSnapshot();
        this.publishedSnapshot = snap;
        return snap;
    }

    public void publishMetricsSnapshot() {
        assertMainThread();
        this.publishedSnapshot = buildSnapshot();
    }

    private TrackerMetricsSnapshot buildSnapshot() {
        long epoch = ++publishEpoch;
        return new TrackerMetricsSnapshot(
                SnapshotConsistency.MAIN_THREAD_CONSISTENT,
                epoch,
                isServerStopped(),
                queuedRecords.size(),
                inFlightRecords.size(),
                historyRing.size(),
                historyCapacity,
                totalRegistered,
                totalCommittedInFlight,
                asyncSuccessCount,
                asyncFailureCount,
                lateOrDuplicateCallbackIgnoredCount,
                disconnectRaceSettledCount,
                shutdownSettledCount,
                forgetWhileInFlightCount,
                historyEvictedCount,
                acceptedEventsBeforeStop.get(),
                droppedEventsAfterStop.get(),
                eventInbox.size()
        );
    }

    public void registerSession(ReferenceScheduler.PlayerState player) {
        assertMainThread();
        if (isServerStopped()) {
            return;
        }
        activeSessions.put(player.sessionKey, player);
    }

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
        publishMetricsSnapshot();
        return processed;
    }

    private void applyAsyncEventOnMainThread(AsyncEvent ev) {
        TokenRecord rec = inFlightRecords.get(ev.dispatchToken());
        if (rec == null) {
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        if (!rec.sessionKey.equals(ev.sessionKey())) {
            lateOrDuplicateCallbackIgnoredCount++;
            return;
        }
        ReferenceScheduler.PlayerState owner = activeSessions.get(rec.sessionKey);
        if (owner == null) {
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
            recordTerminal(rec, TaskState.FUTURE_FAILED);
            owner.asyncWriteFailures++;
            asyncFailureCount++;
        }
    }

    public void registerQueued(ReferenceScheduler.PlayerState player, long dispatchToken, long chunkKey, long bytes) {
        assertMainThread();
        if (isServerStopped()) {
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

    public void markReserved(long dispatchToken, PlayerSessionKey expectedSession) {
        assertMainThread();
        if (!canReserve(dispatchToken, expectedSession)) {
            throw new IllegalStateException("I10b violation: cannot reserve token=" + dispatchToken);
        }
        queuedRecords.get(dispatchToken).state = TaskState.RESERVED;
    }

    public void releaseReservationToQueued(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.RESERVED) {
            throw new IllegalStateException("Cannot release reservation for token=" + dispatchToken);
        }
        rec.state = TaskState.QUEUED;
    }

    public void finalizeReservedToInFlight(ReferenceScheduler.PlayerState player, long dispatchToken) {
        assertMainThread();
        if (player == null || player.sessionKey == null) {
            throw new IllegalArgumentException("player and player.sessionKey must not be null");
        }
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null) {
            throw new IllegalStateException("I10b violation: token=" + dispatchToken + " not present in queuedRecords");
        }
        if (rec.state != TaskState.RESERVED) {
            throw new IllegalStateException("I10b violation: token=" + dispatchToken
                    + " not RESERVED for commit (state=" + rec.state + ")");
        }
        if (!rec.sessionKey.equals(player.sessionKey)) {
            throw new IllegalStateException("I10b violation: session mismatch for token=" + dispatchToken);
        }
        if (inFlightRecords.containsKey(dispatchToken)) {
            throw new IllegalStateException("I10b violation: duplicate IN_FLIGHT token=" + dispatchToken);
        }

        TaskState prevState = rec.state;
        long prevPlayerInFlight = player.inFlightChunkBytes;
        long prevSessionInFlight = inFlightBytesBySession.getOrDefault(rec.sessionKey, 0L);
        long prevCommitted = totalCommittedInFlight;
        try {
            rec.state = TaskState.IN_FLIGHT;
            inFlightRecords.put(dispatchToken, rec);
            inFlightBytesBySession.put(rec.sessionKey, prevSessionInFlight + rec.estimatedPayloadBytes);
            player.inFlightChunkBytes = prevPlayerInFlight + rec.estimatedPayloadBytes;
            totalCommittedInFlight = prevCommitted + 1L;
            if (midTransitionFaultHook != null) {
                midTransitionFaultHook.run();
            }
            queuedRecords.remove(dispatchToken);
        } catch (RuntimeException | Error ex) {
            rec.state = prevState;
            inFlightRecords.remove(dispatchToken);
            if (prevSessionInFlight == 0L) {
                inFlightBytesBySession.remove(rec.sessionKey);
            } else {
                inFlightBytesBySession.put(rec.sessionKey, prevSessionInFlight);
            }
            player.inFlightChunkBytes = prevPlayerInFlight;
            totalCommittedInFlight = prevCommitted;
            queuedRecords.put(dispatchToken, rec);
            throw ex;
        }
    }

    public void settleReservedOnPostAcceptFault(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null) return;
        if (rec.state != TaskState.RESERVED && rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("Cannot settle non-queued/reserved token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.SETTLED_ON_POST_ACCEPT_FAULT);
    }

    public void markCancelledForget(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot cancel non-QUEUED token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.CANCELLED_FORGET);
    }

    public void markDroppedQueue(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || (rec.state != TaskState.QUEUED && rec.state != TaskState.RESERVED)) {
            throw new IllegalStateException("I10b violation: cannot drop token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.DROPPED_QUEUE);
    }

    public void markSkippedStale(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot skip non-QUEUED token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.SKIPPED_STALE);
    }

    public int settleSessionOnDisconnect(ReferenceScheduler.PlayerState player) {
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
                disconnectRaceSettledCount++;
            }
        }
        inFlightBytesBySession.remove(player.sessionKey);
        player.inFlightChunkBytes = 0;
        publishMetricsSnapshot();
        return settled;
    }

    /**
     * Linearizable server shutdown protocol (P1-01):
     * 1. Atomically set STOP_BIT so no new producer can acquire an offer slot.
     * 2. Wait until all in-flight producers that passed the gate finish offer() & release.
     * 3. Final drain of 100% of accepted events before clearing activeSessions.
     * 4. Settle remaining IN_FLIGHT & QUEUED records to SETTLED_ON_SHUTDOWN and publish snapshot.
     */
    public int onServerStop() {
        assertMainThread();
        while (true) {
            long s = lifecycleState.get();
            if ((s & STOP_BIT) != 0L) {
                break;
            }
            if (lifecycleState.compareAndSet(s, s | STOP_BIT)) {
                break;
            }
        }

        boolean interrupted = false;
        while ((lifecycleState.get() & ACTIVE_PRODUCER_MASK) != 0L) {
            synchronized (shutdownWaitMonitor) {
                if ((lifecycleState.get() & ACTIVE_PRODUCER_MASK) != 0L) {
                    try {
                        shutdownWaitMonitor.wait(5L);
                    } catch (InterruptedException ie) {
                        interrupted = true;
                    }
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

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
        publishMetricsSnapshot();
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

    private void subInFlightSessionBytes(PlayerSessionKey sessionKey, long bytes) {
        long cur = inFlightBytesBySession.getOrDefault(sessionKey, 0L);
        long next = cur - bytes;
        if (next <= 0L) {
            inFlightBytesBySession.remove(sessionKey);
        } else {
            inFlightBytesBySession.put(sessionKey, next);
        }
    }

    // ==================== Main-Thread-Only Queries & Counters (P1-03) ====================

    public TaskState stateOf(long dispatchToken) {
        assertMainThread();
        TokenRecord q = queuedRecords.get(dispatchToken);
        if (q != null) return q.state;
        TokenRecord f = inFlightRecords.get(dispatchToken);
        if (f != null) return f.state;
        return historyLookup.get(dispatchToken);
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

    public long expectedInFlightBytesFor(PlayerSessionKey sessionKey) {
        assertMainThread();
        return inFlightBytesBySession.getOrDefault(sessionKey, 0L);
    }

    public int queuedRecordCount() { assertMainThread(); return queuedRecords.size(); }
    public int inFlightCount() { assertMainThread(); return inFlightRecords.size(); }
    public int historySize() { assertMainThread(); return historyRing.size(); }
    public long totalRegistered() { assertMainThread(); return totalRegistered; }
    public long totalCommittedInFlight() { assertMainThread(); return totalCommittedInFlight; }
    public long asyncSuccessCount() { assertMainThread(); return asyncSuccessCount; }
    public long asyncFailureCount() { assertMainThread(); return asyncFailureCount; }
    public long lateOrDuplicateCallbackIgnoredCount() { assertMainThread(); return lateOrDuplicateCallbackIgnoredCount; }
    public long disconnectRaceSettledCount() { assertMainThread(); return disconnectRaceSettledCount; }
    public long shutdownSettledCount() { assertMainThread(); return shutdownSettledCount; }
    public long forgetWhileInFlightCount() { assertMainThread(); return forgetWhileInFlightCount; }
    public long historyEvictedCount() { assertMainThread(); return historyEvictedCount; }
}
