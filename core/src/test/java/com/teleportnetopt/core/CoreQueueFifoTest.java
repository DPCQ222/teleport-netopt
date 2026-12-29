package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Independent unit test suite for PlayerChunkQueue FIFO semantics (FIFO-01 .. FIFO-07).
 * Verifies:
 * - sortByDistance == false strictly preserves FIFO ordering (never LIFO!)
 * - cancelByKey, same-coordinate overwrite, Forget, totalEstimatedBytes, keyToIndex,
 *   high-volume enqueue/poll, mode/position switching, and sortByDistance == true regression safety.
 */
public final class CoreQueueFifoTest {

    private static final long KiB = 1024L;
    private static int passed = 0;

    public static int runAll() {
        passed = 0;
        System.out.println("=== Core PlayerChunkQueue FIFO Semantics Suite (FIFO-01 .. FIFO-07) ===");
        testFifo01BasicAbcOrder();
        testFifo02MidwayInsertOlderStillFirst();
        testFifo03CancelMiddleTaskPreservesFifo();
        testFifo04SameCoordinateOverwriteMovesToBackFifo();
        testFifo05LargeVolumeEnqueuePollZeroLoss();
        testFifo06PlayerPositionAndModeSwitchConsistency();
        testFifo07SortByDistanceTrueNoRegression();
        System.out.println("CORE QUEUE FIFO SUITE: ALL " + passed + " TESTS PASSED.");
        return passed;
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FIFO TEST FAILED: " + msg);
    }

    private static void pass(String id, String detail) {
        passed++;
        System.out.println("[PASS] " + id + ": " + detail);
    }

    private static PlayerChunkQueue.ChunkTask task(long tok, String lbl, int cx, int cz, long seq, long bytes) {
        return new PlayerChunkQueue.ChunkTask(tok, lbl, cx, cz, 1, seq, bytes);
    }

