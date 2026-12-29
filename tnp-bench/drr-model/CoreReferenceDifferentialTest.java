package drrmodel;

import com.teleportnetopt.core.CoreTickSnapshot;
import com.teleportnetopt.core.FairChunkScheduler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P1 (Section 9): Real Tick-by-Tick Differential Test between
 *   - com.teleportnetopt.core.FairChunkScheduler (Pure Java 17 Core)
 *   - drrmodel.ReferenceScheduler (Reference DRR Model)
 *
 * Compares EVERY required field on EVERY tick via TickStateComparator:
 * globalByteDebt, bytesLeft, chunksLeft, tier2Committed, oversizedCommitted,
 * per-player netState, byteDeficit, chunkDeficit, byteDebt, queueTokenOrder,
 * committedTokens, inFlightTokenStates, inFlightChunkBytes, totalSentBytes, totalSentChunks.
 */
public final class CoreReferenceDifferentialTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static void main(String[] args) {
        System.out.println("=== Teleport NetOpt v2.2.3 Core vs Reference Tick-by-Tick Differential Suite ===");
        diffScenarioCaseA();
        diffScenarioCaseB();
        diffScenarioMixedEventsCpuPauseForgetChurn();
        diffScenarioMismatchDiagnostics();
        System.out.println("ALL " + passed + " CORE-VS-REFERENCE DIFFERENTIAL TESTS PASSED.");
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("DIFF TEST FAILED: " + msg);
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

