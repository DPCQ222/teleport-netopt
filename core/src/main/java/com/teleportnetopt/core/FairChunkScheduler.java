package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Pure Java 17 Core Prototype of the Teleport NetOpt 2.0.0 Fair DRR Chunk Scheduler (v2.2.3).
 *
 * Isolation guarantee (enforced by Gradle verifyZeroForbiddenDependencies):
 * - Zero Minecraft, Forge, Netty, fastutil, Mixin, or java.lang.reflect dependencies.
 * - Compiles & executes standalone offline on Java 17.
 * - Semantically aligned tick-for-tick with drrmodel.ReferenceScheduler (verified by CoreReferenceDifferentialTest).
 */
public final class FairChunkScheduler {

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

    public enum DispatchKind {
        NORMAL,
        TIER1,
        TIER2
    }

    private enum FailureKind {
        CHANNEL_UNWRITABLE,
        CHANNEL_CLOSED,
        SYNC_WRITE_EXCEPTION,
        STALE_GENERATION,
        CANCELLED_TOKEN
    }

    private enum AttemptResult {
        COMMITTED,
        SKIPPED_ENTRY,
        FAILED
    }

    public interface DispatchTransport {
        boolean isConnectionOpen(PlayerState player);
        boolean isChannelWritable(PlayerState player);
        DispatchOutcome dispatch(PlayerState player, PlayerChunkQueue.ChunkTask task);
        default void onFailureIsolation(PlayerState player, String reason) {}
    }

    public record Config(
            long globalMaxBytesPerTick,
            int globalMaxChunksPerTick,
            long maxChunkBytesPerTick,
            int minChunkBudgetPerTick,
            int maxChunkBudgetPerTick,
            int p0RadiusChunks,
            int p1RadiusChunks,
            int p0MaxSharePercent,
            int p0p1MaxSharePercent,
            boolean sortByDistance,
            int maxActivePlayersPerTick
    ) {
        public static Config defaultsKiB() {
            return new Config(1536L * 1024L, 96, 384L * 1024L, 2, 48, 1, 3, 80, 90, true, 4096);
        }
    }

    private record DispatchReservation(
            PlayerSessionKey sessionKey,
            long dispatchToken,
            long estimatedPayloadBytes,
            TickBudgetLedger.Stage stage,
            DispatchKind kind,
            long fromDeficit,
            long shortfallDebt,
            TickBudgetLedger.BudgetReservation budgetReservation
    ) {}

    public static final class PlayerState {
        public final PlayerSessionKey sessionKey;
        public final String displayName;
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

        public PlayerState(PlayerSessionKey sessionKey, String displayName) {
            this.sessionKey = sessionKey;
            this.displayName = displayName;
        }

        public boolean isPaused() { return netState == NetState.NET_PAUSED; }
        public boolean isThrottled() { return netState == NetState.NET_THROTTLED; }
    }

    private final Config cfg;
    private final DispatchTransport transport;
    private final AsyncDispatchTracker tracker;

    private long nextDispatchToken = 1L;
    private long nextEnqueueSeq = 0L;
    private long globalByteDebt;
    private int tickNumber;
    private long admissionOverloadTicks;

    private final LinkedHashSet<PlayerSessionKey> admissionRrOrder = new LinkedHashSet<>();
    private final LinkedHashSet<PlayerSessionKey> oversizedRrOrder = new LinkedHashSet<>();
    private final LinkedHashSet<PlayerSessionKey> normalRrOrder = new LinkedHashSet<>();

    public FairChunkScheduler(Config cfg, DispatchTransport transport) {
        this(cfg, transport, new AsyncDispatchTracker());
    }

    public FairChunkScheduler(Config cfg, DispatchTransport transport, AsyncDispatchTracker tracker) {
        this.cfg = cfg;
        this.transport = transport;
        this.tracker = tracker;
    }

    public AsyncDispatchTracker tracker() { return tracker; }
    public long globalByteDebt() { return globalByteDebt; }
    public long admissionOverloadTicks() { return admissionOverloadTicks; }

