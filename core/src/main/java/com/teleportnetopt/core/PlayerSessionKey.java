package com.teleportnetopt.core;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable connection-scoped player session identity: (playerUuid, connectionEpoch).
 * Pure Java 17 — zero Minecraft / Forge / Netty dependencies.
 */
public final class PlayerSessionKey {

    private final UUID playerUuid;
    private final long connectionEpoch;

    public PlayerSessionKey(UUID playerUuid, long connectionEpoch) {
        this.playerUuid = Objects.requireNonNull(playerUuid, "playerUuid");
        if (connectionEpoch <= 0L) {
            throw new IllegalArgumentException("connectionEpoch must be > 0");
        }
        this.connectionEpoch = connectionEpoch;
    }

    public static PlayerSessionKey fromSeed(String stableSeed, long connectionEpoch) {
        return new PlayerSessionKey(
                UUID.nameUUIDFromBytes(stableSeed.getBytes(StandardCharsets.UTF_8)),
                connectionEpoch);
    }

    public UUID playerUuid() { return playerUuid; }
    public long connectionEpoch() { return connectionEpoch; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PlayerSessionKey that)) return false;
        return connectionEpoch == that.connectionEpoch && playerUuid.equals(that.playerUuid);
    }

    @Override
    public int hashCode() {
        return 31 * playerUuid.hashCode() + Long.hashCode(connectionEpoch);
    }

    @Override
    public String toString() {
        return playerUuid.toString().substring(0, 8) + "#e" + connectionEpoch;
    }
}