    private static void diffScenarioCaseA() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        String[] names = {"A", "B", "C", "D"};
        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (String name : names) {
            PlayerSessionKey rk = PlayerSessionKey.of(name, 1L);
            com.teleportnetopt.core.PlayerSessionKey ck = new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, name));
            corePlayers.add(new FairChunkScheduler.PlayerState(ck, name));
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

        List<TickStateComparator.TickSnapshot> refSnaps = new ArrayList<>();
        List<TickStateComparator.TickSnapshot> coreSnaps = new ArrayList<>();
        for (int t = 1; t <= 5; t++) {
            List<String> evs = List.of("CaseA-Tick" + t);
            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, 1.0, true, evs);
            CoreTickSnapshot.TickSnapshot cs = core.drainTick(corePlayers, 1.0, evs);
            refSnaps.add(rr.diffSnapshot);
            coreSnaps.add(adaptCoreSnapshot(cs));
            for (long tok : rr.committedTokens) {
                PlayerSessionKey owner = ref.tracker().sessionOfInFlight(tok);
                ref.tracker().postFutureSuccess(owner, tok);
                core.tracker().postFutureSuccess(new com.teleportnetopt.core.PlayerSessionKey(owner.playerUuid, owner.connectionEpoch), tok);
            }
        }
        TickStateComparator.assertSequenceEquals(refSnaps, coreSnaps);
        passed++;
        System.out.println("[PASS] DIFF-01: Core vs Reference 100% identical across all 5 ticks of Case A");
    }

    private static void diffScenarioCaseB() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        String[] names = {"A", "B", "C"};
        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (String name : names) {
            PlayerSessionKey rk = PlayerSessionKey.of(name, 1L);
            com.teleportnetopt.core.PlayerSessionKey ck = new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, name));
            corePlayers.add(new FairChunkScheduler.PlayerState(ck, name));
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

        List<TickStateComparator.TickSnapshot> refSnaps = new ArrayList<>();
        List<TickStateComparator.TickSnapshot> coreSnaps = new ArrayList<>();
        for (int t = 1; t <= 10; t++) {
            List<String> evs = List.of("CaseB-Tick" + t);
            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, 1.0, true, evs);
            CoreTickSnapshot.TickSnapshot cs = core.drainTick(corePlayers, 1.0, evs);
            refSnaps.add(rr.diffSnapshot);
            coreSnaps.add(adaptCoreSnapshot(cs));
            for (long tok : rr.committedTokens) {
                PlayerSessionKey owner = ref.tracker().sessionOfInFlight(tok);
                ref.tracker().postFutureSuccess(owner, tok);
                core.tracker().postFutureSuccess(new com.teleportnetopt.core.PlayerSessionKey(owner.playerUuid, owner.connectionEpoch), tok);
            }
        }
        TickStateComparator.assertSequenceEquals(refSnaps, coreSnaps);
        passed++;
        System.out.println("[PASS] DIFF-02: Core vs Reference 100% identical across all 10 ticks of Case B");
    }

    private static void diffScenarioMixedEventsCpuPauseForgetChurn() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        List<ReferenceScheduler.PlayerState> refPlayers = new ArrayList<>();
        List<FairChunkScheduler.PlayerState> corePlayers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String n = "M" + i;
            PlayerSessionKey rk = PlayerSessionKey.of(n, 1L);
            com.teleportnetopt.core.PlayerSessionKey ck = new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
            refPlayers.add(new ReferenceScheduler.PlayerState(rk, n));
            corePlayers.add(new FairChunkScheduler.PlayerState(ck, n));
        }

        for (int i = 0; i < 4; i++) {
            for (int k = 0; k < 25; k++) {
                int cx = (k % 5) - 2, cz = (k / 5) - 2; // mixes P0, P1, P2
                long sz = (i == 0 && k == 0) ? 1700 * KiB : ((i == 1 && k == 0) ? 500 * KiB : 40 * KiB);
                ref.enqueueChunk(refPlayers.get(i), "m" + k, cx, cz, 1, sz, 128);
                core.enqueueChunk(corePlayers.get(i), "m" + k, cx, cz, 1, sz, 128);
            }
        }

        double[] cpuScales = {1.0, 0.5, 0.5, 0.75, 1.0, 0.6, 1.0, 1.0, 0.8, 1.0};
        List<TickStateComparator.TickSnapshot> refSnaps = new ArrayList<>();
        List<TickStateComparator.TickSnapshot> coreSnaps = new ArrayList<>();

        for (int t = 1; t <= cpuScales.length; t++) {
            List<String> evs = new ArrayList<>();
            evs.add("cpuScale=" + cpuScales[t - 1]);
            if (t == 2) {
                refPlayers.get(2).netState = ReferenceScheduler.NetState.NET_PAUSED;
                corePlayers.get(2).netState = FairChunkScheduler.NetState.NET_PAUSED;
                evs.add("M2->NET_PAUSED");
            }
            if (t == 3) {
                ref.onForgetChunk(refPlayers.get(3), 0, 0);
                core.onForgetChunk(corePlayers.get(3), 0, 0);
                ref.enqueueChunk(refPlayers.get(3), "reenq", 0, 0, 1, 40 * KiB, 128);
                core.enqueueChunk(corePlayers.get(3), "reenq", 0, 0, 1, 40 * KiB, 128);
                evs.add("M3:Forget+Reenqueue(0,0)");
            }
            if (t == 5) {
                refPlayers.get(2).netState = ReferenceScheduler.NetState.NET_THROTTLED;
                corePlayers.get(2).netState = FairChunkScheduler.NetState.NET_THROTTLED;
                evs.add("M2->NET_THROTTLED");
            }
            if (t == 6) {
                ref.onDimensionSwitch(refPlayers.get(3));
                core.onDimensionSwitch(corePlayers.get(3));
                ref.enqueueChunk(refPlayers.get(3), "g2", 0, 0, 2, 40 * KiB, 128);
                core.enqueueChunk(corePlayers.get(3), "g2", 0, 0, 2, 40 * KiB, 128);
                evs.add("M3:DimSwitch(gen2)");
            }
            if (t == 7) {
                // Dynamic join M4
                PlayerSessionKey rk = PlayerSessionKey.of("M4", 1L);
                com.teleportnetopt.core.PlayerSessionKey ck = new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
                ReferenceScheduler.PlayerState rp4 = new ReferenceScheduler.PlayerState(rk, "M4");
                FairChunkScheduler.PlayerState cp4 = new FairChunkScheduler.PlayerState(ck, "M4");
                refPlayers.add(rp4);
                corePlayers.add(cp4);
                for (int k = 0; k < 5; k++) {
                    ref.enqueueChunk(rp4, "j" + k, k, 0, 1, 40 * KiB, 64);
                    core.enqueueChunk(cp4, "j" + k, k, 0, 1, 40 * KiB, 64);
                }
                evs.add("M4:JOIN");
            }
            if (t == 8) {
                // Dynamic leave M1
                ref.onPlayerDisconnect(refPlayers.get(1));
                core.onPlayerDisconnect(corePlayers.get(1));
                refPlayers.remove(1);
                corePlayers.remove(1);
                evs.add("M1:DISCONNECT");
            }

            ReferenceScheduler.TickReport rr = ref.drainTick(refPlayers, cpuScales[t - 1], true, evs);
            CoreTickSnapshot.TickSnapshot cs = core.drainTick(corePlayers, cpuScales[t - 1], evs);
            refSnaps.add(rr.diffSnapshot);
            coreSnaps.add(adaptCoreSnapshot(cs));

            // Mix async successes & failures identically on both schedulers
            for (int idx = 0; idx < rr.committedTokens.size(); idx++) {
                long tok = rr.committedTokens.get(idx);
                PlayerSessionKey owner = ref.tracker().sessionOfInFlight(tok);
                com.teleportnetopt.core.PlayerSessionKey cOwner =
                        new com.teleportnetopt.core.PlayerSessionKey(owner.playerUuid, owner.connectionEpoch);
                if (idx % 4 == 0) {
                    ref.tracker().postFutureFailure(owner, tok, "sim-io");
                    core.tracker().postFutureFailure(cOwner, tok, "sim-io");
                } else {
                    ref.tracker().postFutureSuccess(owner, tok);
                    core.tracker().postFutureSuccess(cOwner, tok);
                }
            }
        }
        TickStateComparator.assertSequenceEquals(refSnaps, coreSnaps);
        passed++;
        System.out.println("[PASS] DIFF-03: Core vs Reference 100% identical across 10 ticks of CPU scale + Pause + Forget + DimSwitch + Join/Leave + Async Fail");
    }

    private static void diffScenarioMismatchDiagnostics() {
        ReferenceScheduler ref = new ReferenceScheduler(ReferenceScheduler.Config.defaultsKiB(),
                ReferenceScheduler.healthySink(), new InvariantChecker());
        FairChunkScheduler core = new FairChunkScheduler(FairChunkScheduler.Config.defaultsKiB(), healthyCoreTransport());

        PlayerSessionKey rk = PlayerSessionKey.of("DiagP", 1L);
        com.teleportnetopt.core.PlayerSessionKey ck = new com.teleportnetopt.core.PlayerSessionKey(rk.playerUuid, rk.connectionEpoch);
        ReferenceScheduler.PlayerState rp = new ReferenceScheduler.PlayerState(rk, "DiagP");
        FairChunkScheduler.PlayerState cp = new FairChunkScheduler.PlayerState(ck, "DiagP");

        ref.enqueueChunk(rp, "c0", 0, 0, 1, 40 * KiB, 64);
        core.enqueueChunk(cp, "c0", 0, 0, 1, 40 * KiB, 64);
        ref.enqueueChunk(rp, "c1", 1, 0, 1, 40 * KiB, 64);
        core.enqueueChunk(cp, "c1", 1, 0, 1, 40 * KiB, 64);

        TickStateComparator.TickSnapshot r1 = ref.drainTick(List.of(rp), 1.0, true, List.of("T1-identical")).diffSnapshot;
        TickStateComparator.TickSnapshot c1 = adaptCoreSnapshot(core.drainTick(List.of(cp), 1.0, List.of("T1-identical")));

        // Introduce deliberate divergence on Tick 2 (Core receives extra chunk)
        core.enqueueChunk(cp, "extra", 2, 0, 1, 40 * KiB, 64);
        TickStateComparator.TickSnapshot r2 = ref.drainTick(List.of(rp), 1.0, true, List.of("T2-divergent-core")).diffSnapshot;
        TickStateComparator.TickSnapshot c2 = adaptCoreSnapshot(core.drainTick(List.of(cp), 1.0, List.of("T2-divergent-core")));

        TickStateComparator.DifferentialMismatchException caught = null;
        try {
            TickStateComparator.assertSequenceEquals(List.of(r1, r2), List.of(c1, c2));
        } catch (TickStateComparator.DifferentialMismatchException ex) {
            caught = ex;
        }
        require(caught != null, "expected DifferentialMismatchException");
        require(caught.firstMismatchTick == 2, "expected firstMismatchTick=2, got " + caught.firstMismatchTick);
        require(caught.mismatchField != null && !caught.mismatchField.isEmpty(), "mismatchField missing");
        require(caught.referenceExpected != null && caught.coreActual != null, "expected/actual missing");
        require(caught.tickInputEvents.contains("T2-divergent-core"), "tickInputEvents missing");
        require(caught.previousTickSnapshot != null && caught.previousTickSnapshot.tick() == 1,
                "previousTickSnapshot missing");
        passed++;
        System.out.println("[PASS] DIFF-04: Intentional divergence emitted all 6 required fields (tick="
                + caught.firstMismatchTick + ", field=" + caught.mismatchField + ")");
    }
}
