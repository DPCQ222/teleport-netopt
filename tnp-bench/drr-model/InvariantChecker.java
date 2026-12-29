package drrmodel;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Verifies DRR invariants I1 through I10 (with I10a/I10b/I10c split) on every commit and every tick.
 *
 * Fixes:
 * - P0-02: I7 checks unique per-task dispatchToken (Set<Long>), NOT permanent chunk coordinates.
 *          The same (cx, cz) coordinate can legitimately be loaded, forgotten, re-enqueued with a new token,
 *          and committed again, whereas re-committing the same dispatchToken is strictly rejected.
 * - P1-04: Tier-2 entry/exit rules are enforced as executable assertions.
 * - P1-06: Separates I10a (personal credit delta == -s), I10b (monotonic token lifecycle), and
 *          I10c (inFlightChunkBytes == exact sum of IN_FLIGHT tokens).
 */
public final class InvariantChecker {

    private final Set<Long> committedTokens = new HashSet<>();
    private long cumulativeSentBytes;
    private long cumulativeBaseBudgetBytes;
    private int ticksChecked;

    /**
     * Explicit rejection helper so FIX-02 can directly test duplicate dispatchToken rejection.
     */
    public void verifyTokenNotCommitted(long dispatchToken) {
        if (committedTokens.contains(dispatchToken)) {
            throw new IllegalStateException("I7 violated: duplicate commit attempt for dispatchToken=" + dispatchToken);
        }
    }

    public void checkSingleCommit(ReferenceScheduler.PlayerState player,
                                  ReferenceScheduler.ChunkItem chunk,
                                  long netCreditBefore,
                                  long netCreditAfter,
                                  AsyncDispatchTracker tracker) {
        // I7: Same dispatchToken committed at most once (new token for same coordinate is allowed)
        if (!committedTokens.add(chunk.dispatchToken)) {
            throw new AssertionError("I7 violated: dispatchToken committed more than once: " + chunk.dispatchToken);
        }
        // I10a: Personal credit delta == -chunk.estimatedPayloadBytes (single charge)
        long expectedDelta = -chunk.estimatedPayloadBytes;
        long actualDelta = netCreditAfter - netCreditBefore;
        if (actualDelta != expectedDelta) {
            throw new AssertionError("I10a violated for " + player.name + " on token=" + chunk.dispatchToken
                    + ": expected netCredit delta=" + expectedDelta + ", actual=" + actualDelta);
        }
        // I10b: Token must be in IN_FLIGHT immediately after L2 commit
        if (tracker != null && tracker.stateOf(chunk.dispatchToken) != AsyncDispatchTracker.TaskState.IN_FLIGHT) {
            throw new AssertionError("I10b violated: token=" + chunk.dispatchToken
                    + " state=" + tracker.stateOf(chunk.dispatchToken));
        }
        // I10c: Player's inFlightChunkBytes matches exact sum of their IN_FLIGHT tokens
        if (tracker != null) {
            checkInFlightConsistency(player, tracker);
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
        if (p.inFlightChunkBytes < 0) {
            throw new AssertionError("I10c violated for " + p.name
                    + ": negative inFlightChunkBytes=" + p.inFlightChunkBytes);
        }
    }

    public void checkInFlightConsistency(ReferenceScheduler.PlayerState p, AsyncDispatchTracker tracker) {
        long expected = tracker.expectedInFlightBytesFor(p.name);
        if (p.inFlightChunkBytes != expected) {
            throw new AssertionError("I10c violated for " + p.name
                    + ": player.inFlightChunkBytes=" + p.inFlightChunkBytes + ", trackerSum=" + expected);
        }
    }

    public void checkTickEnd(int tick,
                             List<ReferenceScheduler.PlayerState> players,
                             TickBudgetLedger ledger,
                             long globalDebtBefore,
                             long globalDebtAfter,
                             AsyncDispatchTracker tracker) {
        for (ReferenceScheduler.PlayerState p : players) {
            checkPlayerInvariants(p);
            if (tracker != null) {
                checkInFlightConsistency(p, tracker);
            }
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
        // I8 & I9 (P1-04 executable state assertions)
        long bg = ledger.tickGlobalBudgetBytes();
        long sent = ledger.bytesConsumed();
        long repaid = ledger.debtRepaidThisTick();

        if (ledger.isTier2Committed()) {
            // I9: Tier-2 cannot bypass global debt guard and must be the sole dispatch in this tick
            if (globalDebtBefore != 0 || repaid != 0) {
                throw new AssertionError("I9 violated at T" + tick
                        + ": Tier-2 dispatched with globalDebtBefore=" + globalDebtBefore
                        + ", repaid=" + repaid);
            }
            if (ledger.chunksConsumed() != 1
                    || ledger.chunksTier2() != 1
                    || ledger.chunksP0() != 0 || ledger.chunksP1() != 0
                    || ledger.chunksP2() != 0 || ledger.chunksWorkConserving() != 0) {
                throw new AssertionError("I9 violated at T" + tick
                        + ": non-Tier2 dispatch occurred in same tick as Tier-2");
            }
            if (ledger.bytesLeft() != 0 || globalDebtAfter != sent - bg) {
                throw new AssertionError("I8/I9 violated at T" + tick
                        + ": Tier-2 bytesLeft=" + ledger.bytesLeft()
                        + ", globalDebtAfter=" + globalDebtAfter + ", expected=" + (sent - bg));
            }
        } else {
            long stageByteSum = ledger.bytesP0() + ledger.bytesP1() + ledger.bytesP2() + ledger.bytesWorkConserving();
            int stageChunkSum = ledger.chunksP0() + ledger.chunksP1() + ledger.chunksP2() + ledger.chunksWorkConserving();
            if (stageByteSum != sent || stageChunkSum != ledger.chunksConsumed()) {
                throw new AssertionError("I8 violated at T" + tick + ": ledger stage sum mismatch");
            }
            if (sent + ledger.bytesLeft() != ledger.initialAvailBytes()) {
                throw new AssertionError("I8 violated at T" + tick + ": ledger byte conservation mismatch");
            }
            if (ledger.chunksConsumed() + ledger.chunksLeft() != ledger.initialAvailChunks()) {
                throw new AssertionError("I8 violated at T" + tick + ": ledger chunk conservation mismatch");
            }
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
    public int committedTokenCount() { return committedTokens.size(); }
    public int ticksChecked() { return ticksChecked; }
}
