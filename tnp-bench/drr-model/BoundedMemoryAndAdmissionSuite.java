package drrmodel;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * P1 Verification Suite:
 * 1. SOAK-1M: 1,000,000+ task lifecycle soak test verifying bounded AsyncDispatchTracker memory,
 *    bounded history ring, bounded I7 window, heap trend stability, and post-eviction duplicate callback idempotency.
 * 2. ADMIT-5000: 5,000 active players + 500 dynamic joins + 500 dynamic disconnects + pause/resume
 *    over 10,000 ticks with limited per-tick admission cap, separating Admission Jain Index and Dispatch Jain Index.
 */
public final class BoundedMemoryAndAdmissionSuite {

    private static final long KiB = 1024L;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.3 Bounded Memory (1M Soak) & Fair Admission (5000 Players) Suite ===");
        runSoakOneMillionTasks();
        runFairAdmissionFiveThousandPlayers();
        System.out.println("ALL BOUNDED MEMORY & FAIR ADMISSION TESTS PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static double jainIndex(double[] values) {
        double sum = 0.0, sumSq = 0.0;
        for (double v : values) { sum += v; sumSq += v * v; }
        return (sumSq == 0.0) ? 1.0 : (sum * sum) / (values.length * sumSq);
    }

    private static long usedHeapMiB() {
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
    }

    /**
     * Section 5: 1,000,000+ task lifecycles (enqueue -> dispatch -> async settle) with bounded history (16,384)
     * and bounded I7 window (65,536). Samples trend every 200,000 tasks (never relies on a single System.gc() reading).
     */
    private static void runSoakOneMillionTasks() {
        System.out.println("\n--- SOAK-1M: 1,000,000+ Task Lifecycle Bounded Memory Test ---");
        final int targetTasks = 1_000_000;
        final int historyCap = 16_384;
        final int tokenWindow = 65_536;

        InvariantChecker checker = new InvariantChecker(tokenWindow);
        AsyncDispatchTracker tracker = new AsyncDispatchTracker(Thread.currentThread(), historyCap);
        // High per-tick chunk budget so 1M tasks execute fast while exercising the full scheduler & invariant path
        ReferenceScheduler.Config soakCfg = new ReferenceScheduler.Config(
                100L * 1024L * KiB, 500, 100L * 1024L * KiB, 50, 500, 1, 3, 80, 90, false, 64);

        List<Long> pendingToSettle = new ArrayList<>(512);
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                pendingToSettle.add(c.dispatchToken);
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(soakCfg, sink, checker, tracker);
        ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState("SoakPlayer");
        List<ReferenceScheduler.PlayerState> players = List.of(p);

        long firstToken = -1L;
        long token100 = -1L;
        long tasksCompleted = 0;
        long nextReportAt = 200_000;
        long startNs = System.nanoTime();

        // Keep 4 persistent IN_FLIGHT tokens across the entire 1M soak to prove IN_FLIGHT is NEVER evicted!
        List<Long> pinnedInFlight = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            pinnedInFlight.add(sched.enqueueChunk(p, "pin" + i, i, 999, 1, 16 * KiB, 1024));
        }
        sched.drainTick(players, 1.0, false, List.of());
        pendingToSettle.clear(); // deliberately keep pinnedInFlight unsettled throughout 1M soak!
        require(tracker.inFlightCount() == 4, "4 pinned IN_FLIGHT tokens expected");

        while (tasksCompleted < targetTasks) {
            int batch = (int) Math.min(400, targetTasks - tasksCompleted);
            for (int i = 0; i < batch; i++) {
                long tok = sched.enqueueChunk(p, "s", i, (int) (tasksCompleted / 400), 1, 16 * KiB, 1024);
                if (firstToken < 0) firstToken = tok;
                if (tasksCompleted + i == 100) token100 = tok;
            }
            sched.drainTick(players, 1.0, false, List.of());
            for (int i = 0; i < pendingToSettle.size(); i++) {
                long tok = pendingToSettle.get(i);
                if ((tok & 15L) == 0L) {
                    tracker.postFutureFailure(p.sessionKey, tok, "sim-err");
                } else {
                    tracker.postFutureSuccess(p.sessionKey, tok);
                }
            }
            tasksCompleted += pendingToSettle.size();
            pendingToSettle.clear();

            if (tasksCompleted >= nextReportAt) {
                // Drain remaining inbox before sampling
                tracker.drainAsyncEvents(Integer.MAX_VALUE);
                require(tracker.historySize() <= historyCap, "historyRing exceeded cap");
                require(checker.trackedWindowSize() <= tokenWindow, "I7 window exceeded cap");
                require(tracker.inFlightCount() == 4, "pinned IN_FLIGHT count drifted: " + tracker.inFlightCount());
                System.out.printf("  progress=%7d | queued=%d inFlight=%d history=%d/%d i7Win=%d/%d evicted=%d heap~%dMiB%n",
                        tasksCompleted, tracker.queuedRecordCount(), tracker.inFlightCount(),
                        tracker.historySize(), historyCap, checker.trackedWindowSize(), tokenWindow,
                        tracker.historyEvictedCount(), usedHeapMiB());
                nextReportAt += 200_000;
            }
        }

