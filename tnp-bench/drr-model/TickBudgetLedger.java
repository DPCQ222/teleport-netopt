package drrmodel;

/**
 * Single shared tick budget ledger supporting explicit 2-phase reserve -> finalize / release
 * transaction semantics (P0-02) across Tier-2, P0, P1, P2, and Work-Conserving passes.
 *
 * Guarantees:
 * - No pass holds a stale primitive copy of globalBytesLeft or globalChunksLeft.
 * - Budgets can never go negative (enforces I5, I6).
 * - At most one active reservation at a time on the single server main thread.
 * - Reserved bytes/chunks are held until finalized (on CHANNEL_ACCEPTED) or released (on sync reject/exception).
 */
public final class TickBudgetLedger {

    public enum Stage {
        TIER2,
        P0,
        P1,
        P2,
        WORK_CONSERVING
    }

    public static final class BudgetReservation {
        public final long bytes;
        public final int chunks;
        public final Stage stage;
        public final boolean tier1;
        public final boolean tier2;
        public final long tier2OverrunBytes;
        private boolean settled;

        BudgetReservation(long bytes, int chunks, Stage stage, boolean tier1, boolean tier2, long tier2OverrunBytes) {
            this.bytes = bytes;
            this.chunks = chunks;
            this.stage = stage;
            this.tier1 = tier1;
            this.tier2 = tier2;
            this.tier2OverrunBytes = tier2OverrunBytes;
        }

        public boolean isSettled() { return settled; }
    }

    private final long tickGlobalBudgetBytes;
    private final int tickGlobalBudgetChunks;
    private final long debtRepaidThisTick;
    private final long initialAvailBytes;
    private final int initialAvailChunks;

    private long bytesLeft;
    private int chunksLeft;

    private long bytesConsumed;
    private int chunksConsumed;

    private long bytesP0, bytesP1, bytesP2, bytesWorkConserving, bytesTier2;
    private int chunksP0, chunksP1, chunksP2, chunksWorkConserving, chunksTier2;

    private long tier2OverrunBytes;
    private boolean tier2Committed;
    private boolean oversizedCommitted;

    private BudgetReservation activeReservation;

    public TickBudgetLedger(long tickGlobalBudgetBytes, int tickGlobalBudgetChunks, long debtRepaidThisTick) {
        if (tickGlobalBudgetBytes < 0 || tickGlobalBudgetChunks < 0 || debtRepaidThisTick < 0) {
            throw new IllegalArgumentException("Negative ledger initialization parameter");
        }
        if (debtRepaidThisTick > tickGlobalBudgetBytes) {
            throw new IllegalArgumentException("debtRepaidThisTick exceeds tickGlobalBudgetBytes");
        }
        this.tickGlobalBudgetBytes = tickGlobalBudgetBytes;
        this.tickGlobalBudgetChunks = tickGlobalBudgetChunks;
        this.debtRepaidThisTick = debtRepaidThisTick;
        this.initialAvailBytes = tickGlobalBudgetBytes - debtRepaidThisTick;
        this.initialAvailChunks = tickGlobalBudgetChunks;
        this.bytesLeft = this.initialAvailBytes;
        this.chunksLeft = this.initialAvailChunks;
    }

    public boolean hasActiveReservation() {
        return activeReservation != null;
    }

    public boolean canDispatch(long bytes, int chunks) {
        return activeReservation == null
                && bytes >= 0 && chunks >= 0
                && bytesLeft >= bytes && chunksLeft >= chunks;
    }

    public boolean canReserveTier1(long bytes) {
        return !oversizedCommitted && canDispatch(bytes, 1);
    }

    public boolean canConsumeTier2(long packetBytes) {
        return activeReservation == null
                && !tier2Committed
                && !oversizedCommitted
                && debtRepaidThisTick == 0
                && bytesConsumed == 0
                && chunksConsumed == 0
                && chunksLeft >= 1
                && packetBytes > tickGlobalBudgetBytes;
    }

    /** Phase 1 (RESERVED): Locks budget prior to sink.dispatch(). Reversible via releaseReservation(). */
    public BudgetReservation reserveNormalOrTier1(long bytes, int chunks, Stage stage, boolean tier1) {
        if (stage == Stage.TIER2) {
            throw new IllegalArgumentException("Use reserveTier2() for Tier-2");
        }
        if (tier1 ? !canReserveTier1(bytes) : !canDispatch(bytes, chunks)) {
            throw new IllegalStateException("Cannot reserve budget: bytes=" + bytes + ", chunks=" + chunks
                    + ", left=(" + bytesLeft + "," + chunksLeft + "), oversized=" + oversizedCommitted);
        }
        this.bytesLeft -= bytes;
        this.chunksLeft -= chunks;
        BudgetReservation res = new BudgetReservation(bytes, chunks, stage, tier1, false, 0L);
        this.activeReservation = res;
        return res;
    }

