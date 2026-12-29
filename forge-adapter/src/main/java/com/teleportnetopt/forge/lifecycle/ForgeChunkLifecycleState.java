package com.teleportnetopt.forge.lifecycle;

/**
 * Complete 12-stage Forge Chunk Task lifecycle state enum (Stage C).
 */
public enum ForgeChunkLifecycleState {
    CREATED,
    ENQUEUED,
    BUDGET_RESERVED,
    SUBMITTED_IN_FLIGHT,
    PROMISE_SUCCEEDED,
    PROMISE_FAILED,
    CANCELLED_FORGET,
    CANCELLED_UNLOADED,
    EXPIRED_GENERATION,
    REPLACED,
    ABORTED_DISCONNECT,
    ABORTED_SHUTDOWN,
    ABORTED_SYNC_FAULT,
    BYPASSED_VANILLA;

    public boolean isTerminal() {
        return switch (this) {
            case PROMISE_SUCCEEDED, PROMISE_FAILED, CANCELLED_FORGET, CANCELLED_UNLOADED,
                 EXPIRED_GENERATION, REPLACED, ABORTED_DISCONNECT, ABORTED_SHUTDOWN,
                 ABORTED_SYNC_FAULT, BYPASSED_VANILLA -> true;
            default -> false;
        };
    }
}
