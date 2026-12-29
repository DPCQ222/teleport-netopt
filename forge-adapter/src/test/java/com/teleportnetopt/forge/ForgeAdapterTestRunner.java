package com.teleportnetopt.forge;

/** Runs all 36 Forge Adapter Architecture & Integration prototype verification tests. */
public final class ForgeAdapterTestRunner {
    public static void main(String[] args) throws Exception {
        System.out.println("=== Teleport NetOpt 2.0.0 Stage F — Forge Adapter Interface Prototype Verification Suite ===");
        System.out.println("JVM: " + System.getProperty("java.version") + " (" + System.getProperty("java.vm.name") + ")");
        System.out.println("NOTE: Pure Java 17 interface prototype + test doubles driving real Core FairChunkScheduler (ZERO production Mixins).");
        int total = 0;
        total += ForgeBridgeContractTest.runAll();
        total += ForgeLifecycleIntegrationTest.runAll();
        total += ForgeThreadBoundaryTest.runAll();
        total += ForgeFallbackSafetyTest.runAll();
        System.out.println("\nFORGE ADAPTER PROTOTYPE SUITE: ALL " + total + " / 36 TESTS PASSED.");
        if (total != 36) {
            throw new AssertionError("Expected 36 tests, ran " + total);
        }
    }
}
