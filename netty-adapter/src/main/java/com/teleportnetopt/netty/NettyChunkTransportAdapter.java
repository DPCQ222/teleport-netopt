package com.teleportnetopt.netty;

import com.teleportnetopt.core.AsyncDispatchTracker;
import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.core.PlayerChunkQueue;
import com.teleportnetopt.core.PlayerSessionKey;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;

import java.nio.channels.ClosedChannelException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Netty Adapter Layer (separate from pure Java Core — Core has ZERO io.netty imports).
 *
 * Bridges FairChunkScheduler.DispatchTransport to real Netty 4.1.x Channel public APIs ONLY:
 * - Channel.isOpen() / Channel.isActive()
 * - Channel.isWritable() / Channel.bytesBeforeUnwritable()
 * - Channel.write() / Channel.writeAndFlush() / ChannelFuture.addListener()
 *
 * Never accesses Netty private/unsafe internals (no channel.unsafe().outboundBuffer()).
 */
public final class NettyChunkTransportAdapter implements FairChunkScheduler.DispatchTransport {

    private final AsyncDispatchTracker tracker;
    private final Map<PlayerSessionKey, Channel> channels = new HashMap<>();
    private final boolean flushOnWrite;

    public NettyChunkTransportAdapter(AsyncDispatchTracker tracker, boolean flushOnWrite) {
        this.tracker = Objects.requireNonNull(tracker, "tracker");
        this.flushOnWrite = flushOnWrite;
    }

    public void bindChannel(PlayerSessionKey sessionKey, Channel channel) {
        channels.put(Objects.requireNonNull(sessionKey), Objects.requireNonNull(channel));
    }

    public void unbindChannel(PlayerSessionKey sessionKey) {
        channels.remove(sessionKey);
    }

    public Channel channelOf(PlayerSessionKey sessionKey) {
        return channels.get(sessionKey);
    }

    /**
     * Synchronizes Core player backpressure state from real Netty public Channel.isWritable().
     * Called on the server main thread prior to drainTick().
     */
    public void syncBackpressureFromChannel(FairChunkScheduler.PlayerState player) {
        Channel ch = channels.get(player.sessionKey);
        if (ch == null || !ch.isOpen() || !ch.isActive()) {
            return;
        }
        if (!ch.isWritable()) {
            player.netState = FairChunkScheduler.NetState.NET_PAUSED;
        } else if (player.netState == FairChunkScheduler.NetState.NET_PAUSED) {
            player.netState = FairChunkScheduler.NetState.NET_HEALTHY;
        }
    }

    @Override
    public boolean isConnectionOpen(FairChunkScheduler.PlayerState player) {
        Channel ch = channels.get(player.sessionKey);
        return ch != null && ch.isOpen() && ch.isActive();
    }

    @Override
    public boolean isChannelWritable(FairChunkScheduler.PlayerState player) {
        Channel ch = channels.get(player.sessionKey);
        return ch != null && ch.isWritable();
    }

    @Override
    public FairChunkScheduler.DispatchOutcome dispatch(
            FairChunkScheduler.PlayerState player, PlayerChunkQueue.ChunkTask task) {
        Channel ch = channels.get(player.sessionKey);
        if (ch == null || !ch.isOpen() || !ch.isActive()) {
            return FairChunkScheduler.DispatchOutcome.CHANNEL_CLOSED;
        }
        if (!ch.isWritable()) {
            return FairChunkScheduler.DispatchOutcome.CHANNEL_UNWRITABLE;
        }

        // Allocate a real Netty ByteBuf sized to the task payload (capped at 2 MiB for test safety)
        int payloadLen = (int) Math.min(task.estimatedPayloadBytes, 2L * 1024L * 1024L);
        ByteBuf buf = Unpooled.buffer(payloadLen);
        buf.writeZero(payloadLen);

        try {
            ChannelFuture future = flushOnWrite ? ch.writeAndFlush(buf) : ch.write(buf);
            // If Netty failed the write synchronously inside the pipeline (e.g. outbound handler threw or channel closed),
            // do NOT report ACCEPTED and do NOT attach an async failure listener — let Core roll back the reservation cleanly.
            if (future.isDone() && !future.isSuccess()) {
                if (buf.refCnt() > 0) {
                    buf.release();
                }
                Throwable cause = future.cause();
                if (cause instanceof ClosedChannelException) {
                    return FairChunkScheduler.DispatchOutcome.CHANNEL_CLOSED;
                }
                return FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
            }
            final PlayerSessionKey sessionKey = player.sessionKey;
            final long token = task.dispatchToken;
            future.addListener((ChannelFuture f) -> {
                if (f.isSuccess()) {
                    tracker.postFutureSuccess(sessionKey, token);
                } else {
                    Throwable cause = f.cause();
                    String msg = (cause == null) ? "ChannelFuture failed" : cause.getClass().getSimpleName() + ": " + cause.getMessage();
                    tracker.postFutureFailure(sessionKey, token, msg);
                }
            });
            return FairChunkScheduler.DispatchOutcome.ACCEPTED;
        } catch (RuntimeException ex) {
            if (buf.refCnt() > 0) {
                buf.release();
            }
            return FairChunkScheduler.DispatchOutcome.SYNC_WRITE_EXCEPTION;
        }
    }
}
