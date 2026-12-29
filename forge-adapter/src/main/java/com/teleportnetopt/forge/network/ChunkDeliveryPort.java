package com.teleportnetopt.forge.network;

import com.teleportnetopt.core.PlayerSessionKey;
import com.teleportnetopt.forge.chunk.PreparedChunkPacket;

/**
 * Abstract delivery boundary bridging ForgeDispatchCoordinator to Netty Adapter / Connection.send().
 * Checks connection/backpressure via public APIs and forwards async ChannelPromise completions back via callback.
 */
public interface ChunkDeliveryPort {

    enum DeliveryResult {
        ACCEPTED,
        CHANNEL_UNWRITABLE,
        CHANNEL_CLOSED,
        SYNC_WRITE_EXCEPTION,
        ADAPTER_UNAVAILABLE
    }

    interface CompletionCallback {
        void onSuccess();

        void onFailure(String reason);
    }

    boolean isAvailable();

    boolean isConnectionOpen(PlayerSessionKey sessionKey);

    boolean isChannelWritable(PlayerSessionKey sessionKey);

    /**
     * Submits an already-built PreparedChunkPacket to the outbound network pipeline.
     * Contract:
     *   - If DeliveryResult != ACCEPTED, completionCallback MUST NOT be invoked.
     *   - If DeliveryResult == ACCEPTED, completionCallback MAY be invoked asynchronously on a Netty EventLoop thread.
     */
    DeliveryResult deliver(PlayerSessionKey sessionKey, long dispatchToken,
                           PreparedChunkPacket packet, CompletionCallback completionCallback);
}
