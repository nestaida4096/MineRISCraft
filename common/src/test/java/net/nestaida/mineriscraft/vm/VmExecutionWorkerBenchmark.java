package net.nestaida.mineriscraft.vm;

import java.util.Optional;
import java.util.UUID;

/**
 * Headless benchmark for the production VM execution worker.
 *
 * <p>Uses a tiny deterministic RV64 guest loop in RAM so the benchmark does
 * not depend on generated OpenSBI/EDK2 resources. This validates the worker,
 * scheduler and CPU execution path, but is not a firmware-boot benchmark.</p>
 *
 * <p>Does not initialize Minecraft, a game server, a client, or a platform loader.</p>
 */
public final class VmExecutionWorkerBenchmark {
    // addi x1, x1, 1; jal x0, -4
    private static final byte[] GUEST_LOOP = {
            (byte) 0x93, (byte) 0x80, (byte) 0x10, (byte) 0x00,
            (byte) 0x6f, (byte) 0xf0, (byte) 0xdf, (byte) 0xff
    };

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

            // The Sedna boot trampoline transfers control to RAM_BASE. Install
            // a deterministic guest loop there before the production worker starts.
            vm.writePhysicalMemory(SednaVm.RAM_BASE, GUEST_LOOP);
            if (vm.hasFirmwareInstalled()) {
                throw new IllegalStateException("Synthetic worker benchmark unexpectedly has firmware installed.");
            }

            try (VmExecutionWorker worker = new VmExecutionWorker(manager, limits)) {
                // Allow worker scheduling and JIT warmup to proceed.
                Thread.sleep(10_000L);
                long beforeInstructions = vm.instructionsRetired();
                NativeR5Cpu.NativeExecutionMetrics beforeNative = vm.nativeExecutionMetrics();
                long started = System.nanoTime();
                Thread.sleep(durationMillis);
                long elapsedNanos = System.nanoTime() - started;
                long retired = vm.instructionsRetired() - beforeInstructions;
                NativeR5Cpu.NativeExecutionMetrics afterNative = vm.nativeExecutionMetrics();
                long pc = vm.programCounter();
                boolean guestPcValid = Long.compareUnsigned(pc, SednaVm.RAM_BASE) >= 0
                        && Long.compareUnsigned(pc, SednaVm.RAM_BASE + GUEST_LOOP.length) < 0;

                System.out.printf("MineRISCraft headless ExecutionWorker benchmark%n"
                                + "minecraftStarted=false%n"
                                + "worker=production-VmExecutionWorker%n"
                                + "guestRamMiB=512%n"
                                + "guestProgram=synthetic-rv64-integer-loop%n"
                                + "firmwareInstalled=%s%n"
                                + "programCounter=0x%x%n"
                                + "guestPcValid=%s%n"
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
                        vm.hasFirmwareInstalled(), pc, guestPcValid,
                        durationMillis, elapsedNanos, retired,
                        VmExecutionWorker.calculateMips(retired, elapsedNanos),
                        afterNative.optInEnabled(), afterNative.engineAvailable(),
                        delta(afterNative.nativeRunCount(), beforeNative.nativeRunCount()),
                        delta(afterNative.nativeInstructionsRetired(), beforeNative.nativeInstructionsRetired()),
                        delta(afterNative.interpreterFallbackCount(), beforeNative.interpreterFallbackCount()),
                        delta(afterNative.externalRamWriteCount(), beforeNative.externalRamWriteCount()),
                        delta(afterNative.externalRamWriteBytes(), beforeNative.externalRamWriteBytes()),
                        afterNative.cachedBlockCount(), afterNative.peakCachedBlockCount(),
                        afterNative.lastExitReason(),
                        retired > 0 && guestPcValid ? "PASS" : "NO_GUEST_PROGRESS_OR_INVALID_PC");
                if (retired <= 0 || !guestPcValid) {
                    throw new IllegalStateException(
                            "Headless ExecutionWorker did not execute the synthetic guest loop: "
                                    + "retired=" + retired + ", pc=0x" + Long.toUnsignedString(pc, 16));
                }
            }
        }
    }

    private static long delta(long after, long before) {
        return after >= before ? after - before : 0L;
    }
}
