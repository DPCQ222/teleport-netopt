package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.chunk.PreparedChunkPacket;
import com.teleportnetopt.forge.network.ChunkDeliveryPort;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Controllable delivery port simulating Netty Channel state, deferred async promises, and sync faults. */
public final class FakeChunkDeliveryPort implements ChunkDeliveryPort {

    public record PendingDelivery(
            PlayerSessionKey sessionKey,
            long dispatchToken,
            PreparedChunkPacket packet,
            CompletionCallback callback
    ) {}

    private volatile boolean available = true;
    private final Set<PlayerSessionKey> openChannels = new HashSet<>();
    private final Map<PlayerSessionKey, Boolean> writableBySession = new HashMap<>();
    private final Set<PlayerSessionKey> failNextSyncWrite = new HashSet<>();
    private final Deque<PendingDelivery> pendingDeliveries = new ArrayDeque<>();
    public final List<PreparedChunkPacket> deliveredPackets = new ArrayList<>();
    private boolean autoCompleteImmediately = false;

    public void setAvailable(boolean available) { this.available = available; }
    public void setAutoCompleteImmediately(boolean auto) { this.autoCompleteImmediately = auto; }

    public void openChannel(PlayerSessionKey key) {
        openChannels.add(key);
        writableBySession.put(key, true);
    }

    public void closeChannel(PlayerSessionKey key) {
        openChannels.remove(key);
        writableBySession.put(key, false);
    }

    public void setWritable(PlayerSessionKey key, boolean writable) {
        writableBySession.put(key, writable);
    }

    public void failNextSyncWriteFor(PlayerSessionKey key) {
        failNextSyncWrite.add(key);
    }

    @Override public boolean isAvailable() { return available; }
    @Override public boolean isConnectionOpen(PlayerSessionKey key) { return openChannels.contains(key); }
    @Override public boolean isChannelWritable(PlayerSessionKey key) { return writableBySession.getOrDefault(key, false); }

    @Override
    public DeliveryResult deliver(PlayerSessionKey sessionKey, long dispatchToken,
                                  PreparedChunkPacket packet, CompletionCallback completionCallback) {
        if (!available) return DeliveryResult.ADAPTER_UNAVAILABLE;
        if (!openChannels.contains(sessionKey)) return DeliveryResult.CHANNEL_CLOSED;
        if (!writableBySession.getOrDefault(sessionKey, false)) return DeliveryResult.CHANNEL_UNWRITABLE;
        if (failNextSyncWrite.remove(sessionKey)) return DeliveryResult.SYNC_WRITE_EXCEPTION;

        deliveredPackets.add(packet);
        if (autoCompleteImmediately) {
            completionCallback.onSuccess();
        } else {
            synchronized (pendingDeliveries) {
                pendingDeliveries.addLast(new PendingDelivery(sessionKey, dispatchToken, packet, completionCallback));
            }
        }
        return DeliveryResult.ACCEPTED;
    }

    public int pendingCount() {
        synchronized (pendingDeliveries) { return pendingDeliveries.size(); }
    }

    public PendingDelivery pollPending() {
        synchronized (pendingDeliveries) { return pendingDeliveries.pollFirst(); }
    }

    public List<PendingDelivery> drainAllPending() {
        synchronized (pendingDeliveries) {
            List<PendingDelivery> copy = new ArrayList<>(pendingDeliveries);
            pendingDeliveries.clear();
            return copy;
        }
    }
}
