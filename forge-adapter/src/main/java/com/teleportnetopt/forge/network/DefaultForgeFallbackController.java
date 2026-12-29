package com.teleportnetopt.forge.network;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Default implementation of ForgeFallbackController enforcing Stage D safety invariants.
 */
public final class DefaultForgeFallbackController implements ForgeFallbackController {

    private final ForgeThreadExecutor executor;
    private final int maxConsecutiveAsyncFailuresBeforeDisconnect;
    private volatile OperatingMode mode = OperatingMode.ACTIVE;
    private final Map<PlayerSessionKey, Integer> asyncFailuresBySession = new HashMap<>();
    private long totalFallbackEvents;
    private long totalBlockedFallbackAttempts;

    public DefaultForgeFallbackController(ForgeThreadExecutor executor, int maxConsecutiveAsyncFailuresBeforeDisconnect) {
        this.executor = Objects.requireNonNull(executor, "executor");
        if (maxConsecutiveAsyncFailuresBeforeDisconnect <= 0) {
            throw new IllegalArgumentException("maxConsecutiveAsyncFailuresBeforeDisconnect must be > 0");
        }
        this.maxConsecutiveAsyncFailuresBeforeDisconnect = maxConsecutiveAsyncFailuresBeforeDisconnect;
    }

    @Override
    public OperatingMode mode() {
        return mode;
    }

    @Override
    public FallbackDecision handleFailure(FallbackTrigger trigger, PlayerSessionKey affectedSession, String detail) {
        executor.assertServerThread("FallbackController.handleFailure");
        Objects.requireNonNull(trigger, "trigger");
        totalFallbackEvents++;

        return switch (trigger) {
            case CORE_INIT_FAILURE -> {
                mode = OperatingMode.DISABLED_PASSTHROUGH;
                yield new FallbackDecision(FallbackAction.GLOBAL_DISABLE_PASSTHROUGH, mode,
                        "Safe pre-capture disable on Core init failure: " + detail);
            }
            case QUEUE_FULL_PRE_CAPTURE -> new FallbackDecision(FallbackAction.BYPASS_TO_VANILLA, mode,
                    "Safe pre-capture vanilla bypass on queue full: " + detail);
            case NETTY_ADAPTER_UNAVAILABLE -> {
                if (mode == OperatingMode.ACTIVE) {
                    mode = OperatingMode.DEGRADED_BYPASS_NEW;
                }
                yield new FallbackDecision(FallbackAction.BYPASS_TO_VANILLA, mode,
                        "Netty adapter unavailable; bypassing new chunk to vanilla: " + detail);
            }
            case CHANNEL_CLOSED -> new FallbackDecision(FallbackAction.CLEANUP_SESSION, mode,
                    "Channel closed; clean session teardown: " + detail);
            case CORE_SCHEDULER_EXCEPTION -> {
                mode = OperatingMode.DISABLED_PASSTHROUGH;
                yield new FallbackDecision(FallbackAction.DRAIN_QUEUED_TO_VANILLA_AND_DISABLE, mode,
                        "Scheduler exception; bypass ONLY unsubmitted QUEUED tasks and disable adapter: " + detail);
            }
            case SYNC_WRITE_ISOLATION -> new FallbackDecision(FallbackAction.DISCONNECT_SESSION, mode,
                    "Unrecoverable sync write fault after queue drop; disconnect session to prevent chunk holes: " + detail);
            // Explicitly BLOCKED unproven automatic fallbacks (Stage D Section 3):
            case PROMISE_FAILURE_RETRY_REQUESTED -> {
                totalBlockedFallbackAttempts++;
                yield new FallbackDecision(FallbackAction.BLOCKED_UNSAFE_FALLBACK, mode,
                        "BLOCKED-FB-01: Auto re-enqueue after async ChannelPromise failure is unsafe: " + detail);
            }
            case POST_ACCEPT_COMMIT_FAULT -> {
                totalBlockedFallbackAttempts++;
                yield new FallbackDecision(FallbackAction.BLOCKED_UNSAFE_FALLBACK, mode,
                        "BLOCKED-FB-02: Post-accept commit fault cannot auto-retry; must fail-stop disconnect: " + detail);
            }
            case TOKEN_STATE_INCONSISTENCY -> {
                totalBlockedFallbackAttempts++;
                yield new FallbackDecision(FallbackAction.BLOCKED_UNSAFE_FALLBACK, mode,
                        "BLOCKED: Token state inconsistency cannot auto-heal; must fail-stop disconnect: " + detail);
            }
        };
    }

    @Override
    public boolean recordAsyncPromiseFailure(PlayerSessionKey sessionKey, String detail) {
        executor.assertServerThread("FallbackController.recordAsyncPromiseFailure");
        int count = asyncFailuresBySession.merge(sessionKey, 1, Integer::sum);
        return count >= maxConsecutiveAsyncFailuresBeforeDisconnect;
    }

    @Override
    public void clearSessionCounters(PlayerSessionKey sessionKey) {
        executor.assertServerThread("FallbackController.clearSessionCounters");
        asyncFailuresBySession.remove(sessionKey);
    }

    @Override
    public long totalFallbackEvents() {
        executor.assertServerThread("FallbackController.totalFallbackEvents");
        return totalFallbackEvents;
    }

    @Override
    public long totalBlockedFallbackAttempts() {
        executor.assertServerThread("FallbackController.totalBlockedFallbackAttempts");
        return totalBlockedFallbackAttempts;
    }

    @Override
    public boolean tryRecoverToActive(int currentActiveTasks) {
        executor.assertServerThread("FallbackController.tryRecoverToActive");
        if (mode != OperatingMode.DEGRADED_BYPASS_NEW || currentActiveTasks > 0) {
            return false;
        }
        mode = OperatingMode.ACTIVE;
        return true;
    }
}