    public long enqueueChunk(PlayerState p, String label, int cx, int cz, int generation,
                             long estimatedPayloadBytes, int maxQueued) {
        long token = nextDispatchToken++;
        PlayerChunkQueue.ChunkTask task = new PlayerChunkQueue.ChunkTask(
                token, label, cx, cz, generation, nextEnqueueSeq++, estimatedPayloadBytes);
        PlayerChunkQueue.ChunkTask[] replaced = new PlayerChunkQueue.ChunkTask[1];
        if (!p.queue.enqueue(task, maxQueued, p.currentGeneration, replaced)) {
            return -1L;
        }
        tracker.registerQueued(p, token, task.key, estimatedPayloadBytes);
        if (replaced[0] != null) {
            tracker.markDroppedQueue(replaced[0].dispatchToken);
        }
        return token;
    }

    public long onForgetChunk(PlayerState p, int cx, int cz) {
        long key = PlayerChunkQueue.ChunkTask.pack(cx, cz);
        PlayerChunkQueue.ChunkTask cancelled = p.queue.cancelByKey(key);
        if (cancelled != null) {
            tracker.markCancelledForget(cancelled.dispatchToken);
            return cancelled.dispatchToken;
        }
        return -1L;
    }

    public void onDimensionSwitch(PlayerState p) {
        for (PlayerChunkQueue.ChunkTask dropped : p.queue.drainAllForClear()) {
            tracker.markDroppedQueue(dropped.dispatchToken);
        }
        p.currentGeneration++;
        p.byteDeficit = 0;
        p.chunkDeficit = 0;
    }

