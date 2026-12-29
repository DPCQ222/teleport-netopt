package com.teleportnetopt.forge.chunk;

import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.lifecycle.ForgeChunkLifecycleState;

import java.util.Objects;

/**
 * Pure Java Forge Adapter chunk task metadata.
 * Deliberately holds ZERO LevelChunk, ServerLevel, ServerPlayer, Packet, or ByteBuf references.
 */
public final class ForgeChunkTask {
    private final PlayerSessionKey sessionKey;
    private final String dimensionId;
    private final int cx;
    private final int cz;
    private final long coordKey;
    private final int generation;
    private final long estimatedPayloadBytes;
    private final long createdAtTick;

    private long dispatchToken = -1L;
    private ForgeChunkLifecycleState state = ForgeChunkLifecycleState.CREATED;

    public ForgeChunkTask(PlayerSessionKey sessionKey, String dimensionId, int cx, int cz,
                          int generation, long estimatedPayloadBytes, long createdAtTick) {
        if (estimatedPayloadBytes <= 0L) {
            throw new IllegalArgumentException("estimatedPayloadBytes must be > 0");
        }
        this.sessionKey = Objects.requireNonNull(sessionKey, "sessionKey");
        this.dimensionId = Objects.requireNonNull(dimensionId, "dimensionId");
        this.cx = cx;
        this.cz = cz;
        this.coordKey = PlayerChunkQueue.ChunkTask.pack(cx, cz);
        this.generation = generation;
        this.estimatedPayloadBytes = estimatedPayloadBytes;
        this.createdAtTick = createdAtTick;
    }

    public PlayerSessionKey sessionKey() { return sessionKey; }
    public String dimensionId() { return dimensionId; }
    public int cx() { return cx; }
    public int cz() { return cz; }
    public long coordKey() { return coordKey; }
    public int generation() { return generation; }
    public long estimatedPayloadBytes() { return estimatedPayloadBytes; }
    public long createdAtTick() { return createdAtTick; }
    public long dispatchToken() { return dispatchToken; }
    public ForgeChunkLifecycleState state() { return state; }

    public void bindDispatchToken(long token) {
        if (token <= 0L) throw new IllegalArgumentException("token must be > 0");
        if (this.dispatchToken > 0L) throw new IllegalStateException("dispatchToken already bound: " + this.dispatchToken);
        this.dispatchToken = token;
        this.state = ForgeChunkLifecycleState.ENQUEUED;
    }

    public void transitionTo(ForgeChunkLifecycleState next) {
        Objects.requireNonNull(next, "next");
        if (this.state.isTerminal()) {
            throw new IllegalStateException("Cannot transition terminal ForgeChunkTask from " + this.state + " to " + next);
        }
        this.state = next;
    }
}
