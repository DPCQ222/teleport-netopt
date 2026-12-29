package drrmodel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Standalone reference implementation of Teleport NetOpt 2.0.0 v2.2.3 DRR Scheduler.
 *
 * Evolves v2.2.2 with all v2.2.3 P0 & P1 fixes:
 * - P0-01: Single-thread state ownership via AsyncDispatchTracker inbox drained on main thread each tick.
 * - P0-02: Explicit 2-phase reservation state machine:
 *          QUEUED -> PREPARED -> VALIDATED -> RESERVED -> DISPATCHING
 *          -> (CHANNEL_ACCEPTED -> COMMITTED) | (sync reject/exception -> RELEASE_RESERVATION)
 *          plus fail-stop isolation if an unrecoverable internal fault occurs post-accept.
 * - P1 (Session Identity): All state & rings keyed by PlayerSessionKey = (UUID, connectionEpoch).
 * - P1 (Bounded Memory): Active-only tracker maps + bounded diagnostic ring + bounded I7 window.
 * - P1 (Fair Admission): Independent O(1) LinkedHashSet admissionRrOrder rotates excluded players to head next tick.
 * - P1 (Differential Testing): Emits full TickStateComparator.TickSnapshot including queueTokenOrder & inFlightTokenStates.
 */
public final class ReferenceScheduler {

    public static final long MIN_GLOBAL_BYTES_HARD_FLOOR = 64L * 1024L;
    public static final long MIN_PLAYER_QUANTUM_BYTES = 1L;

    public enum NetState {
        NET_HEALTHY,
        NET_THROTTLED,
        NET_PAUSED
    }

    public enum DispatchOutcome {
        ACCEPTED,
        CHANNEL_UNWRITABLE,
        CHANNEL_CLOSED,
        SYNC_WRITE_EXCEPTION
    }

    public enum FailureKind {
        CHANNEL_UNWRITABLE,
        CHANNEL_CLOSED,
        SYNC_WRITE_EXCEPTION,
        STALE_GENERATION,
        CANCELLED_TOKEN,
        VALIDATION_FAILED,
        RESERVATION_FAILED
    }

    public enum DispatchKind {
        NORMAL,
        TIER1,
        TIER2
    }

    private enum AttemptResult {
        COMMITTED,
        SKIPPED_ENTRY,
        FAILED
    }

    public interface DispatchSink {
        boolean isConnectionOpen(PlayerState player);
        boolean isChannelWritable(PlayerState player);
        DispatchOutcome dispatch(PlayerState player, ChunkItem chunk);
        default void onFailureIsolation(PlayerState player, String reason) {}
    }

    public static final class Config {
        public final long globalMaxBytesPerTick;
        public final int globalMaxChunksPerTick;
        public final long maxChunkBytesPerTick;
        public final int minChunkBudgetPerTick;
        public final int maxChunkBudgetPerTick;
        public final int p0RadiusChunks;
        public final int p1RadiusChunks;
        public final int p0MaxSharePercent;
        public final int p0p1MaxSharePercent;
        public final boolean sortByDistance;
        public final int maxActivePlayersPerTick;

        public Config(long globalMaxBytesPerTick, int globalMaxChunksPerTick,
                      long maxChunkBytesPerTick, int minChunkBudgetPerTick, int maxChunkBudgetPerTick,
                      int p0RadiusChunks, int p1RadiusChunks,
                      int p0MaxSharePercent, int p0p1MaxSharePercent, boolean sortByDistance) {
            this(globalMaxBytesPerTick, globalMaxChunksPerTick, maxChunkBytesPerTick,
                    minChunkBudgetPerTick, maxChunkBudgetPerTick, p0RadiusChunks, p1RadiusChunks,
                    p0MaxSharePercent, p0p1MaxSharePercent, sortByDistance, 4096);
        }

        public Config(long globalMaxBytesPerTick, int globalMaxChunksPerTick,
                      long maxChunkBytesPerTick, int minChunkBudgetPerTick, int maxChunkBudgetPerTick,
                      int p0RadiusChunks, int p1RadiusChunks,
                      int p0MaxSharePercent, int p0p1MaxSharePercent,
                      boolean sortByDistance, int maxActivePlayersPerTick) {
            this.globalMaxBytesPerTick = globalMaxBytesPerTick;
            this.globalMaxChunksPerTick = globalMaxChunksPerTick;
            this.maxChunkBytesPerTick = maxChunkBytesPerTick;
            this.minChunkBudgetPerTick = minChunkBudgetPerTick;
            this.maxChunkBudgetPerTick = maxChunkBudgetPerTick;
            this.p0RadiusChunks = p0RadiusChunks;
            this.p1RadiusChunks = p1RadiusChunks;
            this.p0MaxSharePercent = p0MaxSharePercent;
            this.p0p1MaxSharePercent = p0p1MaxSharePercent;
            this.sortByDistance = sortByDistance;
            this.maxActivePlayersPerTick = Math.max(1, maxActivePlayersPerTick);
        }

        public static Config defaultsKiB() {
            return new Config(1536L * 1024L, 96, 384L * 1024L, 2, 48, 1, 3, 80, 90, true);
        }
    }

    public static final class ChunkItem {
        public final long dispatchToken;
        public final String id;
        public final long key;
        public final int cx;
        public final int cz;
        public final int generation;
        public final long enqueueSeq;
        public final long estimatedPayloadBytes;

        public ChunkItem(long dispatchToken, String id, int cx, int cz, int generation,
                         long enqueueSeq, long estimatedPayloadBytes) {
            if (dispatchToken <= 0) {
                throw new IllegalArgumentException("dispatchToken must be > 0");
            }
            if (estimatedPayloadBytes <= 0) {
                throw new IllegalArgumentException("estimatedPayloadBytes must be > 0");
            }
            this.dispatchToken = dispatchToken;
            this.id = id;
            this.key = pack(cx, cz);
            this.cx = cx;
            this.cz = cz;
            this.generation = generation;
            this.enqueueSeq = enqueueSeq;
            this.estimatedPayloadBytes = estimatedPayloadBytes;
        }

        public static long pack(int cx, int cz) {
            return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        }
    }

    /**
     * Explicit reservation record created BEFORE sink.dispatch() and settled immediately after.
     */
    public static final class DispatchReservation {
        public final PlayerSessionKey sessionKey;
        public final long dispatchToken;
        public final long chunkKey;
        public final long estimatedPayloadBytes;
        public final TickBudgetLedger.Stage stage;
        public final DispatchKind kind;
        public final long fromDeficit;
        public final long shortfallDebt;
        public final TickBudgetLedger.BudgetReservation budgetReservation;

