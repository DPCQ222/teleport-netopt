package drrmodel;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Verifies DRR invariants I1 through I10 (I10a/I10b/I10c) with bounded memory (supports 1M+ task soak tests).
 *
 * Fixes:
 * - P0-02 & Bounded Memory: I7 tracks committed dispatchTokens via a bounded sliding window (default 65,536)
 *   coupled with AsyncDispatchTracker's single-consumption QUEUED -> RESERVED -> IN_FLIGHT transition.
 *   Since dispatchTokens are strictly monotonic and never reused, memory stays O(1) over millions of tasks
 *   while guaranteeing no token can ever be committed twice.
 * - P1-04: Tier-2 I8/I9 rules enforced as executable state assertions.
 * - P1-06: Separates I10a (credit delta), I10b (token lifecycle), and I10c (in-flight byte consistency).
 */
public final class InvariantChecker {

    public static final int DEFAULT_TOKEN_WINDOW = 65_536;

    private final int tokenWindowCapacity;
    private final Set<Long> recentCommittedTokens = new HashSet<>();
    private final Deque<Long> recentCommittedOrder = new ArrayDeque<>();

    private long totalCommittedTokens;
    private long cumulativeSentBytes;
    private long cumulativeBaseBudgetBytes;
    private int ticksChecked;

    public InvariantChecker() {
        this(DEFAULT_TOKEN_WINDOW);
    }

    public InvariantChecker(int tokenWindowCapacity) {
        this.tokenWindowCapacity = Math.max(64, tokenWindowCapacity);
    }

    public void verifyTokenNotCommitted(long dispatchToken) {
        if (recentCommittedTokens.contains(dispatchToken)) {
            throw new IllegalStateException("I7 violated: duplicate commit attempt for dispatchToken=" + dispatchToken);
        }
    }

    public void checkSingleCommit(ReferenceScheduler.PlayerState player,
                                  ReferenceScheduler.ChunkItem chunk,
                                  long netCreditBefore,
                                  long netCreditAfter,
                                  AsyncDispatchTracker tracker) {
        // I7: Same dispatchToken committed at most once (bounded window + monotonic token invariant)
        if (!recentCommittedTokens.add(chunk.dispatchToken)) {
            throw new AssertionError("I7 violated: dispatchToken committed more than once: " + chunk.dispatchToken);
        }
        recentCommittedOrder.addLast(chunk.dispatchToken);
        if (recentCommittedOrder.size() > tokenWindowCapacity) {
            Long oldest = recentCommittedOrder.pollFirst();
            if (oldest != null) {
                recentCommittedTokens.remove(oldest);
            }
        }
        totalCommittedTokens++;

        // I10a: Personal credit delta == -chunk.estimatedPayloadBytes
        long expectedDelta = -chunk.estimatedPayloadBytes;
        long actualDelta = netCreditAfter - netCreditBefore;
        if (actualDelta != expectedDelta) {
            throw new AssertionError("I10a violated for " + player.sessionKey + " on token=" + chunk.dispatchToken
                    + ": expected netCredit delta=" + expectedDelta + ", actual=" + actualDelta);
        }
        // I10b: Token must be IN_FLIGHT immediately after commit
        if (tracker != null && tracker.stateOf(chunk.dispatchToken) != AsyncDispatchTracker.TaskState.IN_FLIGHT) {
            throw new AssertionError("I10b violated: token=" + chunk.dispatchToken
                    + " state=" + tracker.stateOf(chunk.dispatchToken));
        }
        // I10c: Player's inFlightChunkBytes matches exact sum of their IN_FLIGHT tokens
        if (tracker != null) {
            checkInFlightConsistency(player, tracker);
        }
        checkPlayerInvariants(player);
    }

    public void checkPlayerInvariants(ReferenceScheduler.PlayerState p) {
        if (p.byteDeficit < 0 || p.chunkDeficit < 0) {
            throw new AssertionError("I1 violated for " + p.sessionKey
                    + ": byteDeficit=" + p.byteDeficit + ", chunkDeficit=" + p.chunkDeficit);
        }
        if (p.byteDebt < 0) {
            throw new AssertionError("I2 violated for " + p.sessionKey + ": byteDebt=" + p.byteDebt);
        }
        if (p.byteDeficit > 0 && p.byteDebt > 0) {
            throw new AssertionError("I3 violated for " + p.sessionKey
                    + ": both byteDeficit=" + p.byteDeficit + " and byteDebt=" + p.byteDebt + " > 0");
        }
        if (p.inFlightChunkBytes < 0) {
            throw new AssertionError("I10c violated for " + p.sessionKey
                    + ": negative inFlightChunkBytes=" + p.inFlightChunkBytes);
        }
    }

    public void checkInFlightConsistency(ReferenceScheduler.PlayerState p, AsyncDispatchTracker tracker) {
        long expected = tracker.expectedInFlightBytesFor(p.sessionKey);
        if (p.inFlightChunkBytes != expected) {
            throw new AssertionError("I10c violated for " + p.sessionKey
                    + ": player.inFlightChunkBytes=" + p.inFlightChunkBytes + ", trackerSum=" + expected);
        }
    }

    public void checkTickEnd(int tick,
                             List<ReferenceScheduler.PlayerState> players,
                             TickBudgetLedger ledger,
                             long globalDebtBefore,
                             long globalDebtAfter,
                             AsyncDispatchTracker tracker) {
        if (ledger.hasActiveReservation()) {
            throw new AssertionError("P0-02 violation at T" + tick + ": leaked unsettled budget reservation");
        }
        for (ReferenceScheduler.PlayerState p : players) {
            checkPlayerInvariants(p);
            if (tracker != null) {
                checkInFlightConsistency(p, tracker);
            }
        }
        if (globalDebtAfter < 0) {
            throw new AssertionError("I4 violated at T" + tick + ": globalByteDebt=" + globalDebtAfter);
        }
        if (ledger.bytesLeft() < 0) {
            throw new AssertionError("I5 violated at T" + tick + ": bytesLeft=" + ledger.bytesLeft());
        }
        if (ledger.chunksLeft() < 0) {
            throw new AssertionError("I6 violated at T" + tick + ": chunksLeft=" + ledger.chunksLeft());
        }

        long bg = ledger.tickGlobalBudgetBytes();
        long sent = ledger.bytesConsumed();
        long repaid = ledger.debtRepaidThisTick();

        if (ledger.isTier2Committed()) {
            if (globalDebtBefore != 0 || repaid != 0) {
                throw new AssertionError("I9 violated at T" + tick
                        + ": Tier-2 dispatched with globalDebtBefore=" + globalDebtBefore + ", repaid=" + repaid);
            }
            if (ledger.chunksConsumed() != 1 || ledger.chunksTier2() != 1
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
    public long committedTokenCount() { return totalCommittedTokens; }
    public int trackedWindowSize() { return recentCommittedTokens.size(); }
    public int ticksChecked() { return ticksChecked; }
}