    /** FIFO-01: sortByDistance=false, enqueue A/B/C -> dequeue strictly A/B/C. */
    private static void testFifo01BasicAbcOrder() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        require(q.enqueue(task(1, "A", 10, 10, 1, 40 * KiB), 64, 1, null), "enq A");
        require(q.enqueue(task(2, "B", 0, 0, 2, 40 * KiB), 64, 1, null), "enq B");
        require(q.enqueue(task(3, "C", 1, 1, 3, 40 * KiB), 64, 1, null), "enq C");

        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.snapshotTokenOrderBestFirst().equals(List.of(1L, 2L, 3L)),
                "expected FIFO snapshot [1,2,3], got " + q.snapshotTokenOrderBestFirst());

        PlayerChunkQueue.ChunkTask p1 = q.pollExactTail(q.peekBest().dispatchToken);
        PlayerChunkQueue.ChunkTask p2 = q.pollExactTail(q.peekBest().dispatchToken);
        PlayerChunkQueue.ChunkTask p3 = q.pollExactTail(q.peekBest().dispatchToken);
        require("A".equals(p1.label) && "B".equals(p2.label) && "C".equals(p3.label),
                "expected A,B,C got " + p1.label + "," + p2.label + "," + p3.label);
        require(q.isEmpty() && q.totalEstimatedBytes() == 0, "queue must be empty & bytes=0");
        pass("FIFO-01", "sortByDistance=false dequeued A -> B -> C strictly in FIFO order");
    }

    /** FIFO-02: Interleaved mid-way inserts never jump ahead of older queued tasks. */
    private static void testFifo02MidwayInsertOlderStillFirst() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        q.enqueue(task(1, "A", 5, 5, 1, 20 * KiB), 64, 1, null);
        q.enqueue(task(2, "B", 6, 6, 2, 30 * KiB), 64, 1, null);
        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.pollExactTail(1L).label.equals("A"), "A must pop first");

        // Insert C & D mid-way (even at closer coords (0,0)!) -> B must still pop before C & D!
        q.enqueue(task(3, "C", 0, 0, 3, 25 * KiB), 64, 1, null);
        q.enqueue(task(4, "D", 0, 1, 4, 35 * KiB), 64, 1, null);
        q.ensureOrdered(0, 0, 1, 3, false);

        require(q.totalEstimatedBytes() == (30 + 25 + 35) * KiB, "totalEstimatedBytes mismatch");
        require(q.pollExactTail(2L).label.equals("B"), "older B must pop before newly inserted C/D");
        require(q.pollExactTail(3L).label.equals("C"), "C must pop next");
        require(q.pollExactTail(4L).label.equals("D"), "D must pop last");
        require(q.isEmpty() && q.totalEstimatedBytes() == 0, "clean empty state");
        pass("FIFO-02", "Mid-way inserts (C, D) preserved older task B priority cleanly");
    }

    /** FIFO-03: Cancelling a middle task (Forget) via swap-remove still preserves strict FIFO for remaining tasks. */
    private static void testFifo03CancelMiddleTaskPreservesFifo() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        for (int i = 1; i <= 5; i++) {
            q.enqueue(task(i, "T" + i, i, 0, i, i * 10 * KiB), 64, 1, null);
        }
        q.ensureOrdered(0, 0, 1, 3, false);
        // Cancel T3 (middle) and T2 (near tail)
        PlayerChunkQueue.ChunkTask c3 = q.cancelByKey(PlayerChunkQueue.ChunkTask.pack(3, 0));
        PlayerChunkQueue.ChunkTask c2 = q.cancelByKey(PlayerChunkQueue.ChunkTask.pack(2, 0));
        require(c3 != null && c3.dispatchToken == 3L && c2 != null && c2.dispatchToken == 2L, "cancel failed");
        require(q.size() == 3 && q.totalEstimatedBytes() == (10 + 40 + 50) * KiB, "size/bytes after cancel wrong");

        q.ensureOrdered(0, 0, 1, 3, false);
        List<Long> order = new ArrayList<>();
        while (!q.isEmpty()) {
            order.add(q.pollExactTail(q.peekBest().dispatchToken).dispatchToken);
        }
        require(order.equals(List.of(1L, 4L, 5L)), "expected [1,4,5], got " + order);
        require(q.totalEstimatedBytes() == 0, "bytes zero after drain");
        pass("FIFO-03", "Middle cancelByKey (Forget) preserved exact FIFO [1, 4, 5] & byte/index integrity");
    }

    /**
     * FIFO-04: Explicit same-coordinate overwrite rule under FIFO:
     * Overwriting existing coordinate (cx, cz) retires old task instance and assigns the new task's
     * newer enqueueSeq, so the replacement moves to the BACK of the FIFO queue (never cuts in line).
     */
    private static void testFifo04SameCoordinateOverwriteMovesToBackFifo() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        PlayerChunkQueue.ChunkTask[] replaced = new PlayerChunkQueue.ChunkTask[1];

        q.enqueue(task(1, "A_old", 1, 1, 1, 20 * KiB), 64, 1, replaced);
        require(replaced[0] == null, "no replacement expected");
        q.enqueue(task(2, "B", 2, 2, 2, 30 * KiB), 64, 1, replaced);
        q.enqueue(task(3, "C", 3, 3, 3, 40 * KiB), 64, 1, replaced);

        // Overwrite coordinate (1,1) with newer token 4 (enqueueSeq = 4, 50 KiB)
        q.enqueue(task(4, "A_new", 1, 1, 4, 50 * KiB), 64, 1, replaced);
        require(replaced[0] != null && replaced[0].dispatchToken == 1L, "expected old token 1 replaced");
        require(q.size() == 3 && q.totalEstimatedBytes() == (30 + 40 + 50) * KiB, "byte delta on overwrite wrong");

        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.pollExactTail(2L).label.equals("B"), "B (seq=2) must pop before overwritten A_new (seq=4)");
        require(q.pollExactTail(3L).label.equals("C"), "C (seq=3) must pop next");
        require(q.pollExactTail(4L).label.equals("A_new"), "A_new (seq=4) must pop last in FIFO order");
        require(q.isEmpty() && q.totalEstimatedBytes() == 0, "clean empty state");
        pass("FIFO-04", "Same-coordinate overwrite retired old token 1, updated bytes, and placed new token 4 at FIFO back");
    }

    /** FIFO-05: Large-volume interleaved enqueue & dequeue (10,000 tasks) with zero loss and exact monotonic FIFO order. */
    private static void testFifo05LargeVolumeEnqueuePollZeroLoss() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        final int total = 10_000;
        long nextSeq = 1L;
        long expectedNextPop = 1L;
        int poppedCount = 0;

        // Enqueue in waves of 50 and pop 25 each wave (keeps continuous backlog of up to ~5,000 while verifying FIFO!)
        for (int wave = 0; wave < total / 50; wave++) {
            for (int k = 0; k < 50; k++) {
                long id = nextSeq++;
                int cx = (int) (id & 1023L);
                int cz = (int) (id >>> 10);
                require(q.enqueue(task(id, "V" + id, cx, cz, id, 16 * KiB), 20_000, 1, null), "enq " + id);
            }
            q.ensureOrdered(0, 0, 1, 3, false);
            for (int k = 0; k < 25; k++) {
                PlayerChunkQueue.ChunkTask best = q.peekBest();
                require(best != null && best.dispatchToken == expectedNextPop,
                        "FIFO violation: expected=" + expectedNextPop + ", actual=" + (best == null ? "null" : best.dispatchToken));
                q.pollExactTail(best.dispatchToken);
                expectedNextPop++;
                poppedCount++;
            }
        }
        // Drain remaining 5,000
        q.ensureOrdered(0, 0, 1, 3, false);
        while (!q.isEmpty()) {
            PlayerChunkQueue.ChunkTask best = q.peekBest();
            require(best.dispatchToken == expectedNextPop, "drain FIFO violation at " + expectedNextPop);
            q.pollExactTail(best.dispatchToken);
            expectedNextPop++;
            poppedCount++;
        }
        require(poppedCount == total && q.isEmpty() && q.totalEstimatedBytes() == 0,
                "loss detected: popped=" + poppedCount);
        pass("FIFO-05", "10,000 interleaved enqueue/poll ops completed with 0 loss and exact 1..10000 FIFO order");
    }

    /** FIFO-06: Switching player position AND toggling sortByDistance (false -> true -> false) keeps queue & index exact. */
    private static void testFifo06PlayerPositionAndModeSwitchConsistency() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        // Token 1: far (20,20), seq=1; Token 2: mid (2,0), seq=2; Token 3: near (0,0), seq=3
        q.enqueue(task(1, "FAR", 20, 20, 1, 40 * KiB), 64, 1, null);
        q.enqueue(task(2, "MID", 2, 0, 2, 40 * KiB), 64, 1, null);
        q.enqueue(task(3, "NEAR", 0, 0, 3, 40 * KiB), 64, 1, null);

        // Mode 1: sortByDistance=false -> FIFO [1, 2, 3]
        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.peekBest().dispatchToken == 1L, "FIFO mode must expose token 1 (FAR) first");

        // Switch to sortByDistance=true at (0,0) -> [3 (P0), 2 (P1), 1 (P2)]
        q.ensureOrdered(0, 0, 1, 3, true);
        require(q.snapshotTokenOrderBestFirst().equals(List.of(3L, 2L, 1L)),
                "distance mode at (0,0) expected [3,2,1], got " + q.snapshotTokenOrderBestFirst());

        // Move player to (20,20) under sortByDistance=true -> [1 (P0), 2 (P2 closer), 3 (P2 farther)]
        q.ensureOrdered(20, 20, 1, 3, true);
        require(q.peekBest().dispatchToken == 1L, "at (20,20) token 1 must be best");

        // Switch back to sortByDistance=false -> must immediately restore FIFO [1, 2, 3], then cancel(2) & pop [1, 3]
        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.snapshotTokenOrderBestFirst().equals(List.of(1L, 2L, 3L)),
                "switch back to FIFO expected [1,2,3], got " + q.snapshotTokenOrderBestFirst());
        require(q.cancelByKey(PlayerChunkQueue.ChunkTask.pack(2, 0)).dispatchToken == 2L, "cancel after mode switch");
        q.ensureOrdered(0, 0, 1, 3, false);
        require(q.pollExactTail(1L).dispatchToken == 1L && q.pollExactTail(3L).dispatchToken == 3L && q.isEmpty(),
                "final drain after mode switch failed");
        pass("FIFO-06", "Player position moves & sortByDistance toggles (false->true->false) preserved order & index integrity");
    }

    /** FIFO-07: sortByDistance=true regression guard (P0 > P1 > P2, closer distSq first, equal-distance FIFO). */
    private static void testFifo07SortByDistanceTrueNoRegression() {
        PlayerChunkQueue q = new PlayerChunkQueue();
        // Player at (0,0), p0Radius=1, p1Radius=3
        q.enqueue(task(1, "P2_far", 10, 10, 1, 40 * KiB), 64, 1, null);
        q.enqueue(task(2, "P1_tie_first", 2, 0, 2, 40 * KiB), 64, 1, null);  // distSq=4, seq=2
        q.enqueue(task(3, "P1_tie_second", -2, 0, 3, 40 * KiB), 64, 1, null); // distSq=4, seq=3
        q.enqueue(task(4, "P0_diag", 1, 1, 4, 40 * KiB), 64, 1, null);       // distSq=2, P0
        q.enqueue(task(5, "P0_center", 0, 0, 5, 40 * KiB), 64, 1, null);     // distSq=0, P0

        q.ensureOrdered(0, 0, 1, 3, true);
        List<Long> actual = new ArrayList<>();
        while (!q.isEmpty()) {
            actual.add(q.pollExactTail(q.peekBest().dispatchToken).dispatchToken);
        }
        // Expected: P0_center(5) -> P0_diag(4) -> P1_tie_first(2) -> P1_tie_second(3) -> P2_far(1)
        require(actual.equals(List.of(5L, 4L, 2L, 3L, 1L)),
                "sortByDistance=true regression: expected [5,4,2,3,1], got " + actual);
        pass("FIFO-07", "sortByDistance=true preserved P0>P1>P2, distSq ASC, and equal-distance FIFO [5,4,2,3,1]");
    }
}