    public void onPlayerDisconnect(PlayerState p) {
        List<PlayerChunkQueue.ChunkTask> dropped = p.queue.drainAllForClear();
        for (PlayerChunkQueue.ChunkTask c : dropped) {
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

    /** High-throughput production tick entrypoint (skips diagnostic CoreTickSnapshot allocation). */
    public List<Long> drainTickNoSnapshot(List<PlayerState> allPlayers, double cpuScaleRaw) {
        List<Long> committed = new ArrayList<>();
        drainTickCore(allPlayers, cpuScaleRaw, List.of(), false, committed);
        return committed;
    }

    public CoreTickSnapshot.TickSnapshot drainTick(List<PlayerState> allPlayers, double cpuScaleRaw,
                                                   List<String> tickInputEvents) {
        return drainTickCore(allPlayers, cpuScaleRaw, tickInputEvents, true, new ArrayList<>());
    }

    private CoreTickSnapshot.TickSnapshot drainTickCore(List<PlayerState> allPlayers, double cpuScaleRaw,
                                                        List<String> tickInputEvents, boolean captureSnapshot,
                                                        List<Long> committedTokens) {
        tickNumber++;
        tracker.drainAsyncEvents(Integer.MAX_VALUE);

        double cpuScale = Math.max(0.50, Math.min(1.00, cpuScaleRaw));
        long bg = Math.max(MIN_GLOBAL_BYTES_HARD_FLOOR, (long) Math.floor(cfg.globalMaxBytesPerTick() * cpuScale));
        int gc = Math.max(1, (int) Math.floor(cfg.globalMaxChunksPerTick() * cpuScale));
        long bpEff = Math.min(cfg.maxChunkBytesPerTick(), bg);
        long playerDeficitCap = 2L * bpEff;
        int playerChunkCap = cfg.maxChunkBudgetPerTick();

        long debtBefore = globalByteDebt;
        long debtRepaid = Math.min(globalByteDebt, bg);
        globalByteDebt -= debtRepaid;
        TickBudgetLedger ledger = new TickBudgetLedger(bg, gc, debtRepaid);

        Map<PlayerSessionKey, List<Long>> perPlayerCommitted = captureSnapshot ? new HashMap<>() : null;

        Map<PlayerSessionKey, PlayerState> presentByKey = new HashMap<>(allPlayers.size() * 2);
        for (PlayerState p : allPlayers) {
            presentByKey.put(p.sessionKey, p);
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

        Map<PlayerSessionKey, PlayerState> admittedByKey = new LinkedHashMap<>();
        List<PlayerSessionKey> rotatedAdmitted = new ArrayList<>();
        int eligibleCount = 0;
        for (PlayerSessionKey key : admissionRrOrder) {
            PlayerState p = presentByKey.get(key);
            if (p.isolated || p.isPaused()) continue;
            if (p.queue.isEmpty()) {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                continue;
            }
            eligibleCount++;
            if (admittedByKey.size() < cfg.maxActivePlayersPerTick()) {
                p.queue.ensureOrdered(p.chunkX, p.chunkZ, cfg.p0RadiusChunks(), cfg.p1RadiusChunks(), cfg.sortByDistance());
                admittedByKey.put(key, p);
                rotatedAdmitted.add(key);
            }
        }
        if (eligibleCount > cfg.maxActivePlayersPerTick()) {
            admissionOverloadTicks++;
            for (PlayerSessionKey k : rotatedAdmitted) rotateToBack(admissionRrOrder, k);
        }

        int n = admittedByKey.size();
        if (n > 0) {
            int totalWeight = 0;
            for (PlayerState p : admittedByKey.values()) {
                totalWeight += (p.isThrottled() ? 1 : 2);
            }
            int baseQC = (n <= gc)
                    ? Math.min(cfg.maxChunkBudgetPerTick(), Math.max(cfg.minChunkBudgetPerTick(), gc / n))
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
            }

            boolean tier2Committed = false;
            if (debtRepaid == 0 && globalByteDebt == 0
                    && ledger.bytesLeft() == bg && ledger.chunksLeft() >= 1) {
                PlayerSessionKey rotatedKey = null;
                for (int prio = 0; prio <= 2 && !tier2Committed; prio++) {
                    for (PlayerSessionKey key : oversizedRrOrder) {
                        PlayerState p = admittedByKey.get(key);
                        if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) continue;
                        PlayerChunkQueue.ChunkTask head = p.queue.peekBest();
                        if (head == null || PlayerChunkQueue.priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                                cfg.p0RadiusChunks(), cfg.p1RadiusChunks()) != prio) continue;
                        if (head.estimatedPayloadBytes <= bg) continue;
                        if (attemptDispatch(p, head, ledger, TickBudgetLedger.Stage.TIER2, DispatchKind.TIER2,
                                Long.MAX_VALUE, 1, committedTokens, perPlayerCommitted) == AttemptResult.COMMITTED) {
                            rotatedKey = key;
                            tier2Committed = true;
                            break;
                        }
                    }
                }
                if (rotatedKey != null) rotateToBack(oversizedRrOrder, rotatedKey);
            }

            if (!tier2Committed && ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
                long phaseBAvailB = ledger.bytesLeft();
                int phaseBAvailC = ledger.chunksLeft();

                boolean hasHeadP1OrP2 = hasHeadInPriority(admittedByKey, 1) || hasHeadInPriority(admittedByKey, 2);
                int p0C = hasHeadP1OrP2 ? (phaseBAvailC * cfg.p0MaxSharePercent() / 100) : phaseBAvailC;
                long p0B = hasHeadP1OrP2 ? (phaseBAvailB * cfg.p0MaxSharePercent() / 100) : phaseBAvailB;
                runPriorityPass(0, TickBudgetLedger.Stage.P0, p0C, p0B, admittedByKey, bg, bpEff, ledger,
                        committedTokens, perPlayerCommitted);

                boolean hasHeadP2 = hasHeadInPriority(admittedByKey, 2);
                int p2FloorC = hasHeadP2 ? (phaseBAvailC * (100 - cfg.p0p1MaxSharePercent()) / 100) : 0;
                long p2FloorB = hasHeadP2 ? (phaseBAvailB * (100 - cfg.p0p1MaxSharePercent()) / 100) : 0;
                runPriorityPass(1, TickBudgetLedger.Stage.P1,
                        Math.max(0, ledger.chunksLeft() - p2FloorC),
                        Math.max(0, ledger.bytesLeft() - p2FloorB),
                        admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted);

                runPriorityPass(2, TickBudgetLedger.Stage.P2,
                        ledger.chunksLeft(), ledger.bytesLeft(),
                        admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted);

                runWorkConservingPass(admittedByKey, bg, bpEff, ledger, committedTokens, perPlayerCommitted);
            }
        }

        for (PlayerState p : allPlayers) {
            if (p.queue.isEmpty()) {
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
            }
        }
        tracker.publishMetricsSnapshot();

        if (!captureSnapshot) {
            return null;
        }

        Map<PlayerSessionKey, CoreTickSnapshot.PlayerSnapshot> snaps = new LinkedHashMap<>();
        for (PlayerState p : allPlayers) {
            Map<Long, String> inFlStates = new LinkedHashMap<>();
            for (Map.Entry<Long, AsyncDispatchTracker.TaskState> en : tracker.inFlightStatesFor(p.sessionKey).entrySet()) {
                inFlStates.put(en.getKey(), en.getValue().name());
            }
            snaps.put(p.sessionKey, new CoreTickSnapshot.PlayerSnapshot(
                    p.sessionKey, p.displayName, p.netState.name(), p.lastQuantumBytes, p.lastQuantumChunks,
                    p.byteDeficit, p.byteDebt, p.chunkDeficit,
                    p.queue.snapshotTokenOrderBestFirst(),
                    List.copyOf(perPlayerCommitted.getOrDefault(p.sessionKey, List.of())),
                    inFlStates, p.inFlightChunkBytes, p.totalSentBytes, p.totalSentChunks));
        }

        return new CoreTickSnapshot.TickSnapshot(
                tickNumber, bg, gc, bpEff, debtBefore, debtRepaid, globalByteDebt,
                ledger.bytesConsumed(), ledger.chunksConsumed(), ledger.bytesLeft(), ledger.chunksLeft(),
                ledger.isTier2Committed(), ledger.isOversizedCommitted(),
                List.copyOf(tickInputEvents), List.copyOf(committedTokens), snaps);
    }

