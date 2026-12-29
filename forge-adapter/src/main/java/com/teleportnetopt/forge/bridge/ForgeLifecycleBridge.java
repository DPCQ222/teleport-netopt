package com.teleportnetopt.forge.bridge;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.player.ForgePlayerSession;

/**
 * Unified Server-Thread entrypoint bridging Minecraft/Forge lifecycle events to Forge Adapter + Pure Java Core.
 * Strictly Server-Thread-only.
 */
public interface ForgeLifecycleBridge {

    enum ActionKind {
        ENQUEUED,
        CANCELLED_QUEUED,
        FORGET_PASSED_THROUGH,
        FORGET_NOOP,
        BYPASSED_VANILLA,
        IGNORED_STALE,
        REJECTED_CLOSED,
        FALLBACK_DISCONNECTED
    }

    record BridgeActionResult(ActionKind kind, long dispatchToken, String detail) {}

    void onPlayerJoin(ForgePlayerSession session);

    void onPlayerPositionUpdated(PlayerSessionKey sessionKey, int chunkX, int chunkZ);

    BridgeActionResult onChunkWatchRequested(PlayerSessionKey sessionKey, int cx, int cz, int generation);

    BridgeActionResult onChunkForgetRequested(PlayerSessionKey sessionKey, int cx, int cz);

    void onDimensionSwitchOrRespawn(PlayerSessionKey sessionKey, String newDimensionId, int newChunkX, int newChunkZ);

    void onPlayerDisconnect(PlayerSessionKey sessionKey, String reason);

    void onServerTick(double cpuScale);

    int onServerStopping();
}