        DispatchReservation(PlayerSessionKey sessionKey, long dispatchToken, long chunkKey,
                            long estimatedPayloadBytes, TickBudgetLedger.Stage stage, DispatchKind kind,
                            long fromDeficit, long shortfallDebt,
                            TickBudgetLedger.BudgetReservation budgetReservation) {
            this.sessionKey = sessionKey;
            this.dispatchToken = dispatchToken;
            this.chunkKey = chunkKey;
            this.estimatedPayloadBytes = estimatedPayloadBytes;
            this.stage = stage;
            this.kind = kind;
            this.fromDeficit = fromDeficit;
            this.shortfallDebt = shortfallDebt;
            this.budgetReservation = budgetReservation;
        }
    }

    public static final class PlayerChunkQueue {
        private final ArrayList<ChunkItem> items = new ArrayList<>();
        private final Map<Long, Integer> keyToIndex = new HashMap<>();
        private long totalEstimatedBytes;
        private boolean orderDirty = true;
        private boolean hasOrderedOnce = false;
        private boolean lastSortByDistance = true;
        private int lastSortChunkX = Integer.MIN_VALUE;
        private int lastSortChunkZ = Integer.MIN_VALUE;

        public boolean enqueue(ChunkItem chunk, int maxQueued, int currentGeneration, ChunkItem[] outReplaced) {
            if (outReplaced != null && outReplaced.length > 0) outReplaced[0] = null;
            if (chunk.generation != currentGeneration) return false;
            Integer existingIdx = keyToIndex.get(chunk.key);
            if (existingIdx != null) {
                ChunkItem old = items.get(existingIdx);
                if (outReplaced != null && outReplaced.length > 0) outReplaced[0] = old;
                totalEstimatedBytes += (chunk.estimatedPayloadBytes - old.estimatedPayloadBytes);
                items.set(existingIdx, chunk);
                orderDirty = true;
                return true;
            }
            if (items.size() >= maxQueued) return false;
            int idx = items.size();
            items.add(chunk);
            keyToIndex.put(chunk.key, idx);
            totalEstimatedBytes += chunk.estimatedPayloadBytes;
            orderDirty = true;
            return true;
        }

        public ChunkItem cancelByKey(long key) {
            Integer idxObj = keyToIndex.remove(key);
            if (idxObj == null) return null;
            int idx = idxObj;
            int lastIdx = items.size() - 1;
            ChunkItem removed = items.get(idx);
            totalEstimatedBytes -= removed.estimatedPayloadBytes;
            if (idx != lastIdx) {
                ChunkItem moved = items.get(lastIdx);
                items.set(idx, moved);
                keyToIndex.put(moved.key, idx);
                orderDirty = true;
            }
            items.remove(lastIdx);
            return removed;
        }

        public void ensureOrdered(int playerChunkX, int playerChunkZ,
                                  int p0Radius, int p1Radius, boolean sortByDistance) {
            if (!orderDirty && hasOrderedOnce && sortByDistance == lastSortByDistance
                    && (!sortByDistance || (playerChunkX == lastSortChunkX && playerChunkZ == lastSortChunkZ))) {
                return;
            }
            if (sortByDistance) {
                items.sort((a, b) -> compareForTailBest(a, b, playerChunkX, playerChunkZ, p0Radius, p1Radius));
                lastSortChunkX = playerChunkX;
                lastSortChunkZ = playerChunkZ;
            } else {
                items.sort((a, b) -> Long.compare(b.enqueueSeq, a.enqueueSeq));
            }
            keyToIndex.clear();
            for (int i = 0, n = items.size(); i < n; i++) {
                keyToIndex.put(items.get(i).key, i);
            }
            lastSortByDistance = sortByDistance;
            hasOrderedOnce = true;
            orderDirty = false;
        }

        public ChunkItem peekBest() {
            return items.isEmpty() ? null : items.get(items.size() - 1);
        }

        public ChunkItem pollExactTail(long expectedToken) {
            int lastIdx = items.size() - 1;
            ChunkItem tail = items.get(lastIdx);
            if (tail.dispatchToken != expectedToken) {
                throw new IllegalStateException("Tail dispatchToken mismatch: expected="
                        + expectedToken + ", actual=" + tail.dispatchToken);
            }
            items.remove(lastIdx);
            keyToIndex.remove(tail.key);
            totalEstimatedBytes -= tail.estimatedPayloadBytes;
            return tail;
        }

        public List<ChunkItem> drainAllForClear() {
            List<ChunkItem> dropped = new ArrayList<>(items);
            items.clear();
            keyToIndex.clear();
            totalEstimatedBytes = 0;
            orderDirty = false;
            hasOrderedOnce = false;
            return dropped;
        }

        /** Returns ordered list of queued tokens from best (next to pop) to worst for differential snapshots. */
        public List<Long> snapshotTokenOrderBestFirst() {
            List<Long> out = new ArrayList<>(items.size());
            for (int i = items.size() - 1; i >= 0; i--) {
                out.add(items.get(i).dispatchToken);
            }
            return out;
        }

        public int size() { return items.size(); }
        public boolean isEmpty() { return items.isEmpty(); }
        public long totalEstimatedBytes() { return totalEstimatedBytes; }

        public void verifyIndexIntegrity() {
            if (items.size() != keyToIndex.size()) throw new AssertionError("Index size mismatch");
            long sum = 0;
            for (int i = 0; i < items.size(); i++) {
                ChunkItem item = items.get(i);
                Integer mapped = keyToIndex.get(item.key);
                if (mapped == null || mapped != i) throw new AssertionError("Corrupted index for key " + item.key);
                sum += item.estimatedPayloadBytes;
            }
            if (sum != totalEstimatedBytes) throw new AssertionError("totalEstimatedBytes drift");
        }
    }

    public static int priorityOf(int cx, int cz, int px, int pz, int p0Radius, int p1Radius) {
        int d = Math.max(Math.abs(cx - px), Math.abs(cz - pz));
        if (d <= p0Radius) return 0;
        if (d <= p1Radius) return 1;
        return 2;
    }

    public static long distSqChunks(int cx, int cz, int px, int pz) {
        long dx = cx - px;
        long dz = cz - pz;
        return dx * dx + dz * dz;
    }

