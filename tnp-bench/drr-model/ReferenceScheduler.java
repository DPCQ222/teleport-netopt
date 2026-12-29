package drrmodel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone reference implementation of Teleport NetOpt 2.0.0 v2.2.2 DRR Scheduler.
 *
 * Incorporates all P0 & P1 fixes from external review of commit 927a1e1:
 * - P0-01: Forget is bound to queued task instances (dispatchToken); coordinate keys are NEVER permanently poisoned.
 * - P0-02: Every enqueued chunk receives a unique monotonic dispatchToken; I7 enforces uniqueness per token.
 * - P0-03: Full async ChannelFuture model via AsyncDispatchTracker (success, failure, duplicate callback,
 *          disconnect race, Forget-vs-in-flight race).
 * - P1-02: Stable player-ID round-robin rings (normalRrOrder / oversizedRrOrder) resilient to dynamic join/leave/pause.
 * - P1-03: Explicit validate-before-mutate transaction boundary in commitDispatch().
 * - P1-05: Strict qB >= 1 byte floor + configurable maxActivePlayersPerTick guard (eliminates qB == 0 starvation).
 * - P1-06: I10a / I10b / I10c verified across personal credit, queue token lifecycle, and in-flight state.
 * - P1-07: Emits TickStateComparator.TickSnapshot for differential Core testing.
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
        CANCELLED_TOKEN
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

    public static final class PlayerChunkQueue {
        private final ArrayList<ChunkItem> items = new ArrayList<>();
        private final Map<Long, Integer> keyToIndex = new HashMap<>();
        private long totalEstimatedBytes;
        private boolean orderDirty = true;
        private int lastSortChunkX = Integer.MIN_VALUE;
        private int lastSortChunkZ = Integer.MIN_VALUE;

        /**
         * Enqueues a chunk task with a fresh dispatchToken.
         * If an older queued task exists for the same coordinate, it is replaced and returned via outReplaced[0]
         * so the tracker can retire the superseded token cleanly.
         */
        public boolean enqueue(ChunkItem chunk, int maxQueued, int currentGeneration, ChunkItem[] outReplaced) {
            if (outReplaced != null && outReplaced.length > 0) {
                outReplaced[0] = null;
            }
            if (chunk.generation != currentGeneration) {
                return false;
            }
            Integer existingIdx = keyToIndex.get(chunk.key);
            if (existingIdx != null) {
                ChunkItem old = items.get(existingIdx);
                if (outReplaced != null && outReplaced.length > 0) {
                    outReplaced[0] = old;
                }
                totalEstimatedBytes += (chunk.estimatedPayloadBytes - old.estimatedPayloadBytes);
                items.set(existingIdx, chunk);
                orderDirty = true;
                return true;
            }
            if (items.size() >= maxQueued) {
                return false;
            }
            int idx = items.size();
            items.add(chunk);
            keyToIndex.put(chunk.key, idx);
            totalEstimatedBytes += chunk.estimatedPayloadBytes;
            orderDirty = true;
            return true;
        }

        /**
         * Removes and returns the currently queued ChunkItem at chunkKey, or null if absent.
         * Uses O(1) Swap-Remove and updates the moved element's index.
         */
        public ChunkItem cancelByKey(long key) {
            Integer idxObj = keyToIndex.remove(key);
            if (idxObj == null) {
                return null;
            }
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
            if (!sortByDistance) {
                return;
            }
            if (!orderDirty && playerChunkX == lastSortChunkX && playerChunkZ == lastSortChunkZ) {
                return;
            }
            items.sort((a, b) -> compareForTailBest(a, b, playerChunkX, playerChunkZ, p0Radius, p1Radius));
            keyToIndex.clear();
            for (int i = 0, n = items.size(); i < n; i++) {
                keyToIndex.put(items.get(i).key, i);
            }
            lastSortChunkX = playerChunkX;
            lastSortChunkZ = playerChunkZ;
            orderDirty = false;
        }

        /** Pure read-only peek of best element at array tail. Zero mutations. */
        public ChunkItem peekBest() {
            return items.isEmpty() ? null : items.get(items.size() - 1);
        }

        public ChunkItem pollExactTail(long expectedToken) {
            int lastIdx = items.size() - 1;
            ChunkItem tail = items.get(lastIdx);
            if (tail.dispatchToken != expectedToken) {
                throw new IllegalStateException("Tail dispatchToken mismatch during commit: expected="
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
            return dropped;
        }

        public int size() { return items.size(); }
        public boolean isEmpty() { return items.isEmpty(); }
        public long totalEstimatedBytes() { return totalEstimatedBytes; }

        public void verifyIndexIntegrity() {
            if (items.size() != keyToIndex.size()) {
                throw new AssertionError("Index size mismatch");
            }
            long sum = 0;
            for (int i = 0; i < items.size(); i++) {
                ChunkItem item = items.get(i);
                Integer mapped = keyToIndex.get(item.key);
                if (mapped == null || mapped != i) {
                    throw new AssertionError("Corrupted index for key " + item.key);
                }
                sum += item.estimatedPayloadBytes;
            }
            if (sum != totalEstimatedBytes) {
                throw new AssertionError("totalEstimatedBytes drift: " + totalEstimatedBytes + " vs " + sum);
            }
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
        if (prioA != prioB) {
            return Integer.compare(prioB, prioA); // P0(0) > P1(1) > P2(2) at tail
        }
        long distA = distSqChunks(a.cx, a.cz, px, pz);
        long distB = distSqChunks(b.cx, b.cz, px, pz);
        if (distA != distB) {
            return Long.compare(distB, distA); // smaller distSq at tail
        }
        return Long.compare(b.enqueueSeq, a.enqueueSeq); // smaller seq (FIFO) at tail
    }

    public static final class PlayerState {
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

        // Fairness telemetry
        public int activeTicks;
        public int currentWaitStreak;
        public int maxWaitTicks;
        public long maxByteDeficitSeen;
        public long maxByteDebtSeen;

        public PlayerState(String name) {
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
        public final List<String> oversizedOrderAfter;
        public final List<String> normalOrderAfter;
        public final List<Long> committedTokens = new ArrayList<>();
        public final List<String> events = new ArrayList<>();
        public final Map<String, String> playerSnapshots = new LinkedHashMap<>();
        public final TickStateComparator.TickSnapshot diffSnapshot;

        TickReport(int tick, long bgBytes, int gcChunks, long bpEffBytes,
                   long globalDebtBefore, long debtRepaid, long globalDebtAfter,
                   TickBudgetLedger ledger, List<String> oversizedOrderAfter, List<String> normalOrderAfter,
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
            this.oversizedOrderAfter = oversizedOrderAfter;
            this.normalOrderAfter = normalOrderAfter;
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

    // P1-02: Stable player-ID round-robin rings (immune to list-index shift on join/leave/pause)
    private final List<String> oversizedRrOrder = new ArrayList<>();
    private final List<String> normalRrOrder = new ArrayList<>();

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
    public List<String> oversizedRrOrder() { return List.copyOf(oversizedRrOrder); }
    public List<String> normalRrOrder() { return List.copyOf(normalRrOrder); }

    /**
     * Enqueues a chunk task for a player, always allocating a brand-new dispatchToken.
     *
     * @return the newly allocated dispatchToken, or -1 if rejected (stale generation or queue full)
     */
    public long enqueueChunk(PlayerState p, String id, int cx, int cz, int generation,
                             long estimatedPayloadBytes, int maxQueued) {
        long token = nextDispatchToken++;
        ChunkItem item = new ChunkItem(token, id, cx, cz, generation, nextEnqueueSeq++, estimatedPayloadBytes);
        ChunkItem[] replaced = new ChunkItem[1];
        if (!p.queue.enqueue(item, maxQueued, p.currentGeneration, replaced)) {
            return -1L;
        }
        tracker.registerQueued(token, p.name, item.key, estimatedPayloadBytes);
        if (replaced[0] != null) {
            tracker.markDroppedQueue(replaced[0].dispatchToken);
        }
        return token;
    }

    /**
     * P0-01: Handles ClientboundForgetLevelChunkPacket for (cx, cz).
     * Cancels ONLY the currently queued task instance (if any) at that coordinate.
     * Does NOT permanently poison (cx, cz), and does NOT corrupt any in-flight token.
     */
    public long onForgetChunk(PlayerState p, int cx, int cz) {
        long key = ChunkItem.pack(cx, cz);
        tracker.hasInFlightForCoordinate(p.name, key); // records race metric if an older token is in-flight
        ChunkItem cancelled = p.queue.cancelByKey(key);
        if (cancelled != null) {
            tracker.markCancelledForget(cancelled.dispatchToken);
            return cancelled.dispatchToken;
        }
        return -1L;
    }

    /** Handles dimension switch: drops all queued chunks, bumps generation, clears deficit (keeps personal debt). */
    public void onDimensionSwitch(PlayerState p) {
        for (ChunkItem dropped : p.queue.drainAllForClear()) {
            tracker.markDroppedQueue(dropped.dispatchToken);
        }
        p.currentGeneration++;
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
    }

    /** Handles player disconnect/quit: drops queued chunks, settles in-flight tokens, removes from RR rings. */
    public void onPlayerDisconnect(PlayerState p) {
        List<ChunkItem> dropped = p.queue.drainAllForClear();
        for (ChunkItem c : dropped) {
            tracker.markDroppedQueue(c.dispatchToken);
        }
        p.closedDrops += dropped.size();
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
        p.byteDebt = 0;
        tracker.settleAllOnDisconnect(p);
        oversizedRrOrder.remove(p.name);
        normalRrOrder.remove(p.name);
    }

    /** Explicit hook for FIX-02 to verify duplicate commit of an already-committed dispatchToken is rejected. */
    public void attemptDuplicateCommitForTest(long dispatchToken) {
        if (checker != null) {
            checker.verifyTokenNotCommitted(dispatchToken);
        }
        if (!tracker.canTransitionToInFlight(dispatchToken)) {
            throw new IllegalStateException("I7/I10b rejected duplicate commit for dispatchToken=" + dispatchToken);
        }
    }

    public TickReport drainTick(List<PlayerState> allPlayers, double cpuScaleRaw) {
        tickNumber++;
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

        // Sync stable RR rings with current player roster (P1-02)
        Map<String, PlayerState> activeByName = new LinkedHashMap<>();
        Map<String, PlayerState> presentByName = new HashMap<>();
        for (PlayerState p : allPlayers) {
            presentByName.put(p.name, p);
            if (!oversizedRrOrder.contains(p.name)) {
                oversizedRrOrder.add(p.name);
            }
            if (!normalRrOrder.contains(p.name)) {
                normalRrOrder.add(p.name);
            }
        }
        oversizedRrOrder.removeIf(name -> !presentByName.containsKey(name));
        normalRrOrder.removeIf(name -> !presentByName.containsKey(name));

        // Filter active, non-isolated, non-paused players (capped by maxActivePlayersPerTick per P1-05)
        Map<String, Integer> sentBeforeTick = new HashMap<>();
        for (PlayerState p : allPlayers) {
            p.lastQuantumBytes = 0;
            p.lastQuantumChunks = 0;
            sentBeforeTick.put(p.name, p.totalSentChunks);
            if (p.isolated || p.isPaused()) {
                continue; // NET_PAUSED: deficit and debt strictly frozen
            }
            p.queue.ensureOrdered(p.chunkX, p.chunkZ, cfg.p0RadiusChunks, cfg.p1RadiusChunks, cfg.sortByDistance);
            if (!p.queue.isEmpty()) {
                if (activeByName.size() < cfg.maxActivePlayersPerTick) {
                    activeByName.put(p.name, p);
                    p.activeTicks++;
                }
            } else {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
            }
        }

        int n = activeByName.size();
        if (n > 0) {
            // ===== Steps 3, 4, 5: Quantum -> Personal Debt Repayment -> Deficit Update =====
            int totalWeight = 0;
            for (PlayerState p : activeByName.values()) {
                totalWeight += (p.isThrottled() ? 1 : 2);
            }
            int baseQC = (n <= gc)
                    ? Math.min(cfg.maxChunkBudgetPerTick, Math.max(cfg.minChunkBudgetPerTick, gc / n))
                    : 1;

            for (PlayerState p : activeByName.values()) {
                // P1-05: Strict >= 1 B/tick floor so no active non-paused player ever receives qB == 0
                long rawQB = p.isThrottled()
                        ? Math.min(Math.max(MIN_PLAYER_QUANTUM_BYTES, bpEff / 2L), bg / totalWeight)
                        : Math.min(bpEff, (2L * bg) / totalWeight);
                long qB = Math.max(MIN_PLAYER_QUANTUM_BYTES, rawQB);
                int qC = baseQC;
                p.lastQuantumBytes = qB;
                p.lastQuantumChunks = qC;

                // Step 3: Repay personal byte debt first
                long personalRepaid = Math.min(p.byteDebt, qB);
                p.byteDebt -= personalRepaid;
                long qBNet = qB - personalRepaid;

                // Steps 4-5: Update deficit (positive qBNet only when byteDebt == 0)
                p.byteDeficit = Math.min(playerDeficitCap, p.byteDeficit + qBNet);
                p.chunkDeficit = Math.min(playerChunkCap, p.chunkDeficit + qC);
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
                for (int prio = 0; prio <= 2 && !tier2Committed; prio++) {
                    for (int i = 0; i < oversizedRrOrder.size(); i++) {
                        String name = oversizedRrOrder.get(i);
                        PlayerState p = activeByName.get(name);
                        if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) {
                            continue;
                        }
                        ChunkItem head = p.queue.peekBest();
                        if (head == null || priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                                cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) {
                            continue;
                        }
                        if (head.estimatedPayloadBytes <= bg) {
                            continue;
                        }
                        if (attemptDispatch(p, head, ledger, TickBudgetLedger.Stage.TIER2,
                                DispatchKind.TIER2, Long.MAX_VALUE, 1, committedTokens, events)
                                == AttemptResult.COMMITTED) {
                            rotateToBack(oversizedRrOrder, name);
                            tier2Committed = true;
                            break;
                        }
                    }
                }
            }

            // ===== Phase B (Steps 6, 7, 8): P0 -> P1 -> P2 -> Work-Conserving (shared ledger) =====
            if (!tier2Committed && ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
                long phaseBAvailB = ledger.bytesLeft();
                int phaseBAvailC = ledger.chunksLeft();

                // Pass P0
                boolean hasHeadP1OrP2 = hasHeadInPriority(activeByName, 1) || hasHeadInPriority(activeByName, 2);
                int p0C = hasHeadP1OrP2 ? (phaseBAvailC * cfg.p0MaxSharePercent / 100) : phaseBAvailC;
                long p0B = hasHeadP1OrP2 ? (phaseBAvailB * cfg.p0MaxSharePercent / 100) : phaseBAvailB;
                runPriorityPass(0, TickBudgetLedger.Stage.P0, p0C, p0B, activeByName, bg, bpEff, ledger, committedTokens, events);

                // Pass P1 (reads live ledger balances)
                boolean hasHeadP2 = hasHeadInPriority(activeByName, 2);
                int p2FloorC = hasHeadP2 ? (phaseBAvailC * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                long p2FloorB = hasHeadP2 ? (phaseBAvailB * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                int p1C = Math.max(0, ledger.chunksLeft() - p2FloorC);
                long p1B = Math.max(0, ledger.bytesLeft() - p2FloorB);
                runPriorityPass(1, TickBudgetLedger.Stage.P1, p1C, p1B, activeByName, bg, bpEff, ledger, committedTokens, events);

                // Pass P2 (reads live ledger balances)
                runPriorityPass(2, TickBudgetLedger.Stage.P2,
                        ledger.chunksLeft(), ledger.bytesLeft(), activeByName, bg, bpEff, ledger, committedTokens, events);

                // Work-Conserving Pass (reads live ledger balances)
                runWorkConservingPass(activeByName, bg, bpEff, ledger, committedTokens, events);
            }
        }

        // ===== Step 12: Post-tick telemetry, empty-queue deficit cleanup & invariant checks =====
        for (PlayerState p : allPlayers) {
            p.queue.verifyIndexIntegrity();
            if (activeByName.containsKey(p.name)) {
                int deltaSent = p.totalSentChunks - sentBeforeTick.getOrDefault(p.name, 0);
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

        Map<String, String> textSnaps = new LinkedHashMap<>();
        Map<String, TickStateComparator.PlayerTickSnapshot> diffPlayers = new LinkedHashMap<>();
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
            diffPlayers.put(p.name, new TickStateComparator.PlayerTickSnapshot(
                    p.name, p.netState.name(), p.lastQuantumBytes, p.lastQuantumChunks,
                    p.byteDeficit, p.byteDebt, p.chunkDeficit, p.queue.size(),
                    p.inFlightChunkBytes, p.totalSentBytes, p.totalSentChunks));
        }

        TickStateComparator.TickSnapshot diffSnap = new TickStateComparator.TickSnapshot(
                tickNumber, bg, gc, bpEff, debtBefore, debtRepaid, globalByteDebt,
                ledger.bytesConsumed(), ledger.chunksConsumed(), ledger.bytesLeft(), ledger.chunksLeft(),
                ledger.isTier2Committed(), ledger.isOversizedCommitted(),
                List.copyOf(committedTokens), diffPlayers);

        return new TickReport(tickNumber, bg, gc, bpEff, debtBefore, debtRepaid,
                globalByteDebt, ledger, List.copyOf(oversizedRrOrder), List.copyOf(normalRrOrder),
                committedTokens, events, textSnaps, diffSnap);
    }

    private void runPriorityPass(int prio, TickBudgetLedger.Stage stage,
                                 int passChunkCap, long passByteCap,
                                 Map<String, PlayerState> activeByName, long bg, long bpEff,
                                 TickBudgetLedger ledger, List<Long> committedTokens, List<String> events) {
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
                for (int i = 0; i < oversizedRrOrder.size(); i++) {
                    String name = oversizedRrOrder.get(i);
                    PlayerState p = activeByName.get(name);
                    if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) {
                        continue;
                    }
                    ChunkItem head = p.queue.peekBest();
                    if (head == null) continue;
                    if (priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                            cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) {
                        continue;
                    }
                    long s = head.estimatedPayloadBytes;
                    if (s > bpEff && s <= bg && s <= remPassB) {
                        if (attemptDispatch(p, head, ledger, stage, DispatchKind.TIER1,
                                passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                                committedTokens, events) == AttemptResult.COMMITTED) {
                            passBytesSpent += s;
                            passChunksSpent += 1;
                            rotateToBack(oversizedRrOrder, name);
                            break;
                        }
                    }
                }
            }
        }

        // Step 7: Normal DRR round-robin using stable normalRrOrder (P1-02)
        boolean anyProgress = true;
        while (anyProgress) {
            anyProgress = false;
            List<String> scanOrder = new ArrayList<>(normalRrOrder);
            for (String name : scanOrder) {
                long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
                int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
                if (remPassC < 1 || remPassB <= 0) {
                    return;
                }
                PlayerState p = activeByName.get(name);
                if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0 || p.chunkDeficit < 1) {
                    continue;
                }
                ChunkItem head = p.queue.peekBest();
                if (head == null) continue;
                if (priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                        cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) {
                    continue;
                }
                long s = head.estimatedPayloadBytes;
                if (s <= bpEff && p.byteDeficit >= s && s <= remPassB) {
                    AttemptResult res = attemptDispatch(p, head, ledger, stage, DispatchKind.NORMAL,
                            passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                            committedTokens, events);
                    if (res == AttemptResult.COMMITTED) {
                        passBytesSpent += s;
                        passChunksSpent += 1;
                        rotateToBack(normalRrOrder, name);
                        anyProgress = true;
                    } else if (res == AttemptResult.SKIPPED_ENTRY) {
                        anyProgress = true;
                    }
                }
            }
        }
    }

    private void runWorkConservingPass(Map<String, PlayerState> activeByName, long bg, long bpEff,
                                       TickBudgetLedger ledger, List<Long> committedTokens, List<String> events) {
        if (ledger.bytesLeft() <= 0 || ledger.chunksLeft() <= 0) {
            return;
        }
        runPriorityPass(0, TickBudgetLedger.Stage.WORK_CONSERVING,
                ledger.chunksLeft(), ledger.bytesLeft(), activeByName, bg, bpEff, ledger, committedTokens, events);
        if (ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
            runPriorityPass(1, TickBudgetLedger.Stage.WORK_CONSERVING,
                    ledger.chunksLeft(), ledger.bytesLeft(), activeByName, bg, bpEff, ledger, committedTokens, events);
        }
    }

    private AttemptResult attemptDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                          TickBudgetLedger.Stage stage, DispatchKind kind,
                                          long passBytesRem, int passChunksRem,
                                          List<Long> committedTokens, List<String> events) {
        // Stage 2: prepareDispatch() — zero mutations
        FailureKind prepFail = prepareDispatch(p, chunk, ledger, kind, passBytesRem, passChunksRem);
        if (prepFail != null) {
            handleDispatchFailure(p, chunk, prepFail, events);
            return (prepFail == FailureKind.STALE_GENERATION || prepFail == FailureKind.CANCELLED_TOKEN)
                    ? AttemptResult.SKIPPED_ENTRY : AttemptResult.FAILED;
        }

        // Stage 3: dispatch() — L2 synchronous Channel accept boundary
        DispatchOutcome outcome = sink.dispatch(p, chunk);
        if (outcome != DispatchOutcome.ACCEPTED) {
            FailureKind fail = switch (outcome) {
                case CHANNEL_UNWRITABLE -> FailureKind.CHANNEL_UNWRITABLE;
                case CHANNEL_CLOSED -> FailureKind.CHANNEL_CLOSED;
                case SYNC_WRITE_EXCEPTION -> FailureKind.SYNC_WRITE_EXCEPTION;
                default -> throw new AssertionError();
            };
            handleDispatchFailure(p, chunk, fail, events);
            return AttemptResult.FAILED;
        }

        // Stage 4: commitDispatch() — validate-before-mutate atomic commit
        commitDispatch(p, chunk, ledger, stage, kind, committedTokens, events);
        return AttemptResult.COMMITTED;
    }

    private FailureKind prepareDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                        DispatchKind kind, long passBytesRem, int passChunksRem) {
        if (p.isolated || !sink.isConnectionOpen(p)) {
            return FailureKind.CHANNEL_CLOSED;
        }
        if (chunk.generation != p.currentGeneration) {
            return FailureKind.STALE_GENERATION;
        }
        if (tracker.stateOf(chunk.dispatchToken) != AsyncDispatchTracker.TaskState.QUEUED) {
            return FailureKind.CANCELLED_TOKEN;
        }
        if (p.isPaused() || !sink.isChannelWritable(p)) {
            return FailureKind.CHANNEL_UNWRITABLE;
        }
        if (kind == DispatchKind.TIER2) {
            if (!ledger.canConsumeTier2(chunk.estimatedPayloadBytes)) {
                throw new IllegalStateException("Tier-2 budget precondition failed");
            }
        } else {
            long s = chunk.estimatedPayloadBytes;
            if (!ledger.canDispatch(s, 1) || s > passBytesRem || passChunksRem < 1) {
                throw new IllegalStateException("Non-Tier2 budget precondition failed");
            }
        }
        return null;
    }

    /**
     * P1-03: Two-phase validate-before-mutate commit so no exception can leave half-mutated state.
     */
    private void commitDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                TickBudgetLedger.Stage stage, DispatchKind kind,
                                List<Long> committedTokens, List<String> events) {
        long s = chunk.estimatedPayloadBytes;

        // Phase 1: Validate ALL preconditions BEFORE mutating any structure
        ChunkItem tail = p.queue.peekBest();
        if (tail == null || tail.dispatchToken != chunk.dispatchToken) {
            throw new IllegalStateException("Pre-commit queue tail mismatch");
        }
        if (p.byteDebt != 0) {
            throw new IllegalStateException("Pre-commit player has unpaid personal debt");
        }
        if (!tracker.canTransitionToInFlight(chunk.dispatchToken)) {
            throw new IllegalStateException("Pre-commit token not QUEUED: " + chunk.dispatchToken);
        }
        if (checker != null) {
            checker.verifyTokenNotCommitted(chunk.dispatchToken);
        }
        if (kind == DispatchKind.TIER2) {
            if (!ledger.canConsumeTier2(s)) {
                throw new IllegalStateException("Pre-commit Tier-2 ledger check failed");
            }
        } else {
            if (!ledger.canDispatch(s, 1)) {
                throw new IllegalStateException("Pre-commit ledger check failed");
            }
            if (kind == DispatchKind.TIER1 && ledger.isOversizedCommitted()) {
                throw new IllegalStateException("Pre-commit duplicate oversized in tick");
            }
        }

        // Phase 2: Pure in-memory deterministic commit (no external I/O, no sink calls)
        long netCreditBefore = p.byteDeficit - p.byteDebt;

        p.queue.pollExactTail(chunk.dispatchToken);

        long fromDef = Math.min(p.byteDeficit, s);
        p.byteDeficit -= fromDef;
        long shortfall = s - fromDef;
        p.byteDebt += shortfall;
        p.chunkDeficit = Math.max(0, p.chunkDeficit - 1);

        if (kind == DispatchKind.TIER2) {
            long overrun = ledger.consumeTier2(s);
            globalByteDebt += overrun;
        } else {
            ledger.consume(s, 1, stage);
            if (kind == DispatchKind.TIER1) {
                ledger.markTier1Committed();
            }
        }

        tracker.markInFlight(p, chunk.dispatchToken);
        p.totalSentBytes += s;
        p.totalSentChunks += 1;
        committedTokens.add(chunk.dispatchToken);

        long netCreditAfter = p.byteDeficit - p.byteDebt;
        if (checker != null) {
            checker.checkSingleCommit(p, chunk, netCreditBefore, netCreditAfter, tracker);
        }
        events.add(p.name + ":" + stage + ":" + kind + "(#" + chunk.dispatchToken + "," + (s / 1024) + "KiB)");
    }

    private void handleDispatchFailure(PlayerState p, ChunkItem chunk, FailureKind kind, List<String> events) {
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
                for (ChunkItem c : dropped) {
                    tracker.markDroppedQueue(c.dispatchToken);
                }
                p.failedDrops += dropped.size();
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                p.byteDebt = 0;
                tracker.settleAllOnDisconnect(p);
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
        }
    }

    private boolean hasHeadInPriority(Map<String, PlayerState> activeByName, int prio) {
        for (PlayerState p : activeByName.values()) {
            if (p.isolated || p.isPaused()) continue;
            ChunkItem h = p.queue.peekBest();
            if (h != null && priorityOf(h.cx, h.cz, p.chunkX, p.chunkZ,
                    cfg.p0RadiusChunks, cfg.p1RadiusChunks) == prio) {
                return true;
            }
        }
        return false;
    }

    private static void rotateToBack(List<String> order, String name) {
        if (order.remove(name)) {
            order.add(name);
        }
    }

    public static void printReport(TickReport r) {
        Map<String, Integer> compact = new LinkedHashMap<>();
        for (String e : r.events) {
            // Strip token id for compact multi-chunk display while preserving stage/kind/size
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
        System.out.printf("T%d | BG=%dKiB GC=%d BP_eff=%dKiB | gDebt: %d->repaid %d->%dKiB | sent=%dKiB(%dc) [T2=%d P0=%d P1=%d P2=%d WC=%d] | left=%dKiB(%dc) | ovOrder=%s nmOrder=%s%n",
                r.tick, r.bgBytes / 1024, r.gcChunks, r.bpEffBytes / 1024,
                r.globalDebtBefore / 1024, r.debtRepaid / 1024, r.globalDebtAfter / 1024,
                l.bytesConsumed() / 1024, l.chunksConsumed(),
                l.chunksTier2(), l.chunksP0(), l.chunksP1(), l.chunksP2(), l.chunksWorkConserving(),
                l.bytesLeft() / 1024, l.chunksLeft(), r.oversizedOrderAfter, r.normalOrderAfter);
        System.out.println("    events : " + (evSb.length() == 0 ? "NONE" : evSb));
        System.out.print("    players: ");
        int i = 0;
        for (Map.Entry<String, String> en : r.playerSnapshots.entrySet()) {
            if (i++ > 0) System.out.print(" | ");
            System.out.print(en.getKey() + "[" + en.getValue() + "]");
        }
        System.out.println();
    }

    public static DispatchSink healthySink() {
        return new DispatchSink() {
            @Override public boolean isConnectionOpen(PlayerState player) { return true; }
            @Override public boolean isChannelWritable(PlayerState player) { return true; }
            @Override public DispatchOutcome dispatch(PlayerState player, ChunkItem chunk) { return DispatchOutcome.ACCEPTED; }
        };
    }
}
