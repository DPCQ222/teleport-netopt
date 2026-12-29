package drrmodel;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * P1 (Section 9): Tick-by-tick differential testing engine between ReferenceScheduler and Core.
 *
 * Compares on EVERY tick:
 * - globalByteDebt, bytesLeft, chunksLeft, tier2Committed, oversizedCommitted
 * - Per-session: netState (incl. NET_PAUSED), byteDeficit, chunkDeficit, byteDebt,
 *                queueTokenOrder, committedTokens, inFlightTokenStates
 *
 * On mismatch, emits a full structured diagnostic report containing:
 * 1. First mismatch tick
 * 2. Mismatch field
 * 3. Core actual value
 * 4. Reference expected value
 * 5. Tick input events
 * 6. Full previous tick snapshot
 */
public final class TickStateComparator {

    public record PlayerTickSnapshot(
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
            Map<Long, AsyncDispatchTracker.TaskState> inFlightTokenStates,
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
            Map<PlayerSessionKey, PlayerTickSnapshot> players
    ) {}

    public static final class DifferentialMismatchException extends AssertionError {
        private static final long serialVersionUID = 1L;
        public final int firstMismatchTick;
        public final String mismatchField;
        public final transient Object referenceExpected;
        public final transient Object coreActual;
        public final transient List<String> tickInputEvents;
        public final transient TickSnapshot previousTickSnapshot;

        public DifferentialMismatchException(int tick, String field, Object expected, Object actual,
                                             List<String> inputEvents, TickSnapshot prevSnapshot) {
            super(format(tick, field, expected, actual, inputEvents, prevSnapshot));
            this.firstMismatchTick = tick;
            this.mismatchField = field;
            this.referenceExpected = expected;
            this.coreActual = actual;
            this.tickInputEvents = inputEvents;
            this.previousTickSnapshot = prevSnapshot;
        }

        private static String format(int tick, String field, Object expected, Object actual,
                                     List<String> inputEvents, TickSnapshot prev) {
            return "DIFFERENTIAL MISMATCH DETECTED\n"
                    + "  firstMismatchTick : " + tick + "\n"
                    + "  mismatchField     : " + field + "\n"
                    + "  referenceExpected : " + expected + "\n"
                    + "  coreActual        : " + actual + "\n"
                    + "  tickInputEvents   : " + inputEvents + "\n"
                    + "  previousTickState : " + (prev == null ? "<none (Tick 1)>" : prev);
        }
    }

    private TickStateComparator() {}

