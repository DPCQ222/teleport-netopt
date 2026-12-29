package com.teleportnetopt.forge.lifecycle;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.chunk.ForgeChunkTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Server-Thread-owned 1:1 registry maintaining Core dispatchToken <-> ForgeChunkTask mapping.
 * Ensures zero dangling mappings across replacement, Forget, generation switch, disconnect, and shutdown.
 */
public final class ForgeChunkTaskRegistry {

    private final ForgeThreadExecutor executor;
    private final Map<Long, ForgeChunkTask> activeByToken = new LinkedHashMap<>();
    private final Map<PlayerSessionKey, Map<Long, Long>> queuedTokenBySessionAndCoord = new HashMap<>();

    public ForgeChunkTaskRegistry(ForgeThreadExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * Registers a newly enqueued task and retires any previous queued task at the same coordinate as REPLACED.
     */
    public ForgeChunkTask registerEnqueued(ForgeChunkTask task) {
        executor.assertServerThread("TaskRegistry.registerEnqueued");
        if (task.dispatchToken() <= 0L) {
            throw new IllegalStateException("Task must have bound dispatchToken > 0");
        }
        if (activeByToken.containsKey(task.dispatchToken())) {
            throw new IllegalStateException("Duplicate dispatchToken in registry: " + task.dispatchToken());
        }
        Map<Long, Long> byCoord = queuedTokenBySessionAndCoord.computeIfAbsent(task.sessionKey(), k -> new HashMap<>());
        Long oldToken = byCoord.put(task.coordKey(), task.dispatchToken());
        ForgeChunkTask replaced = null;
        if (oldToken != null) {
            replaced = activeByToken.remove(oldToken);
            if (replaced != null && !replaced.state().isTerminal()) {
                replaced.transitionTo(ForgeChunkLifecycleState.REPLACED);
            }
        }
        activeByToken.put(task.dispatchToken(), task);
        return replaced;
    }

    public ForgeChunkTask getActive(long dispatchToken) {
        executor.assertServerThread("TaskRegistry.getActive");
        return activeByToken.get(dispatchToken);
    }

    public void markSubmittedInFlight(long dispatchToken) {
        executor.assertServerThread("TaskRegistry.markSubmittedInFlight");
        ForgeChunkTask task = activeByToken.get(dispatchToken);
        if (task == null) {
            throw new IllegalStateException("Missing active task on commit: " + dispatchToken);
        }
        unmapQueuedCoord(task);
        task.transitionTo(ForgeChunkLifecycleState.SUBMITTED_IN_FLIGHT);
    }

    public ForgeChunkTask retireTerminal(long dispatchToken, ForgeChunkLifecycleState terminalState) {
        executor.assertServerThread("TaskRegistry.retireTerminal");
        if (!terminalState.isTerminal()) {
            throw new IllegalArgumentException("Expected terminal state, got " + terminalState);
        }
        ForgeChunkTask task = activeByToken.remove(dispatchToken);
        if (task != null) {
            unmapQueuedCoord(task);
            if (!task.state().isTerminal()) {
                task.transitionTo(terminalState);
            }
        }
        return task;
    }

    public List<ForgeChunkTask> retireQueuedForSession(PlayerSessionKey sessionKey, ForgeChunkLifecycleState terminalState) {
        executor.assertServerThread("TaskRegistry.retireQueuedForSession");
        List<ForgeChunkTask> retired = new ArrayList<>();
        Map<Long, Long> byCoord = queuedTokenBySessionAndCoord.remove(sessionKey);
        if (byCoord != null) {
            for (Long tok : byCoord.values()) {
                ForgeChunkTask t = activeByToken.remove(tok);
                if (t != null) {
                    if (!t.state().isTerminal()) t.transitionTo(terminalState);
                    retired.add(t);
                }
            }
        }
        return retired;
    }

    public List<ForgeChunkTask> retireAllForSession(PlayerSessionKey sessionKey, ForgeChunkLifecycleState terminalState) {
        executor.assertServerThread("TaskRegistry.retireAllForSession");
        queuedTokenBySessionAndCoord.remove(sessionKey);
        List<ForgeChunkTask> retired = new ArrayList<>();
        List<Long> tokensToRemove = new ArrayList<>();
        for (ForgeChunkTask t : activeByToken.values()) {
            if (t.sessionKey().equals(sessionKey)) {
                tokensToRemove.add(t.dispatchToken());
            }
        }
        for (Long tok : tokensToRemove) {
            ForgeChunkTask t = activeByToken.remove(tok);
            if (t != null) {
                if (!t.state().isTerminal()) t.transitionTo(terminalState);
                retired.add(t);
            }
        }
        return retired;
    }

    public List<ForgeChunkTask> retireAllOnShutdown() {
        executor.assertServerThread("TaskRegistry.retireAllOnShutdown");
        queuedTokenBySessionAndCoord.clear();
        List<ForgeChunkTask> all = new ArrayList<>(activeByToken.values());
        activeByToken.clear();
        for (ForgeChunkTask t : all) {
            if (!t.state().isTerminal()) {
                t.transitionTo(ForgeChunkLifecycleState.ABORTED_SHUTDOWN);
            }
        }
        return all;
    }

    public int activeCount() {
        executor.assertServerThread("TaskRegistry.activeCount");
        return activeByToken.size();
    }

    public int queuedCount() {
        executor.assertServerThread("TaskRegistry.queuedCount");
        int count = 0;
        for (Map<Long, Long> m : queuedTokenBySessionAndCoord.values()) count += m.size();
        return count;
    }

    public int inFlightCount() {
        executor.assertServerThread("TaskRegistry.inFlightCount");
        int count = 0;
        for (ForgeChunkTask t : activeByToken.values()) {
            if (t.state() == ForgeChunkLifecycleState.SUBMITTED_IN_FLIGHT) count++;
        }
        return count;
    }

    public List<ForgeChunkTask> snapshotActiveTasks() {
        executor.assertServerThread("TaskRegistry.snapshotActiveTasks");
        return new ArrayList<>(activeByToken.values());
    }

    private void unmapQueuedCoord(ForgeChunkTask task) {
        Map<Long, Long> byCoord = queuedTokenBySessionAndCoord.get(task.sessionKey());
        if (byCoord != null) {
            Long cur = byCoord.get(task.coordKey());
            if (cur != null && cur == task.dispatchToken()) {
                byCoord.remove(task.coordKey());
            }
            if (byCoord.isEmpty()) {
                queuedTokenBySessionAndCoord.remove(task.sessionKey());
            }
        }
    }
}
