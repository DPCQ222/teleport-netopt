package drrmodel;

/**
 * Single shared tick budget ledger for all priority passes (Tier-2, P0, P1, P2, Work-Conserving).
 * Guarantees:
 * - No pass holds a stale primitive copy of globalBytesLeft or globalChunksLeft.
 * - Budgets can never go negative (enforces I5, I6).
 * - Each committed dispatch consumes budget exactly once.
 */
public final class TickBudgetLedger {

    public enum Stage {
        TIER2,
        P0,
        P1,
        P2,
        WORK_CONSERVING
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

    public boolean canDispatch(long bytes, int chunks) {
        return bytes >= 0 && chunks >= 0 && bytesLeft >= bytes && chunksLeft >= chunks;
    }

    public void consume(long bytes, int chunks, Stage stage) {
        if (stage == Stage.TIER2) {
            throw new IllegalArgumentException("Use consumeTier2() for Tier-2 dispatches");
        }
        if (!canDispatch(bytes, chunks)) {
            throw new IllegalStateException(
                    "Budget underflow: req=(" + bytes + "B, " + chunks + "c), left=("
                            + bytesLeft + "B, " + chunksLeft + "c)");
        }
        this.bytesLeft -= bytes;
        this.chunksLeft -= chunks;
        this.bytesConsumed += bytes;
        this.chunksConsumed += chunks;
        switch (stage) {
            case P0 -> { bytesP0 += bytes; chunksP0 += chunks; }
            case P1 -> { bytesP1 += bytes; chunksP1 += chunks; }
            case P2 -> { bytesP2 += bytes; chunksP2 += chunks; }
            case WORK_CONSERVING -> { bytesWorkConserving += bytes; chunksWorkConserving += chunks; }
            default -> throw new AssertionError("Unexpected stage: " + stage);
        }
    }

    /**
     * Commits a single Tier-2 super-oversized packet (packetBytes > tickGlobalBudgetBytes).
     * Requires zero prior debt repayment and zero prior consumption in this tick.
     *
     * @return overrun bytes to be added to globalByteDebt
     */
    public long consumeTier2(long packetBytes) {
        if (tier2Committed || oversizedCommitted) {
            throw new IllegalStateException("Oversized packet already committed in this tick");
        }
        if (debtRepaidThisTick != 0 || bytesConsumed != 0 || chunksConsumed != 0) {
            throw new IllegalStateException("Tier-2 illegal after debt repayment or prior dispatch");
        }
        if (chunksLeft < 1) {
            throw new IllegalStateException("No chunk budget left for Tier-2");
        }
        if (packetBytes <= tickGlobalBudgetBytes) {
            throw new IllegalArgumentException("Packet is not Tier-2: " + packetBytes + " <= " + tickGlobalBudgetBytes);
        }
        this.tier2OverrunBytes = packetBytes - tickGlobalBudgetBytes;
        this.bytesLeft = 0;
        this.chunksLeft -= 1;
        this.bytesConsumed += packetBytes;
        this.chunksConsumed += 1;
        this.bytesTier2 += packetBytes;
        this.chunksTier2 += 1;
        this.tier2Committed = true;
        this.oversizedCommitted = true;
        return this.tier2OverrunBytes;
    }

    public void markTier1Committed() {
        if (oversizedCommitted) {
            throw new IllegalStateException("Oversized packet already committed in this tick");
        }
        this.oversizedCommitted = true;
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