    public static void assertTickEquals(TickSnapshot expectedRef, TickSnapshot actualCore,
                                        TickSnapshot previousRefSnapshot) {
        int t = expectedRef.tick();
        List<String> inEv = expectedRef.inputEvents();

        check(t, "tick", expectedRef.tick(), actualCore.tick(), inEv, previousRefSnapshot);
        check(t, "bgBytes", expectedRef.bgBytes(), actualCore.bgBytes(), inEv, previousRefSnapshot);
        check(t, "gcChunks", expectedRef.gcChunks(), actualCore.gcChunks(), inEv, previousRefSnapshot);
        check(t, "bpEffBytes", expectedRef.bpEffBytes(), actualCore.bpEffBytes(), inEv, previousRefSnapshot);
        check(t, "globalDebtBefore", expectedRef.globalDebtBefore(), actualCore.globalDebtBefore(), inEv, previousRefSnapshot);
        check(t, "debtRepaid", expectedRef.debtRepaid(), actualCore.debtRepaid(), inEv, previousRefSnapshot);
        check(t, "globalByteDebt", expectedRef.globalDebtAfter(), actualCore.globalDebtAfter(), inEv, previousRefSnapshot);
        check(t, "bytesConsumed", expectedRef.bytesConsumed(), actualCore.bytesConsumed(), inEv, previousRefSnapshot);
        check(t, "chunksConsumed", expectedRef.chunksConsumed(), actualCore.chunksConsumed(), inEv, previousRefSnapshot);
        check(t, "bytesLeft", expectedRef.bytesLeft(), actualCore.bytesLeft(), inEv, previousRefSnapshot);
        check(t, "chunksLeft", expectedRef.chunksLeft(), actualCore.chunksLeft(), inEv, previousRefSnapshot);
        check(t, "tier2Committed", expectedRef.tier2Committed(), actualCore.tier2Committed(), inEv, previousRefSnapshot);
        check(t, "oversizedCommitted", expectedRef.oversizedCommitted(), actualCore.oversizedCommitted(), inEv, previousRefSnapshot);
        check(t, "committedTokensInOrder", expectedRef.committedTokensInOrder(), actualCore.committedTokensInOrder(), inEv, previousRefSnapshot);
        check(t, "playerSessionKeys", expectedRef.players().keySet(), actualCore.players().keySet(), inEv, previousRefSnapshot);

        for (PlayerSessionKey key : expectedRef.players().keySet()) {
            PlayerTickSnapshot exp = expectedRef.players().get(key);
            PlayerTickSnapshot act = actualCore.players().get(key);
            String p = "player[" + key + "].";
            check(t, p + "netState", exp.netState(), act.netState(), inEv, previousRefSnapshot);
            check(t, p + "quantumBytes", exp.quantumBytes(), act.quantumBytes(), inEv, previousRefSnapshot);
            check(t, p + "quantumChunks", exp.quantumChunks(), act.quantumChunks(), inEv, previousRefSnapshot);
            check(t, p + "byteDeficit", exp.byteDeficit(), act.byteDeficit(), inEv, previousRefSnapshot);
            check(t, p + "byteDebt", exp.byteDebt(), act.byteDebt(), inEv, previousRefSnapshot);
            check(t, p + "chunkDeficit", exp.chunkDeficit(), act.chunkDeficit(), inEv, previousRefSnapshot);
            check(t, p + "queueTokenOrder", exp.queueTokenOrder(), act.queueTokenOrder(), inEv, previousRefSnapshot);
            check(t, p + "committedTokensThisTick", exp.committedTokensThisTick(), act.committedTokensThisTick(), inEv, previousRefSnapshot);
            check(t, p + "inFlightTokenStates", exp.inFlightTokenStates(), act.inFlightTokenStates(), inEv, previousRefSnapshot);
            check(t, p + "inFlightChunkBytes", exp.inFlightChunkBytes(), act.inFlightChunkBytes(), inEv, previousRefSnapshot);
            check(t, p + "totalSentBytes", exp.totalSentBytes(), act.totalSentBytes(), inEv, previousRefSnapshot);
            check(t, p + "totalSentChunks", exp.totalSentChunks(), act.totalSentChunks(), inEv, previousRefSnapshot);
        }
    }

    public static void assertSequenceEquals(List<TickSnapshot> referenceRun, List<TickSnapshot> coreRun) {
        if (referenceRun.size() != coreRun.size()) {
            throw new DifferentialMismatchException(
                    Math.min(referenceRun.size(), coreRun.size()) + 1,
                    "sequenceLength", referenceRun.size(), coreRun.size(),
                    List.of(), referenceRun.isEmpty() ? null : referenceRun.get(referenceRun.size() - 1));
        }
        TickSnapshot prev = null;
        for (int i = 0; i < referenceRun.size(); i++) {
            TickSnapshot ref = referenceRun.get(i);
            TickSnapshot core = coreRun.get(i);
            assertTickEquals(ref, core, prev);
            prev = ref;
        }
    }

    private static void check(int tick, String field, Object expected, Object actual,
                              List<String> inEv, TickSnapshot prev) {
        if (!Objects.equals(expected, actual)) {
            throw new DifferentialMismatchException(tick, field, expected, actual, inEv, prev);
        }
    }
}
