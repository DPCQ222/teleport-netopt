package drrmodel;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable connection-scoped player session identity: (playerUuid, connectionEpoch).
 *
 * Fixes P1 (Player Connection Session Identity):
 * - Same player UUID reconnecting receives a strictly greater connectionEpoch.
 * - Disconnect, Forget, and async ChannelFuture callbacks target an exact PlayerSessionKey,
 *   so late callbacks from an old connection can NEVER mutate a newer connection for the same UUID.
 */
public final class PlayerSessionKey {

    public final UUID playerUuid;
    public final long connectionEpoch;

    public PlayerSessionKey(UUID playerUuid, long connectionEpoch) {
        this.playerUuid = Objects.requireNonNull(playerUuid, "playerUuid");
        if (connectionEpoch <= 0) {
            throw new IllegalArgumentException("connectionEpoch must be > 0");
        }
        this.connectionEpoch = connectionEpoch;
    }

    public static PlayerSessionKey of(String stableSeed, long connectionEpoch) {
        return new PlayerSessionKey(UUID.nameUUIDFromBytes(stableSeed.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                connectionEpoch);
    }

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
