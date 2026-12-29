package com.teleportnetopt.forge.player;

import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-Thread-owned registry binding ForgePlayerSession <-> Core FairChunkScheduler.PlayerState.
 * Guarantees each reconnect gets a unique (UUID, connectionEpoch) and isolates old connections cleanly.
 */
public final class ForgePlayerSessionRegistry {

    public static final class SessionBinding {
        public final ForgePlayerSession session;
        public final FairChunkScheduler.PlayerState coreState;

        public SessionBinding(ForgePlayerSession session, FairChunkScheduler.PlayerState coreState) {
            this.session = session;
            this.coreState = coreState;
        }
    }

    private final ForgeThreadExecutor executor;
    private final Map<PlayerSessionKey, SessionBinding> byKey = new LinkedHashMap<>();
    private final Map<UUID, PlayerSessionKey> activeByUuid = new LinkedHashMap<>();

    public ForgePlayerSessionRegistry(ForgeThreadExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    public SessionBinding register(ForgePlayerSession session) {
        executor.assertServerThread("SessionRegistry.register");
        Objects.requireNonNull(session, "session");
        PlayerSessionKey key = session.sessionKey();
        if (byKey.containsKey(key)) {
            throw new IllegalStateException("Duplicate PlayerSessionKey registration: " + key);
        }
        FairChunkScheduler.PlayerState coreState = new FairChunkScheduler.PlayerState(key, session.playerName());
        coreState.chunkX = session.chunkX();
        coreState.chunkZ = session.chunkZ();
        coreState.currentGeneration = session.currentGeneration();
        SessionBinding binding = new SessionBinding(session, coreState);
        byKey.put(key, binding);
        activeByUuid.put(key.playerUuid(), key);
        return binding;
    }

    public SessionBinding get(PlayerSessionKey key) {
        executor.assertServerThread("SessionRegistry.get");
        return byKey.get(key);
    }

    public SessionBinding remove(PlayerSessionKey key) {
        executor.assertServerThread("SessionRegistry.remove");
        SessionBinding removed = byKey.remove(key);
        if (removed != null) {
            PlayerSessionKey current = activeByUuid.get(key.playerUuid());
            if (key.equals(current)) {
                activeByUuid.remove(key.playerUuid());
            }
        }
        return removed;
    }

    public List<FairChunkScheduler.PlayerState> snapshotCoreRoster() {
        executor.assertServerThread("SessionRegistry.snapshotCoreRoster");
        List<FairChunkScheduler.PlayerState> out = new ArrayList<>(byKey.size());
        for (SessionBinding b : byKey.values()) {
            b.coreState.chunkX = b.session.chunkX();
            b.coreState.chunkZ = b.session.chunkZ();
            b.coreState.currentGeneration = b.session.currentGeneration();
            out.add(b.coreState);
        }
        return out;
    }

    public List<SessionBinding> snapshotBindings() {
        executor.assertServerThread("SessionRegistry.snapshotBindings");
        return new ArrayList<>(byKey.values());
    }

    public int activeSessionCount() {
        executor.assertServerThread("SessionRegistry.activeSessionCount");
        return byKey.size();
    }

    public void clearAll() {
        executor.assertServerThread("SessionRegistry.clearAll");
        byKey.clear();
        activeByUuid.clear();
    }
}
