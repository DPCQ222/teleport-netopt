package com.teleportnetopt.forge.network;

import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.bridge.VanillaStateBridge;
import com.teleportnetopt.forge.chunk.ForgeChunkPacketFactory;
import com.teleportnetopt.forge.chunk.ForgeChunkSource;
import com.teleportnetopt.forge.chunk.ForgeChunkTask;
import com.teleportnetopt.forge.chunk.ForgeChunkTaskFactory;
import com.teleportnetopt.forge.diagnostics.ForgeAdapterDiagnostics;
import com.teleportnetopt.forge.lifecycle.ForgeChunkLifecycleState;
import com.teleportnetopt.forge.lifecycle.ForgeChunkTaskRegistry;
import com.teleportnetopt.forge.player.ForgePlayerSession;
import com.teleportnetopt.forge.player.ForgePlayerSessionRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Default implementation of ForgeDispatchCoordinator (Stage F verifiable prototype).
 * Strictly enforces Server-Thread ownership, lazy packet construction, zero duplicate sends,
 * zero chunk holes on pre-capture queue-full, and explicit BLOCKED guardrails for unsafe fallbacks.
 */
public final class DefaultForgeDispatchCoordinator implements ForgeDispatchCoordinator {

    private final ForgeThreadExecutor executor;
    private final ForgeChunkSource chunkSource;
    private final ForgeChunkTaskFactory taskFactory;
    private final ForgeChunkPacketFactory packetFactory;
    private final VanillaStateBridge vanillaState;
    private final ChunkDeliveryPort deliveryPort;
    private final ForgeFallbackController fallbackController;
    private final ForgePlayerSessionRegistry sessionRegistry;
    private final ForgeChunkTaskRegistry taskRegistry;
    private final AsyncDispatchTracker tracker;
    private final FairChunkScheduler scheduler;
    private final int maxQueuedPerPlayer;

    private long tickCounter;
    private boolean stopped;
    private Runnable injectedSchedulerFault;

    private long totalEnqueued;
    private long totalCommitted;
    private long totalBypassedVanilla;
    private long totalForgetsCancelled;
    private long totalForgetsPassedThrough;
    private long totalDisconnectsTriggered;

    public DefaultForgeDispatchCoordinator(
            FairChunkScheduler.Config schedulerConfig,
            int maxQueuedPerPlayer,
            ForgeThreadExecutor executor,
            ForgeChunkSource chunkSource,
            ForgeChunkTaskFactory taskFactory,
            ForgeChunkPacketFactory packetFactory,
            VanillaStateBridge vanillaState,
            ChunkDeliveryPort deliveryPort,
            ForgeFallbackController fallbackController) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.chunkSource = Objects.requireNonNull(chunkSource, "chunkSource");
        this.taskFactory = Objects.requireNonNull(taskFactory, "taskFactory");
        this.packetFactory = Objects.requireNonNull(packetFactory, "packetFactory");
        this.vanillaState = Objects.requireNonNull(vanillaState, "vanillaState");
        this.deliveryPort = Objects.requireNonNull(deliveryPort, "deliveryPort");
        this.fallbackController = Objects.requireNonNull(fallbackController, "fallbackController");
        if (maxQueuedPerPlayer <= 0) throw new IllegalArgumentException("maxQueuedPerPlayer must be > 0");
        this.maxQueuedPerPlayer = maxQueuedPerPlayer;

