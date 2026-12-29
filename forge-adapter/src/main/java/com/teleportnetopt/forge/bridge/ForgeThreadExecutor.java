package com.teleportnetopt.forge.bridge;

/**
 * Encapsulates Minecraft Server Thread ownership verification and safe cross-thread dispatch.
 * Only {@link #isServerThread()} and {@link #executeOnServerThread(Runnable)} may be called asynchronously.
 */
public interface ForgeThreadExecutor {

    boolean isServerThread();

    void assertServerThread(String operation);

    /**
     * Submits a runnable to the Server Thread. Returns {@code false} if the server is stopping/stopped.
     */
    boolean executeOnServerThread(Runnable task);

    boolean isShutdown();
}