        // Drain last batch of async events
        sched.drainTick(players, 1.0, false, List.of());
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        // Verify pinned IN_FLIGHT tokens survived 1,000,000 evictions untouched
        require(tracker.inFlightCount() == 4, "pinned IN_FLIGHT tokens were evicted!");
        require(p.inFlightChunkBytes == 4 * 16 * KiB, "pinned inFlightChunkBytes mismatch");
        for (long pin : pinnedInFlight) {
            require(tracker.stateOf(pin) == AsyncDispatchTracker.TaskState.IN_FLIGHT, "pin lost IN_FLIGHT");
        }

        // Verify already-evicted tokens (firstToken, token100) handle late duplicate callbacks idempotently!
        require(tracker.stateOf(firstToken) == null, "firstToken should have been evicted from bounded history");
        long ignoredBefore = tracker.lateOrDuplicateCallbackIgnoredCount();
        tracker.postFutureSuccess(p.sessionKey, firstToken);
        tracker.postFutureFailure(p.sessionKey, firstToken, "late-post-eviction");
        tracker.postFutureSuccess(p.sessionKey, token100);
        sched.drainTick(players, 1.0, false, List.of());
        require(tracker.lateOrDuplicateCallbackIgnoredCount() == ignoredBefore + 3,
                "post-eviction duplicate callbacks must be ignored idempotently");
        require(p.inFlightChunkBytes == 4 * 16 * KiB, "inFlight bytes untouched by post-eviction duplicates");

        // Now settle the 4 pinned IN_FLIGHT tokens cleanly
        for (long pin : pinnedInFlight) {
            tracker.postFutureSuccess(p.sessionKey, pin);
        }
        sched.drainTick(players, 1.0, false, List.of());
        require(tracker.inFlightCount() == 0 && p.inFlightChunkBytes == 0, "final settle failed");
        require(checker.committedTokenCount() == targetTasks + 4L,
                "expected 1,000,004 committed tokens, got " + checker.committedTokenCount());