    private void runPriorityPass(int prio, TickBudgetLedger.Stage stage, int passChunkCap, long passByteCap,
                                 Map<PlayerSessionKey, PlayerState> admittedByKey, long bg, long bpEff,
                                 TickBudgetLedger ledger, List<Long> committedTokens,
                                 Map<PlayerSessionKey, List<Long>> perPlayerCommitted) {
        if (passChunkCap <= 0 || passByteCap <= 0 || ledger.chunksLeft() <= 0 || ledger.bytesLeft() <= 0) return;
        int passChunksSpent = 0;
        long passBytesSpent = 0;

        if (!ledger.isOversizedCommitted()) {
            long remPassB = Math.min(passByteCap - passBytesSpent, ledger.bytesLeft());
            int remPassC = Math.min(passChunkCap - passChunksSpent, ledger.chunksLeft());
            if (remPassC >= 1 && remPassB > bpEff) {
                PlayerSessionKey rotated = null;
                for (PlayerSessionKey key : oversizedRrOrder) {
                    PlayerState p = admittedByKey.get(key);
                    if (p == null || p.isolated || p.isPaused() || p.byteDebt > 0) continue;
                    PlayerChunkQueue.ChunkTask head = p.queue.peekBest();
                    if (head == null) continue;
                    if (PlayerChunkQueue.priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                            cfg.p0RadiusChunks(), cfg.p1RadiusChunks()) != prio) continue;
                    long s = head.estimatedPayloadBytes;
                    if (s > bpEff && s <= bg && s <= remPassB) {
                        if (attemptDispatch(p, head, ledger, stage, DispatchKind.TIER1,
                                passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                                committedTokens, perPlayerCommitted) == AttemptResult.COMMITTED) {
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

        List<PlayerSessionKey> passRing = new ArrayList<>(admittedByKey.size());
        for (PlayerSessionKey key : normalRrOrder) {
            if (admittedByKey.containsKey(key)) passRing.add(key);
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
                PlayerChunkQueue.ChunkTask head = p.queue.peekBest();
                if (head == null) continue;
                if (PlayerChunkQueue.priorityOf(head.cx, head.cz, p.chunkX, p.chunkZ,
                        cfg.p0RadiusChunks(), cfg.p1RadiusChunks()) != prio) continue;
                long s = head.estimatedPayloadBytes;
                if (s <= bpEff && p.byteDeficit >= s && s <= remPassB) {
                    AttemptResult res = attemptDispatch(p, head, ledger, stage, DispatchKind.NORMAL,
                            passByteCap - passBytesSpent, passChunkCap - passChunksSpent,
                            committedTokens, perPlayerCommitted);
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
                                       Map<PlayerSessionKey, List<Long>> perPlayerCommitted) {
        if (ledger.bytesLeft() <= 0 || ledger.chunksLeft() <= 0) return;
        runPriorityPass(0, TickBudgetLedger.Stage.WORK_CONSERVING,
                ledger.chunksLeft(), ledger.bytesLeft(), admittedByKey, bg, bpEff, ledger,
                committedTokens, perPlayerCommitted);
        if (ledger.bytesLeft() > 0 && ledger.chunksLeft() > 0) {
            runPriorityPass(1, TickBudgetLedger.Stage.WORK_CONSERVING,
                    ledger.chunksLeft(), ledger.bytesLeft(), admittedByKey, bg, bpEff, ledger,
                    committedTokens, perPlayerCommitted);
        }
    }

    private AttemptResult attemptDispatch(PlayerState p, PlayerChunkQueue.ChunkTask task, TickBudgetLedger ledger,
                                          TickBudgetLedger.Stage stage, DispatchKind kind,
                                          long passBytesRem, int passChunksRem,
                                          List<Long> committedTokens,
                                          Map<PlayerSessionKey, List<Long>> perPlayerCommitted) {
        FailureKind prepFail = prepareDispatch(p, task);
        if (prepFail != null) {
            handlePreReserveFailure(p, task, prepFail);
            return (prepFail == FailureKind.STALE_GENERATION || prepFail == FailureKind.CANCELLED_TOKEN)
                    ? AttemptResult.SKIPPED_ENTRY : AttemptResult.FAILED;
        }
        if (!validateBeforeReserve(p, task, ledger, kind, passBytesRem, passChunksRem)) {
            return AttemptResult.FAILED;
        }
        DispatchReservation res;
        try {
            long s = task.estimatedPayloadBytes;
            long fromDef = Math.min(p.byteDeficit, s);
            long shortfall = s - fromDef;
            TickBudgetLedger.BudgetReservation bRes = (kind == DispatchKind.TIER2)
                    ? ledger.reserveTier2(s)
                    : ledger.reserveNormalOrTier1(s, 1, stage, kind == DispatchKind.TIER1);
            try {
                tracker.markReserved(task.dispatchToken, p.sessionKey);
            } catch (RuntimeException ex) {
                ledger.releaseReservation(bRes);
                throw ex;
            }
            res = new DispatchReservation(p.sessionKey, task.dispatchToken, s, stage, kind, fromDef, shortfall, bRes);
        } catch (RuntimeException ex) {
            return AttemptResult.FAILED;
        }

        DispatchOutcome outcome;
        try {
            outcome = transport.dispatch(p, task);
        } catch (RuntimeException ex) {
            outcome = DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }

        if (outcome != DispatchOutcome.ACCEPTED) {
            ledger.releaseReservation(res.budgetReservation());
            if (tracker.stateOf(res.dispatchToken()) == AsyncDispatchTracker.TaskState.RESERVED) {
                tracker.releaseReservationToQueued(res.dispatchToken());
            }
            FailureKind fail = switch (outcome) {
                case CHANNEL_UNWRITABLE -> FailureKind.CHANNEL_UNWRITABLE;
                case CHANNEL_CLOSED -> FailureKind.CHANNEL_CLOSED;
                case SYNC_WRITE_EXCEPTION -> FailureKind.SYNC_WRITE_EXCEPTION;
                default -> throw new AssertionError();
            };
            handlePreReserveFailure(p, task, fail);
            return AttemptResult.FAILED;
        }

        try {
            p.queue.pollExactTail(res.dispatchToken());
            p.byteDeficit -= res.fromDeficit();
            p.byteDebt += res.shortfallDebt();
            p.chunkDeficit = Math.max(0, p.chunkDeficit - 1);
            long overrun = ledger.finalizeReservation(res.budgetReservation());
            if (overrun > 0) globalByteDebt += overrun;
            tracker.finalizeReservedToInFlight(p, res.dispatchToken());
            p.totalSentBytes += res.estimatedPayloadBytes();
            p.totalSentChunks += 1;
            committedTokens.add(res.dispatchToken());
            if (perPlayerCommitted != null) {
                perPlayerCommitted.computeIfAbsent(p.sessionKey, k -> new ArrayList<>()).add(res.dispatchToken());
            }
        } catch (Throwable unrecoverable) {
            PlayerChunkQueue.ChunkTask tail = p.queue.peekBest();
            if (tail != null && tail.dispatchToken == res.dispatchToken()) {
                p.queue.pollExactTail(res.dispatchToken());
            }
            if (!res.budgetReservation().isSettled()) {
                long overrun = ledger.finalizeReservation(res.budgetReservation());
                if (overrun > 0) globalByteDebt += overrun;
            }
            tracker.settleReservedOnPostAcceptFault(res.dispatchToken());
            for (PlayerChunkQueue.ChunkTask c : p.queue.drainAllForClear()) {
                tracker.markDroppedQueue(c.dispatchToken);
            }
            p.byteDeficit = 0;
            p.chunkDeficit = 0;
            p.byteDebt = 0;
            tracker.settleSessionOnDisconnect(p);
            p.isolated = true;
            transport.onFailureIsolation(p, "POST_ACCEPT_COMMIT_FAULT: " + unrecoverable.getMessage());
        }
        return AttemptResult.COMMITTED;
    }

    private FailureKind prepareDispatch(PlayerState p, PlayerChunkQueue.ChunkTask task) {
        if (p.isolated || !transport.isConnectionOpen(p)) return FailureKind.CHANNEL_CLOSED;
        if (task.generation != p.currentGeneration) return FailureKind.STALE_GENERATION;
        if (tracker.stateOf(task.dispatchToken) != AsyncDispatchTracker.TaskState.QUEUED) return FailureKind.CANCELLED_TOKEN;
        if (p.isPaused() || !transport.isChannelWritable(p)) return FailureKind.CHANNEL_UNWRITABLE;
        return null;
    }

    private boolean validateBeforeReserve(PlayerState p, PlayerChunkQueue.ChunkTask task, TickBudgetLedger ledger,
                                          DispatchKind kind, long passBytesRem, int passChunksRem) {
        long s = task.estimatedPayloadBytes;
        PlayerChunkQueue.ChunkTask tail = p.queue.peekBest();
        if (tail == null || tail.dispatchToken != task.dispatchToken) return false;
        if (p.byteDebt != 0) return false;
        if (!tracker.canReserve(task.dispatchToken, p.sessionKey)) return false;
        if (kind == DispatchKind.TIER2) return ledger.canConsumeTier2(s);
        if (s > passBytesRem || passChunksRem < 1) return false;
        return kind == DispatchKind.TIER1 ? ledger.canReserveTier1(s) : ledger.canDispatch(s, 1);
    }

    private void handlePreReserveFailure(PlayerState p, PlayerChunkQueue.ChunkTask task, FailureKind kind) {
        switch (kind) {
            case CHANNEL_UNWRITABLE -> p.netState = NetState.NET_PAUSED;
            case CHANNEL_CLOSED -> onPlayerDisconnect(p);
            case SYNC_WRITE_EXCEPTION -> {
                List<PlayerChunkQueue.ChunkTask> dropped = p.queue.drainAllForClear();
                for (PlayerChunkQueue.ChunkTask c : dropped) tracker.markDroppedQueue(c.dispatchToken);
                p.failedDrops += dropped.size();
                p.byteDeficit = 0;
                p.chunkDeficit = 0;
                p.byteDebt = 0;
                tracker.settleSessionOnDisconnect(p);
                p.isolated = true;
                transport.onFailureIsolation(p, "SYNC_WRITE_EXCEPTION");
            }
            case STALE_GENERATION -> {
                p.queue.pollExactTail(task.dispatchToken);
                tracker.markSkippedStale(task.dispatchToken);
            }
            case CANCELLED_TOKEN -> p.queue.pollExactTail(task.dispatchToken);
        }
    }

    private boolean hasHeadInPriority(Map<PlayerSessionKey, PlayerState> admittedByKey, int prio) {
        for (PlayerState p : admittedByKey.values()) {
            if (p.isolated || p.isPaused()) continue;
            PlayerChunkQueue.ChunkTask h = p.queue.peekBest();
            if (h != null && PlayerChunkQueue.priorityOf(h.cx, h.cz, p.chunkX, p.chunkZ,
                    cfg.p0RadiusChunks(), cfg.p1RadiusChunks()) == prio) return true;
        }
        return false;
    }

    private static void rotateToBack(LinkedHashSet<PlayerSessionKey> order, PlayerSessionKey key) {
        if (order.remove(key)) order.add(key);
    }
}
