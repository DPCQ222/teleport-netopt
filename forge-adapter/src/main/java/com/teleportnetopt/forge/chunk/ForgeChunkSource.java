package com.teleportnetopt.forge.chunk;

/**
 * Pure Java query interface over vanilla ChunkMap / ChunkHolder readiness and byte estimation.
 * Strictly Server-Thread-only; never leaks ServerLevel, ChunkHolder, or LevelChunk.
 */
public interface ForgeChunkSource {

    enum AvailabilityStatus {
        READY,
        NOT_LOADED,
        UNLOADING,
        DIMENSION_CLOSED
    }

    record ChunkAvailability(AvailabilityStatus status, long estimatedPayloadBytes) {
        public static ChunkAvailability ready(long estimatedPayloadBytes) {
            if (estimatedPayloadBytes <= 0L) {
                throw new IllegalArgumentException("estimatedPayloadBytes must be > 0");
            }
            return new ChunkAvailability(AvailabilityStatus.READY, estimatedPayloadBytes);
        }

        public static ChunkAvailability unavailable(AvailabilityStatus status) {
            if (status == AvailabilityStatus.READY) {
                throw new IllegalArgumentException("Use ready() for READY status");
            }
            return new ChunkAvailability(status, 0L);
        }

        public boolean isReady() {
            return status == AvailabilityStatus.READY;
        }
    }

    ChunkAvailability checkAvailability(String dimensionId, int cx, int cz);
}