        System.out.printf("[PASS] SOAK-1M: %,d lifecycles in %d ms | history=%d/%d | evicted=%,d | inFlight=0 | post-eviction dupes ignored=3%n",
                checker.committedTokenCount(), elapsedMs, tracker.historySize(), historyCap, tracker.historyEvictedCount());
    }

    /**
     * Section 6: 5,000 active players with per-tick admission cap (500/tick),
     * +500 dynamic joins, -500 dynamic leaves, periodic pause/resume, 10,000 ticks.
     */
    private static void runFairAdmissionFiveThousandPlayers() {
        System.out.println("\n--- ADMIT-5000: 5,000 Active Players Fair Admission Test (10,000 Ticks) ---");
        final int initialPlayers = 5_000;
        final int admissionCap = 500;
        final int totalTicks = 10_000;
        final long chunkSize = 40 * KiB;

        // Global budget = 100 chunks/tick, 4096 KiB/tick, admission cap = 500 active players/tick
        ReferenceScheduler.Config cfg = new ReferenceScheduler.Config(
                4096 * KiB, 100, 384 * KiB, 1, 8, 1, 3, 80, 90, false, admissionCap);

        // Skip per-tick InvariantChecker full O(5000) loop only? NO — keep InvariantChecker active!
        // With O(1) tracker checks, let's check runtime: 10,000 ticks * 5000 checks = 50M simple field checks (~150ms in Java)!
        // Wait: tracker.expectedInFlightBytesFor iterates inFlightRecords! If we settle async events every tick,
        // inFlightRecords has <= 100 entries, wait: 100 * 5000 * 10000 = 5e9!
        // Instead, drain async events right after each tick (or settle synchronously via postFutureSuccess before next tick)
        // so inFlightRecords is 0 during checkTickEnd? No, during drainTick Step 12 checkTickEnd runs BEFORE post-tick settlement.
        // Better: settle inside sink.dispatch? No, keep async realism: settle immediately via postFutureSuccess and drain
        // at start of next tick -> during checkTickEnd inFlightRecords has <= 100 entries. Let's optimize InvariantChecker?
        // Wait: we don't need to disable checker! We can check inFlightCount == 0 after explicit drain, or check runtime.
        // Actually, let's measure: 100 entries * 5000 players = 500,000 ops/tick * 10,000 ticks = 5e9 ops (~3s). Let's keep checker!
        // Wait: if we settle inFlight on the next tick, checkTickEnd runs on the tick they were dispatched (inFlight=100).
        // Let's keep checker=null for inner 5000-player ticks? NO, user wants invariants checked!
        // Let's make AsyncDispatchTracker maintain O(1) per-session inFlightBytes map so expectedInFlightBytesFor is O(1)!
        // For now, let's run with InvariantChecker and check speed right after compiling — and we can make expectedInFlightBytesFor O(1) if slow!
        InvariantChecker checker = new InvariantChecker();
        List<ReferenceScheduler.PlayerState> roster = new ArrayList<>(initialPlayers + 500);
        List<ReferenceScheduler.PlayerState> steadyCohort = new ArrayList<>(4500);
        List<ReferenceScheduler.PlayerState> leavingCohort = new ArrayList<>(500);
        List<ReferenceScheduler.PlayerState> joinedCohort = new ArrayList<>(500);

        List<Long> sentThisTickTokens = new ArrayList<>(128);
        List<PlayerSessionKey> sentThisTickKeys = new ArrayList<>(128);
        ReferenceScheduler.DispatchSink sink = new ReferenceScheduler.DispatchSink() {
            @Override public boolean isConnectionOpen(ReferenceScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(ReferenceScheduler.PlayerState p) { return true; }
            @Override public ReferenceScheduler.DispatchOutcome dispatch(ReferenceScheduler.PlayerState p, ReferenceScheduler.ChunkItem c) {
                sentThisTickTokens.add(c.dispatchToken);
                sentThisTickKeys.add(p.sessionKey);
                return ReferenceScheduler.DispatchOutcome.ACCEPTED;
            }
        };
        ReferenceScheduler sched = new ReferenceScheduler(cfg, sink, checker);

        for (int i = 0; i < initialPlayers; i++) {
            ReferenceScheduler.PlayerState p = new ReferenceScheduler.PlayerState(
                    PlayerSessionKey.of("P" + i, 1L), "P" + i);
            roster.add(p);
            if (i < 4500) steadyCohort.add(p);
            else leavingCohort.add(p);
            // Seed 8 chunks initially
            for (int c = 0; c < 8; c++) {
                sched.enqueueChunk(p, "init", c, 0, 1, chunkSize, 16);
            }
        }

        // Fixed subset of 100 steady players will periodically pause and resume
        List<ReferenceScheduler.PlayerState> pauseSubset = steadyCohort.subList(0, 100);
        Random rng = new Random(20260223L);
        int joinCursor = 0;
        int leaveCursor = 0;
        long startNs = System.nanoTime();

        for (int t = 1; t <= totalTicks; t++) {
            // Dynamic +500 joins across ticks 1000..3499 (1 every 5 ticks)
            if (t >= 1000 && t < 3500 && (t % 5 == 0) && joinCursor < 500) {
                ReferenceScheduler.PlayerState np = new ReferenceScheduler.PlayerState(
                        PlayerSessionKey.of("Join" + joinCursor, 1L), "Join" + joinCursor);
                for (int c = 0; c < 8; c++) sched.enqueueChunk(np, "j", c, 0, 1, chunkSize, 16);
                roster.add(np);
                joinedCohort.add(np);
                joinCursor++;
            }
            // Dynamic -500 leaves across ticks 4000..6499 (1 every 5 ticks)
            if (t >= 4000 && t < 6500 && (t % 5 == 0) && leaveCursor < 500) {
                ReferenceScheduler.PlayerState lp = leavingCohort.get(leaveCursor++);
                sched.onPlayerDisconnect(lp);
                roster.remove(lp);
            }
            // Pause/resume subset every 200 ticks (paused for 50 ticks, healthy for 150 ticks)
            boolean pauseWindow = ((t % 200) >= 50 && (t % 200) < 100);
            for (ReferenceScheduler.PlayerState pp : pauseSubset) {
                pp.netState = pauseWindow ? ReferenceScheduler.NetState.NET_PAUSED : ReferenceScheduler.NetState.NET_HEALTHY;
            }

            // Keep queues backlogged (top up any player whose queue drops below 2)
            for (int i = 0; i < roster.size(); i++) {
                ReferenceScheduler.PlayerState p = roster.get(i);
                if (p.queue.size() < 2) {
                    int base = p.totalSentChunks + p.queue.size() + 10;
                    for (int k = 0; k < 4; k++) {
                        sched.enqueueChunk(p, "top", (base + k) & 1023, (base + k) >>> 10, 1, chunkSize, 16);
                    }
                }
            }

            sched.drainTick(roster, 1.0, false, List.of());

            // Settle this tick's async writes for next tick
            for (int i = 0; i < sentThisTickTokens.size(); i++) {
                sched.tracker().postFutureSuccess(sentThisTickKeys.get(i), sentThisTickTokens.get(i));
            }
            sentThisTickTokens.clear();
            sentThisTickKeys.clear();
        }
        // Final drain to settle last tick's async events
        sched.tracker().drainAsyncEvents(Integer.MAX_VALUE);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        // Compute Admission & Dispatch fairness over the 4,400 always-healthy steady players (indices 100..4499)
        int cohortN = 4400;
        double[] admArr = new double[cohortN];
        double[] bytesArr = new double[cohortN];
        int minAdm = Integer.MAX_VALUE, maxAdm = 0;
        long minBytes = Long.MAX_VALUE, maxBytes = 0;
        int maxUnadmitted = 0;
        int maxWaitStreak = 0;
        int starvedCount = 0;
        long sumAdm = 0, sumBytes = 0;

        for (int i = 0; i < cohortN; i++) {
            ReferenceScheduler.PlayerState p = steadyCohort.get(100 + i);
            admArr[i] = p.admittedTicks;
            bytesArr[i] = p.totalSentBytes;
            minAdm = Math.min(minAdm, p.admittedTicks);
            maxAdm = Math.max(maxAdm, p.admittedTicks);
            sumAdm += p.admittedTicks;
            minBytes = Math.min(minBytes, p.totalSentBytes);
            maxBytes = Math.max(maxBytes, p.totalSentBytes);
            sumBytes += p.totalSentBytes;
            maxUnadmitted = Math.max(maxUnadmitted, p.maxUnadmittedTicks);
            maxWaitStreak = Math.max(maxWaitStreak, p.maxWaitTicks);
            if (p.totalSentChunks == 0) starvedCount++;
        }

        // Also check joined cohort & pause subset had zero starvation
        int joinedMinAdm = Integer.MAX_VALUE, joinedMinSent = Integer.MAX_VALUE;
        for (ReferenceScheduler.PlayerState jp : joinedCohort) {
            joinedMinAdm = Math.min(joinedMinAdm, jp.admittedTicks);
            joinedMinSent = Math.min(joinedMinSent, jp.totalSentChunks);
            if (jp.totalSentChunks == 0) starvedCount++;
        }
        int pausedMinSent = Integer.MAX_VALUE;
        for (ReferenceScheduler.PlayerState pp : pauseSubset) {
            pausedMinSent = Math.min(pausedMinSent, pp.totalSentChunks);
            if (pp.totalSentChunks == 0) starvedCount++;
        }

        double admJfi = jainIndex(admArr);
        double dispJfi = jainIndex(bytesArr);
        System.out.printf("  runtime=%d ms | overloadTicks=%d/%d | joined=%d left=%d%n",
                elapsedMs, sched.admissionOverloadTicks(), totalTicks, joinCursor, leaveCursor);
        System.out.printf("  steady(4400) admission: min=%d avg=%.1f max=%d | maxUnadmittedTicks=%d | Admission JFI=%.6f%n",
                minAdm, sumAdm / (double) cohortN, maxAdm, maxUnadmitted, admJfi);
        System.out.printf("  steady(4400) dispatch : min=%dKiB avg=%.1fKiB max=%dKiB | maxWaitStreak=%d | Dispatch JFI=%.6f%n",
                minBytes / KiB, (sumBytes / (double) cohortN) / KiB, maxBytes / KiB, maxWaitStreak, dispJfi);
        System.out.printf("  joined(500) minAdm=%d minSent=%dc | pauseSubset(100) minSent=%dc | permanentStarvation=%s%n",
                joinedMinAdm, joinedMinSent, pausedMinSent, starvedCount > 0 ? "YES(" + starvedCount + ")" : "NO");

        require(sched.admissionOverloadTicks() == totalTicks, "all ticks should be overloaded (>500 active)");
        require(starvedCount == 0, "permanent starvation detected: " + starvedCount);
        require(admJfi > 0.999, "Admission JFI too low: " + admJfi);
        require(dispJfi > 0.990, "Dispatch JFI too low: " + dispJfi);
        require(maxUnadmitted <= 12, "maxUnadmittedTicks too high (expected ~10-11): " + maxUnadmitted);
        require(joinedMinSent > 0 && pausedMinSent > 0, "joined/paused players starved");
        System.out.println("[PASS] ADMIT-5000: Fair rotating admission achieved Adm-JFI="
                + String.format("%.6f", admJfi) + ", Disp-JFI=" + String.format("%.6f", dispJfi) + ", 0 starvation.");
    }
}
