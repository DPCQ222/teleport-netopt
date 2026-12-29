package com.teleportnetopt.forge.chunk;

import com.teleportnetopt.core.PlayerSessionKey;

import java.util.Objects;

/**
 * Transient, self-contained chunk packet wrapper built lazily on the Server Thread at dispatch time.
 * In production MC 1.20.1, opaquePayload holds an immutable ClientboundLevelChunkWithLightPacket snapshot
 * (zero LevelChunk reference, zero pooled off-heap ByteBuf).
 */
public record PreparedChunkPacket(
        long dispatchToken,
        PlayerSessionKey sessionKey,
        String dimensionId,
        int cx,
        int cz,
        int generation,
        long actualPayloadBytes,
        Object opaquePayload
) {
    public PreparedChunkPacket {
        if (dispatchToken <= 0L) throw new IllegalArgumentException("dispatchToken must be > 0");
        if (actualPayloadBytes <= 0L) throw new IllegalArgumentException("actualPayloadBytes must be > 0");
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(opaquePayload, "opaquePayload");
    }
}