    public static int compareForTailBest(ChunkItem a, ChunkItem b, int px, int pz, int p0Radius, int p1Radius) {
        int prioA = priorityOf(a.cx, a.cz, px, pz, p0Radius, p1Radius);
        int prioB = priorityOf(b.cx, b.cz, px, pz, p0Radius, p1Radius);
        if (prioA != prioB) return Integer.compare(prioB, prioA);
        long distA = distSqChunks(a.cx, a.cz, px, pz);
        long distB = distSqChunks(b.cx, b.cz, px, pz);
        if (distA != distB) return Long.compare(distB, distA);
        return Long.compare(b.enqueueSeq, a.enqueueSeq);
    }

    public static final class PlayerState {
        public final PlayerSessionKey sessionKey;
        public final String name;
        public final PlayerChunkQueue queue = new PlayerChunkQueue();
        public int chunkX;
        public int chunkZ;
        public int currentGeneration = 1;
        public NetState netState = NetState.NET_HEALTHY;
        public boolean isolated;

        public long byteDeficit;
        public int chunkDeficit;
        public long byteDebt;
        public long lastQuantumBytes;
        public int lastQuantumChunks;

        public long inFlightChunkBytes;
        public long totalSentBytes;
        public int totalSentChunks;
        public int closedDrops;
        public int failedDrops;
        public long asyncWriteFailures;

        // Admission & Dispatch Fairness telemetry (separated cleanly per Section 6)
        public int eligibleTicks;
        public int admittedTicks;
        public int currentUnadmittedStreak;
        public int maxUnadmittedTicks;
        public int currentWaitStreak;
        public int maxWaitTicks;
        public long maxByteDeficitSeen;
        public long maxByteDebtSeen;

        public PlayerState(String name) {
            this(PlayerSessionKey.of(name, 1L), name);
        }

        public PlayerState(PlayerSessionKey sessionKey, String name) {
            this.sessionKey = sessionKey;
            this.name = name;
        }

        public boolean isPaused() { return netState == NetState.NET_PAUSED; }
        public boolean isThrottled() { return netState == NetState.NET_THROTTLED; }
    }

    public static final class TickReport {
        public final int tick;
        public final long bgBytes;
        public final int gcChunks;
        public final long bpEffBytes;
        public final long globalDebtBefore;
        public final long debtRepaid;
        public final long globalDebtAfter;
        public final TickBudgetLedger ledger;
        public final int eligibleCount;
        public final int admittedCount;
        public final int asyncEventsDrained;
        public final List<Long> committedTokens = new ArrayList<>();
        public final List<String> events = new ArrayList<>();
        public final Map<String, String> playerSnapshots = new LinkedHashMap<>();
        public final TickStateComparator.TickSnapshot diffSnapshot;

        TickReport(int tick, long bgBytes, int gcChunks, long bpEffBytes,
                   long globalDebtBefore, long debtRepaid, long globalDebtAfter,
                   TickBudgetLedger ledger, int eligibleCount, int admittedCount, int asyncEventsDrained,
                   List<Long> committedTokens, List<String> events,
                   Map<String, String> playerSnapshots, TickStateComparator.TickSnapshot diffSnapshot) {
            this.tick = tick;
            this.bgBytes = bgBytes;
            this.gcChunks = gcChunks;
            this.bpEffBytes = bpEffBytes;
            this.globalDebtBefore = globalDebtBefore;
            this.debtRepaid = debtRepaid;
            this.globalDebtAfter = globalDebtAfter;
            this.ledger = ledger;
            this.eligibleCount = eligibleCount;
            this.admittedCount = admittedCount;
            this.asyncEventsDrained = asyncEventsDrained;
            this.committedTokens.addAll(committedTokens);
            this.events.addAll(events);
            this.playerSnapshots.putAll(playerSnapshots);
            this.diffSnapshot = diffSnapshot;
        }
    }

    private final Config cfg;
    private final DispatchSink sink;
    private final InvariantChecker checker;
    private final AsyncDispatchTracker tracker;

    private long nextDispatchToken = 1L;
    private long nextEnqueueSeq = 0L;
    private long globalByteDebt;
    private int tickNumber;
    private long admissionOverloadTicks;
    private long postAcceptCommitFaultCount;

    // Test-only fault injection hooks for TxFaultInjectionSuite (default false)
    private boolean faultInjectPostAcceptCommit;
    private boolean faultInjectReservationFailure;

    // O(1) stable player-session round-robin rings (keyed by PlayerSessionKey, never list index or name)
    private final LinkedHashSet<PlayerSessionKey> admissionRrOrder = new LinkedHashSet<>();
    private final LinkedHashSet<PlayerSessionKey> oversizedRrOrder = new LinkedHashSet<>();
    private final LinkedHashSet<PlayerSessionKey> normalRrOrder = new LinkedHashSet<>();

    public ReferenceScheduler(Config cfg, DispatchSink sink, InvariantChecker checker) {
        this(cfg, sink, checker, new AsyncDispatchTracker());
    }

    public ReferenceScheduler(Config cfg, DispatchSink sink, InvariantChecker checker,
                              AsyncDispatchTracker tracker) {
        this.cfg = cfg;
        this.sink = sink;
        this.checker = checker;
        this.tracker = tracker;
    }

    public AsyncDispatchTracker tracker() { return tracker; }
    public long globalByteDebt() { return globalByteDebt; }
    public long admissionOverloadTicks() { return admissionOverloadTicks; }
    public long postAcceptCommitFaultCount() { return postAcceptCommitFaultCount; }

    /** Fault injection toggles for TxFaultInjectionSuite only. */
    public void setFaultInjectPostAcceptCommit(boolean enable) { this.faultInjectPostAcceptCommit = enable; }
    public void setFaultInjectReservationFailure(boolean enable) { this.faultInjectReservationFailure = enable; }

    public long enqueueChunk(PlayerState p, String id, int cx, int cz, int generation,
                             long estimatedPayloadBytes, int maxQueued) {
        long token = nextDispatchToken++;
        ChunkItem item = new ChunkItem(token, id, cx, cz, generation, nextEnqueueSeq++, estimatedPayloadBytes);
        ChunkItem[] replaced = new ChunkItem[1];
        if (!p.queue.enqueue(item, maxQueued, p.currentGeneration, replaced)) {
            return -1L;
        }
        tracker.registerQueued(p, token, item.key, estimatedPayloadBytes);
        if (replaced[0] != null) {
            tracker.markDroppedQueue(replaced[0].dispatchToken);
        }
        return token;
    }

    public long onForgetChunk(PlayerState p, int cx, int cz) {
        long key = ChunkItem.pack(cx, cz);
        tracker.hasInFlightForCoordinate(p.sessionKey, key);
        ChunkItem cancelled = p.queue.cancelByKey(key);
        if (cancelled != null) {
            tracker.markCancelledForget(cancelled.dispatchToken);
            return cancelled.dispatchToken;
        }
        return -1L;
    }