    /** Phase 1 (RESERVED): Locks Tier-2 tick exclusivity prior to sink.dispatch(). Reversible via releaseReservation(). */
    public BudgetReservation reserveTier2(long packetBytes) {
        if (!canConsumeTier2(packetBytes)) {
            throw new IllegalStateException("Cannot reserve Tier-2 for packetBytes=" + packetBytes);
        }
        long overrun = packetBytes - tickGlobalBudgetBytes;
        this.bytesLeft = 0;
        this.chunksLeft -= 1;
        BudgetReservation res = new BudgetReservation(packetBytes, 1, Stage.TIER2, false, true, overrun);
        this.activeReservation = res;
        return res;
    }

    /** Phase 2a (RELEASE_RESERVATION): Restores locked budget when sync dispatch is rejected or throws. */
    public void releaseReservation(BudgetReservation res) {
        if (res == null || res.settled) {
            return;
        }
        if (this.activeReservation != res) {
            throw new IllegalStateException("Mismatched active reservation on release");
        }
        if (res.tier2) {
            this.bytesLeft = this.initialAvailBytes;
            this.chunksLeft += 1;
        } else {
            this.bytesLeft += res.bytes;
            this.chunksLeft += res.chunks;
        }
        res.settled = true;
        this.activeReservation = null;
    }

    /**
     * Phase 2b (COMMITTED): Infallible pure-memory finalization after CHANNEL_ACCEPTED.
     * Cannot fail due to business validation because all checks completed before reserve().
     */
    public long finalizeReservation(BudgetReservation res) {
        if (res == null || res.settled || this.activeReservation != res) {
            throw new IllegalStateException("Invalid reservation on finalize");
        }
        this.bytesConsumed += res.bytes;
        this.chunksConsumed += res.chunks;
        if (res.tier2) {
            this.bytesTier2 += res.bytes;
            this.chunksTier2 += res.chunks;
            this.tier2OverrunBytes = res.tier2OverrunBytes;
            this.tier2Committed = true;
            this.oversizedCommitted = true;
        } else {
            switch (res.stage) {
                case P0 -> { bytesP0 += res.bytes; chunksP0 += res.chunks; }
                case P1 -> { bytesP1 += res.bytes; chunksP1 += res.chunks; }
                case P2 -> { bytesP2 += res.bytes; chunksP2 += res.chunks; }
                case WORK_CONSERVING -> { bytesWorkConserving += res.bytes; chunksWorkConserving += res.chunks; }
                default -> throw new AssertionError("Unexpected stage: " + res.stage);
            }
            if (res.tier1) {
                this.oversizedCommitted = true;
            }
        }
        res.settled = true;
        this.activeReservation = null;
        return res.tier2OverrunBytes;
    }

    public long tickGlobalBudgetBytes() { return tickGlobalBudgetBytes; }
    public int tickGlobalBudgetChunks() { return tickGlobalBudgetChunks; }
    public long debtRepaidThisTick() { return debtRepaidThisTick; }
    public long initialAvailBytes() { return initialAvailBytes; }
    public int initialAvailChunks() { return initialAvailChunks; }
    public long bytesLeft() { return bytesLeft; }
    public int chunksLeft() { return chunksLeft; }
    public long bytesConsumed() { return bytesConsumed; }
    public int chunksConsumed() { return chunksConsumed; }
    public long bytesP0() { return bytesP0; }
    public long bytesP1() { return bytesP1; }
    public long bytesP2() { return bytesP2; }
    public long bytesWorkConserving() { return bytesWorkConserving; }
    public long bytesTier2() { return bytesTier2; }
    public int chunksP0() { return chunksP0; }
    public int chunksP1() { return chunksP1; }
    public int chunksP2() { return chunksP2; }
    public int chunksWorkConserving() { return chunksWorkConserving; }
    public int chunksTier2() { return chunksTier2; }
    public long tier2OverrunBytes() { return tier2OverrunBytes; }
    public boolean isTier2Committed() { return tier2Committed; }
    public boolean isOversizedCommitted() { return oversizedCommitted; }
}
