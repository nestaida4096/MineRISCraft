package net.nestaida.mineriscraft.vm;

import java.util.Optional;
import java.util.UUID;

/**
 * Headless benchmark for the production VM execution worker and embedded firmware boot path.
 * Does not initialize Minecraft, a game server, a client, or any platform loader.
 */
public final class VmExecutionWorkerBenchmark {
    private VmExecutionWorkerBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        long durationMillis = args.length > 0 ? Long.parseLong(args[0]) : 30_000L;
        if (durationMillis < 5_000L || durationMillis > 180_000L) {
            throw new IllegalArgumentException("durationMillis must be in 5000..180000");
        }

        VmResourceLimits limits = VmResourceLimits.multiplayerDefaults();
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            UUID owner = UUID.randomUUID();
            Optional<VmRuntimeManager.GuestHandle> created = manager.create(owner, 512);
            if (created.isEmpty()) {
                throw new IllegalStateException("Could not reserve 512 MiB headless benchmark guest.");
            }
            UUID guestId = created.get().id();
            SednaVm vm = manager.getVm(guestId)
                    .orElseThrow(() -> new IllegalStateException("Headless benchmark guest disappeared."));

            try (VmExecutionWorker worker = new VmExecutionWorker(manager, limits)) {
                // Allow firmware initialization and JIT warmup to proceed through the real worker.
                Thread.sleep(10_000L);
                long beforeInstructions = vm.instructionsRetired();
                NativeR5Cpu.NativeExecutionMetrics beforeNative = vm.nativeExecutionMetrics();
                long started = System.nanoTime();
                Thread.sleep(durationMillis);
                long elapsedNanos = System.nanoTime() - started;
                long retired = vm.instructionsRetired() - beforeInstructions;
                NativeR5Cpu.NativeExecutionMetrics afterNative = vm.nativeExecutionMetrics();

                System.out.printf("MineRISCraft headless ExecutionWorker benchmark%n"
                                + "minecraftStarted=false%n"
                                + "worker=production-VmExecutionWorker%n"
                                + "guestRamMiB=512%n"
                                + "durationMillis=%d%n"
                                + "elapsedNanos=%d%n"
                                + "instructionsRetired=%d%n"
                                + "mips=%.6f%n"
                                + "nativeOptIn=%s%n"
                                + "nativeEngineAvailable=%s%n"
                                + "nativeRunsMeasured=%d%n"
                                + "nativeInstructionsRetiredMeasured=%d%n"
                                + "interpreterFallbacksMeasured=%d%n"
                                + "externalRamWritesMeasured=%d%n"
                                + "externalRamWriteBytesMeasured=%d%n"
                                + "nativeCachedBlocks=%d%n"
                                + "nativePeakCachedBlocks=%d%n"
                                + "nativeLastExitReason=%s%n"
                                + "validation=%s%n",
                        durationMillis, elapsedNanos, retired,
                        VmExecutionWorker.calculateMips(retired, elapsedNanos),
                        afterNative.optInEnabled(), afterNative.engineAvailable(),
                        delta(afterNative.nativeRunCount(), beforeNative.nativeRunCount()),
                        delta(afterNative.nativeInstructionsRetired(), beforeNative.nativeInstructionsRetired()),
                        delta(afterNative.interpreterFallbackCount(), beforeNative.interpreterFallbackCount()),
                        delta(afterNative.externalRamWriteCount(), beforeNative.externalRamWriteCount()),
                        delta(afterNative.externalRamWriteBytes(), beforeNative.externalRamWriteBytes()),
                        afterNative.cachedBlockCount(), afterNative.peakCachedBlockCount(),
                        afterNative.lastExitReason(), retired > 0 ? "PASS" : "NO_GUEST_PROGRESS");
                if (retired <= 0) {
                    throw new IllegalStateException("Headless firmware/worker path retired no guest instructions.");
                }
            }
        }
    }

    private static long delta(long after, long before) {
        return after >= before ? after - before : 0L;
    }
}