        this.executor.assertServerThread("Coordinator.<init>");
        this.sessionRegistry = new ForgePlayerSessionRegistry(executor);
        this.taskRegistry = new ForgeChunkTaskRegistry(executor);
        this.tracker = new AsyncDispatchTracker();
        this.scheduler = new FairChunkScheduler(
                Objects.requireNonNull(schedulerConfig, "schedulerConfig"),
                this,
                this.tracker);
    }

    /** Test-only hook to inject a deterministic scheduler exception during onServerTick (FORGE-FALLBACK-02). */
    public void injectNextTickSchedulerFault(Runnable fault) {
        executor.assertServerThread("Coordinator.injectNextTickSchedulerFault");
        this.injectedSchedulerFault = fault;
    }

    @Override
    public ForgeFallbackController fallbackController() { return fallbackController; }

    @Override
    public ForgeChunkTaskRegistry taskRegistry() { return taskRegistry; }

    @Override
    public ForgePlayerSessionRegistry sessionRegistry() { return sessionRegistry; }

    @Override
    public AsyncDispatchTracker coreTracker() { return tracker; }

    @Override
    public ForgeFallbackController.FallbackDecision evaluateFallback(
            ForgeFallbackController.FallbackTrigger trigger, PlayerSessionKey sessionKey, String detail) {
        executor.assertServerThread("Coordinator.evaluateFallback");
        return fallbackController.handleFailure(trigger, sessionKey, detail);
    }

    @Override
    public void onPlayerJoin(ForgePlayerSession session) {
        executor.assertServerThread("Coordinator.onPlayerJoin");
        if (stopped) return;
        sessionRegistry.register(session);
    }

    @Override
    public void onPlayerPositionUpdated(PlayerSessionKey sessionKey, int chunkX, int chunkZ) {
        executor.assertServerThread("Coordinator.onPlayerPositionUpdated");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(sessionKey);
        if (b == null) return;
        b.session.updateChunkPos(chunkX, chunkZ);
        b.coreState.chunkX = chunkX;
        b.coreState.chunkZ = chunkZ;
    }

    @Override
    public BridgeActionResult onChunkWatchRequested(PlayerSessionKey sessionKey, int cx, int cz, int generation) {
        executor.assertServerThread("Coordinator.onChunkWatchRequested");
        if (stopped) {
            return new BridgeActionResult(ActionKind.REJECTED_CLOSED, -1L, "Server stopping/stopped");
        }
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(sessionKey);
        if (b == null || !b.session.isConnectionOpen() || !deliveryPort.isConnectionOpen(sessionKey)) {
            return new BridgeActionResult(ActionKind.REJECTED_CLOSED, -1L, "Session or connection closed");
        }
        if (b.session.isChangingDimension() || generation != b.session.currentGeneration()) {
            return new BridgeActionResult(ActionKind.IGNORED_STALE, -1L,
                    "Generation mismatch or changing dimension: req=" + generation + " cur=" + b.session.currentGeneration());
        }
        if (!vanillaState.isChunkInVanillaViewRange(b.session, cx, cz)) {
            return new BridgeActionResult(ActionKind.IGNORED_STALE, -1L, "Outside vanilla view range");
        }

        // Check fallback mode or Netty delivery unavailability BEFORE capturing into Core queue
        if (fallbackController.mode() != ForgeFallbackController.OperatingMode.ACTIVE || !deliveryPort.isAvailable()) {
            if (!deliveryPort.isAvailable()) {
                fallbackController.handleFailure(
                        ForgeFallbackController.FallbackTrigger.NETTY_ADAPTER_UNAVAILABLE,
                        sessionKey, "DeliveryPort unavailable on watch");
            }
            // Cancel any stale queued task at this coordinate before bypassing to prevent out-of-order double send (BLOCKED-FB-03 guard)
            cancelQueuedAtCoordIfPresent(b, cx, cz, "PRE_BYPASS_DEDUP");
            if (vanillaState.passThroughVanillaChunk(b.session, cx, cz, "FALLBACK_MODE_" + fallbackController.mode())) {
                totalBypassedVanilla++;
                return new BridgeActionResult(ActionKind.BYPASSED_VANILLA, -1L, "Bypassed safely to vanilla");
            }
            return new BridgeActionResult(ActionKind.REJECTED_CLOSED, -1L, "Vanilla bypass failed");
        }

        ForgeChunkSource.ChunkAvailability avail = chunkSource.checkAvailability(b.session.dimensionId(), cx, cz);
        if (!avail.isReady()) {
            return new BridgeActionResult(ActionKind.IGNORED_STALE, -1L, "Chunk unavailable: " + avail.status());
        }

        ForgeChunkTask task = taskFactory.createTask(b.session, cx, cz, avail.estimatedPayloadBytes(), tickCounter);
        b.coreState.currentGeneration = b.session.currentGeneration();
        long token = scheduler.enqueueChunk(
                b.coreState,
                b.session.dimensionId() + ":" + cx + "," + cz,
                cx, cz, generation,
                avail.estimatedPayloadBytes(),
                maxQueuedPerPlayer);

        if (token <= 0L) {
            // Queue full (pre-capture): NEVER silently drop an in-range chunk! Bypass safely to vanilla.
            fallbackController.handleFailure(
                    ForgeFallbackController.FallbackTrigger.QUEUE_FULL_PRE_CAPTURE,
                    sessionKey, "maxQueuedPerPlayer=" + maxQueuedPerPlayer);
            if (vanillaState.passThroughVanillaChunk(b.session, cx, cz, "QUEUE_FULL_PRE_CAPTURE")) {
                totalBypassedVanilla++;
                return new BridgeActionResult(ActionKind.BYPASSED_VANILLA, -1L, "Queue full; safely bypassed to vanilla");
            }
            return new BridgeActionResult(ActionKind.REJECTED_CLOSED, -1L, "Queue full and vanilla bypass failed");
        }

        task.bindDispatchToken(token);
        ForgeChunkTask replaced = taskRegistry.registerEnqueued(task);
        if (replaced != null) {
            vanillaState.recordAdapterCancelled(sessionKey, cx, cz, replaced.dispatchToken(), "REPLACED");
        }
        vanillaState.recordAdapterQueued(sessionKey, cx, cz, token);
        totalEnqueued++;
        return new BridgeActionResult(ActionKind.ENQUEUED, token, "Enqueued");
    }

    @Override
    public BridgeActionResult onChunkForgetRequested(PlayerSessionKey sessionKey, int cx, int cz) {
        executor.assertServerThread("Coordinator.onChunkForgetRequested");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(sessionKey);
        if (b == null) {
            return new BridgeActionResult(ActionKind.FORGET_NOOP, -1L, "Unknown session");
        }
        long cancelledToken = scheduler.onForgetChunk(b.coreState, cx, cz);
        if (cancelledToken > 0L) {
            taskRegistry.retireTerminal(cancelledToken, ForgeChunkLifecycleState.CANCELLED_FORGET);
            vanillaState.recordAdapterCancelled(sessionKey, cx, cz, cancelledToken, "FORGET");
            totalForgetsCancelled++;
            // If an earlier copy of this coordinate was ALREADY sent to the client in this generation,
            // we MUST still pass through Forget so the client unloads it; otherwise cancelling the queued chunk suffices!
            if (vanillaState.hasSentChunkInCurrentGeneration(sessionKey, cx, cz)) {
                vanillaState.passThroughVanillaForget(b.session, cx, cz);
                totalForgetsPassedThrough++;
                return new BridgeActionResult(ActionKind.FORGET_PASSED_THROUGH, cancelledToken,
                        "Cancelled queued newer task AND passed through Forget for previously sent chunk");
            }
            return new BridgeActionResult(ActionKind.CANCELLED_QUEUED, cancelledToken,
                    "Cancelled queued chunk before network send");
        }
        // Chunk was already IN_FLIGHT, previously sent, or never queued -> pass through Forget in strict FIFO after send
        vanillaState.passThroughVanillaForget(b.session, cx, cz);
        totalForgetsPassedThrough++;
        return new BridgeActionResult(ActionKind.FORGET_PASSED_THROUGH, -1L, "Passed Forget through to vanilla");
    }

    @Override
    public void onDimensionSwitchOrRespawn(PlayerSessionKey sessionKey, String newDimensionId, int newChunkX, int newChunkZ) {
        executor.assertServerThread("Coordinator.onDimensionSwitchOrRespawn");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(sessionKey);
        if (b == null) return;

        // 1. Retire all queued tasks for old generation in Registry & VanillaStateBridge
        List<ForgeChunkTask> expired = taskRegistry.retireQueuedForSession(
                sessionKey, ForgeChunkLifecycleState.EXPIRED_GENERATION);
        for (ForgeChunkTask t : expired) {
            vanillaState.recordAdapterCancelled(sessionKey, t.cx(), t.cz(), t.dispatchToken(), "DIMENSION_SWITCH_OR_RESPAWN");
        }
        // 2. Clear Core queue & increment generation (must happen synchronously at ClientboundRespawnPacket point!)
        scheduler.onDimensionSwitch(b.coreState);
        b.session.incrementGeneration("DIMENSION_SWITCH_OR_RESPAWN");
        b.session.updateDimension(newDimensionId, newChunkX, newChunkZ);
        b.coreState.currentGeneration = b.session.currentGeneration();
        b.coreState.chunkX = newChunkX;
        b.coreState.chunkZ = newChunkZ;
        vanillaState.onDimensionSwitchOrRespawn(sessionKey);
    }

    @Override
    public void onPlayerDisconnect(PlayerSessionKey sessionKey, String reason) {
        executor.assertServerThread("Coordinator.onPlayerDisconnect");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.remove(sessionKey);
        if (b == null) return;
        b.session.markClosed();

        List<ForgeChunkTask> retired = taskRegistry.retireAllForSession(
                sessionKey, ForgeChunkLifecycleState.ABORTED_DISCONNECT);
        for (ForgeChunkTask t : retired) {
            vanillaState.recordAdapterCancelled(sessionKey, t.cx(), t.cz(), t.dispatchToken(), "DISCONNECT:" + reason);
        }
        scheduler.onPlayerDisconnect(b.coreState);
        vanillaState.clearSessionState(sessionKey);
        fallbackController.clearSessionCounters(sessionKey);
    }

    @Override
    public void onServerTick(double cpuScale) {
        executor.assertServerThread("Coordinator.onServerTick");
        if (stopped) return;
        tickCounter++;

        // Always settle async completions from MPSC inbox even if adapter is degraded/disabled
        tracker.drainAsyncEvents(Integer.MAX_VALUE);
        reconcileTerminatedTasksFromTracker();

        if (fallbackController.mode() == ForgeFallbackController.OperatingMode.DISABLED_PASSTHROUGH) {
            return;
        }

        // Sync backpressure & prune unloaded/stale queue heads cleanly before Core schedules
        List<ForgePlayerSessionRegistry.SessionBinding> bindings = sessionRegistry.snapshotBindings();
        for (ForgePlayerSessionRegistry.SessionBinding b : bindings) {
            if (!b.session.isConnectionOpen() || !deliveryPort.isConnectionOpen(b.session.sessionKey())) {
                fallbackController.handleFailure(
                        ForgeFallbackController.FallbackTrigger.CHANNEL_CLOSED,
                        b.session.sessionKey(), "Detected closed channel on tick");
                onPlayerDisconnect(b.session.sessionKey(), "CHANNEL_CLOSED_ON_TICK");
                continue;
            }
            if (!deliveryPort.isAvailable()) {
                fallbackController.handleFailure(
                        ForgeFallbackController.FallbackTrigger.NETTY_ADAPTER_UNAVAILABLE,
                        b.session.sessionKey(), "DeliveryPort unavailable on tick");
                drainQueuedToVanillaForSession(b, "DELIVERY_PORT_UNAVAILABLE");
                continue;
            }
            if (!deliveryPort.isChannelWritable(b.session.sessionKey())) {
                b.coreState.netState = FairChunkScheduler.NetState.NET_PAUSED;
            } else if (b.coreState.netState == FairChunkScheduler.NetState.NET_PAUSED) {
                b.coreState.netState = FairChunkScheduler.NetState.NET_HEALTHY;
            }
            pruneUnloadedOrStaleHeads(b);
        }

        List<FairChunkScheduler.PlayerState> roster = sessionRegistry.snapshotCoreRoster();
        try {
            if (injectedSchedulerFault != null) {
                Runnable f = injectedSchedulerFault;
                injectedSchedulerFault = null;
                f.run();
            }
            List<Long> committedTokens = scheduler.drainTickNoSnapshot(roster, cpuScale);
            for (long tok : committedTokens) {
                ForgeChunkTask t = taskRegistry.getActive(tok);
                if (t != null && t.state() != ForgeChunkLifecycleState.SUBMITTED_IN_FLIGHT) {
                    taskRegistry.markSubmittedInFlight(tok);
                    vanillaState.recordAdapterCommitted(t.sessionKey(), t.cx(), t.cz(), tok);
                    totalCommitted++;
                }
            }
        } catch (RuntimeException ex) {
            // Stage D Scenario #2: Scheduler exception -> disable adapter & bypass ONLY unsubmitted QUEUED tasks!
            fallbackController.handleFailure(
                    ForgeFallbackController.FallbackTrigger.CORE_SCHEDULER_EXCEPTION,
                    null, ex.getClass().getSimpleName() + ": " + ex.getMessage());
            for (ForgePlayerSessionRegistry.SessionBinding b : sessionRegistry.snapshotBindings()) {
                drainQueuedToVanillaForSession(b, "CORE_SCHEDULER_EXCEPTION");
            }
        }

        // Reconcile any immediate/sync completions or internal Core drops after drainTick
        tracker.drainAsyncEvents(Integer.MAX_VALUE);
        reconcileTerminatedTasksFromTracker();
    }

    @Override
    public int onServerStopping() {
        executor.assertServerThread("Coordinator.onServerStopping");
        if (stopped) return 0;
        stopped = true;
        List<FairChunkScheduler.PlayerState> roster = sessionRegistry.snapshotCoreRoster();
        int settledOnStop = scheduler.onServerStop(roster);
        taskRegistry.retireAllOnShutdown();
        for (ForgePlayerSessionRegistry.SessionBinding b : sessionRegistry.snapshotBindings()) {
            b.session.markClosed();
            vanillaState.clearSessionState(b.session.sessionKey());
            fallbackController.clearSessionCounters(b.session.sessionKey());
        }
        sessionRegistry.clearAll();
        return settledOnStop;
    }

    // ==================== FairChunkScheduler.DispatchTransport ====================

    @Override
    public boolean isConnectionOpen(FairChunkScheduler.PlayerState player) {
        executor.assertServerThread("Coordinator.isConnectionOpen");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(player.sessionKey);
        return b != null && b.session.isConnectionOpen() && deliveryPort.isConnectionOpen(player.sessionKey);
    }

    @Override
    public boolean isChannelWritable(FairChunkScheduler.PlayerState player) {
        executor.assertServerThread("Coordinator.isChannelWritable");
        return deliveryPort.isAvailable() && deliveryPort.isChannelWritable(player.sessionKey);
    }

    @Override
    public FairChunkScheduler.DispatchOutcome dispatch(
            FairChunkScheduler.PlayerState player, PlayerChunkQueue.ChunkTask coreTask) {
        executor.assertServerThread("Coordinator.dispatch");
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(player.sessionKey);
        if (b == null || !b.session.isConnectionOpen() || !deliveryPort.isConnectionOpen(player.sessionKey)) {
            return FairChunkScheduler.DispatchOutcome.CHANNEL_CLOSED;
        }
        if (!deliveryPort.isAvailable()) {
            fallbackController.handleFailure(
                    ForgeFallbackController.FallbackTrigger.NETTY_ADAPTER_UNAVAILABLE,
                    player.sessionKey, "DeliveryPort unavailable during dispatch");
            return FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
        }
        if (!deliveryPort.isChannelWritable(player.sessionKey)) {
            return FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
        }

        ForgeChunkTask task = taskRegistry.getActive(coreTask.dispatchToken);
        if (task == null || !task.sessionKey().equals(player.sessionKey)) {
            fallbackController.handleFailure(
                    ForgeFallbackController.FallbackTrigger.TOKEN_STATE_INCONSISTENCY,
                    player.sessionKey, "Missing/mismatched ForgeChunkTask for token=" + coreTask.dispatchToken);
            return FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }
        if (task.generation() != b.session.currentGeneration()
                || !task.dimensionId().equals(b.session.dimensionId())
                || b.session.isChangingDimension()) {
            return FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }

        // Lazy packet construction strictly on Server Thread at actual dispatch instant!
        ForgeChunkPacketFactory.PacketBuildResult build = packetFactory.buildPacket(b.session, task);
        if (!build.isOk()) {
            return FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }

        final PlayerSessionKey sessionKey = player.sessionKey;
        final long token = coreTask.dispatchToken;
        // EventLoop-safe callback: captures ONLY immutable (sessionKey, token) and posts to Core MPSC inbox!
        ChunkDeliveryPort.CompletionCallback callback = new ChunkDeliveryPort.CompletionCallback() {
            @Override public void onSuccess() { tracker.postFutureSuccess(sessionKey, token); }
            @Override public void onFailure(String reason) { tracker.postFutureFailure(sessionKey, token, reason); }
        };

        ChunkDeliveryPort.DeliveryResult result = deliveryPort.deliver(sessionKey, token, build.packet(), callback);
        return switch (result) {
            case ACCEPTED -> FairChunkScheduler.DispatchOutcome.ACCEPTED;
            case CHANNEL_UNWRITABLE, ADAPTER_UNAVAILABLE -> FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
            case CHANNEL_CLOSED -> FairChunkScheduler.DispatchOutcome.CHANNEL_CLOSED;
            case SYNC_WRITE_EXCEPTION -> FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
        };
    }

    @Override
    public void onFailureIsolation(FairChunkScheduler.PlayerState player, String reason) {
        executor.assertServerThread("Coordinator.onFailureIsolation");
        ForgeFallbackController.FallbackTrigger trigger = reason.startsWith("POST_ACCEPT_COMMIT_FAULT")
                ? ForgeFallbackController.FallbackTrigger.POST_ACCEPT_COMMIT_FAULT
                : ForgeFallbackController.FallbackTrigger.SYNC_WRITE_ISOLATION;
        fallbackController.handleFailure(trigger, player.sessionKey, reason);
        triggerSessionDisconnect(player.sessionKey, "ISOLATION:" + reason);
    }

    // ==================== Internal Helpers (Server Thread Only) ====================

    private void cancelQueuedAtCoordIfPresent(ForgePlayerSessionRegistry.SessionBinding b, int cx, int cz, String reason) {
        long oldTok = scheduler.onForgetChunk(b.coreState, cx, cz);
        if (oldTok > 0L) {
            taskRegistry.retireTerminal(oldTok, ForgeChunkLifecycleState.CANCELLED_FORGET);
            vanillaState.recordAdapterCancelled(b.session.sessionKey(), cx, cz, oldTok, reason);
        }
    }

    private void pruneUnloadedOrStaleHeads(ForgePlayerSessionRegistry.SessionBinding b) {
        // Cleanly retire any queued head whose chunk was unloaded or left view range BEFORE Core attempts dispatch
        while (!b.coreState.queue.isEmpty()) {
            b.coreState.queue.ensureOrdered(b.coreState.chunkX, b.coreState.chunkZ, 3, 6, true);
            PlayerChunkQueue.ChunkTask head = b.coreState.queue.peekBest();
            if (head == null) break;
            ForgeChunkTask task = taskRegistry.getActive(head.dispatchToken);
            boolean staleGen = head.generation != b.session.currentGeneration()
                    || (task != null && !task.dimensionId().equals(b.session.dimensionId()));
            boolean unloaded = !staleGen && (!vanillaState.isChunkLoadedAndTicking(b.session.dimensionId(), head.cx, head.cz)
                    || !chunkSource.checkAvailability(b.session.dimensionId(), head.cx, head.cz).isReady());
            if (!staleGen && !unloaded) break;

            long removedTok = scheduler.onForgetChunk(b.coreState, head.cx, head.cz);
            if (removedTok > 0L) {
                ForgeChunkLifecycleState terminal = staleGen
                        ? ForgeChunkLifecycleState.EXPIRED_GENERATION
                        : ForgeChunkLifecycleState.CANCELLED_UNLOADED;
                taskRegistry.retireTerminal(removedTok, terminal);
                vanillaState.recordAdapterCancelled(b.session.sessionKey(), head.cx, head.cz, removedTok, terminal.name());
            } else {
                break;
            }
        }
    }

    private void drainQueuedToVanillaForSession(ForgePlayerSessionRegistry.SessionBinding b, String reason) {
        List<ForgeChunkTask> queued = taskRegistry.retireQueuedForSession(
                b.session.sessionKey(), ForgeChunkLifecycleState.BYPASSED_VANILLA);
        for (ForgeChunkTask t : queued) {
            scheduler.onForgetChunk(b.coreState, t.cx(), t.cz());
            if (vanillaState.isChunkInVanillaViewRange(b.session, t.cx(), t.cz())
                    && chunkSource.checkAvailability(t.dimensionId(), t.cx(), t.cz()).isReady()) {
                boolean ok = vanillaState.passThroughVanillaChunk(b.session, t.cx(), t.cz(), reason);
                if (ok) {
                    totalBypassedVanilla++;
                } else {
                    triggerSessionDisconnect(b.session.sessionKey(), "BYPASS_DRAIN_FAILED:" + reason);
                    return;
                }
            }
        }
    }

    private void reconcileTerminatedTasksFromTracker() {
        List<ForgeChunkTask> active = taskRegistry.snapshotActiveTasks();
        List<PlayerSessionKey> sessionsToDisconnect = new ArrayList<>();
        for (ForgeChunkTask t : active) {
            AsyncDispatchTracker.TaskState st = tracker.stateOf(t.dispatchToken());
            if (st == null || st == AsyncDispatchTracker.TaskState.QUEUED
                    || st == AsyncDispatchTracker.TaskState.RESERVED
                    || st == AsyncDispatchTracker.TaskState.IN_FLIGHT) {
                continue;
            }
            switch (st) {
                case FUTURE_SUCCEEDED -> {
                    taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.PROMISE_SUCCEEDED);
                    vanillaState.recordAdapterSettled(t.sessionKey(), t.cx(), t.cz(), t.dispatchToken(), true);
                }
                case FUTURE_FAILED -> {
                    taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.PROMISE_FAILED);
                    vanillaState.recordAdapterSettled(t.sessionKey(), t.cx(), t.cz(), t.dispatchToken(), false);
                    if (fallbackController.recordAsyncPromiseFailure(t.sessionKey(), "ASYNC_PROMISE_FAILED")) {
                        sessionsToDisconnect.add(t.sessionKey());
                    }
                }
                case CANCELLED_FORGET -> taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.CANCELLED_FORGET);
                case SKIPPED_STALE -> taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.EXPIRED_GENERATION);
                case DROPPED_QUEUE, SETTLED_ON_DISCONNECT, SETTLED_ON_POST_ACCEPT_FAULT ->
                        taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.ABORTED_SYNC_FAULT);
                case SETTLED_ON_SHUTDOWN -> taskRegistry.retireTerminal(t.dispatchToken(), ForgeChunkLifecycleState.ABORTED_SHUTDOWN);
                default -> { }
            }
        }
        for (PlayerSessionKey k : sessionsToDisconnect) {
            triggerSessionDisconnect(k, "REPEATED_ASYNC_PROMISE_FAILURES");
        }
    }

    private void triggerSessionDisconnect(PlayerSessionKey sessionKey, String reason) {
        ForgePlayerSessionRegistry.SessionBinding b = sessionRegistry.get(sessionKey);
        if (b == null) return;
        totalDisconnectsTriggered++;
        b.session.requestDisconnect(reason);
        onPlayerDisconnect(sessionKey, reason);
    }

    @Override
    public ForgeAdapterDiagnostics snapshotDiagnostics() {
        executor.assertServerThread("Coordinator.snapshotDiagnostics");
        return new ForgeAdapterDiagnostics(
                fallbackController.mode(),
                sessionRegistry.activeSessionCount(),
                taskRegistry.activeCount(),
                taskRegistry.queuedCount(),
                taskRegistry.inFlightCount(),
                tracker.inFlightCount(),
                tracker.pendingInboxSize(),
                totalEnqueued,
                totalCommitted,
                totalBypassedVanilla,
                totalForgetsCancelled,
                totalForgetsPassedThrough,
                totalDisconnectsTriggered,
                fallbackController.totalFallbackEvents(),
                fallbackController.totalBlockedFallbackAttempts()
        );
    }
}
