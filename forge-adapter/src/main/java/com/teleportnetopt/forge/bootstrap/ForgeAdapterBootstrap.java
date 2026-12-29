package com.teleportnetopt.forge.bootstrap;

import com.teleportnetopt.core.FairChunkScheduler;
import com.teleportnetopt.forge.bridge.ForgeThreadExecutor;
import com.teleportnetopt.forge.bridge.VanillaStateBridge;
import com.teleportnetopt.forge.chunk.ForgeChunkPacketFactory;
import com.teleportnetopt.forge.chunk.ForgeChunkSource;
import com.teleportnetopt.forge.chunk.ForgeChunkTaskFactory;
import com.teleportnetopt.forge.network.ChunkDeliveryPort;
import com.teleportnetopt.forge.network.DefaultForgeDispatchCoordinator;
import com.teleportnetopt.forge.network.DefaultForgeFallbackController;
import com.teleportnetopt.forge.network.ForgeDispatchCoordinator;
import com.teleportnetopt.forge.network.ForgeFallbackController;

import java.util.function.Supplier;

/**
 * Pure-Java design-phase bootstrap (zero @Mod, zero production Mixins).
 * Guarantees safe pre-capture fallback to DISABLED_PASSTHROUGH if Core initialization fails.
 */
public final class ForgeAdapterBootstrap {

    public record BootstrapResult(
            boolean initialized,
            ForgeDispatchCoordinator coordinator,
            ForgeFallbackController fallbackController,
            String errorDetail
    ) {}

    private ForgeAdapterBootstrap() {}

    public static BootstrapResult initialize(
            Supplier<FairChunkScheduler.Config> configSupplier,
            int maxQueuedPerPlayer,
            int maxConsecutiveAsyncFailuresBeforeDisconnect,
            ForgeThreadExecutor executor,
            ForgeChunkSource chunkSource,
            ForgeChunkTaskFactory taskFactory,
            ForgeChunkPacketFactory packetFactory,
            VanillaStateBridge vanillaState,
            ChunkDeliveryPort deliveryPort) {
        executor.assertServerThread("ForgeAdapterBootstrap.initialize");
        ForgeFallbackController fallback = new DefaultForgeFallbackController(
                executor, maxConsecutiveAsyncFailuresBeforeDisconnect);
        try {
            FairChunkScheduler.Config cfg = configSupplier.get();
            if (cfg == null) {
                throw new IllegalStateException("Scheduler config supplier returned null");
            }
            ForgeDispatchCoordinator coordinator = new DefaultForgeDispatchCoordinator(
                    cfg, maxQueuedPerPlayer, executor, chunkSource, taskFactory,
                    packetFactory, vanillaState, deliveryPort, fallback);
            return new BootstrapResult(true, coordinator, fallback, "OK");
        } catch (RuntimeException ex) {
            fallback.handleFailure(
                    ForgeFallbackController.FallbackTrigger.CORE_INIT_FAILURE,
                    null, ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return new BootstrapResult(false, null, fallback, ex.getMessage());
        }
    }
}
