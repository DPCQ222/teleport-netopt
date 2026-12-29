package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.bridge.VanillaStateBridge;
import com.teleportnetopt.forge.player.ForgePlayerSession;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Test double modeling vanilla geometric view range and recording every bypass/forget/commit event. */
public final class FakeVanillaStateBridge implements VanillaStateBridge {
    private final ForgeThreadExecutor executor;
    private final FakeForgeChunkSource chunkSource;
    private final Map<PlayerSessionKey, Set<Long>> sentCoordsInCurGen = new HashMap<>();
    public final List<String> vanillaBypassedChunks = new ArrayList<>();
    public final List<String> vanillaPassedForgets = new ArrayList<>();
    public final List<String> auditEvents = new ArrayList<>();
    public boolean failPassThrough = false;

    public FakeVanillaStateBridge(ForgeThreadExecutor executor, FakeForgeChunkSource chunkSource) {
        this.executor = executor;
        this.chunkSource = chunkSource;
    }

    @Override
    public boolean isChunkInVanillaViewRange(ForgePlayerSession session, int cx, int cz) {
        executor.assertServerThread("FakeVanillaStateBridge.isChunkInVanillaViewRange");
        int dist = Math.max(Math.abs(cx - session.chunkX()), Math.abs(cz - session.chunkZ()));
        return dist <= session.viewDistance() + 1;
    }

    @Override
    public boolean isChunkLoadedAndTicking(String dimensionId, int cx, int cz) {
        executor.assertServerThread("FakeVanillaStateBridge.isChunkLoadedAndTicking");
        return chunkSource.checkAvailability(dimensionId, cx, cz).isReady();
    }

    @Override
    public boolean hasSentChunkInCurrentGeneration(PlayerSessionKey sessionKey, int cx, int cz) {
        executor.assertServerThread("FakeVanillaStateBridge.hasSentChunkInCurrentGeneration");
        return sentCoordsInCurGen.getOrDefault(sessionKey, Set.of())
                .contains(PlayerChunkQueue.ChunkTask.pack(cx, cz));
    }

    @Override
    public void recordAdapterQueued(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken) {
        executor.assertServerThread("FakeVanillaStateBridge.recordAdapterQueued");
        auditEvents.add("QUEUED:" + dispatchToken + ":" + cx + "," + cz);
    }

    @Override
    public void recordAdapterCommitted(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken) {
        executor.assertServerThread("FakeVanillaStateBridge.recordAdapterCommitted");
        sentCoordsInCurGen.computeIfAbsent(sessionKey, k -> new HashSet<>())
                .add(PlayerChunkQueue.ChunkTask.pack(cx, cz));
        auditEvents.add("COMMITTED:" + dispatchToken + ":" + cx + "," + cz);
    }

    @Override
    public void recordAdapterSettled(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken, boolean success) {
        executor.assertServerThread("FakeVanillaStateBridge.recordAdapterSettled");
        auditEvents.add((success ? "SETTLED_OK:" : "SETTLED_FAIL:") + dispatchToken);
    }

    @Override
    public void recordAdapterCancelled(PlayerSessionKey sessionKey, int cx, int cz, long dispatchToken, String reason) {
        executor.assertServerThread("FakeVanillaStateBridge.recordAdapterCancelled");
        auditEvents.add("CANCELLED:" + dispatchToken + ":" + reason);
    }

    @Override
    public boolean passThroughVanillaChunk(ForgePlayerSession session, int cx, int cz, String reason) {
        executor.assertServerThread("FakeVanillaStateBridge.passThroughVanillaChunk");
        if (failPassThrough || !session.isConnectionOpen()) return false;
        sentCoordsInCurGen.computeIfAbsent(session.sessionKey(), k -> new HashSet<>())
                .add(PlayerChunkQueue.ChunkTask.pack(cx, cz));
        vanillaBypassedChunks.add(session.sessionKey().connectionEpoch() + ":" + cx + "," + cz + ":" + reason);
        return true;
    }

    @Override
    public boolean passThroughVanillaForget(ForgePlayerSession session, int cx, int cz) {
        executor.assertServerThread("FakeVanillaStateBridge.passThroughVanillaForget");
        Set<Long> s = sentCoordsInCurGen.get(session.sessionKey());
        if (s != null) s.remove(PlayerChunkQueue.ChunkTask.pack(cx, cz));
        vanillaPassedForgets.add(session.sessionKey().connectionEpoch() + ":" + cx + "," + cz);
        return true;
    }

    @Override
    public void onDimensionSwitchOrRespawn(PlayerSessionKey sessionKey) {
        executor.assertServerThread("FakeVanillaStateBridge.onDimensionSwitchOrRespawn");
        sentCoordsInCurGen.remove(sessionKey);
    }

    @Override
    public void clearSessionState(PlayerSessionKey sessionKey) {
        executor.assertServerThread("FakeVanillaStateBridge.clearSessionState");
        sentCoordsInCurGen.remove(sessionKey);
    }
}
