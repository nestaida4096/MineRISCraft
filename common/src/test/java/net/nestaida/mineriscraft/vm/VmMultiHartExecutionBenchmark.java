package net.nestaida.mineriscraft.vm;

/**
 * Compares 1, 2 and 4 interpreter harts with the same deterministic RV64 loop.
 * This isolates the configurable-hart scheduler; it is not a firmware or desktop benchmark.
 */
public final class VmMultiHartExecutionBenchmark {
    // addi x1, x1, 1; jal x0, -4
    private static final byte[] GUEST_LOOP = {
            (byte) 0x93, (byte) 0x80, (byte) 0x10, (byte) 0x00,
            (byte) 0x6f, (byte) 0xf0, (byte) 0xdf, (byte) 0xff
    };

    private static final int BATCH_CYCLES = 32_768;

    private VmMultiHartExecutionBenchmark() {
    }

    public static void main(String[] args) {
        final long warmupMillis = args.length > 0 ? Long.parseLong(args[0]) : 2_000L;
        final long measurementMillis = args.length > 1 ? Long.parseLong(args[1]) : 5_000L;
        if (warmupMillis < 100L || warmupMillis > 60_000L
                || measurementMillis < 500L || measurementMillis > 60_000L) {
            throw new IllegalArgumentException("Expected warmup 100..60000 ms and measurement 500..60000 ms.");
        }

        final VmResourceLimits limits = new VmResourceLimits(
                1, 1, 64, 64, Long.MAX_VALUE, 1, 1, 4, 4);
        System.out.printf("MineRISCraft multi-hart interpreter benchmark%n"
                + "minecraftStarted=false%n"
                + "guestProgram=synthetic-rv64-integer-loop%n"
                + "warmupMillis=%d%nmeasurementMillis=%d%n", warmupMillis, measurementMillis);

        for (final int vcpuCount : new int[]{1, 2, 4}) {
            try (SednaVm vm = new SednaVm(16, limits, vcpuCount)) {
                vm.writePhysicalMemory(SednaVm.RAM_BASE, GUEST_LOOP);
                for (int hartId = 0; hartId < vcpuCount; hartId++) {
                    vm.debugInterface(hartId).setProgramCounter(SednaVm.RAM_BASE);
                }

                runFor(vm, warmupMillis);
                final long[] before = vm.instructionsRetiredPerHart();
                final long started = System.nanoTime();
                runFor(vm, measurementMillis);
                final long elapsedNanos = Math.max(1L, System.nanoTime() - started);
                final long[] after = vm.instructionsRetiredPerHart();
                long aggregateRetired = 0L;
                boolean allHartsProgressed = true;
                for (int hartId = 0; hartId < vcpuCount; hartId++) {
                    final long retired = Math.max(0L, after[hartId] - before[hartId]);
                    aggregateRetired = Math.addExact(aggregateRetired, retired);
                    allHartsProgressed &= retired > 0L;
                    System.out.printf("vcpuCount=%d%n"
                                    + "hartId=%d%n"
                                    + "instructionsRetired=%d%n"
                                    + "mips=%.6f%n",
                            vcpuCount, hartId, retired,
                            VmExecutionWorker.calculateMips(retired, elapsedNanos));
                }
                final double aggregateMips = VmExecutionWorker.calculateMips(
                        aggregateRetired, elapsedNanos);
                System.out.printf("vcpuCount=%d%n"
                                + "aggregateInstructionsRetired=%d%n"
                                + "aggregateMips=%.6f%n"
                                + "elapsedNanos=%d%n"
                                + "validation=%s%n",
                        vcpuCount, aggregateRetired, aggregateMips, elapsedNanos,
                        allHartsProgressed ? "PASS" : "HART_DID_NOT_PROGRESS");
                if (!allHartsProgressed) {
                    throw new IllegalStateException("One or more configured harts made no forward progress.");
                }
            }
        }
    }

    private static void runFor(final SednaVm vm, final long durationMillis) {
        final long durationNanos = Math.multiplyExact(durationMillis, 1_000_000L);
        final long deadline = System.nanoTime() + durationNanos;
        do {
            vm.executeInstructions(BATCH_CYCLES);
        } while (System.nanoTime() < deadline);
    }
}
