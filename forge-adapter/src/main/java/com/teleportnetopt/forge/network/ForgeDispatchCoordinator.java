package com.teleportnetopt.forge.network;

import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeLifecycleBridge;
import com.teleportnetopt.forge.diagnostics.ForgeAdapterDiagnostics;
import com.teleportnetopt.forge.lifecycle.ForgeChunkTaskRegistry;
import com.teleportnetopt.forge.player.ForgePlayerSessionRegistry;

/**
 * Central Server-Thread coordinator gluing ForgeLifecycleBridge, FairChunkScheduler (Core),
 * ForgeChunkPacketFactory, ChunkDeliveryPort (Netty), VanillaStateBridge, and ForgeFallbackController.
 */
public interface ForgeDispatchCoordinator extends ForgeLifecycleBridge, FairChunkScheduler.DispatchTransport {

    ForgeFallbackController fallbackController();

    ForgeChunkTaskRegistry taskRegistry();

    ForgePlayerSessionRegistry sessionRegistry();

    AsyncDispatchTracker coreTracker();

    ForgeAdapterDiagnostics snapshotDiagnostics();

    /**
     * Explicit API to verify BLOCKED fallback policy (e.g., callers requesting unsafe auto-retry on async failure).
     */
    ForgeFallbackController.FallbackDecision evaluateFallback(
            ForgeFallbackController.FallbackTrigger trigger, PlayerSessionKey sessionKey, String detail);
}
