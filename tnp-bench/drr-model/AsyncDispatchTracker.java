package drrmodel;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Tracks per-dispatchToken lifecycle states across sync L2 commit and async L3 ChannelFuture completion.
 *
 * Fixes:
 * - P0-01: Forget is bound strictly to queued task instances (dispatchToken), never permanently poisoning coordinates.
 * - P0-02: Uniqueness (I7) is tracked per dispatchToken, allowing the same (cx, cz) coordinate to reload & re-send.
 * - P0-03: Full async ChannelFuture model: success, failure, duplicate callback idempotency, disconnect race,
 *          and Forget-vs-in-flight race.
 * - P1-06: Verifies I10b (monotonic task token lifecycle) and I10c (exact single in-flight byte release).
 */
public final class AsyncDispatchTracker {

    public enum TaskState {
        QUEUED,
        CANCELLED_FORGET,
        DROPPED_QUEUE,
        SKIPPED_STALE,
        IN_FLIGHT,
        FUTURE_SUCCEEDED,
        FUTURE_FAILED,
        SETTLED_ON_DISCONNECT
    }

    public static final class TokenRecord {
        public final long dispatchToken;
        public final String playerName;
        public final long chunkKey;
        public final long estimatedPayloadBytes;
        public TaskState state;

        TokenRecord(long dispatchToken, String playerName, long chunkKey, long estimatedPayloadBytes) {
            this.dispatchToken = dispatchToken;
            this.playerName = playerName;
            this.chunkKey = chunkKey;
            this.estimatedPayloadBytes = estimatedPayloadBytes;
            this.state = TaskState.QUEUED;
        }
    }

    private final Map<Long, TokenRecord> records = new HashMap<>();
    private final Map<Long, TokenRecord> inFlight = new HashMap<>();

    private long asyncSuccessCount;
    private long asyncFailureCount;
    private long duplicateCallbackIgnoredCount;
    private long disconnectRaceSettledCount;
    private long forgetWhileInFlightCount;

    public void registerQueued(long dispatchToken, String playerName, long chunkKey, long bytes) {
        if (records.containsKey(dispatchToken)) {
            throw new IllegalStateException("Duplicate dispatchToken allocated: " + dispatchToken);
        }
        records.put(dispatchToken, new TokenRecord(dispatchToken, playerName, chunkKey, bytes));
    }

    public void markCancelledForget(long dispatchToken) {
        TokenRecord rec = requireRecord(dispatchToken);
        if (rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot mark CANCELLED_FORGET from " + rec.state);
        }
        rec.state = TaskState.CANCELLED_FORGET;
    }

    public void markDroppedQueue(long dispatchToken) {
        TokenRecord rec = requireRecord(dispatchToken);
        if (rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot mark DROPPED_QUEUE from " + rec.state);
        }
        rec.state = TaskState.DROPPED_QUEUE;
    }

    public void markSkippedStale(long dispatchToken) {
        TokenRecord rec = requireRecord(dispatchToken);
        if (rec.state != TaskState.QUEUED) {
            throw new IllegalStateException("I10b violation: cannot mark SKIPPED_STALE from " + rec.state);
        }
        rec.state = TaskState.SKIPPED_STALE;
    }

    /** Pre-validation for P1-03 transaction safety before mutating any state. */
    public boolean canTransitionToInFlight(long dispatchToken) {
        TokenRecord rec = records.get(dispatchToken);
        return rec != null && rec.state == TaskState.QUEUED && !inFlight.containsKey(dispatchToken);
    }

    public void markInFlight(ReferenceScheduler.PlayerState player, long dispatchToken) {
        TokenRecord rec = requireRecord(dispatchToken);
        if (rec.state != TaskState.QUEUED || inFlight.containsKey(dispatchToken)) {
            throw new IllegalStateException("I10b/I7 violation: token " + dispatchToken + " cannot enter IN_FLIGHT from " + rec.state);
        }
        rec.state = TaskState.IN_FLIGHT;
        inFlight.put(dispatchToken, rec);
        player.inFlightChunkBytes += rec.estimatedPayloadBytes;
    }

    /**
     * Simulates L3 ChannelFuture asynchronous success callback (Netty EventLoop).
     * Idempotent on duplicate callbacks or callbacks arriving after disconnect.
     *
     * @return true if this call transitioned IN_FLIGHT -> FUTURE_SUCCEEDED; false if ignored as duplicate/late.
     */
    public boolean onFutureSuccess(ReferenceScheduler.PlayerState player, long dispatchToken) {
        TokenRecord rec = records.get(dispatchToken);
        if (rec == null) {
            throw new IllegalArgumentException("Unknown dispatchToken: " + dispatchToken);
        }
        if (!rec.playerName.equals(player.name)) {
            throw new IllegalArgumentException("Owner mismatch for token=" + dispatchToken
                    + ": record belongs to " + rec.playerName + ", got " + player.name);
        }
        if (rec.state != TaskState.IN_FLIGHT) {
            // Duplicate callback or late callback after disconnect: idempotently ignore
            duplicateCallbackIgnoredCount++;
            return false;
        }
        inFlight.remove(dispatchToken);
        rec.state = TaskState.FUTURE_SUCCEEDED;
        releaseInFlightBytes(player, rec.estimatedPayloadBytes);
        asyncSuccessCount++;
        return true;
    }

