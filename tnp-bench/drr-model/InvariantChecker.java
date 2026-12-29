package drrmodel;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Verifies DRR invariants I1 through I10 on every tick and every committed dispatch.
 */
public final class InvariantChecker {

    private final Set<String> committedChunkIds = new HashSet<>();
    private long cumulativeSentBytes;
    private long cumulativeBaseBudgetBytes;
    private int ticksChecked;

    public void checkSingleCommit(ReferenceScheduler.PlayerState player,
                                  ReferenceScheduler.ChunkItem chunk,
                                  long netCreditBefore,
                                  long netCreditAfter) {
        // I7: Single chunk committed at most once
        if (!committedChunkIds.add(chunk.id)) {
            throw new AssertionError("I7 violated: chunk committed more than once: " + chunk.id);
        }
        // I10: Player charged exactly once for chunk.estimatedPayloadBytes
        long expectedDelta = -chunk.estimatedPayloadBytes;
        long actualDelta = netCreditAfter - netCreditBefore;
        if (actualDelta != expectedDelta) {
            throw new AssertionError("I10 violated for " + player.name + " on " + chunk.id
                    + ": expected netCredit delta=" + expectedDelta + ", actual=" + actualDelta);
        }
        // I1, I2, I3 immediately after charge
        checkPlayerInvariants(player);
    }

    public void checkPlayerInvariants(ReferenceScheduler.PlayerState p) {
        if (p.byteDeficit < 0 || p.chunkDeficit < 0) {
            throw new AssertionError("I1 violated for " + p.name
                    + ": byteDeficit=" + p.byteDeficit + ", chunkDeficit=" + p.chunkDeficit);
        }
        if (p.byteDebt < 0) {
            throw new AssertionError("I2 violated for " + p.name + ": byteDebt=" + p.byteDebt);
        }
        if (p.byteDeficit > 0 && p.byteDebt > 0) {
            throw new AssertionError("I3 violated for " + p.name
                    + ": both byteDeficit=" + p.byteDeficit + " and byteDebt=" + p.byteDebt + " > 0");
        }
    }

    public void checkTickEnd(int tick,
                             List<ReferenceScheduler.PlayerState> players,
                             TickBudgetLedger ledger,
                             long globalDebtBefore,
                             long globalDebtAfter) {
        for (ReferenceScheduler.PlayerState p : players) {
            checkPlayerInvariants(p);
        }
        // I4: globalByteDebt >= 0
        if (globalDebtAfter < 0) {
            throw new AssertionError("I4 violated at T" + tick + ": globalByteDebt=" + globalDebtAfter);
        }
        // I5: globalBytesLeft >= 0
        if (ledger.bytesLeft() < 0) {
            throw new AssertionError("I5 violated at T" + tick + ": bytesLeft=" + ledger.bytesLeft());
        }
        // I6: globalChunksLeft >= 0
        if (ledger.chunksLeft() < 0) {
            throw new AssertionError("I6 violated at T" + tick + ": chunksLeft=" + ledger.chunksLeft());
        }
        // I8 & I9: Legal budget & debt conservation
        long bg = ledger.tickGlobalBudgetBytes();
        long sent = ledger.bytesConsumed();
        long repaid = ledger.debtRepaidThisTick();

        if (ledger.isTier2Committed()) {
            // I9: Tier-2 cannot bypass global debt guard
            if (globalDebtBefore != 0 || repaid != 0) {
                throw new AssertionError("I9 violated at T" + tick
                        + ": Tier-2 dispatched with globalDebtBefore=" + globalDebtBefore
                        + ", repaid=" + repaid);
            }
            if (ledger.chunksConsumed() != 1 || globalDebtAfter != sent - bg) {
                throw new AssertionError("I8/I9 violated at T" + tick
                        + ": Tier-2 chunks=" + ledger.chunksConsumed()
                        + ", globalDebtAfter=" + globalDebtAfter + ", expected=" + (sent - bg));
            }
        } else {
            if (sent > ledger.initialAvailBytes()) {
                throw new AssertionError("I8 violated at T" + tick
                        + ": non-Tier2 sent=" + sent + " > avail=" + ledger.initialAvailBytes());
            }
            if (ledger.chunksConsumed() > ledger.tickGlobalBudgetChunks()) {
                throw new AssertionError("I8 violated at T" + tick
                        + ": chunksConsumed=" + ledger.chunksConsumed()
                        + " > G_c=" + ledger.tickGlobalBudgetChunks());
            }
            if (globalDebtAfter != globalDebtBefore - repaid) {
                throw new AssertionError("I8 violated at T" + tick
                        + ": non-Tier2 mutated globalByteDebt unexpectedly");
            }
        }

        // Potential conservation: Y_t - D_t + D_{t-1} <= B_G(t)
        long lhs = sent - globalDebtAfter + globalDebtBefore;
        if (lhs > bg) {
            throw new AssertionError("I8 potential violated at T" + tick + ": " + lhs + " > " + bg);
        }

        cumulativeSentBytes += sent;
        cumulativeBaseBudgetBytes += bg;
        ticksChecked++;

        if (cumulativeSentBytes > cumulativeBaseBudgetBytes + globalDebtAfter) {
            throw new AssertionError("I8 cumulative bound violated at T" + tick
                    + ": cumSent=" + cumulativeSentBytes
                    + " > cumBG+D_T=" + (cumulativeBaseBudgetBytes + globalDebtAfter));
        }
    }

    public long cumulativeSentBytes() { return cumulativeSentBytes; }
    public long cumulativeBaseBudgetBytes() { return cumulativeBaseBudgetBytes; }
    public int committedChunkCount() { return committedChunkIds.size(); }
    public int ticksChecked() { return ticksChecked; }
}
