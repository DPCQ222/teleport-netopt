package com.teleportnetopt.forge.bridge;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.player.ForgePlayerSession;

/**
 * Isolates read-only vanilla geometric tracking queries and controlled vanilla pass-through boundaries.
 * Strictly Server-Thread-only (zero async access).
 */
public interface VanillaStateBridge {

    boolean isChunkInVanillaViewRange(ForgePlayerSession session, int cx, int cz);

    boolean isChunkLoadedAndTicking(String dimensionId, int cx, int cz);

    /** True if this coordinate has already been committed/bypassed to network for this session's current generation. */
    boolean hasSentChunkInCurrentGeneration(PlayerSessionKey sessionKey, int cx, int cz);

    void recordAdapterQueued(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken);

    void recordAdapterCommitted(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken);

    void recordAdapterSettled(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken, boolean success);

    void recordAdapterCancelled(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken, String reason);

    /**
     * Safe pre-capture or queued-only pass-through to vanilla synchronous send.
     * Must NEVER be called for an already IN_FLIGHT token.
     */
    boolean passThroughVanillaChunk(ForgePlayerSession session, int cx, int cz, String reason);

    /**
     * Passes ClientboundForgetLevelChunkPacket through to vanilla when the chunk was already sent/in-flight.
     */
    boolean passThroughVanillaForget(ForgePlayerSession session, int cx, int cz);

    void onDimensionSwitchOrRespawn(PlayerSessionKey sessionKey);

    void clearSessionState(PlayerSessionKey sessionKey);
}
