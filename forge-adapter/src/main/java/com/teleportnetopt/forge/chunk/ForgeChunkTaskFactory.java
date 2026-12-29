package com.teleportnetopt.forge.chunk;

import com.teleportnetopt.forge.player.ForgePlayerSession;

/**
 * Creates pure-Java ForgeChunkTask instances on the Server Thread without constructing Packets or retaining LevelChunk.
 */
public interface ForgeChunkTaskFactory {

    ForgeChunkTask createTask(ForgePlayerSession session, int cx, int cz, long estimatedPayloadBytes, long currentTick);

    static ForgeChunkTaskFactory defaultFactory() {
        return (session, cx, cz, estimatedPayloadBytes, currentTick) -> {
            if (!session.isConnectionOpen()) {
                throw new IllegalStateException("Cannot create chunk task for closed session: " + session.sessionKey());
            }
            return new ForgeChunkTask(
                    session.sessionKey(),
                    session.dimensionId(),
                    cx, cz,
                    session.currentGeneration(),
                    estimatedPayloadBytes,
                    currentTick
            );
        };
    }
}
