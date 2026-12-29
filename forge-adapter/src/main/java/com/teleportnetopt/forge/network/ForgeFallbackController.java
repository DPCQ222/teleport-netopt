package com.teleportnetopt.forge.network;

import com.teleportnetopt.core.PlayerSessionKey;

/**
 * Manages fault classification, safe fallback transitions, and explicit BLOCKED guardrails (Stage D).
 * Never approves an unproven automatic fallback that could duplicate sends or leave chunk holes.
 */
public interface ForgeFallbackController {

    enum OperatingMode {
        ACTIVE,
        DEGRADED_BYPASS_NEW,
        DISABLED_PASSTHROUGH
    }

    enum FallbackTrigger {
        CORE_INIT_FAILURE,
        CORE_SCHEDULER_EXCEPTION,
        NETTY_ADAPTER_UNAVAILABLE,
        QUEUE_FULL_PRE_CAPTURE,
        CHANNEL_CLOSED,
        PROMISE_FAILURE_RETRY_REQUESTED,
        POST_ACCEPT_COMMIT_FAULT,
        TOKEN_STATE_INCONSISTENCY,
        SYNC_WRITE_ISOLATION
    }

    enum FallbackAction {
        BYPASS_TO_VANILLA,
        DRAIN_QUEUED_TO_VANILLA_AND_DISABLE,
        CLEANUP_SESSION,
        DISCONNECT_SESSION,
        GLOBAL_DISABLE_PASSTHROUGH,
        /** Explicitly marks paths that CANNOT safely auto-fallback (e.g. async retry or post-accept fault). */
        BLOCKED_UNSAFE_FALLBACK
    }

    record FallbackDecision(FallbackAction action, OperatingMode resultingMode, String reason) {
        public boolean isBlocked() {
            return action == FallbackAction.BLOCKED_UNSAFE_FALLBACK;
        }
    }

    /** Thread-safe read of current operating mode. */
    OperatingMode mode();

    FallbackDecision handleFailure(FallbackTrigger trigger, PlayerSessionKey affectedSession, String detail);

    /** Records an async ChannelPromise failure for a session; returns true if escalation to disconnect is required. */
    boolean recordAsyncPromiseFailure(PlayerSessionKey sessionKey, String detail);

    void clearSessionCounters(PlayerSessionKey sessionKey);

    long totalFallbackEvents();

    long totalBlockedFallbackAttempts();

    /**
     * Explicit controlled recovery from DEGRADED_BYPASS_NEW -> ACTIVE.
     * Refuses recovery if activeTasks > 0 or if mode is DISABLED_PASSTHROUGH after fatal fault.
     */
    boolean tryRecoverToActive(int currentActiveTasks);
}
