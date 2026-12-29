package com.teleportnetopt.forge.player;

import com.teleportnetopt.core.PlayerSessionKey;

/**
 * Pure Java view of a connected player session, decoupling Core from ServerPlayer and Connection.
 * Mutable access is Server-Thread-only; {@link #sessionKey()} is immutable and safe to capture in EventLoop callbacks.
 */
public interface ForgePlayerSession {

    PlayerSessionKey sessionKey();

    String playerName();

    String dimensionId();

    int chunkX();

    int chunkZ();

    int viewDistance();

    int currentGeneration();

    boolean isConnectionOpen();

    boolean isAlive();

    boolean isChangingDimension();

    int incrementGeneration(String reason);

    void updateDimension(String newDimensionId, int newChunkX, int newChunkZ);

    void updateChunkPos(int newChunkX, int newChunkZ);

    void markClosed();

    void requestDisconnect(String reason);
}
