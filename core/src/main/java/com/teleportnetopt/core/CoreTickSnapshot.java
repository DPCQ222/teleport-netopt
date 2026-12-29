package com.teleportnetopt.core;

import java.util.List;
import java.util.Map;

/**
 * Immutable tick-level and per-session state snapshots emitted by FairChunkScheduler
 * for tick-by-tick differential testing against drrmodel.ReferenceScheduler.
 * Pure Java 17 — zero external dependencies.
 */
public final class CoreTickSnapshot {

    public record PlayerSnapshot(
            PlayerSessionKey sessionKey,
            String displayName,
            String netState,
            long quantumBytes,
            int quantumChunks,
            long byteDeficit,
            long byteDebt,
            int chunkDeficit,
            List<Long> queueTokenOrder,
            List<Long> committedTokensThisTick,
            Map<Long, String> inFlightTokenStates,
            long inFlightChunkBytes,
            long totalSentBytes,
            int totalSentChunks
    ) {}

    public record TickSnapshot(
            int tick,
            long bgBytes,
            int gcChunks,
            long bpEffBytes,
            long globalDebtBefore,
            long debtRepaid,
            long globalDebtAfter,
            long bytesConsumed,
            int chunksConsumed,
            long bytesLeft,
            int chunksLeft,
            boolean tier2Committed,
            boolean oversizedCommitted,
            List<String> inputEvents,
            List<Long> committedTokensInOrder,
            Map<PlayerSessionKey, PlayerSnapshot> players
    ) {}

    private CoreTickSnapshot() {}
}
