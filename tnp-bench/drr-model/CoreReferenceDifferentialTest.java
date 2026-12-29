package drrmodel;

import com.teleportnetopt.core.CoreTickSnapshot;
import com.teleportnetopt.core.FairChunkScheduler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * P1-02 (v2.2.4): Strengthened Core vs Reference Tick-by-Tick Differential Suite (DIFF-01 .. DIFF-10).
 *
 * Compares EVERY required field on EVERY tick via TickStateComparator:
 * - globalByteDebt, bytesLeft, chunksLeft, tier2Committed, oversizedCommitted, committedTokensInOrder
 * - Per-session: netState (incl. NET_PAUSED), quantumBytes, quantumChunks, byteDeficit, byteDebt,
 *   chunkDeficit, queueTokenOrder, committedTokensThisTick, inFlightTokenStates, inFlightChunkBytes,
 *   totalSentBytes, totalSentChunks.
 *
 * All randomized scenarios use fixed deterministic seeds so any mismatch is 100% reproducible.
 */
public final class CoreReferenceDifferentialTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.4 Core vs Reference Tick-by-Tick Differential Suite (DIFF-01..DIFF-10) ===");
        diff01CaseA();
        diff02CaseB();
        diff03MixedEventsCpuPauseForgetChurn();
        diff04MismatchDiagnosticsSixFields();
        diff05LongHorizonRandomArrivalsAndSizes();
        diff06DynamicJoinLeaveAnd5000PlayerAdmission();
        diff07Tier2AndNormalMixedCompetition();
        diff08ForgetReenqueueDimensionSwitchInterleave();
        diff09NetPausedAndContinuousCpuScaleChanges();
        diff10AsyncSuccessFailureDuplicateAndReconnectInterleave();
        System.out.println("ALL " + passed + " CORE-VS-REFERENCE DIFFERENTIAL TESTS PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("DIFF TEST FAILED: " + msg);
    }

    private static com.teleportnetopt.core.PlayerSessionKey toCoreKey(PlayerSessionKey rk) {
        return new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
    }

    private static TickStateComparator.TickSnapshot adaptCoreSnapshot(CoreTickSnapshot.TickSnapshot c) {
        Map<PlayerSessionKey, TickStateComparator.PlayerTickSnapshot> players = new LinkedHashMap<>();
        for (Map.Entry<com.teleportnetopt.core.PlayerSessionKey, CoreTickSnapshot.PlayerSnapshot> en : c.players().entrySet()) {
            com.teleportnetopt.core.PlayerSessionKey ck = en.getKey();
            CoreTickSnapshot.PlayerSnapshot cp = en.getValue();
            PlayerSessionKey rk = new PlayerSessionKey(ck.playerUuid(), ck.connectionEpoch());
            Map<Long, AsyncDispatchTracker.TaskState> inFl = new LinkedHashMap<>();
            for (Map.Entry<Long, String> fe : cp.inFlightTokenStates().entrySet()) {
                inFl.put(fe.getKey(), AsyncDispatchTracker.TaskState.valueOf(fe.getValue()));
            }
            players.put(rk, new TickStateComparator.PlayerTickSnapshot(
                    rk, cp.displayName(), cp.netState(), cp.quantumBytes(), cp.quantumChunks(),
                    cp.byteDeficit(), cp.byteDebt(), cp.chunkDeficit(),
                    cp.queueTokenOrder(), cp.committedTokensThisTick(), inFl,
                    cp.inFlightChunkBytes(), cp.totalSentBytes(), cp.totalSentChunks()));
        }
        return new TickStateComparator.TickSnapshot(
                c.tick(), c.bgBytes(), c.gcChunks(), c.bpEffBytes(),
                c.globalDebtBefore(), c.debtRepaid(), c.globalDebtAfter(),
                c.bytesConsumed(), c.chunksConsumed(), c.bytesLeft(), c.chunksLeft(),
                c.tier2Committed(), c.oversizedCommitted(),
                c.inputEvents(), c.committedTokensInOrder(), players);
    }

    private static FairChunkScheduler.DispatchTransport healthyCoreTransport() {
        return new FairChunkScheduler.DispatchTransport() {
            @Override public boolean isConnectionOpen(FairChunkScheduler.PlayerState p) { return true; }
            @Override public boolean isChannelWritable(FairChunkScheduler.PlayerState p) { return true; }
            @Override public FairChunkScheduler.DispatchOutcome dispatch(
                    FairChunkScheduler.PlayerState p, com.teleportnetopt.core.PlayerChunkQueue.ChunkTask t) {
                return FairChunkScheduler.DispatchOutcome.ACCEPTED;
            }
        };
    }

    private static void settleAllBoth(ReferenceScheduler ref, FairChunkScheduler core, List<Long> committedTokens) {
        for (long tok : committedTokens) {
            PlayerSessionKey owner = ref.tracker().sessionOfInFlight(tok);
            if (owner != null) {
                ref.tracker().postFutureSuccess(owner, tok);
                core.tracker().postFutureSuccess(toCoreKey(owner), tok);
            }
        }
    }

    private static void diff01CaseA() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        String[] names = {"A", "B", "C", "D"};
        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (String name : names) {
            PlayerSessionKey rk = PlayerSessionKey.of(name, 1L);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, name));
            corePlayers.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), name));
        }
        for (int i = 0; i < 3; i++) {
            ref.enqueueChunk(refPlayers.get(i), "t1", 5, 5, 1, 600 * KiB, 128);
            core.enqueueChunk(corePlayers.get(i), "t1", 5, 5, 1, 600 * KiB, 128);
            for (int k = 0; k < 40; k++) {
                ref.enqueueChunk(refPlayers.get(i), "n" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 128);
                core.enqueueChunk(corePlayers.get(i), "n" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 128);
            }
        }
        for (int k = 0; k < 60; k++) {
            ref.enqueueChunk(refPlayers.get(3), "d" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 128);
            core.enqueueChunk(corePlayers.get(3), "d" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 128);
        }

        TickStateComparator.TickSnapshot prev = null;
        for (int t = 1; t <= 5; t++) {
            List<String> evs = List.of("CaseA-T" + t);
            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(corePlayers, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        passed++;
        System.out.println("[PASS] DIFF-01: Core vs Reference 100% identical across 5 ticks of Case A");
    }

    private static void diff02CaseB() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        String[] names = {"A", "B", "C"};
        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (String name : names) {
            PlayerSessionKey rk = PlayerSessionKey.of(name, 1L);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, name));
            corePlayers.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), name));
        }
        for (int i = 0; i < 2; i++) {
            ref.enqueueChunk(refPlayers.get(i), "t2a", 5, 5, 1, 1800 * KiB, 256);
            core.enqueueChunk(corePlayers.get(i), "t2a", 5, 5, 1, 1800 * KiB, 256);
            ref.enqueueChunk(refPlayers.get(i), "t2b", 5, 6, 1, 1800 * KiB, 256);
            core.enqueueChunk(corePlayers.get(i), "t2b", 5, 6, 1, 1800 * KiB, 256);
            for (int k = 0; k < 20; k++) {
                ref.enqueueChunk(refPlayers.get(i), "n" + k, 8 + k, 8, 1, 40 * KiB, 256);
                core.enqueueChunk(corePlayers.get(i), "n" + k, 8 + k, 8, 1, 40 * KiB, 256);
            }
        }
        for (int k = 0; k < 100; k++) {
            ref.enqueueChunk(refPlayers.get(2), "c" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 256);
            core.enqueueChunk(corePlayers.get(2), "c" + k, 6 + (k % 10), 6 + (k / 10), 1, 40 * KiB, 256);
        }

        TickStateComparator.TickSnapshot prev = null;
        for (int t = 1; t <= 10; t++) {
            List<String> evs = List.of("CaseB-T" + t);
            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(corePlayers, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        passed++;
        System.out.println("[PASS] DIFF-02: Core vs Reference 100% identical across 10 ticks of Case B");
    }

    private static void diff03MixedEventsCpuPauseForgetChurn() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            PlayerSessionKey rk = PlayerSessionKey.of("M" + i, 1L);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, "M" + i));
            corePlayers.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), "M" + i));
        }
        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 25; k++) {
                int cx = (k % 5) - 2, cz = (k / 5) - 2;
                long sz = (i == 0 && k == 0) ? 1700 * KiB : ((i == 1 && k == 0) ? 500 * KiB : 40 * KiB);
                ref.enqueueChunk(refPlayers.get(i), "m" + k, cx, cz, 1, sz, 128);
                core.enqueueChunk(corePlayers.get(i), "m" + k, cx, cz, 1, sz, 128);
            }
        }
        double[] cpuScales = {1.0, 0.5, 0.5, 0.75, 1.0, 0.6, 1.0, 1.0, 0.8, 1.0};
        TickStateComparator.TickSnapshot prev = null;
        for (int t = 1; t <= cpuScales.length; t++) {
            List<String> evs = new ArrayList<>(List.of("cpu=" + cpuScales[t - 1]));
            if (t == 2) { refPlayers.get(2).netState = ReferenceScheduler.NetState.NET_PAUSED; corePlayers.get(2).netState = FairChunkScheduler.NetState.NET_PAUSED; evs.add("M2:PAUSE"); }
            if (t == 3) { ref.onForgetChunk(refPlayers.get(3), 0, 0); core.onForgetChunk(corePlayers.get(3), 0, 0); ref.enqueueChunk(refPlayers.get(3), "re", 0, 0, 1, 40 * KiB, 128); core.enqueueChunk(corePlayers.get(3), "re", 0, 0, 1, 40 * KiB, 128); evs.add("M3:FORGET+REENQ"); }
            if (t == 5) { refPlayers.get(2).netState = ReferenceScheduler.NetState.NET_THROTTLED; corePlayers.get(2).netState = FairChunkScheduler.NetState.NET_THROTTLED; evs.add("M2:THROTTLED"); }
            if (t == 6) { ref.onDimensionSwitch(refPlayers.get(3)); core.onDimensionSwitch(corePlayers.get(3)); ref.enqueueChunk(refPlayers.get(3), "g2", 0, 0, 2, 40 * KiB, 128); core.enqueueChunk(corePlayers.get(3), "g2", 0, 0, 2, 40 * KiB, 128); evs.add("M3:DIMSWITCH"); }
            if (t == 7) {
                PlayerSessionKey rk = PlayerSessionKey.of("M4", 1L);
                ReferenceScheduler.PlayerState rp4 = new ReferenceScheduler.PlayerState(rk, "M4");
                FairChunkScheduler.PlayerState cp4 = new FairChunkScheduler.PlayerState(toCoreKey(rk), "M4");
                refPlayers.add(rp4); corePlayers.add(cp4);
                for (int k = 0; k < 5; k++) { ref.enqueueChunk(rp4, "j" + k, k, 0, 1, 40 * KiB, 64); core.enqueueChunk(cp4, "j" + k, k, 0, 1, 40 * KiB, 64); }
                evs.add("M4:JOIN");
            }
            if (t == 8) { ref.onPlayerDisconnect(refPlayers.get(1)); core.onPlayerDisconnect(corePlayers.get(1)); refPlayers.remove(1); corePlayers.remove(1); evs.add("M1:DISC"); }

            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, cpuScales[t - 1], true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(corePlayers, cpuScales[t - 1], evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        passed++;
        System.out.println("[PASS] DIFF-03: Core vs Reference 100% identical across 10 ticks of mixed lifecycle events");
    }

    private static void diff04MismatchDiagnosticsSixFields() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());
        PlayerSessionKey rk = PlayerSessionKey.of("DiagP", 1L);
        ReferenceScheduler.PlayerState rp = new ReferenceScheduler.PlayerState(rk, "DiagP");
        FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(toCoreKey(rk), "DiagP");
        ref.enqueueChunk(rp, "c0", 0, 0, 1, 40 * KiB, 64); core.enqueueChunk(cp, "c0", 0, 0, 1, 40 * KiB, 64);
        ref.enqueueChunk(rp, "c1", 1, 0, 1, 40 * KiB, 64); core.enqueueChunk(cp, "c1", 1, 0, 1, 40 * KiB, 64);

        TickStateComparator.TickSnapshot r1 = ref.drainTick(List.of(rp), 1.0, true, List.of("T1-identical")).diffSnapshot;
        TickStateComparator.TickSnapshot c1 = adaptCoreSnapshot(core.drainTick(List.of(cp), 1.0, List.of("T1-identical")));
        core.enqueueChunk(cp, "extra", 2, 0, 1, 40 * KiB, 64);
        TickStateComparator.TickSnapshot r2 = ref.drainTick(List.of(rp), 1.0, true, List.of("T2-divergent")).diffSnapshot;
        TickStateComparator.TickSnapshot c2 = adaptCoreSnapshot(core.drainTick(List.of(cp), 1.0, List.of("T2-divergent")));

        TickStateComparator.DifferentialMismatchException caught = null;
        try {
            TickStateComparator.assertSequenceEquals(List.of(r1, r2), List.of(c1, c2));
        } catch (TickStateComparator.DifferentialMismatchException ex) {
            caught = ex;
        }
        require(caught != null && caught.firstMismatchTick == 2 && caught.mismatchField != null
                && caught.referenceExpected != null && caught.coreActual != null
                && caught.tickInputEvents.contains("T2-divergent")
                && caught.previousTickSnapshot != null && caught.previousTickSnapshot.tick() == 1,
                "missing diagnostic fields");
        passed++;
        System.out.println("[PASS] DIFF-04: Intentional divergence emitted all 6 diagnostic fields (tick=2, field="
                + caught.mismatchField + ")");
    }

    /** DIFF-05: Long-horizon (500 ticks, fixed seed 22405L) random arrivals & random packet sizes (8..1800 KiB). */
    private static void diff05LongHorizonRandomArrivalsAndSizes() {
        final long seed = 22405L;
        final int ticks = 500;
        final long[] sizesKiB = {8, 24, 40, 120, 320, 520, 1800};
        Random rng = new Random(seed);

        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            PlayerSessionKey rk = PlayerSessionKey.of("D5P" + i, 1L);
            refP.add(new ReferenceScheduler.PlayerState(rk, "D5P" + i));
            coreP.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), "D5P" + i));
        }

        TickStateComparator.TickSnapshot prev = null;
        long totalCommits = 0;
        for (int t = 1; t <= ticks; t++) {
            List<String> evs = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int arrivals = rng.nextInt(3); // 0..2 arrivals/tick
                for (int a = 0; a < arrivals; a++) {
                    int cx = rng.nextInt(21) - 10;
                    int cz = rng.nextInt(21) - 10;
                    int cls = rng.nextInt(100) < 92 ? rng.nextInt(5) : (5 + rng.nextInt(2));
                    long sz = sizesKiB[cls] * KiB;
                    long rt = ref.enqueueChunk(refP.get(i), "r", cx, cz, 1, sz, 64);
                    long ct = core.enqueueChunk(coreP.get(i), "r", cx, cz, 1, sz, 64);
                    require(rt == ct, "enqueue token mismatch at T" + t);
                    if (rt > 0) evs.add("P" + i + ":ENQ(" + cx + "," + cz + "," + sizesKiB[cls] + "K)");
                }
            }
            ReferenceScheduler.TickReport rr = ref.drainTick(refP, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            totalCommits += rr.committedTokens.size();
            settleAllBoth(ref, core, rr.committedTokens);
        }
        passed++;
        System.out.println("[PASS] DIFF-05: 500 ticks random arrivals/sizes (seed=" + seed
                + ", commits=" + totalCommits + ") 100% tick-by-tick identical");
    }

    /** DIFF-06: Dynamic join/leave + 5,000 active players fair admission overload (40 full-snapshot ticks, seed 22406L). */
    private static void diff06DynamicJoinLeaveAnd5000PlayerAdmission() {
        final long seed = 22406L;
        final int initialPlayers = 5_000;
        final int admissionCap = 500;
        final int ticks = 40;
        Random rng = new Random(seed);

        ReferenceScheduler.Config refCfg = new ReferenceScheduler.Config(
                4096 * KiB, 100, 384 * KiB, 1, 8, 1, 3, 80, 90, false, admissionCap);
        FairChunkScheduler.Config coreCfg = new FairChunkScheduler.Config(
                4096 * KiB, 100, 384 * KiB, 1, 8, 1, 3, 80, 90, false, admissionCap);

        ReferenceScheduler ref = new ReferenceScheduler(refCfg, ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(coreCfg, healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>(initialPlayers + 200);
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>(initialPlayers + 200);
        for (int i = 0; i < initialPlayers; i++) {
            PlayerSessionKey rk = PlayerSessionKey.of("D6P" + i, 1L);
            ReferenceScheduler.PlayerState rp = new ReferenceScheduler.PlayerState(rk, "D6P" + i);
            FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(toCoreKey(rk), "D6P" + i);
            refP.add(rp); coreP.add(cp);
            for (int c = 0; c < 3; c++) {
                ref.enqueueChunk(rp, "i" + c, c, 0, 1, 40 * KiB, 16);
                core.enqueueChunk(cp, "i" + c, c, 0, 1, 40 * KiB, 16);
            }
        }

        TickStateComparator.TickSnapshot prev = null;
        int joined = 0, left = 0;
        for (int t = 1; t <= ticks; t++) {
            List<String> evs = new ArrayList<>();
            // 5 dynamic joins & 5 dynamic leaves per tick
            for (int j = 0; j < 5; j++) {
                PlayerSessionKey rk = PlayerSessionKey.of("D6Join" + joined, 1L);
                ReferenceScheduler.PlayerState rp = new ReferenceScheduler.PlayerState(rk, "D6Join" + joined);
                FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(toCoreKey(rk), "D6Join" + joined);
                ref.enqueueChunk(rp, "j0", 0, 0, 1, 40 * KiB, 16);
                core.enqueueChunk(cp, "j0", 0, 0, 1, 40 * KiB, 16);
                refP.add(rp); coreP.add(cp);
                joined++;
            }
            for (int l = 0; l < 5; l++) {
                int idx = rng.nextInt(refP.size());
                ref.onPlayerDisconnect(refP.remove(idx));
                core.onPlayerDisconnect(coreP.remove(idx));
                left++;
            }
            // Toggle pause on 20 random players
            for (int pIdx = 0; pIdx < 20; pIdx++) {
                int idx = rng.nextInt(refP.size());
                boolean pause = (t % 2 == 0);
                refP.get(idx).netState = pause ? ReferenceScheduler.NetState.NET_PAUSED : ReferenceScheduler.NetState.NET_HEALTHY;
                coreP.get(idx).netState = pause ? FairChunkScheduler.NetState.NET_PAUSED : FairChunkScheduler.NetState.NET_HEALTHY;
            }
            evs.add("T" + t + ":roster=" + refP.size() + ",+5/-5");

            ReferenceScheduler.TickReport rr = ref.drainTick(refP, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        require(ref.admissionOverloadTicks() == ticks && core.admissionOverloadTicks() == ticks, "overload count mismatch");
        passed++;
        System.out.println("[PASS] DIFF-06: 5,000-player fair admission + join(" + joined + ")/leave(" + left
                + ") 100% identical across all " + ticks + " full-snapshot ticks (seed=" + seed + ")");
    }

    /** DIFF-07: Tier-2 + Normal mixed competition (200 ticks, fixed seed 22407L, 3 Tier-2 + 6 Normal). */
    private static void diff07Tier2AndNormalMixedCompetition() {
        final long seed = 22407L;
        final int ticks = 200;
        Random rng = new Random(seed);

        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String n = (i < 3 ? "T2_" : "N_") + i;
            PlayerSessionKey rk = PlayerSessionKey.of("D7_" + n, 1L);
            refP.add(new ReferenceScheduler.PlayerState(rk, n));
            coreP.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), n));
        }

        TickStateComparator.TickSnapshot prev = null;
        int tier2Ticks = 0;
        for (int t = 1; t <= ticks; t++) {
            List<String> evs = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                if (refP.get(i).queue.size() < 3) {
                    long sz = (rng.nextBoolean() ? 1800 : 2100) * KiB;
                    int cx = rng.nextInt(5) - 2, cz = rng.nextInt(5) - 2;
                    ref.enqueueChunk(refP.get(i), "t2", cx, cz, 1, sz, 32);
                    core.enqueueChunk(coreP.get(i), "t2", cx, cz, 1, sz, 32);
                    evs.add("T2_" + i + ":ENQ(" + (sz / KiB) + "K)");
                }
            }
            for (int i = 3; i < 9; i++) {
                while (refP.get(i).queue.size() < 5) {
                    int cx = rng.nextInt(15) - 7, cz = rng.nextInt(15) - 7;
                    long sz = (rng.nextInt(10) == 0 ? 520 : 40) * KiB;
                    ref.enqueueChunk(refP.get(i), "n", cx, cz, 1, sz, 32);
                    core.enqueueChunk(coreP.get(i), "n", cx, cz, 1, sz, 32);
                }
            }
            ReferenceScheduler.TickReport rr = ref.drainTick(refP, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            if (rr.ledger.isTier2Committed()) tier2Ticks++;
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        require(tier2Ticks > 20, "expected substantial Tier-2 dispatches, got " + tier2Ticks);
        passed++;
        System.out.println("[PASS] DIFF-07: 200 ticks Tier-2 + Normal competition (tier2Ticks=" + tier2Ticks
                + ", seed=" + seed + ") 100% identical");
    }

    /** DIFF-08: Forget, same-coordinate re-enqueue & dimension switch interleaving (150 ticks, seed 22408L). */
    private static void diff08ForgetReenqueueDimensionSwitchInterleave() {
        final long seed = 22408L;
        final int ticks = 150;
        Random rng = new Random(seed);

        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            PlayerSessionKey rk = PlayerSessionKey.of("D8P" + i, 1L);
            refP.add(new ReferenceScheduler.PlayerState(rk, "D8P" + i));
            coreP.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), "D8P" + i));
        }

        TickStateComparator.TickSnapshot prev = null;
        int forgets = 0, dimSwitches = 0;
        for (int t = 1; t <= ticks; t++) {
            List<String> evs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                ReferenceScheduler.PlayerState rp = refP.get(i);
                FairChunkScheduler.PlayerState cp = coreP.get(i);
                // Enqueue in a tight 4x4 coord box so Forget & re-enqueue constantly collide on same coordinates
                for (int k = 0; k < 4; k++) {
                    int cx = rng.nextInt(4), cz = rng.nextInt(4);
                    ref.enqueueChunk(rp, "c", cx, cz, rp.currentGeneration, 40 * KiB, 32);
                    core.enqueueChunk(cp, "c", cx, cz, cp.currentGeneration, 40 * KiB, 32);
                }
                if (rng.nextDouble() < 0.45) {
                    int fx = rng.nextInt(4), fz = rng.nextInt(4);
                    long rCan = ref.onForgetChunk(rp, fx, fz);
                    long cCan = core.onForgetChunk(cp, fx, fz);
                    require(rCan == cCan, "forget mismatch at T" + t);
                    if (rCan > 0) forgets++;
                    // Immediately re-enqueue same coord half the time
                    if (rng.nextBoolean()) {
                        ref.enqueueChunk(rp, "re", fx, fz, rp.currentGeneration, 40 * KiB, 32);
                        core.enqueueChunk(cp, "re", fx, fz, cp.currentGeneration, 40 * KiB, 32);
                    }
                    evs.add("P" + i + ":FORGET(" + fx + "," + fz + ")");
                }
                if (rng.nextDouble() < 0.08) {
                    ref.onDimensionSwitch(rp);
                    core.onDimensionSwitch(cp);
                    dimSwitches++;
                    evs.add("P" + i + ":DIM_GEN_" + rp.currentGeneration);
                }
            }
            ReferenceScheduler.TickReport rr = ref.drainTick(refP, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        require(forgets > 50 && dimSwitches > 10, "insufficient forget/dimSwitch coverage");
        passed++;
        System.out.println("[PASS] DIFF-08: 150 ticks Forget(" + forgets + ")/Re-enqueue/DimSwitch(" + dimSwitches
                + ") 100% identical (seed=" + seed + ")");
    }

    /** DIFF-09: NET_PAUSED / NET_THROTTLED transitions + continuous CPU Scale variation (150 ticks, seed 22409L). */
    private static void diff09NetPausedAndContinuousCpuScaleChanges() {
        final long seed = 22409L;
        final int ticks = 150;
        Random rng = new Random(seed);

        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            PlayerSessionKey rk = PlayerSessionKey.of("D9P" + i, 1L);
            refP.add(new ReferenceScheduler.PlayerState(rk, "D9P" + i));
            coreP.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), "D9P" + i));
        }

        TickStateComparator.TickSnapshot prev = null;
        for (int t = 1; t <= ticks; t++) {
            // Smoothly oscillating + random jitter CPU scale in [0.40, 1.05] (testing clamping to [0.50, 1.00])
            double cpuScale = 0.50 + 0.50 * Math.abs(Math.sin(t * 0.17)) + (rng.nextDouble() - 0.5) * 0.15;
            List<String> evs = new ArrayList<>(List.of(String.format("cpuScale=%.3f", cpuScale)));
            for (int i = 0; i < 6; i++) {
                double r = rng.nextDouble();
                if (r < 0.15) {
                    int st = rng.nextInt(3);
                    refP.get(i).netState = ReferenceScheduler.NetState.values()[st];
                    coreP.get(i).netState = FairChunkScheduler.NetState.values()[st];
                    evs.add("P" + i + ":" + refP.get(i).netState);
                }
                if (refP.get(i).queue.size() < 8) {
                    long sz = (rng.nextInt(20) == 0) ? 1600 * KiB : ((rng.nextInt(8) == 0) ? 450 * KiB : 40 * KiB);
                    ref.enqueueChunk(refP.get(i), "c", (t * 6 + i) & 255, t >>> 4, 1, sz, 64);
                    core.enqueueChunk(coreP.get(i), "c", (t * 6 + i) & 255, t >>> 4, 1, sz, 64);
                }
            }
            ReferenceScheduler.TickReport rr = ref.drainTick(refP, cpuScale, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, cpuScale, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;
            settleAllBoth(ref, core, rr.committedTokens);
        }
        passed++;
        System.out.println("[PASS] DIFF-09: 150 ticks NET_PAUSED/THROTTLED + continuous CPU scale changes 100% identical (seed="
                + seed + ")");
    }

    /** DIFF-10: Async success, async failure, duplicate/conflicting callbacks & disconnect/reconnect interleave (150 ticks). */
    private static void diff10AsyncSuccessFailureDuplicateAndReconnectInterleave() {
        final long seed = 22410L;
        final int ticks = 150;
        Random rng = new Random(seed);

        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        UUID[] uuids = new UUID[6];
        long[] epochs = new long[6];
        List<ReferenceScheduler.PlayerState> refP = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> coreP = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            uuids[i] = UUID.nameUUIDFromBytes(("D10_U" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            epochs[i] = 1L;
            PlayerSessionKey rk = new PlayerSessionKey(uuids[i], epochs[i]);
            refP.add(new ReferenceScheduler.PlayerState(rk, "U" + i));
            coreP.add(new FairChunkScheduler.PlayerState(toCoreKey(rk), "U" + i));
        }

        List<long[]> historyTokens = new ArrayList<>(); // [token, playerIdx, epoch]
        TickStateComparator.TickSnapshot prev = null;
        int asyncOk = 0, asyncFail = 0, dupPosts = 0, reconnects = 0;

        for (int t = 1; t <= ticks; t++) {
            List<String> evs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                while (refP.get(i).queue.size() < 4) {
                    int cx = rng.nextInt(32), cz = rng.nextInt(32);
                    ref.enqueueChunk(refP.get(i), "a", cx, cz, 1, 40 * KiB, 32);
                    core.enqueueChunk(coreP.get(i), "a", cx, cz, 1, 40 * KiB, 32);
                }
            }

            // Deliver delayed/duplicate/conflicting callbacks BEFORE tick drain
            for (int k = 0; k < 6 && !historyTokens.isEmpty(); k++) {
                long[] rec = historyTokens.get(rng.nextInt(historyTokens.size()));
                long tok = rec[0];
                int pIdx = (int) rec[1];
                long ep = rec[2];
                PlayerSessionKey rk = new PlayerSessionKey(uuids[pIdx], ep);
                com.teleportnetopt.core.PlayerSessionKey ck = toCoreKey(rk);
                if (rng.nextInt(4) == 0) {
                    ref.tracker().postFutureFailure(rk, tok, "sim-fail");
                    core.tracker().postFutureFailure(ck, tok, "sim-fail");
                    asyncFail++;
                } else {
                    ref.tracker().postFutureSuccess(rk, tok);
                    core.tracker().postFutureSuccess(ck, tok);
                    asyncOk++;
                }
                // Deliberate duplicate callback
                if (rng.nextBoolean()) {
                    ref.tracker().postFutureFailure(rk, tok, "dup");
                    core.tracker().postFutureFailure(ck, tok, "dup");
                    dupPosts++;
                }
            }

            // Occasionally disconnect & immediately reconnect SAME UUID with epoch+1!
            if (t % 12 == 0) {
                int idx = rng.nextInt(6);
                ref.onPlayerDisconnect(refP.get(idx));
                core.onPlayerDisconnect(coreP.get(idx));
                epochs[idx]++;
                PlayerSessionKey newRk = new PlayerSessionKey(uuids[idx], epochs[idx]);
                refP.set(idx, new ReferenceScheduler.PlayerState(newRk, "U" + idx));
                coreP.set(idx, new FairChunkScheduler.PlayerState(toCoreKey(newRk), "U" + idx));
                reconnects++;
                evs.add("U" + idx + ":RECONNECT_E" + epochs[idx]);
            }

            ReferenceScheduler.TickReport rr = ref.drainTick(refP, 1.0, true, evs);
            TickStateComparator.TickSnapshot cs = adaptCoreSnapshot(core.drainTick(coreP, 1.0, evs));
            TickStateComparator.assertTickEquals(rr.diffSnapshot, cs, prev);
            prev = rr.diffSnapshot;

            for (long tok : rr.committedTokens) {
                PlayerSessionKey owner = ref.tracker().sessionOfInFlight(tok);
                if (owner != null) {
                    int idx = -1;
                    for (int i = 0; i < 6; i++) if (uuids[i].equals(owner.playerUuid)) { idx = i; break; }
                    if (idx >= 0) {
                        historyTokens.add(new long[]{tok, idx, owner.connectionEpoch});
                        if (historyTokens.size() > 64) historyTokens.remove(0);
                    }
                }
            }
        }
        passed++;
        System.out.println("[PASS] DIFF-10: 150 ticks async ok(" + asyncOk + ")/fail(" + asyncFail
                + ")/dups(" + dupPosts + ")/reconnects(" + reconnects + ") 100% identical (seed=" + seed + ")");
    }
}