    public void onDimensionSwitch(PlayerState p) {
        for (ChunkItem dropped : p.queue.drainAllForClear()) {
            tracker.markDroppedQueue(dropped.dispatchToken);
        }
        p.currentGeneration++;
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
    }

    public void onPlayerDisconnect(PlayerState p) {
        List<ChunkItem> dropped = p.queue.drainAllForClear();
        for (ChunkItem c : dropped) {
            tracker.markDroppedQueue(c.dispatchToken);
        }
        p.closedDrops += dropped.size();
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
        p.byteDebt = 0;
        tracker.settleSessionOnDisconnect(p);
        admissionRrOrder.remove(p.sessionKey);
        oversizedRrOrder.remove(p.sessionKey);
        normalRrOrder.remove(p.sessionKey);
    }

    public int onServerStop(List<PlayerState> allPlayers) {
        for (PlayerState p : allPlayers) {
            p.queue.drainAllForClear();
            p.byteDeficit = 0;
            p.chunkDeficit = 0;
            p.byteDebt = 0;
        }
        admissionRrOrder.clear();
        oversizedRrOrder.clear();
        normalRrOrder.clear();
        return tracker.onServerStop();
    }

    public void attemptDuplicateCommitForTest(long dispatchToken, PlayerSessionKey sessionKey) {
        if (checker != null) {
            checker.verifyTokenNotCommitted(dispatchToken);
        }
        if (!tracker.canReserve(dispatchToken, sessionKey)) {
            throw new IllegalStateException("I7/I10b rejected duplicate commit for dispatchToken=" + dispatchToken);
        }
    }

    public TickReport drainTick(List<PlayerState> allPlayers, double cpuScaleRaw) {
        return drainTick(allPlayers, cpuScaleRaw, true, List.of());
    }

