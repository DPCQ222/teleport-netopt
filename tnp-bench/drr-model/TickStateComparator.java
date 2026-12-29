package drrmodel;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * P1-07: Tick-by-tick differential testing contract between ReferenceScheduler and future
 * production com.teleportnetopt.core.FairChunkScheduler.
 *
 * Any Core implementation can emit TickSnapshot after each tick and assert exact field-by-field
 * equivalence against ReferenceScheduler via assertTickEquals().
 */
public final class TickStateComparator {

    public record PlayerTickSnapshot(
            String playerName,
            String netState,
            long quantumBytes,
            int quantumChunks,
            long byteDeficit,
            long byteDebt,
            int chunkDeficit,
            int queuedChunks,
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
            List<Long> committedTokensInOrder,
            Map<String, PlayerTickSnapshot> players
    ) {}

    private TickStateComparator() {}

    public static void assertTickEquals(TickSnapshot expected, TickSnapshot actual) {
        String prefix = "Differential mismatch at T" + expected.tick() + ": ";
        assertEq(prefix + "tick", expected.tick(), actual.tick());
        assertEq(prefix + "bgBytes", expected.bgBytes(), actual.bgBytes());
        assertEq(prefix + "gcChunks", expected.gcChunks(), actual.gcChunks());
        assertEq(prefix + "bpEffBytes", expected.bpEffBytes(), actual.bpEffBytes());
        assertEq(prefix + "globalDebtBefore", expected.globalDebtBefore(), actual.globalDebtBefore());
        assertEq(prefix + "debtRepaid", expected.debtRepaid(), actual.debtRepaid());
        assertEq(prefix + "globalDebtAfter", expected.globalDebtAfter(), actual.globalDebtAfter());
        assertEq(prefix + "bytesConsumed", expected.bytesConsumed(), actual.bytesConsumed());
        assertEq(prefix + "chunksConsumed", expected.chunksConsumed(), actual.chunksConsumed());
        assertEq(prefix + "bytesLeft", expected.bytesLeft(), actual.bytesLeft());
        assertEq(prefix + "chunksLeft", expected.chunksLeft(), actual.chunksLeft());
        assertEq(prefix + "tier2Committed", expected.tier2Committed(), actual.tier2Committed());
        assertEq(prefix + "oversizedCommitted", expected.oversizedCommitted(), actual.oversizedCommitted());
        assertEq(prefix + "committedTokensInOrder", expected.committedTokensInOrder(), actual.committedTokensInOrder());
        assertEq(prefix + "playerKeys", expected.players().keySet(), actual.players().keySet());

        for (String name : expected.players().keySet()) {
            PlayerTickSnapshot expP = expected.players().get(name);
            PlayerTickSnapshot actP = actual.players().get(name);
            assertEq(prefix + "player[" + name + "]", expP, actP);
        }
    }

    private static void assertEq(String field, Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(field + " expected=" + expected + ", actual=" + actual);
        }
    }
}