    /**
     * Simulates L3 ChannelFuture asynchronous failure callback (Netty EventLoop).
     * CRITICAL: Never re-enqueues the chunk and never rolls back already-committed TickBudgetLedger/deficit/debt.
     *
     * @return true if this call transitioned IN_FLIGHT -> FUTURE_FAILED; false if ignored as duplicate/late.
     */
    public boolean onFutureFailure(ReferenceScheduler.PlayerState player, long dispatchToken, String cause) {
        TokenRecord rec = records.get(dispatchToken);
        if (rec == null) {
            throw new IllegalArgumentException("Unknown dispatchToken: " + dispatchToken);
        }
        if (!rec.playerName.equals(player.name)) {
            throw new IllegalArgumentException("Owner mismatch for token=" + dispatchToken
                    + ": record belongs to " + rec.playerName + ", got " + player.name);
        }
        if (rec.state != TaskState.IN_FLIGHT) {
            duplicateCallbackIgnoredCount++;
            return false;
        }
        inFlight.remove(dispatchToken);
        rec.state = TaskState.FUTURE_FAILED;
        releaseInFlightBytes(player, rec.estimatedPayloadBytes);
        player.asyncWriteFailures++;
        asyncFailureCount++;
        return true;
    }

    /**
     * Settles all in-flight tokens for a disconnected/isolated player so late Netty callbacks
     * cannot cause negative inFlightChunkBytes or corrupt a reconnected session.
     */
    public int settleAllOnDisconnect(ReferenceScheduler.PlayerState player) {
        int settled = 0;
        Iterator<Map.Entry<Long, TokenRecord>> it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            TokenRecord rec = it.next().getValue();
            if (rec.playerName.equals(player.name)) {
                rec.state = TaskState.SETTLED_ON_DISCONNECT;
                it.remove();
                settled++;
                disconnectRaceSettledCount++;
            }
        }
        player.inFlightChunkBytes = 0;
        return settled;
    }

    /**
     * Observes a Forget event for (player, chunkKey). Does NOT disturb in-flight tokens
     * (they already entered Netty before the Forget packet; TCP preserves order), nor does it
     * permanently poison chunkKey for future re-enqueues.
     */
    public boolean hasInFlightForCoordinate(String playerName, long chunkKey) {
        for (TokenRecord rec : inFlight.values()) {
            if (rec.playerName.equals(playerName) && rec.chunkKey == chunkKey) {
                forgetWhileInFlightCount++;
                return true;
            }
        }
        return false;
    }

    private void releaseInFlightBytes(ReferenceScheduler.PlayerState player, long bytes) {
        if (player.inFlightChunkBytes < bytes) {
            throw new AssertionError("I10c violation: inFlightChunkBytes underflow for " + player.name
                    + " (current=" + player.inFlightChunkBytes + ", release=" + bytes + ")");
        }
        player.inFlightChunkBytes -= bytes;
    }

    private TokenRecord requireRecord(long dispatchToken) {
        TokenRecord rec = records.get(dispatchToken);
        if (rec == null) {
            throw new IllegalStateException("Unregistered dispatchToken: " + dispatchToken);
        }
        return rec;
    }

    public TaskState stateOf(long dispatchToken) {
        TokenRecord rec = records.get(dispatchToken);
        return rec == null ? null : rec.state;
    }

    public String ownerOf(long dispatchToken) {
        TokenRecord rec = records.get(dispatchToken);
        return rec == null ? null : rec.playerName;
    }

    public int inFlightCount() { return inFlight.size(); }
    public int inFlightCountFor(String playerName) {
        int c = 0;
        for (TokenRecord rec : inFlight.values()) {
            if (rec.playerName.equals(playerName)) c++;
        }
        return c;
    }

    public long expectedInFlightBytesFor(String playerName) {
        long sum = 0;
        for (TokenRecord rec : inFlight.values()) {
            if (rec.playerName.equals(playerName)) sum += rec.estimatedPayloadBytes;
        }
        return sum;
    }

    public long asyncSuccessCount() { return asyncSuccessCount; }
    public long asyncFailureCount() { return asyncFailureCount; }
    public long duplicateCallbackIgnoredCount() { return duplicateCallbackIgnoredCount; }
    public long disconnectRaceSettledCount() { return disconnectRaceSettledCount; }
    public long forgetWhileInFlightCount() { return forgetWhileInFlightCount; }
}
