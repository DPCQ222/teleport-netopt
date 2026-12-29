package com.teleportnetopt.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tail-best priority/distance/FIFO chunk queue with O(1) swap-remove and coordinate key index.
 * Pure Java 17 — zero external dependencies.
 */
public final class PlayerChunkQueue {

    public static final class ChunkTask {
        public final long dispatchToken;
        public final String label;
        public final long key;
        public final int cx;
        public final int cz;
        public final int generation;
        public final long enqueueSeq;
        public final long estimatedPayloadBytes;

        public ChunkTask(long dispatchToken, String label, int cx, int cz, int generation,
                         long enqueueSeq, long estimatedPayloadBytes) {
            if (dispatchToken <= 0L) throw new IllegalArgumentException("dispatchToken must be > 0");
            if (estimatedPayloadBytes <= 0L) throw new IllegalArgumentException("estimatedPayloadBytes must be > 0");
            this.dispatchToken = dispatchToken;
            this.label = label;
            this.key = pack(cx, cz);
            this.cx = cx;
            this.cz = cz;
            this.generation = generation;
            this.enqueueSeq = enqueueSeq;
            this.estimatedPayloadBytes = estimatedPayloadBytes;
        }

        public static long pack(int cx, int cz) {
            return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        }
    }

    private final ArrayList<ChunkTask> items = new ArrayList<>();
    private final Map<Long, Integer> keyToIndex = new HashMap<>();
    private long totalEstimatedBytes;
    private boolean orderDirty = true;
    private boolean hasOrderedOnce = false;
    private boolean lastSortByDistance = true;
    private int lastSortChunkX = Integer.MIN_VALUE;
    private int lastSortChunkZ = Integer.MIN_VALUE;

    public static int priorityOf(int cx, int cz, int px, int pz, int p0Radius, int p1Radius) {
        int d = Math.max(Math.abs(cx - px), Math.abs(cz - pz));
        if (d <= p0Radius) return 0;
        if (d <= p1Radius) return 1;
        return 2;
    }

    public static long distSqChunks(int cx, int cz, int px, int pz) {
        long dx = cx - px;
        long dz = cz - pz;
        return dx * dx + dz * dz;
    }

    public static int compareForTailBest(ChunkTask a, ChunkTask b, int px, int pz, int p0Radius, int p1Radius) {
        int prioA = priorityOf(a.cx, a.cz, px, pz, p0Radius, p1Radius);
        int prioB = priorityOf(b.cx, b.cz, px, pz, p0Radius, p1Radius);
        if (prioA != prioB) return Integer.compare(prioB, prioA);
        long distA = distSqChunks(a.cx, a.cz, px, pz);
        long distB = distSqChunks(b.cx, b.cz, px, pz);
        if (distA != distB) return Long.compare(distB, distA);
        return Long.compare(b.enqueueSeq, a.enqueueSeq);
    }

    public boolean enqueue(ChunkTask task, int maxQueued, int currentGeneration, ChunkTask[] outReplaced) {
        if (outReplaced != null && outReplaced.length > 0) outReplaced[0] = null;
        if (task.generation != currentGeneration) return false;
        Integer existingIdx = keyToIndex.get(task.key);
        if (existingIdx != null) {
            ChunkTask old = items.get(existingIdx);
            if (outReplaced != null && outReplaced.length > 0) outReplaced[0] = old;
            totalEstimatedBytes += (task.estimatedPayloadBytes - old.estimatedPayloadBytes);
            items.set(existingIdx, task);
            orderDirty = true;
            return true;
        }
        if (items.size() >= maxQueued) return false;
        int idx = items.size();
        items.add(task);
        keyToIndex.put(task.key, idx);
        totalEstimatedBytes += task.estimatedPayloadBytes;
        orderDirty = true;
        return true;
    }

    public ChunkTask cancelByKey(long key) {
        Integer idxObj = keyToIndex.remove(key);
        if (idxObj == null) return null;
        int idx = idxObj;
        int lastIdx = items.size() - 1;
        ChunkTask removed = items.get(idx);
        totalEstimatedBytes -= removed.estimatedPayloadBytes;
        if (idx != lastIdx) {
            ChunkTask moved = items.get(lastIdx);
            items.set(idx, moved);
            keyToIndex.put(moved.key, idx);
            orderDirty = true;
        }
        items.remove(lastIdx);
        return removed;
    }

    /**
     * Ensures the best next-to-dispatch task resides at the array tail (items.size() - 1) and
     * keeps keyToIndex strictly synchronized:
     * - sortByDistance == true : priority (P0>P1>P2), then closest chunk distSq, then FIFO (enqueueSeq ASC).
     * - sortByDistance == false: strict FIFO (earliest enqueueSeq placed at array tail for O(1) tail pop).
     */
    public void ensureOrdered(int playerChunkX, int playerChunkZ,
                              int p0Radius, int p1Radius, boolean sortByDistance) {
        if (!orderDirty && hasOrderedOnce && sortByDistance == lastSortByDistance
                && (!sortByDistance || (playerChunkX == lastSortChunkX && playerChunkZ == lastSortChunkZ))) {
            return;
        }
        if (sortByDistance) {
            items.sort((a, b) -> compareForTailBest(a, b, playerChunkX, playerChunkZ, p0Radius, p1Radius));
            lastSortChunkX = playerChunkX;
            lastSortChunkZ = playerChunkZ;
        } else {
            items.sort((a, b) -> Long.compare(b.enqueueSeq, a.enqueueSeq));
        }
        keyToIndex.clear();
        for (int i = 0, n = items.size(); i < n; i++) {
            keyToIndex.put(items.get(i).key, i);
        }
        lastSortByDistance = sortByDistance;
        hasOrderedOnce = true;
        orderDirty = false;
    }

    public ChunkTask peekBest() {
        return items.isEmpty() ? null : items.get(items.size() - 1);
    }

    public ChunkTask pollExactTail(long expectedToken) {
        int lastIdx = items.size() - 1;
        ChunkTask tail = items.get(lastIdx);
        if (tail.dispatchToken != expectedToken) {
            throw new IllegalStateException("Tail dispatchToken mismatch");
        }
        items.remove(lastIdx);
        keyToIndex.remove(tail.key);
        totalEstimatedBytes -= tail.estimatedPayloadBytes;
        return tail;
    }

    public List<ChunkTask> drainAllForClear() {
        List<ChunkTask> dropped = new ArrayList<>(items);
        items.clear();
        keyToIndex.clear();
        totalEstimatedBytes = 0;
        orderDirty = false;
        hasOrderedOnce = false;
        return dropped;
    }

    public List<Long> snapshotTokenOrderBestFirst() {
        List<Long> out = new ArrayList<>(items.size());
        for (int i = items.size() - 1; i >= 0; i--) {
            out.add(items.get(i).dispatchToken);
        }
        return out;
    }

    public int size() { return items.size(); }
    public boolean isEmpty() { return items.isEmpty(); }
    public long totalEstimatedBytes() { return totalEstimatedBytes; }
}
