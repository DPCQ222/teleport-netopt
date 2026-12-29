package com.teleportnetopt.forge.fakes;

import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Test double for ForgeThreadExecutor with strict Server Thread enforcement. */
public final class FakeForgeThreadExecutor implements ForgeThreadExecutor {
    private volatile Thread serverThread;
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final Queue<Runnable> pendingTasks = new ConcurrentLinkedQueue<>();

    public FakeForgeThreadExecutor() {
        this.serverThread = Thread.currentThread();
    }

    public void bindCurrentThreadAsServerThread() {
        this.serverThread = Thread.currentThread();
    }

    public void markShutdown() {
        this.shutdown.set(true);
    }

    @Override
    public boolean isServerThread() {
        return Thread.currentThread() == serverThread;
    }

    @Override
    public void assertServerThread(String operation) {
        if (!isServerThread()) {
            throw new IllegalStateException("Cross-thread violation on " + operation
                    + ": expected ServerThread=" + serverThread.getName()
                    + ", actual=" + Thread.currentThread().getName());
        }
    }

    @Override
    public boolean executeOnServerThread(Runnable task) {
        if (shutdown.get()) return false;
        pendingTasks.offer(task);
        return true;
    }

    @Override
    public boolean isShutdown() {
        return shutdown.get();
    }

    public int drainPendingOnServerThread() {
        assertServerThread("FakeForgeThreadExecutor.drainPending");
        int ran = 0;
        Runnable r;
        while ((r = pendingTasks.poll()) != null) {
            r.run();
            ran++;
        }
        return ran;
    }

    public List<Runnable> remainingTasks() {
        return new ArrayList<>(pendingTasks);
    }
}
