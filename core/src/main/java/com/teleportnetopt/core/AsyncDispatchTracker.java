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
 * Single-thread state-ownership async dispatch tracker with:
 * - P1-01 (v2.2.4): Linearizable lock-free shutdown protocol using 64-bit packed AtomicLong lifecycleState
 *   (Bit 63 = STOP_BIT, Bits 0..62 = active producer count). Producers linearize strictly BEFORE or AFTER
 *   onServerStop(); shutdown waits for all pre-stop producers to finish offer() before final drain, guaranteeing
 *   pendingInboxSize == 0 after onServerStop() with zero lost pre-stop events.
 * - P1-03 (v2.2.4): Strict read-thread boundaries. ALL non-atomic mutable getters enforce assertMainThread().
 *   Cross-thread monitoring MUST read the immutable volatile TrackerMetricsSnapshot via snapshotMetrics().
 *
 * Pure Java 17 — zero Minecraft / Forge / Netty / fastutil / reflection dependencies.
 */
public final class AsyncDispatchTracker {

    public static final int DEFAULT_HISTORY_CAPACITY = 16_384;

    // Bit 63 marks STOPPING/STOPPED; bits 0..62 count active producers inside [acquire -> offer -> release].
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

    public record CompletedEntry(long dispatchToken, PlayerSessionKey sessionKey, TaskState terminalState) {}

    public enum SnapshotConsistency {
        /** Cross-thread monitoring view mixing last main-thread publication with live atomic/inbox gauges. */
        WEAKLY_CONSISTENT,
        /** Snapshot captured & published on the server main thread at an explicit state boundary. */
        MAIN_THREAD_CONSISTENT
    }

    /**
     * Immutable monitoring snapshot safe to read from ANY thread without touching internal maps or PlayerState.
     * Note: All fields are primitives or enums (deeply immutable).
     * See docs/design/METRICS-SNAPSHOT-SEMANTICS.md for exact consistency guarantees per SnapshotConsistency mode.
     */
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

    // Test-only deterministic race/fault-injection hooks (null in normal production execution)
    private volatile Runnable postGateBeforeOfferHook;
    private Runnable midTransitionFaultHook;

    // Main-thread exclusively owned mutable state (zero lock contention on tick hot path)
    private final Map<PlayerSessionKey, FairChunkScheduler.PlayerState> activeSessions = new HashMap<>();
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
    private long historyEvictedCount;
    private long publishEpoch;

    // Cross-thread readable immutable telemetry snapshot published by main thread
    private volatile TrackerMetricsSnapshot publishedSnapshot;

    public AsyncDispatchTracker() {
        this(Thread.currentThread(), DEFAULT_HISTORY_CAPACITY);
    }

    public AsyncDispatchTracker(Thread mainThread, int historyCapacity) {
        if (historyCapacity < 16) throw new IllegalArgumentException("historyCapacity must be >= 16");
        this.mainThread = mainThread;
        this.historyCapacity = historyCapacity;
        this.historyRing = new ArrayDeque<>(Math.min(historyCapacity, 1024));
        this.historyLookup = new HashMap<>(Math.min(historyCapacity, 1024));
        this.publishedSnapshot = buildSnapshot();
    }

    private void assertMainThread() {
        if (Thread.currentThread() != mainThread) {
            throw new IllegalStateException(
                    "Thread ownership violation: main-thread tracker state accessed from "
                            + Thread.currentThread().getName() + " (expected " + mainThread.getName() + ")");
        }
    }

    /** Test-only hook invoked strictly AFTER CAS gate acquisition and BEFORE eventInbox.offer(). */
    public void setPostGateBeforeOfferHookForTest(Runnable hook) {
        assertMainThread();
        this.postGateBeforeOfferHook = hook;
    }

    /** Test-only hook invoked mid-transition inside finalizeReservedToInFlight() to verify rollback safety. */
    public void setMidTransitionFaultHookForTest(Runnable hook) {
        assertMainThread();
        this.midTransitionFaultHook = hook;
    }

    // ==================== Thread-Safe Producer Entrypoints (Lock-Free Hot Path) ====================