    /**
     * @param captureDiffSnapshot set false in 10,000-tick / 5,000-player high-scale benchmarks to avoid
     *                            per-tick full queue-copy overhead; true for differential & standard runs.
     */
    public TickReport drainTick(List<PlayerState> allPlayers, double cpuScaleRaw,
                                boolean captureDiffSnapshot, List<String> tickInputEvents) {
        tickNumber++;
        // Step 0: Drain cross-thread async ChannelFuture events onto server main thread (P0-01)
        int drainedAsync = tracker.drainAsyncEvents(Integer.MAX_VALUE);

        double cpuScale = Math.max(0.50, Math.min(1.00, cpuScaleRaw));

        // ===== Step 1: Reset per-tick effective global budgets =====
        long bg = Math.max(MIN_GLOBAL_BYTES_HARD_FLOOR, (long) Math.floor(cfg.globalMaxBytesPerTick * cpuScale));
        int gc = Math.max(1, (int) Math.floor(cfg.globalMaxChunksPerTick * cpuScale));
        long bpEff = Math.min(cfg.maxChunkBytesPerTick, bg);
        long playerDeficitCap = 2L * bpEff;
        int playerChunkCap = cfg.maxChunkBudgetPerTick;

        // ===== Step 2: Global debt repayment & shared TickBudgetLedger creation =====
        long debtBefore = globalByteDebt;
        long debtRepaid = Math.min(globalByteDebt, bg);
        globalByteDebt -= debtRepaid;
        TickBudgetLedger ledger = new TickBudgetLedger(bg, gc, debtRepaid);
        List<String> events = new ArrayList<>();
        List<Long> committedTokens = new ArrayList<>();
        Map<PlayerSessionKey, List<Long>> perPlayerCommitted = new HashMap<>();

        // Sync O(1) stable PlayerSessionKey rings with current roster
        Map<PlayerSessionKey, PlayerState> presentByKey = new HashMap<>(allPlayers.size() * 2);
        Map<PlayerSessionKey, Integer> sentBeforeTick = new HashMap<>(allPlayers.size() * 2);
        for (PlayerState p : allPlayers) {
            presentByKey.put(p.sessionKey, p);
            sentBeforeTick.put(p.sessionKey, p.totalSentChunks);
            tracker.registerSession(p);
            p.lastQuantumBytes = 0;
            p.lastQuantumChunks = 0;
            admissionRrOrder.add(p.sessionKey);
            oversizedRrOrder.add(p.sessionKey);
            normalRrOrder.add(p.sessionKey);
        }
        admissionRrOrder.removeIf(k -> !presentByKey.containsKey(k));
        oversizedRrOrder.removeIf(k -> !presentByKey.containsKey(k));
        normalRrOrder.removeIf(k -> !presentByKey.containsKey(k));

        // ===== Fair Active Player Admission (Section 6) =====
        // Scan admissionRrOrder so excluded players rotate to head next tick (zero fixed-list bias).
        Map<PlayerSessionKey, PlayerState> admittedByKey = new LinkedHashMap<>();
        List<PlayerSessionKey> rotatedAdmitted = new ArrayList<>();
        int eligibleCount = 0;
        for (PlayerSessionKey key : admissionRrOrder) {
            PlayerState p = presentByKey.get(key);
            if (p.isolated || p.isPaused()) {
                continue; // NET_PAUSED: deficit & debt strictly frozen, does not consume admission slot
            }
            if (p.queue.isEmpty()) {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                continue;
            }
            eligibleCount++;
            p.eligibleTicks++;
            if (admittedByKey.size() < cfg.maxActivePlayersPerTick) {
                p.queue.ensureOrdered(p.chunkX, p.chunkZ, cfg.p0RadiusChunks, cfg.p1RadiusChunks, cfg.sortByDistance);
                admittedByKey.put(key, p);
                rotatedAdmitted.add(key);
                p.admittedTicks++;
                p.currentUnadmittedStreak = 0;
            } else {
                p.currentUnadmittedStreak++;
                p.maxUnadmittedTicks = Math.max(p.maxUnadmittedTicks, p.currentUnadmittedStreak);
            }
        }
        if (eligibleCount > cfg.maxActivePlayersPerTick) {
            admissionOverloadTicks++;
            // Move admitted slice to the tail of admissionRrOrder -> excluded players go FIRST next tick
            for (PlayerSessionKey k : rotatedAdmitted) {
                admissionRrOrder.remove(k);
                admissionRrOrder.add(k);
            }
        }

        int n = admittedByKey.size();
        if (n > 0) {
            // ===== Steps 3, 4, 5: Quantum -> Personal Debt Repayment -> Deficit Update =====
            int totalWeight = 0;
            for (PlayerState p : admittedByKey.values()) {
                totalWeight += (p.isThrottled() ? 1 : 2);
            }
            int baseQC = (n <= gc)
                    ? Math.min(cfg.maxChunkBudgetPerTick, Math.max(cfg.minChunkBudgetPerTick, gc / n))
                    : 1;

            for (PlayerState p : admittedByKey.values()) {
                long rawQB = p.isThrottled()
                        ? Math.min(Math.max(MIN_PLAYER_QUANTUM_BYTES, bpEff / 2L), bg / totalWeight)
                        : Math.min(bpEff, (2L * bg) / totalWeight);
                long qB = Math.max(MIN_PLAYER_QUANTUM_BYTES, rawQB);
                p.lastQuantumBytes = qB;
                p.lastQuantumChunks = baseQC;

                long personalRepaid = Math.min(p.byteDebt, qB);
                p.byteDebt -= personalRepaid;
                long qBNet = qB - personalRepaid;

                p.byteDeficit = Math.min(playerDeficitCap, p.byteDeficit + qBNet);
                p.chunkDeficit = Math.min(playerChunkCap, p.chunkDeficit + baseQC);
                p.maxByteDeficitSeen = Math.max(p.maxByteDeficitSeen, p.byteDeficit);
                p.maxByteDebtSeen = Math.max(p.maxByteDebtSeen, p.byteDebt);
                if (checker != null) {
                    checker.checkPlayerInvariants(p);
                }
            }

            // ===== Phase A (Step 9 Gate): Tier-2 Super-Oversized (s > bg) =====
            boolean tier2Committed = false;
            if (debtRepaid == 0 && globalByteDebt == 0
                    && ledger.bytesLeft() == bg && ledger.chunksLeft() >= 1) {
                PlayerSessionKey rotatedKey = null;
                for (int prio = 0; prio <= 2 && !tier2Committed; prio++) {
                    for (PlayerSessionKey key : oversizedRrOrder) {
                        PlayerState p = admittedByKey.get(key);
                        if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) continue;
                        ChunkItem head = p.queue.peekBest();
                        if (head == null || priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                                cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) continue;
                        if (head.estimatedPayloadBytes <= bg) continue;
                        if (attemptDispatch(p, head, ledger, TickBudgetLedger.Stage.TIER2,
                                DispatchKind.TIER2, Long.MAX_VALUE, 1, committedTokens, perPlayerCommitted, events)
                                == AttemptResult.COMMITTED) {
                            rotatedKey = key;
                            tier2Committed = true;
                            break;
                        }
                    }
                }
                if (rotatedKey != null) {
                    rotateToBack(oversizedRrOrder, rotatedKey);
                }
            }

            // ===== Phase B (Steps 6, 7, 8): P0 -> P1 -> P2 -> Work-Conserving =====
            if (!tier2Committed && ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
                long phaseBAvailB = ledger.bytesLeft();
                int phaseBAvailC = ledger.chunksLeft();

                boolean hasHeadP1OrP2 = hasHeadInPriority(admittedByKey, 1) || hasHeadInPriority(admittedByKey, 2);
                int p0C = hasHeadP1OrP2 ? (phaseBAvailC * cfg.p0MaxSharePercent / 100) : phaseBAvailC;
                long p0B = hasHeadP1OrP2 ? (phaseBAvailB * cfg.p0MaxSharePercent / 100) : phaseBAvailB;
                runPriorityPass(0, TickBudgetLedger.Stage.P0, p0C, p0B, admittedByKey, bg, bpEff, ledger,
                        committedTokens, perPlayerCommitted, events);

                boolean hasHeadP2 = hasHeadInPriority(admittedByKey, 2);
                int p2FloorC = hasHeadP2 ? (phaseBAvailC * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                long p2FloorB = hasHeadP2 ? (phaseBAvailB * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                runPriorityPass(1, TickBudgetLedger.Stage.P1,
                        Math.max(0, ledger.chunksLeft() - p2FloorC),
                        Math.max(0, ledger.bytesLeft() - p2FloorB),
                        admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted, events);

                runPriorityPass(2, TickBudgetLedger.Stage.P2,
                        ledger.chunksLeft(), ledger.bytesLeft(),
                        admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted, events);

                runWorkConservingPass(admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted, events);
            }
        }

        // ===== Step 12: Telemetry, empty-queue deficit cleanup & invariant verification =====
        for (PlayerState p : allPlayers) {
            if (captureDiffSnapshot) {
                p.queue.verifyIndexIntegrity();
            }
            if (admittedByKey.containsKey(p.sessionKey)) {
                int deltaSent = p.totalSentChunks - sentBeforeTick.getOrDefault(p.sessionKey, 0);
                if (deltaSent > 0) {
                    p.currentWaitStreak = 0;
                } else if (!p.queue.isEmpty() && !p.isPaused() && !p.isolated) {
                    p.currentWaitStreak++;
                    p.maxWaitTicks = Math.max(p.maxWaitTicks, p.currentWaitStreak);
                }
            }
            if (p.queue.isEmpty()) {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
            }
            p.maxByteDeficitSeen = Math.max(p.maxByteDeficitSeen, p.byteDeficit);
            p.maxByteDebtSeen = Math.max(p.maxByteDebtSeen, p.byteDebt);
        }

        if (checker != null) {
            checker.checkTickEnd(tickNumber, allPlayers, ledger, debtBefore, globalByteDebt, tracker);
        }
        tracker.publishMetricsSnapshot();

        Map<String, String> textSnaps = new LinkedHashMap<>();
        TickStateComparator.TickSnapshot diffSnap = null;
        if (captureDiffSnapshot) {
            Map<PlayerSessionKey, TickStateComparator.PlayerTickSnapshot> diffPlayers = new LinkedHashMap<>();
            for (PlayerState p : allPlayers) {
                textSnaps.put(p.name,
                        String.format("state=%s qB=%dKiB def=%dKiB debt=%dKiB cDef=%d q=%d inFl=%dKiB",
                                p.netState.name().replace("NET_", ""),
                                p.lastQuantumBytes / 1024,
                                p.byteDeficit / 1024,
                                p.byteDebt / 1024,
                                p.chunkDeficit,
                                p.queue.size(),
                                p.inFlightChunkBytes / 1024));
                diffPlayers.put(p.sessionKey, new TickStateComparator.PlayerTickSnapshot(
                        p.sessionKey, p.name, p.netState.name(), p.lastQuantumBytes, p.lastQuantumChunks,
                        p.byteDeficit, p.byteDebt, p.chunkDeficit,
                        p.queue.snapshotTokenOrderBestFirst(),
                        List.copyOf(perPlayerCommitted.getOrDefault(p.sessionKey, List.of())),
                        tracker.inFlightStatesFor(p.sessionKey),
                        p.inFlightChunkBytes, p.totalSentBytes, p.totalSentChunks));
            }
            diffSnap = new TickStateComparator.TickSnapshot(
                    tickNumber, bg, gc, bpEff, debtBefore, debtRepaid, globalByteDebt,
                    ledger.bytesConsumed(), ledger.chunksConsumed(), ledger.bytesLeft(), ledger.chunksLeft(),
                    ledger.isTier2Committed(), ledger.isOversizedCommitted(),
                    List.copyOf(tickInputEvents), List.copyOf(committedTokens), diffPlayers);
        }

        return new TickReport(tickNumber, bg, gc, bpEff, debtBefore, debtRepaid, globalByteDebt,
                ledger, eligibleCount, n, drainedAsync, committedTokens, events, textSnaps, diffSnap);
    }

    private void runPriorityPass(int prio, TickBudgetLedger.Stage stage,
                                 int passChunkCap, long passByteCap,
                                 Map<PlayerSessionKey, PlayerState> admittedByKey, long bg, long bpEff,
                                 TickBudgetLedger ledger, List<Long> committedTokens,
                                 Map<PlayerSessionKey, List<Long>> perPlayerCommitted, List<String> events) {
        if (passChunkCap <= 0 || passByteCap <= 0 || ledger.chunksLeft() <= 0 || ledger.bytesLeft() <= 0) {
            return;
        }
        int passChunksSpent = 0;
        long passBytesSpent = 0;

        // Step 8: Tier-1 Oversized within this priority tier (at most 1 oversized per tick)
        if (!ledger.isOversizedCommitted()) {
            long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
            int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
            if (remPassC >= 1 && remPassB > bpEff) {
                PlayerSessionKey rotated = null;
                for (PlayerSessionKey key : oversizedRrOrder) {
                    PlayerState p = admittedByKey.get(key);
                    if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) continue;
                    ChunkItem head = p.queue.peekBest();
                    if (head == null) continue;
                    if (priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                            cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) continue;
                    long s = head.estimatedPayloadBytes;
                    if (s > bpEff && s <= bg && s <= remPassB) {
                        if (attemptDispatch(p, head, ledger, stage, DispatchKind.TIER1,
                                passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                                committedTokens, perPlayerCommitted, events) == AttemptResult.COMMITTED) {
                            passBytesSpent += s;
                            passChunksSpent += 1;
                            rotated = key;
                            break;
                        }
                    }
                }
                if (rotated != null) rotateToBack(oversizedRrOrder, rotated);
            }
        }

        // Step 7: Normal DRR round-robin using stable normalRrOrder (only scanning admitted keys)
        List<PlayerSessionKey> passRing = new ArrayList<>(admittedByKey.size());
        for (PlayerSessionKey key : normalRrOrder) {
            if (admittedByKey.containsKey(key)) {
                passRing.add(key);
            }
        }
        boolean anyProgress = true;
        while (anyProgress) {
            anyProgress = false;
            List<PlayerSessionKey> rotatedThisRound = new ArrayList<>();
            for (PlayerSessionKey key : passRing) {
                long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
                int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
                if (remPassC < 1 || remPassB <= 0) {
                    for (PlayerSessionKey rk : rotatedThisRound) rotateToBack(normalRrOrder, rk);
                    return;
                }
                PlayerState p = admittedByKey.get(key);
                if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0 || p.chunkDeficit < 1) continue;
                ChunkItem head = p.queue.peekBest();
                if (head == null) continue;
                if (priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                        cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) continue;
                long s = head.estimatedPayloadBytes;
                if (s <= bpEff && p.byteDeficit >= s && s <= remPassB) {
                    AttemptResult res = attemptDispatch(p, head, ledger, stage, DispatchKind.NORMAL,
                            passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                            committedTokens, perPlayerCommitted, events);
                    if (res == AttemptResult.COMMITTED) {
                        passBytesSpent += s;
                        passChunksSpent += 1;
                        rotatedThisRound.add(key);
                        anyProgress = true;
                    } else if (res == AttemptResult.SKIPPED_ENTRY) {
                        anyProgress = true;
                    }
                }
            }
            for (PlayerSessionKey rk : rotatedThisRound) rotateToBack(normalRrOrder, rk);
            if (anyProgress && !rotatedThisRound.isEmpty()) {
                passRing.clear();
                for (PlayerSessionKey key : normalRrOrder) {
                    if (admittedByKey.containsKey(key)) passRing.add(key);
                }
            }
        }
    }

    private void runWorkConservingPass(Map<PlayerSessionKey, PlayerState> admittedByKey, long bg, long bpEff,
                                       TickBudgetLedger ledger, List<Long> committedTokens,
                                       Map<PlayerSessionKey, List<Long>> perPlayerCommitted, List<String> events) {
        if (ledger.bytesLeft() <= 0 || ledger.chunksLeft() <= 0) return;
        runPriorityPass(0, TickBudgetLedger.Stage.WORK_CONSERVING,
                ledger.chunksLeft(), ledger.bytesLeft(), admittedByKey, bg, bpEff, ledger,
                committedTokens, perPlayerCommitted, events);
        if (ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
            runPriorityPass(1, TickBudgetLedger.Stage.WORK_CONSERVING,
                    ledger.chunksLeft(), ledger.bytesLeft(), admittedByKey, bg, bpEff, ledger,
                    committedTokens, perPlayerCommitted, events);
        }
    }

    /**
     * P0-02 Full Transaction State Machine:
     *   QUEUED -> PREPARED -> VALIDATED -> RESERVED -> DISPATCHING
     *          -> (ACCEPTED -> COMMITTED / fail-stop on internal fault)
     *          -> (sync reject/exception -> RELEASE_RESERVATION -> handleDispatchFailure)
     */
    private AttemptResult attemptDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                          TickBudgetLedger.Stage stage, DispatchKind kind,
                                          long passBytesRem, int passChunksRem,
                                          List<Long> committedTokens,
                                          Map<PlayerSessionKey, List<Long>> perPlayerCommitted,
                                          List<String> events) {
        // 1. PREPARED: Connection / generation / token / writability check (zero mutations)
        FailureKind prepFail = prepareDispatch(p, chunk);
        if (prepFail != null) {
            handlePreReserveFailure(p, chunk, prepFail, events);
            return (prepFail == FailureKind.STALE_GENERATION || prepFail == FailureKind.CANCELLED_TOKEN)
                    ? AttemptResult.SKIPPED_ENTRY : AttemptResult.FAILED;
        }

        // 2. VALIDATED: ALL business/ledger/token/I7 preconditions checked BEFORE dispatch()
        if (!validateBeforeReserve(p, chunk, ledger, kind, passBytesRem, passChunksRem)) {
            events.add(p.name + ":FAIL_VALIDATED");
            return AttemptResult.FAILED;
        }

        // 3. RESERVED: Lock budget & token reservation prior to sink.dispatch()
        DispatchReservation reservation;
        try {
            reservation = reserveForDispatch(p, chunk, ledger, stage, kind);
        } catch (RuntimeException ex) {
            events.add(p.name + ":FAIL_RESERVATION");
            return AttemptResult.FAILED;
        }

        // 4. DISPATCHING: Invoke transport L2 write; catch any unchecked sync exception
        DispatchOutcome outcome;
        try {
            outcome = sink.dispatch(p, chunk);
        } catch (RuntimeException ex) {
            outcome = DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }

        if (outcome != DispatchOutcome.ACCEPTED) {
            // RELEASE_RESERVATION: Roll back locked budget & token state cleanly before failure handling
            releaseReservation(ledger, reservation);
            FailureKind fail = switch (outcome) {
                case CHANNEL_UNWRITABLE -> FailureKind.CHANNEL_UNWRITABLE;
                case CHANNEL_CLOSED -> FailureKind.CHANNEL_CLOSED;
                case SYNC_WRITE_EXCEPTION -> FailureKind.SYNC_WRITE_EXCEPTION;
                default -> throw new AssertionError();
            };
            handlePreReserveFailure(p, chunk, fail, events);
            return AttemptResult.FAILED;
        }

        // 5. CHANNEL_ACCEPTED -> COMMITTED (infallible pure-memory finalize + fail-stop safety net)
        commitReservation(p, chunk, ledger, reservation, committedTokens, perPlayerCommitted, events);
        return AttemptResult.COMMITTED;
    }

    private FailureKind prepareDispatch(PlayerState p, ChunkItem chunk) {
        if (p.isolated || !sink.isConnectionOpen(p)) return FailureKind.CHANNEL_CLOSED;
        if (chunk.generation != p.currentGeneration) return FailureKind.STALE_GENERATION;
        if (tracker.stateOf(chunk.dispatchToken) != AsyncDispatchTracker.TaskState.QUEUED) {
            return FailureKind.CANCELLED_TOKEN;
        }
        if (p.isPaused() || !sink.isChannelWritable(p)) return FailureKind.CHANNEL_UNWRITABLE;
        return null;
    }

    private boolean validateBeforeReserve(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                          DispatchKind kind, long passBytesRem, int passChunksRem) {
        long s = chunk.estimatedPayloadBytes;
        ChunkItem tail = p.queue.peekBest();
        if (tail == null || tail.dispatchToken != chunk.dispatchToken) return false;
        if (p.byteDebt != 0) return false;
        if (!tracker.canReserve(chunk.dispatchToken, p.sessionKey)) return false;
        if (checker != null) {
            try {
                checker.verifyTokenNotCommitted(chunk.dispatchToken);
            } catch (IllegalStateException ex) {
                return false;
            }
        }
        if (kind == DispatchKind.TIER2) {
            return ledger.canConsumeTier2(s);
        }
        if (s > passBytesRem || passChunksRem < 1) return false;
        return kind == DispatchKind.TIER1 ? ledger.canReserveTier1(s) : ledger.canDispatch(s, 1);
    }

    private DispatchReservation reserveForDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                                   TickBudgetLedger.Stage stage, DispatchKind kind) {
        if (faultInjectReservationFailure) {
            throw new IllegalStateException("Fault-injected reservation failure");
        }
        long s = chunk.estimatedPayloadBytes;
        long fromDef = Math.min(p.byteDeficit, s);
        long shortfall = s - fromDef;

        TickBudgetLedger.BudgetReservation budgetRes = (kind == DispatchKind.TIER2)
                ? ledger.reserveTier2(s)
                : ledger.reserveNormalOrTier1(s, 1, stage, kind == DispatchKind.TIER1);
        try {
            tracker.markReserved(chunk.dispatchToken, p.sessionKey);
        } catch (RuntimeException ex) {
            ledger.releaseReservation(budgetRes);
            throw ex;
        }
        return new DispatchReservation(p.sessionKey, chunk.dispatchToken, chunk.key, s,
                stage, kind, fromDef, shortfall, budgetRes);
    }

    private void releaseReservation(TickBudgetLedger ledger, DispatchReservation res) {
        ledger.releaseReservation(res.budgetReservation);
        if (tracker.stateOf(res.dispatchToken) == AsyncDispatchTracker.TaskState.RESERVED) {
            tracker.releaseReservationToQueued(res.dispatchToken);
        }
    }

    /**
     * Infallible finalization after CHANNEL_ACCEPTED.
     * If an unrecoverable internal fault occurs (simulated via faultInjectPostAcceptCommit),
     * enters fail-stop isolation: removes already-accepted chunk from queue so it is NEVER resent,
     * settles reservation consistently, and isolates the player connection.
     */
    private void commitReservation(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                   DispatchReservation res, List<Long> committedTokens,
                                   Map<PlayerSessionKey, List<Long>> perPlayerCommitted,
                                   List<String> events) {
        try {
            if (faultInjectPostAcceptCommit) {
                throw new InternalError("Fault-injected post-accept commit failure");
            }
            long netCreditBefore = p.byteDeficit - p.byteDebt;

            p.queue.pollExactTail(res.dispatchToken);
            p.byteDeficit -= res.fromDeficit;
            p.byteDebt += res.shortfallDebt;
            p.chunkDeficit = Math.max(0, p.chunkDeficit - 1);

            long tier2Overrun = ledger.finalizeReservation(res.budgetReservation);
            if (tier2Overrun > 0) {
                globalByteDebt += tier2Overrun;
            }

            tracker.finalizeReservedToInFlight(p, res.dispatchToken);
            p.totalSentBytes += res.estimatedPayloadBytes;
            p.totalSentChunks += 1;
            committedTokens.add(res.dispatchToken);
            perPlayerCommitted.computeIfAbsent(p.sessionKey, k -> new ArrayList<>()).add(res.dispatchToken);

            long netCreditAfter = p.byteDeficit - p.byteDebt;
            if (checker != null) {
                checker.checkSingleCommit(p, chunk, netCreditBefore, netCreditAfter, tracker);
            }
            events.add(p.name + ":" + res.stage + ":" + res.kind + "(#" + res.dispatchToken + ","
                    + (res.estimatedPayloadBytes / 1024) + "KiB)");
        } catch (Throwable unrecoverable) {
            enterFailStopIsolation(p, chunk, ledger, res, unrecoverable, events);
        }
    }

    /**
     * Fail-stop recovery if an unrecoverable internal fault occurs AFTER CHANNEL_ACCEPTED.
     * Guarantees:
     * 1. Already-accepted chunk is removed from queue (never re-sent).
     * 2. Ledger reservation is cleanly finalized (bytes already entered Netty channel).
     * 3. Player session is isolated & remaining queue dropped to prevent silent state corruption.
     */
    private void enterFailStopIsolation(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                        DispatchReservation res, Throwable cause, List<String> events) {
        postAcceptCommitFaultCount++;
        // Remove the accepted chunk from queue if still present
        ChunkItem tail = p.queue.peekBest();
        if (tail != null && tail.dispatchToken == res.dispatchToken) {
            p.queue.pollExactTail(res.dispatchToken);
        }
        // Finalize ledger reservation because bytes WERE accepted by Netty channel (preserves I8)
        if (!res.budgetReservation.isSettled()) {
            long overrun = ledger.finalizeReservation(res.budgetReservation);
            if (overrun > 0) globalByteDebt += overrun;
        }
        tracker.settleReservedOnPostAcceptFault(res.dispatchToken);

        // Drop remaining queue & isolate connection
        List<ChunkItem> dropped = p.queue.drainAllForClear();
        for (ChunkItem c : dropped) {
            tracker.markDroppedQueue(c.dispatchToken);
        }
        p.failedDrops += dropped.size();
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
        p.byteDebt = 0;
        tracker.settleSessionOnDisconnect(p);
        p.isolated = true;
        sink.onFailureIsolation(p, "POST_ACCEPT_COMMIT_FAULT: " + cause.getMessage());
        events.add(p.name + ":FAIL_STOP_POST_ACCEPT_ISOLATED");
    }

    private void handlePreReserveFailure(PlayerState p, ChunkItem chunk, FailureKind kind, List<String> events) {
        switch (kind) {
            case CHANNEL_UNWRITABLE -> {
                p.netState = NetState.NET_PAUSED;
                events.add(p.name + ":FAIL_UNWRITABLE->PAUSED");
            }
            case CHANNEL_CLOSED -> {
                onPlayerDisconnect(p);
                events.add(p.name + ":FAIL_CLOSED(drop=" + p.closedDrops + ")");
            }
            case SYNC_WRITE_EXCEPTION -> {
                List<ChunkItem> dropped = p.queue.drainAllForClear();
                for (ChunkItem c : dropped) tracker.markDroppedQueue(c.dispatchToken);
                p.failedDrops += dropped.size();
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                p.byteDebt = 0;
                tracker.settleSessionOnDisconnect(p);
                p.isolated = true;
                sink.onFailureIsolation(p, "SYNC_WRITE_EXCEPTION");
                events.add(p.name + ":FAIL_ISOLATED");
            }
            case STALE_GENERATION -> {
                p.queue.pollExactTail(chunk.dispatchToken);
                tracker.markSkippedStale(chunk.dispatchToken);
                events.add(p.name + ":SKIP_STALE_GEN");
            }
            case CANCELLED_TOKEN -> {
                p.queue.pollExactTail(chunk.dispatchToken);
                events.add(p.name + ":SKIP_CANCELLED");
            }
            default -> events.add(p.name + ":FAIL_" + kind);
        }
    }

    private boolean hasHeadInPriority(Map<PlayerSessionKey, PlayerState> admittedByKey, int prio) {
        for (PlayerState p : admittedByKey.values()) {
            if (p.isolated || p.isPaused()) continue;
            ChunkItem h = p.queue.peekBest();
            if (h != null && priorityOf(h.cx, h.cz, p.chunkX, p.chunkZ,
                    cfg.p0RadiusChunks, cfg.p1RadiusChunks) == prio) {
                return true;
            }
        }
        return false;
    }

    private static void rotateToBack(LinkedHashSet<PlayerSessionKey> order, PlayerSessionKey key) {
        if (order.remove(key)) {
            order.add(key);
        }
    }

    public static void printReport(TickReport r) {
        Map<String, Integer> compact = new LinkedHashMap<>();
        for (String e : r.events) {
            String key = e.replaceAll("#\\d+,", "");
            compact.merge(key, 1, Integer::sum);
        }
        StringBuilder evSb = new StringBuilder();
        for (Map.Entry<String, Integer> en : compact.entrySet()) {
            if (evSb.length() > 0) evSb.append(", ");
            evSb.append(en.getKey());
            if (en.getValue() > 1) evSb.append("x").append(en.getValue());
        }
        TickBudgetLedger l = r.ledger;
        System.out.printf("T%d | BG=%dKiB GC=%d BP_eff=%dKiB | gDebt: %d->repaid %d->%dKiB | sent=%dKiB(%dc) [T2=%d P0=%d P1=%d P2=%d WC=%d] | left=%dKiB(%dc) | adm=%d/%d async=%d%n",
                r.tick, r.bgBytes / 1024, r.gcChunks, r.bpEffBytes / 1024,
                r.globalDebtBefore / 1024, r.debtRepaid / 1024, r.globalDebtAfter / 1024,
                l.bytesConsumed() / 1024, l.chunksConsumed(),
                l.chunksTier2(), l.chunksP0(), l.chunksP1(), l.chunksP2(), l.chunksWorkConserving(),
                l.bytesLeft() / 1024, l.chunksLeft(), r.admittedCount, r.eligibleCount, r.asyncEventsDrained);
        System.out.println("    events : " + (evSb.length() == 0 ? "NONE" : evSb));
        if (!r.playerSnapshots.isEmpty()) {
            System.out.print("    players: ");
            int i = 0;
            for (Map.Entry<String, String> en : r.playerSnapshots.entrySet()) {
                if (i++ > 0) System.out.print(" | ");
                System.out.print(en.getKey() + "[" + en.getValue() + "]");
            }
            System.out.println();
        }
    }

    public static DispatchSink healthySink() {
        return new DispatchSink() {
            @Override public boolean isConnectionOpen(PlayerState player) { return true; }
            @Override public boolean isChannelWritable(PlayerState player) { return true; }
            @Override public DispatchOutcome dispatch(PlayerState player, ChunkItem chunk) { return DispatchOutcome.ACCEPTED; }
        };
    }
}
