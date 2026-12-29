package com.teleportnetopt.forge.chunk;

import com.teleportnetopt.forge.player.ForgePlayerSession;

/**
 * Lazily builds a PreparedChunkPacket ONLY at dispatch time on the Minecraft Server Thread.
 * Strictly Server-Thread-only; never called from Netty EventLoop or Chunk Worker threads.
 */
public interface ForgeChunkPacketFactory {

    enum BuildStatus {
        OK,
        CHUNK_UNAVAILABLE,
        STALE_GENERATION,
        BUILD_FAILED
    }

    record PacketBuildResult(BuildStatus status, PreparedChunkPacket packet, String detail) {
        public static PacketBuildResult ok(PreparedChunkPacket packet) {
            return new PacketBuildResult(BuildStatus.OK, packet, "OK");
        }

        public static PacketBuildResult failed(BuildStatus status, String detail) {
            if (status == BuildStatus.OK) throw new IllegalArgumentException("Use ok()");
            return new PacketBuildResult(status, null, detail);
        }

        public boolean isOk() {
            return status == BuildStatus.OK && packet != null;
        }
    }

    PacketBuildResult buildPacket(ForgePlayerSession session, ForgeChunkTask task);
}
