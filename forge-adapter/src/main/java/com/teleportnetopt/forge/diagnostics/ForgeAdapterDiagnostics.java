package com.teleportnetopt.forge.diagnostics;

import com.teleportnetopt.forge.network.ForgeFallbackController;

/**
 * Immutable pure-Java diagnostics snapshot for Forge Adapter observability.
 */
public record ForgeAdapterDiagnostics(
        ForgeFallbackController.OperatingMode mode,
        int activeSessions,
        int activeRegistryTasks,
        int queuedRegistryTasks,
        int inFlightRegistryTasks,
        int coreTrackerInFlight,
        int corePendingInboxSize,
        long totalEnqueued,
        long totalCommitted,
        long totalBypassedVanilla,
        long totalForgetsCancelled,
        long totalForgetsPassedThrough,
        long totalDisconnectsTriggered,
        long totalFallbackEvents,
        long totalBlockedFallbackAttempts
) {}
