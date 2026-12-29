package drrmodel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Standalone reference implementation of Teleport NetOpt 2.0.0 v2.2.1 DRR Scheduler.
 * Mirrors the v2.2.1 Engineering Design Specification pseudocode 1-to-1:
 * - Shared TickBudgetLedger across Tier-2, P0, P1, P2, and Work-Conserving passes.
 * - Explicit 4-stage dispatch commit pipeline: peekBest -> prepareDispatch -> dispatch -> commitDispatch
 *   with handleDispatchFailure().
 * - Pure Java (zero MC / Forge / Netty dependencies).
 */
public final class ReferenceScheduler {

    public static final long MIN_GLOBAL_BYTES_HARD_FLOOR = 64L * 1024L;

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
        CHUNK_FORGOTTEN
    }

    public enum DispatchKind {
        NORMAL,
        TIER1,
        TIER2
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

        public Config(long globalMaxBytesPerTick, int globalMaxChunksPerTick,
                      long maxChunkBytesPerTick, int minChunkBudgetPerTick, int maxChunkBudgetPerTick,
                      int p0RadiusChunks, int p1RadiusChunks,
                      int p0MaxSharePercent, int p0p1MaxSharePercent, boolean sortByDistance) {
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
        }

        public static Config defaultsKiB() {
            return new Config(1536L * 1024L, 96, 384L * 1024L, 2, 48, 1, 3, 80, 90, true);
        }
    }

    public static final class ChunkItem {
        public final String id;
        public final long key;
        public final int cx;
        public final int cz;
        public final int generation;
        public final long enqueueSeq;
        public final long estimatedPayloadBytes;

        public ChunkItem(String id, int cx, int cz, int generation, long enqueueSeq, long estimatedPayloadBytes) {
            if (estimatedPayloadBytes <= 0) {
                throw new IllegalArgumentException("estimatedPayloadBytes must be > 0");
            }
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

        public boolean enqueue(ChunkItem chunk, int maxQueued, int currentGeneration) {
            if (chunk.generation != currentGeneration) {
                return false;
            }
            Integer existingIdx = keyToIndex.get(chunk.key);
            if (existingIdx != null) {
                ChunkItem old = items.get(existingIdx);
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

        public boolean cancelByKey(long key) {
            Integer idxObj = keyToIndex.remove(key);
            if (idxObj == null) {
                return false;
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
            return true;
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

        /**
         * Pure read-only peek of best element at array tail. No mutation.
         */
        public ChunkItem peekBest() {
            return items.isEmpty() ? null : items.get(items.size() - 1);
        }

        public ChunkItem pollExactTail(long expectedKey) {
            int lastIdx = items.size() - 1;
            ChunkItem tail = items.get(lastIdx);
            if (tail.key != expectedKey) {
                throw new IllegalStateException("Tail key mismatch during commit");
            }
            items.remove(lastIdx);
            keyToIndex.remove(tail.key);
            totalEstimatedBytes -= tail.estimatedPayloadBytes;
            return tail;
        }

        public void clear() {
            items.clear();
            keyToIndex.clear();
            totalEstimatedBytes = 0;
            orderDirty = false;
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
        public final Set<Long> forgottenKeys = new HashSet<>();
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

        public PlayerState(String name) {
            this.name = name;
        }

        public boolean isPaused() {
            return netState == NetState.NET_PAUSED;
        }

        public boolean isThrottled() {
            return netState == NetState.NET_THROTTLED;
        }

        public void switchDimension() {
            queue.clear();
            forgottenKeys.clear();
            currentGeneration++;
            byteDeficit = 0;
            chunkDeficit = 0;
            // Personal byteDebt is intentionally retained across dimension switches
        }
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
        public final int oversizedRrAfter;
        public final int normalRrAfter;
        public final List<String> events = new ArrayList<>();
        public final Map<String, String> playerSnapshots = new LinkedHashMap<>();

        TickReport(int tick, long bgBytes, int gcChunks, long bpEffBytes,
                   long globalDebtBefore, long debtRepaid, long globalDebtAfter,
                   TickBudgetLedger ledger, int oversizedRrAfter, int normalRrAfter) {
            this.tick = tick;
            this.bgBytes = bgBytes;
            this.gcChunks = gcChunks;
            this.bpEffBytes = bpEffBytes;
            this.globalDebtBefore = globalDebtBefore;
            this.debtRepaid = debtRepaid;
            this.globalDebtAfter = globalDebtAfter;
            this.ledger = ledger;
            this.oversizedRrAfter = oversizedRrAfter;
            this.normalRrAfter = normalRrAfter;
        }
    }

    private final Config cfg;
    private final DispatchSink sink;
    private final InvariantChecker checker;

    private long globalByteDebt;
    private int oversizedRrCursor;
    private int normalRrCursor;
    private int tickNumber;

    public ReferenceScheduler(Config cfg, DispatchSink sink, InvariantChecker checker) {
        this.cfg = cfg;
        this.sink = sink;
        this.checker = checker;
    }

    public long globalByteDebt() { return globalByteDebt; }
    public int oversizedRrCursor() { return oversizedRrCursor; }
    public int normalRrCursor() { return normalRrCursor; }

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

        // Filter active, non-isolated, non-paused players
        List<PlayerState> active = new ArrayList<>();
        for (PlayerState p : allPlayers) {
            p.lastQuantumBytes = 0;
            p.lastQuantumChunks = 0;
            if (p.isolated || p.isPaused()) {
                continue; // NET_PAUSED: deficit and debt strictly frozen
            }
            p.queue.ensureOrdered(p.chunkX, p.chunkZ, cfg.p0RadiusChunks, cfg.p1RadiusChunks, cfg.sortByDistance);
            if (!p.queue.isEmpty()) {
                active.add(p);
            } else {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
            }
        }

        int n = active.size();
        if (n > 0) {
            oversizedRrCursor %= n;
            normalRrCursor %= n;

            // ===== Steps 3, 4, 5: Quantum -> Personal Debt Repayment -> Deficit Update =====
            int totalWeight = 0;
            for (PlayerState p : active) {
                totalWeight += (p.isThrottled() ? 1 : 2);
            }
            int baseQC = (n <= gc)
                    ? Math.min(cfg.maxChunkBudgetPerTick, Math.max(cfg.minChunkBudgetPerTick, gc / n))
                    : 1;

            for (PlayerState p : active) {
                long qB = p.isThrottled()
                        ? Math.min(bpEff / 2L, bg / totalWeight)
                        : Math.min(bpEff, (2L * bg) / totalWeight);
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
                if (checker != null) {
                    checker.checkPlayerInvariants(p);
                }
            }

            // ===== Phase A (Step 9 Gate): Tier-2 Super-Oversized (s > bg) =====
            boolean tier2Committed = false;
            if (debtRepaid == 0 && globalByteDebt == 0
                    && ledger.bytesLeft() == bg && ledger.chunksLeft() >= 1) {
                for (int prio = 0; prio <= 2 && !tier2Committed; prio++) {
                    for (int off = 0; off < n; off++) {
                        int idx = (oversizedRrCursor + off) % n;
                        PlayerState p = active.get(idx);
                        if (p.isolated || p.isPaused() || p.byteDebt > 0) {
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
                                DispatchKind.TIER2, Long.MAX_VALUE, 1, events) == AttemptResult.COMMITTED) {
                            oversizedRrCursor = (idx + 1) % n;
                            tier2Committed = true;
                            break;
                        }
                    }
                }
            }

            // ===== Phase B (Steps 6, 7, 8): P0 -> P1 -> P2 Dual-Dimension Priority Passes =====
            if (!tier2Committed && ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
                long phaseBAvailB = ledger.bytesLeft();
                int phaseBAvailC = ledger.chunksLeft();

                // Pass P0
                boolean hasHeadP1OrP2 = hasHeadInPriority(active, 1) || hasHeadInPriority(active, 2);
                int p0C = hasHeadP1OrP2 ? (phaseBAvailC * cfg.p0MaxSharePercent / 100) : phaseBAvailC;
                long p0B = hasHeadP1OrP2 ? (phaseBAvailB * cfg.p0MaxSharePercent / 100) : phaseBAvailB;
                runPriorityPass(0, TickBudgetLedger.Stage.P0, p0C, p0B, active, bg, bpEff, ledger, events);

                // Pass P1 (reads live ledger.chunksLeft() / ledger.bytesLeft() after P0)
                boolean hasHeadP2 = hasHeadInPriority(active, 2);
                int p2FloorC = hasHeadP2 ? (phaseBAvailC * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                long p2FloorB = hasHeadP2 ? (phaseBAvailB * (100 - cfg.p0p1MaxSharePercent) / 100) : 0;
                int p1C = Math.max(0, ledger.chunksLeft() - p2FloorC);
                long p1B = Math.max(0, ledger.bytesLeft() - p2FloorB);
                runPriorityPass(1, TickBudgetLedger.Stage.P1, p1C, p1B, active, bg, bpEff, ledger, events);

                // Pass P2 (reads live ledger.chunksLeft() / ledger.bytesLeft() after P1)
                runPriorityPass(2, TickBudgetLedger.Stage.P2,
                        ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger, events);

                // Work-Conserving Pass (reads live ledger balances)
                runWorkConservingPass(active, bg, bpEff, ledger, events);
            }
        }

        // ===== Step 12: Post-tick empty queue deficit cleanup & invariant verification =====
        for (PlayerState p : allPlayers) {
            p.queue.verifyIndexIntegrity();
            if (p.queue.isEmpty()) {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
            }
        }

        if (checker != null) {
            checker.checkTickEnd(tickNumber, allPlayers, ledger, debtBefore, globalByteDebt);
        }

        TickReport report = new TickReport(tickNumber, bg, gc, bpEff, debtBefore, debtRepaid,
                globalByteDebt, ledger, oversizedRrCursor, normalRrCursor);
        report.events.addAll(events);
        for (PlayerState p : allPlayers) {
            report.playerSnapshots.put(p.name,
                    String.format("state=%s qB=%dKiB def=%dKiB debt=%dKiB cDef=%d q=%d",
                            p.netState.name().replace("NET_", ""),
                            p.lastQuantumBytes / 1024,
                            p.byteDeficit / 1024,
                            p.byteDebt / 1024,
                            p.chunkDeficit,
                            p.queue.size()));
        }
        return report;
    }

    private enum AttemptResult {
        COMMITTED,
        SKIPPED_ENTRY,
        FAILED
    }

    private void runPriorityPass(int prio, TickBudgetLedger.Stage stage,
                                 int passChunkCap, long passByteCap,
                                 List<PlayerState> active, long bg, long bpEff,
                                 TickBudgetLedger ledger, List<String> events) {
        if (passChunkCap <= 0 || passByteCap <= 0 || ledger.chunksLeft() <= 0 || ledger.bytesLeft() <= 0) {
            return;
        }
        int n = active.size();
        int passChunksSpent = 0;
        long passBytesSpent = 0;

        // Step 8: Tier-1 Oversized within this priority tier (at most 1 oversized per tick)
        if (!ledger.isOversizedCommitted()) {
            long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
            int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
            if (remPassC >= 1 && remPassB > bpEff) {
                for (int off = 0; off < n; off++) {
                    int idx = (oversizedRrCursor + off) % n;
                    PlayerState p = active.get(idx);
                    if (p.isolated || p.isPaused() || p.byteDebt > 0) {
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
                                passByteCap - passBytesSpent, passChunkCap - passChunksSpent, events)
                                == AttemptResult.COMMITTED) {
                            passBytesSpent += s;
                            passChunksSpent += 1;
                            oversizedRrCursor = (idx + 1) % n;
                            break;
                        }
                    }
                }
            }
        }

        // Step 7: Normal DRR round-robin within this priority tier
        int idleStreak = 0;
        while (idleStreak < n) {
            long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
            int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
            if (remPassC < 1 || remPassB <= 0) {
                break;
            }
            int idx = normalRrCursor;
            normalRrCursor = (normalRrCursor + 1) % n;
            PlayerState p = active.get(idx);
            if (p.isolated || p.isPaused() || p.byteDebt > 0 || p.chunkDeficit < 1) {
                idleStreak++;
                continue;
            }
            ChunkItem head = p.queue.peekBest();
            if (head == null) {
                idleStreak++;
                continue;
            }
            if (priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                    cfg.p0RadiusChunks, cfg.p1RadiusChunks) != prio) {
                idleStreak++;
                continue;
            }
            long s = head.estimatedPayloadBytes;
            if (s <= bpEff && p.byteDeficit >= s && s <= remPassB) {
                AttemptResult res = attemptDispatch(p, head, ledger, stage, DispatchKind.NORMAL,
                        passByteCap - passBytesSpent, passChunkCap - passChunksSpent, events);
                if (res == AttemptResult.COMMITTED) {
                    passBytesSpent += s;
                    passChunksSpent += 1;
                    idleStreak = 0;
                    continue;
                }
                if (res == AttemptResult.SKIPPED_ENTRY) {
                    idleStreak = 0; // Queue shrank; allow re-evaluating next head chunk in same pass
                    continue;
                }
            }
            idleStreak++;
        }
    }

    private void runWorkConservingPass(List<PlayerState> active, long bg, long bpEff,
                                       TickBudgetLedger ledger, List<String> events) {
        if (ledger.bytesLeft() <= 0 || ledger.chunksLeft() <= 0) {
            return;
        }
        runPriorityPass(0, TickBudgetLedger.Stage.WORK_CONSERVING,
                ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger, events);
        if (ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
            runPriorityPass(1, TickBudgetLedger.Stage.WORK_CONSERVING,
                    ledger.chunksLeft(), ledger.bytesLeft(), active, bg, bpEff, ledger, events);
        }
    }

    /**
     * Explicit 4-stage pipeline:
     *   peekBest() [done by caller] -> prepareDispatch() -> dispatch() -> commitDispatch()
     *                                                            |
     *                                                       (on failure)
     *                                                            v
     *                                                  handleDispatchFailure()
     */
    private AttemptResult attemptDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                          TickBudgetLedger.Stage stage, DispatchKind kind,
                                          long passBytesRem, int passChunksRem, List<String> events) {
        // Stage 2: prepareDispatch() — pure pre-flight check, zero irreversible mutations
        FailureKind prepFail = prepareDispatch(p, chunk, ledger, kind, passBytesRem, passChunksRem);
        if (prepFail != null) {
            handleDispatchFailure(p, chunk, prepFail, events);
            return (prepFail == FailureKind.STALE_GENERATION || prepFail == FailureKind.CHUNK_FORGOTTEN)
                    ? AttemptResult.SKIPPED_ENTRY : AttemptResult.FAILED;
        }

        // Stage 3: dispatch() — hand packet to transport; ACCEPTED = Channel accepted write (L2)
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

        // Stage 4: commitDispatch() — atomic ledger, queue, and player state commit
        commitDispatch(p, chunk, ledger, stage, kind, events);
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
        if (p.forgottenKeys.contains(chunk.key)) {
            return FailureKind.CHUNK_FORGOTTEN;
        }
        if (p.isPaused() || !sink.isChannelWritable(p)) {
            return FailureKind.CHANNEL_UNWRITABLE;
        }
        if (kind == DispatchKind.TIER2) {
            if (ledger.isOversizedCommitted() || ledger.chunksLeft() < 1) {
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

    private void commitDispatch(PlayerState p, ChunkItem chunk, TickBudgetLedger ledger,
                                TickBudgetLedger.Stage stage, DispatchKind kind, List<String> events) {
        long s = chunk.estimatedPayloadBytes;
        long netCreditBefore = p.byteDeficit - p.byteDebt;

        // 1. Remove chunk from queue
        p.queue.pollExactTail(chunk.key);

        // 2. Single-ledger player charge (enforces I1, I2, I3, I10)
        long fromDef = Math.min(p.byteDeficit, s);
        p.byteDeficit -= fromDef;
        long shortfall = s - fromDef;
        p.byteDebt += shortfall;
        p.chunkDeficit = Math.max(0, p.chunkDeficit - 1);

        // 3. Single global budget ledger charge (enforces I4, I5, I6, I8, I9)
        if (kind == DispatchKind.TIER2) {
            long overrun = ledger.consumeTier2(s);
            globalByteDebt += overrun;
        } else {
            ledger.consume(s, 1, stage);
            if (kind == DispatchKind.TIER1) {
                ledger.markTier1Committed();
            }
        }

        // 4. Stats & in-flight tracking
        p.inFlightChunkBytes += s;
        p.totalSentBytes += s;
        p.totalSentChunks += 1;

        long netCreditAfter = p.byteDeficit - p.byteDebt;
        if (checker != null) {
            checker.checkSingleCommit(p, chunk, netCreditBefore, netCreditAfter);
        }
        events.add(p.name + ":" + stage + ":" + kind + "(" + (s / 1024) + "KiB)");
    }

    private void handleDispatchFailure(PlayerState p, ChunkItem chunk, FailureKind kind, List<String> events) {
        switch (kind) {
            case CHANNEL_UNWRITABLE -> {
                // Keep chunk in queue; zero charges; transition player to NET_PAUSED for remainder of tick
                p.netState = NetState.NET_PAUSED;
                events.add(p.name + ":FAIL_UNWRITABLE->PAUSED");
            }
            case CHANNEL_CLOSED -> {
                // Drop remaining queue; clear deficit/debt/inFlight; zero global budget charge
                p.closedDrops += p.queue.size();
                p.queue.clear();
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                p.byteDebt = 0;
                p.inFlightChunkBytes = 0;
                events.add(p.name + ":FAIL_CLOSED(drop=" + p.closedDrops + ")");
            }
            case SYNC_WRITE_EXCEPTION -> {
                // Failure isolation: drop queue, isolate player, zero global budget charge
                p.failedDrops += p.queue.size();
                p.queue.clear();
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                p.byteDebt = 0;
                p.inFlightChunkBytes = 0;
                p.isolated = true;
                sink.onFailureIsolation(p, "SYNC_WRITE_EXCEPTION");
                events.add(p.name + ":FAIL_ISOLATED");
            }
            case STALE_GENERATION, CHUNK_FORGOTTEN -> {
                // Remove stale/forgotten entry without charging player or global budget
                p.queue.pollExactTail(chunk.key);
                events.add(p.name + ":SKIP_" + kind);
            }
        }
    }

    private boolean hasHeadInPriority(List<PlayerState> active, int prio) {
        for (PlayerState p : active) {
            if (p.isolated || p.isPaused()) continue;
            ChunkItem h = p.queue.peekBest();
            if (h != null && priorityOf(h.cx, h.cz, p.chunkX, p.chunkZ,
                    cfg.p0RadiusChunks, cfg.p1RadiusChunks) == prio) {
                return true;
            }
        }
        return false;
    }

    public static void printReport(TickReport r) {
        Map<String, Integer> compact = new LinkedHashMap<>();
        for (String e : r.events) {
            compact.merge(e, 1, Integer::sum);
        }
        StringBuilder evSb = new StringBuilder();
        for (Map.Entry<String, Integer> en : compact.entrySet()) {
            if (evSb.length() > 0) evSb.append(", ");
            evSb.append(en.getKey());
            if (en.getValue() > 1) evSb.append("x").append(en.getValue());
        }
        TickBudgetLedger l = r.ledger;
        System.out.printf("T%d | BG=%dKiB GC=%d BP_eff=%dKiB | gDebt: %d->repaid %d->%dKiB | sent=%dKiB(%dc) [T2=%d P0=%d P1=%d P2=%d WC=%d] | left=%dKiB(%dc) | ovRR=%d nmRR=%d%n",
                r.tick, r.bgBytes / 1024, r.gcChunks, r.bpEffBytes / 1024,
                r.globalDebtBefore / 1024, r.debtRepaid / 1024, r.globalDebtAfter / 1024,
                l.bytesConsumed() / 1024, l.chunksConsumed(),
                l.chunksTier2(), l.chunksP0(), l.chunksP1(), l.chunksP2(), l.chunksWorkConserving(),
                l.bytesLeft() / 1024, l.chunksLeft(), r.oversizedRrAfter, r.normalRrAfter);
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
