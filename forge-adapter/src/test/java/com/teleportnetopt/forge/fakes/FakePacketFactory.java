package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.chunk.ForgeChunkPacketFactory;
import com.teleportnetopt.forge.chunk.ForgeChunkSource;
import com.teleportnetopt.forge.chunk.ForgeChunkTask;
import com.teleportnetopt.forge.chunk.PreparedChunkPacket;
import com.teleportnetopt.forge.player.ForgePlayerSession;

import java.util.ArrayList;
import java.util.List;

/** Test double verifying lazy Server-Thread packet construction and latest chunk-version snapshotting. */
public final class FakePacketFactory implements ForgeChunkPacketFactory {

    public record SnapshotPayload(String dim, int cx, int cz, int versionAtBuild) {}

    private final ForgeThreadExecutor executor;
    private final FakeForgeChunkSource chunkSource;
    public boolean failNextBuild = false;
    public final List<PreparedChunkPacket> builtPackets = new ArrayList<>();

    public FakePacketFactory(ForgeThreadExecutor executor, FakeForgeChunkSource chunkSource) {
        this.executor = executor;
        this.chunkSource = chunkSource;
    }

    @Override
    public PacketBuildResult buildPacket(ForgePlayerSession session, ForgeChunkTask task) {
        executor.assertServerThread("FakePacketFactory.buildPacket");
        if (failNextBuild) {
            failNextBuild = false;
            return PacketBuildResult.failed(BuildStatus.BUILD_FAILED, "Injected packet build fault");
        }
        if (task.generation() != session.currentGeneration()
                || !task.dimensionId().equals(session.dimensionId())) {
            return PacketBuildResult.failed(BuildStatus.STALE_GENERATION, "Stale generation at build time");
        }
        ForgeChunkSource.ChunkAvailability avail = chunkSource.checkAvailability(task.dimensionId(), task.cx(), task.cz());
        if (!avail.isReady()) {
            return PacketBuildResult.failed(BuildStatus.CHUNK_UNAVAILABLE, "Chunk unloaded before build");
        }
        int ver = chunkSource.currentChunkVersion(task.dimensionId(), task.cx(), task.cz());
        PreparedChunkPacket pkt = new PreparedChunkPacket(
                task.dispatchToken(),
                task.sessionKey(),
                task.dimensionId(),
                task.cx(), task.cz(),
                task.generation(),
                avail.estimatedPayloadBytes(),
                new SnapshotPayload(task.dimensionId(), task.cx(), task.cz(), ver));
        builtPackets.add(pkt);
        return PacketBuildResult.ok(pkt);
    }
}
