package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.chunk.ForgeChunkSource;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Test double simulating vanilla ChunkMap readiness and chunk unload/dimension close transitions. */
public final class FakeForgeChunkSource implements ForgeChunkSource {
    private final ForgeThreadExecutor executor;
    private final Map<String, Map<Long, Long>> loadedChunksByDim = new HashMap<>();
    private final Set<String> closedDimensions = new HashSet<>();
    private final Map<String, Map<Long, Integer>> chunkDataVersion = new HashMap<>();

    public FakeForgeChunkSource(ForgeThreadExecutor executor) {
        this.executor = executor;
    }

    public void loadChunk(String dim, int cx, int cz, long estBytes) {
        executor.assertServerThread("FakeChunkSource.loadChunk");
        long k = PlayerChunkQueue.ChunkTask.pack(cx, cz);
        loadedChunksByDim.computeIfAbsent(dim, d -> new HashMap<>()).put(k, estBytes);
        chunkDataVersion.computeIfAbsent(dim, d -> new HashMap<>()).merge(k, 1, Integer::sum);
    }

    public void mutateChunkData(String dim, int cx, int cz) {
        executor.assertServerThread("FakeChunkSource.mutateChunkData");
        long k = PlayerChunkQueue.ChunkTask.pack(cx, cz);
        chunkDataVersion.computeIfAbsent(dim, d -> new HashMap<>()).merge(k, 1, Integer::sum);
    }

    public int currentChunkVersion(String dim, int cx, int cz) {
        executor.assertServerThread("FakeChunkSource.currentChunkVersion");
        return chunkDataVersion.getOrDefault(dim, Map.of()).getOrDefault(PlayerChunkQueue.ChunkTask.pack(cx, cz), 0);
    }

    public void unloadChunk(String dim, int cx, int cz) {
        executor.assertServerThread("FakeChunkSource.unloadChunk");
        Map<Long, Long> m = loadedChunksByDim.get(dim);
        if (m != null) m.remove(PlayerChunkQueue.ChunkTask.pack(cx, cz));
    }

    public void closeDimension(String dim) {
        executor.assertServerThread("FakeChunkSource.closeDimension");
        closedDimensions.add(dim);
    }

    @Override
    public ChunkAvailability checkAvailability(String dimensionId, int cx, int cz) {
        executor.assertServerThread("FakeChunkSource.checkAvailability");
        if (closedDimensions.contains(dimensionId)) {
            return ChunkAvailability.unavailable(AvailabilityStatus.DIMENSION_CLOSED);
        }
        Long bytes = loadedChunksByDim.getOrDefault(dimensionId, Map.of())
                .get(PlayerChunkQueue.ChunkTask.pack(cx, cz));
        if (bytes == null) {
            return ChunkAvailability.unavailable(AvailabilityStatus.NOT_LOADED);
        }
        return ChunkAvailability.ready(bytes);
    }
}