    /**
     * Thread-safe entrypoint callable from any Netty EventLoop / worker thread.
     * Linearizable with respect to onServerStop():
     * - Returns true  => guaranteed to be enqueued and drained before onServerStop() finishes.
     * - Returns false => rejected because STOP_BIT was already set; never touches eventInbox.
     */
    public boolean postFutureSuccess(PlayerSessionKey sessionKey, long dispatchToken) {
        return postEvent(new AsyncEvent(AsyncEventKind.FUTURE_SUCCEEDED, sessionKey, dispatchToken, null));
    }

    /**
     * Thread-safe entrypoint callable from any Netty EventLoop / worker thread.
     * Linearizable with respect to onServerStop().
     */
    public boolean postFutureFailure(PlayerSessionKey sessionKey, long dispatchToken, String cause) {
        return postEvent(new AsyncEvent(AsyncEventKind.FUTURE_FAILED, sessionKey, dispatchToken, cause));
    }

    private boolean postEvent(AsyncEvent ev) {
        // Phase 1: Lock-free CAS acquire active producer slot ONLY while STOP_BIT == 0.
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
            // Phase 2: Release active producer slot. If STOP_BIT is now set and active count hits 0, wake shutdown.
            long after = lifecycleState.decrementAndGet();
            if (after == STOP_BIT) {
                synchronized (shutdownWaitMonitor) {
                    shutdownWaitMonitor.notifyAll();
                }
            }
        }
    }

    // ==================== Thread-Safe Read-Only Monitoring APIs ====================

    /**
     * Cross-thread lock-free Weakly Consistent Snapshot (alias of snapshotWeaklyConsistent()).
     * Combines the latest main-thread published counters with live atomic/inbox gauges; fields may
     * come from slightly different observation instants and MUST NOT be treated as strictly atomic across fields.
     */
    public TrackerMetricsSnapshot snapshotMetrics() {
        return snapshotWeaklyConsistent();
    }

    /** Explicit Weakly Consistent Snapshot for cross-thread monitoring, status display, and telemetry polling. */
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
                base.historyEvictedCount(),
                acceptedEventsBeforeStop.get(),
                droppedEventsAfterStop.get(),
                eventInbox.size()
        );
    }

    /**
     * Lock-free cross-thread read of the last unmodified snapshot published by the server main thread.
     * Main-thread-owned fields inside this record are mutually consistent as of publishEpoch, though
     * potentially lagging behind the latest live producer activity.
     */
    public TrackerMetricsSnapshot lastPublishedMainThreadSnapshot() {
        return publishedSnapshot;
    }

    public boolean isServerStopped() { return (lifecycleState.get() & STOP_BIT) != 0L; }
    public int pendingInboxSize() { return eventInbox.size(); }
    public int historyCapacity() { return historyCapacity; }
    public long acceptedEventsBeforeStop() { return acceptedEventsBeforeStop.get(); }
    public long droppedEventsAfterStop() { return droppedEventsAfterStop.get(); }

    // ==================== Server Main Thread Exclusive Methods ====================

    /**
     * Captures and publishes a fresh Main-thread Consistent Snapshot at the current main-thread boundary.
     * Enforces assertMainThread() so it can be used for tick-level diagnostics and internal invariants.
     */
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
                historyEvictedCount,
                acceptedEventsBeforeStop.get(),
                droppedEventsAfterStop.get(),
                eventInbox.size()
        );
    }

    public void registerSession(FairChunkScheduler.PlayerState player) {
        assertMainThread();
        if (!isServerStopped()) activeSessions.put(player.sessionKey, player);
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
        publishMetricsSnapshot();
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
        if (isServerStopped()) throw new IllegalStateException("Server stopped");
        activeSessions.putIfAbsent(player.sessionKey, player);
        if (queuedRecords.containsKey(dispatchToken) || inFlightRecords.containsKey(dispatchToken)) {
            throw new IllegalStateException("Duplicate dispatchToken: " + dispatchToken);
        }
        queuedRecords.put(dispatchToken, new TokenRecord(dispatchToken, player.sessionKey, chunkKey, bytes));
        totalRegistered++;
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

    /**
     * P1 (v2.2.5) Exception-safe transition RESERVED -> IN_FLIGHT:
     * Validates ALL preconditions (non-null player/session, token exists, state == RESERVED,
     * sessionKey match, not already IN_FLIGHT) BEFORE mutating any state or removing from queuedRecords.
     * Provides strong commit-or-rollback consistency if an unexpected runtime fault occurs mid-transition.
     */
    public void finalizeReservedToInFlight(FairChunkScheduler.PlayerState player, long dispatchToken) {
        assertMainThread();
        if (player == null || player.sessionKey == null) {
            throw new IllegalArgumentException("player and player.sessionKey must not be null");
        }
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null) {
            throw new IllegalStateException("Token not present in queuedRecords: " + dispatchToken);
        }
        if (rec.state != TaskState.RESERVED) {
            throw new IllegalStateException("Token not RESERVED for commit: token=" + dispatchToken
                    + ", state=" + rec.state);
        }
        if (!rec.sessionKey.equals(player.sessionKey)) {
            throw new IllegalStateException("Session mismatch on finalize: token=" + dispatchToken
                    + ", expected=" + rec.sessionKey + ", actual=" + player.sessionKey);
        }
        if (inFlightRecords.containsKey(dispatchToken)) {
            throw new IllegalStateException("Duplicate IN_FLIGHT token=" + dispatchToken);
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
            throw new IllegalStateException("Cannot settle non-queued/reserved token=" + dispatchToken
                    + ", state=" + rec.state);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.SETTLED_ON_POST_ACCEPT_FAULT);
    }

    public void markCancelledForget(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("Cannot cancel non-QUEUED token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.CANCELLED_FORGET);
    }

    public void markDroppedQueue(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || (rec.state != TaskState.QUEUED && rec.state != TaskState.RESERVED)) {
            throw new IllegalStateException("Cannot drop token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
        recordTerminal(rec, TaskState.DROPPED_QUEUE);
    }

    public void markSkippedStale(long dispatchToken) {
        assertMainThread();
        TokenRecord rec = queuedRecords.get(dispatchToken);
        if (rec == null || rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("Cannot skip non-QUEUED token=" + dispatchToken);
        }
        queuedRecords.remove(dispatchToken);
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
     * 2. Wait for all producers that acquired slots before STOP_BIT to complete eventInbox.offer() and release.
     * 3. Drain 100% of accepted events on the main thread (zero lost pre-stop events).
     * 4. Settle remaining IN_FLIGHT & QUEUED records to SETTLED_ON_SHUTDOWN and publish final snapshot.
     * Post-condition: pendingInboxSize() == 0, inFlightCount() == 0, queuedRecordCount() == 0.
     */
    public int onServerStop() {
        assertMainThread();
        // Step 1: Atomically close the producer gate (idempotent).
        while (true) {
            long s = lifecycleState.get();
            if ((s & STOP_BIT) != 0L) {
                break;
            }
            if (lifecycleState.compareAndSet(s, s | STOP_BIT)) {
                break;
            }
        }

        // Step 2: Quiescence barrier — wait for every in-flight producer to finish offer() and decrement count.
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

        // Step 3: Drain all accepted pre-stop events before tearing down activeSessions.
        drainAsyncEvents(Integer.MAX_VALUE);

        // Step 4: Settle all remaining IN_FLIGHT & QUEUED records.
        int settled = 0;
        Iterator<Map.Entry<Long, TokenRecord>> it = inFlightRecords.entrySet().iterator();
        while (it.hasNext()) {
            TokenRecord rec = it.next().getValue();
            it.remove();
            recordTerminal(rec, TaskState.SETTLED_ON_SHUTDOWN);
            settled++;
            shutdownSettledCount++;
        }
        for (FairChunkScheduler.PlayerState p : activeSessions.values()) p.inFlightChunkBytes = 0;
        for (TokenRecord q : queuedRecords.values()) recordTerminal(q, TaskState.SETTLED_ON_SHUTDOWN);
        queuedRecords.clear();
        inFlightBytesBySession.clear();
        activeSessions.clear();
        publishMetricsSnapshot();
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

    // ==================== Main-Thread-Only State & Counter Getters (P1-03) ====================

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
    public long historyEvictedCount() { assertMainThread(); return historyEvictedCount; }
}
