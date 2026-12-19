package net.nestaida.mineriscraft.vm;

import java.util.Optional;
import java.util.UUID;

/**
 * Runs the same deterministic RV64I guest programs through Sedna directly or
 * through MineRISCraft's VmRuntimeManager scheduler path.
 *
 * <p>This is a CPU/scheduler microbenchmark. The runtime-manager mode includes
 * MineRISCraft scheduling overhead, but deliberately excludes Minecraft server
 * tick dispatch, the background worker, guest I/O sampling and rendering.</p>
 */
public final class SednaVmParityBenchmark {
    private static final long BASE = SednaVm.RAM_BASE;
    private static final int DEFAULT_WARMUP = 1_000_000;
    private static final int DEFAULT_MEASURE = 10_000_000;
    private static final int DEFAULT_BATCH = 250_000;
    // Sedna executes a cached trace before checking its cycle budget. A 4 KiB
    // page can contain at most 2,048 compressed instructions, so reserve this
    // tail and finish it with the debugger's exact single-step operation.
    private static final int SINGLE_STEP_TAIL = 2_048;

    private SednaVmParityBenchmark() {
    }

    public static void main(String[] args) {
        String path = argument(args, 0, "--sedna");
        String workload = argument(args, 1, "--integer");
        int warmup = integerArgument(args, 2, DEFAULT_WARMUP);
        int measure = integerArgument(args, 3, DEFAULT_MEASURE);
        int batch = integerArgument(args, 4, DEFAULT_BATCH);
        int samples = integerArgument(args, 5, 7);
        if (samples <= 0 || samples > 31) throw new IllegalArgumentException("samples must be 1..31");
        int blockSize = blockSize(workload);
        validateCounts(warmup, measure, batch, blockSize);

        if (!"--sedna".equals(path) && !"--mod-runtime".equals(path)) {
            throw new IllegalArgumentException("path must be --sedna or --mod-runtime");
        }
        double[] samplesMips = new double[samples];
        for (int i = 0; i < samples; i++) {
            System.out.printf("sampleIndex=%d/%d%n", i + 1, samples);
            samplesMips[i] = "--sedna".equals(path)
                    ? runSedna(workload, warmup, measure, batch)
                    : runModRuntime(workload, warmup, measure, batch);
        }
        reportStatistics(samplesMips);
    }

    private static double runSedna(String workload, int warmup, int measure, int batch) {
        VmResourceLimits limits = benchmarkLimits();
        try (SednaVm vm = new SednaVm(16, limits)) {
            prepare(vm, workload, warmup, measure);
            runDirect(vm, warmup, batch);
            NativeR5Cpu.NativeExecutionMetrics warmupMetrics = vm.nativeExecutionMetrics();
            long before = vm.instructionsRetired();
            long started = System.nanoTime();
            runDirect(vm, measure, batch);
            long elapsed = System.nanoTime() - started;
            return report("sedna-direct", workload, warmup, measure,
                    vm.instructionsRetired() - before, elapsed, vm, warmupMetrics);
        }
    }

    private static double runModRuntime(String workload, int warmup, int measure, int batch) {
        VmResourceLimits limits = benchmarkLimits();
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            UUID owner = UUID.randomUUID();
            Optional<VmRuntimeManager.GuestHandle> created = manager.create(owner, 16);
            if (created.isEmpty()) {
                throw new IllegalStateException("Could not reserve benchmark guest.");
            }
            UUID guestId = created.get().id();
            SednaVm vm = manager.getVm(guestId)
                    .orElseThrow(() -> new IllegalStateException("Benchmark guest disappeared."));
            prepare(vm, workload, warmup, measure);
            long nextInterval = runThroughRuntimeManager(manager, guestId, warmup, batch, 1L);
            NativeR5Cpu.NativeExecutionMetrics warmupMetrics = vm.nativeExecutionMetrics();
            long before = vm.instructionsRetired();
            long started = System.nanoTime();
            runThroughRuntimeManager(manager, guestId, measure, batch, nextInterval);
            long elapsed = System.nanoTime() - started;
            return report("mineriscraft-runtime-manager", workload, warmup, measure,
                    vm.instructionsRetired() - before, elapsed, vm, warmupMetrics);
        }
    }

    private static VmResourceLimits benchmarkLimits() {
        return new VmResourceLimits(1, 1, 64, 64,
                50_000_000L, 4096, 4096);
    }

    private static void prepare(SednaVm vm, String workload, int warmup, int measure) {
        byte[] program = program(workload);
        vm.writePhysicalMemory(BASE, program);
        vm.debugInterface().setProgramCounter(BASE);
        long[] registers = new long[32];
        if ("--mixed".equals(workload)) {
            registers[31] = (warmup + (long) measure) / 16L;
        } else if ("--region".equals(workload)) {
            registers[31] = warmup / 5L;
        } else if ("--memory".equals(workload)) {
            registers[2] = BASE + 0x1000L;
            registers[31] = (warmup + (long) measure) / 6L;
            vm.writePhysicalMemory(BASE + 0x1000L, new byte[Long.BYTES]);
        } else if ("--m-mul-paired".equals(workload)) {
            registers[1] = 0xf123456789abcdefL;
            registers[2] = 0x123456789abcdefL;
            registers[31] = (warmup + (long) measure) / 9L;
        } else if ("--m-mul-separate".equals(workload)) {
            registers[1] = 0xf123456789abcdefL;
            registers[2] = 0x123456789abcdefL;
            registers[5] = 0x8000000000001234L;
            registers[6] = 0x123456789abcdef0L;
            registers[9] = 0xdeadbeefcafebabeL;
            registers[10] = 0x0123456789abcdefL;
            registers[13] = 0x8123456789abcdefL;
            registers[14] = 0x7fffffffffffffffL;
            registers[31] = (warmup + (long) measure) / 8L;
        }
        for (int i = 1; i < registers.length; i++) {
            vm.setGeneralRegister(i, registers[i]);
        }
    }

    private static void runDirect(SednaVm vm, int count, int batch) {
        long start = vm.instructionsRetired();
        while (vm.instructionsRetired() - start < count - SINGLE_STEP_TAIL) {
            long remaining = count - (vm.instructionsRetired() - start);
            int request = (int) Math.min(batch, remaining - SINGLE_STEP_TAIL);
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(request);
            if (result.halted() || (result.instructionsRetired() == 0 && vm.isHalted())) {
                throw new IllegalStateException("Sedna stopped at PC 0x"
                        + Long.toHexString(vm.programCounter()));
            }
        }
        while (vm.instructionsRetired() - start < count) {
            vm.debugInterface().step();
        }
        requireExact(count, vm.instructionsRetired() - start);
    }

    private static long runThroughRuntimeManager(
            VmRuntimeManager manager, UUID guestId, int count, int batch, long firstInterval) {
        SednaVm vm = manager.getVm(guestId)
                .orElseThrow(() -> new IllegalStateException("Benchmark guest disappeared."));
        long start = vm.instructionsRetired();
        // VmTickBudget keeps its accounting interval across calls. Continue the
        // sequence after warmup instead of resetting it to 1 for measurement.
        long interval = firstInterval;
        while (vm.instructionsRetired() - start < count - SINGLE_STEP_TAIL) {
            long remaining = count - (vm.instructionsRetired() - start);
            int request = (int) Math.min(batch, remaining - SINGLE_STEP_TAIL);
            VmExecutionScheduler.TickResult result = manager.tick(interval++, request);
            if (!result.failures().isEmpty() || !result.haltedGuests().isEmpty()
                    || (result.executedInstructions() == 0 && vm.isHalted())) {
                throw new IllegalStateException("MineRISCraft runtime scheduler stopped at PC 0x"
                        + Long.toHexString(vm.programCounter()) + ", result=" + result);
            }
        }
        // The final at-most-2,048 instructions are single-stepped to prevent
        // Sedna's trace-level cycle-budget overshoot from contaminating parity.
        // This tiny tail is included in elapsed time but bypasses scheduler dispatch.
        while (vm.instructionsRetired() - start < count) {
            vm.debugInterface().step();
        }
        requireExact(count, vm.instructionsRetired() - start);
        return interval;
    }

    private static double report(String path, String workload, int warmup, int requested,
                               long measured, long elapsedNanos, SednaVm vm,
                               NativeR5Cpu.NativeExecutionMetrics warmupMetrics) {
        long[] actual = vm.generalRegisters();
        long total = (long) warmup + requested;
        long loops;
        long expectedPc;
        long[] expected = new long[32];
        if ("--integer".equals(workload)) {
            loops = total / 4L;
            expected[1] = loops;
            expected[2] = loops;
            expected[3] = loops;
            expectedPc = BASE;
        } else if ("--memory".equals(workload)) {
            loops = total / 6L;
            expected[1] = loops;
            expected[2] = BASE + 0x1000L;
            expected[3] = loops;
            expected[4] = loops + 1L;
            expected[31] = 0L;
            expectedPc = BASE + 24L;
        } else if ("--m-mul-paired".equals(workload)) {
            loops = total / 9L;
            expected[31] = 0L;
            expectedPc = BASE + 36L;
            verifyMultiplyPaired(actual, expected);
        } else if ("--m-mul-separate".equals(workload)) {
            loops = total / 8L;
            expected[31] = 0L;
            expectedPc = BASE + 32L;
            verifyMultiplySeparate(actual, expected);
        } else if ("--mixed".equals(workload)) {
            loops = total / 16L;
            expected[31] = 0L;
            expected[1] = loops;
            expected[2] = 0L;
            expected[3] = 0L;
            expected[4] = 0L;
            expected[5] = 0L;
            expected[6] = 0L;
            expected[7] = 0L;
            expected[8] = 0L;
            expected[9] = 0L;
            expected[10] = 0L;
            expected[11] = 0L;
            expected[12] = 0L;
            expected[13] = 0L;
            expected[14] = 0L;
            // The exact independent mixed-ALU reference is checked below.
            expectedPc = BASE + 64L;
            verifyMixed(actual, total / 16L);
        } else {
            loops = total / 5L;
            expected[1] = loops;
            expected[31] = -(long) requested / 5L;
            // The warmup's final iteration takes the fallthrough path (+3);
            // all other iterations take the taken path (+5).
            expected[2] = loops + 5L;
            expectedPc = BASE;
        }

        if (!"--mixed".equals(workload) && !"--m-mul-paired".equals(workload)
                && !"--m-mul-separate".equals(workload)) {
            for (int i = 0; i < 32; i++) {
                if (actual[i] != expected[i]) {
                    throw new IllegalStateException("Register x" + i + " mismatch: expected "
                            + expected[i] + " but got " + actual[i]);
                }
            }
        }
        if ("--memory".equals(workload)) {
            byte[] stored;
            try {
                stored = vm.debugInterface().loadDebug(BASE + 0x1000L, Long.BYTES);
            } catch (Exception exception) {
                throw new IllegalStateException("Could not inspect benchmark RAM side effect.", exception);
            }
            long memoryWord = 0L;
            for (int i = 0; i < stored.length; i++) memoryWord |= (stored[i] & 0xffL) << (i * 8);
            if (memoryWord != total / 6L) {
                throw new IllegalStateException("RAM store/load side effect mismatch: " + memoryWord);
            }
            System.out.printf("memoryWord=%d%n", memoryWord);
        }
        if (measured != requested || vm.programCounter() != expectedPc) {
            throw new IllegalStateException("Final CPU state mismatch: retired=" + measured
                    + "/" + requested + " pc=0x" + Long.toHexString(vm.programCounter())
                    + " expectedPc=0x" + Long.toHexString(expectedPc));
        }

        double mips = VmExecutionWorker.calculateMips(measured, elapsedNanos);
        System.out.printf("MineRISCraft RV64 parity benchmark%n"
                        + "executionPath=%s%nworkload=%s%n"
                        + "nativeBatchLimit=%s%n"
                        + "warmupInstructions=%d%nmeasuredInstructions=%d%n"
                        + "elapsedNanos=%d%n"
                        + "elapsedMs=%.6f%nmips=%.6f%n"
                        + "pc=0x%x%nvalidation=PASS%n",
                path, workloadName(workload),
                vm.nativeExecutionMetrics().optInEnabled()
                        ? Long.toString(Long.getLong("mineriscraft.nativeBatch", 16_384L)) : "not-applicable",
                warmup, measured, elapsedNanos, elapsedNanos / 1_000_000.0, mips, vm.programCounter());
        for (int i = 1; i < 32; i++) {
            if (actual[i] != 0) {
                System.out.printf("x%d=%d%n", i, actual[i]);
            }
        }
        NativeR5Cpu.NativeExecutionMetrics nativeMetrics = vm.nativeExecutionMetrics();
        long measuredNativeHooks = counterDelta(
                nativeMetrics.nativeHookCount(), warmupMetrics.nativeHookCount());
        long measuredNativeRuns = counterDelta(
                nativeMetrics.nativeRunCount(), warmupMetrics.nativeRunCount());
        long measuredNativeRetired = counterDelta(
                nativeMetrics.nativeInstructionsRetired(), warmupMetrics.nativeInstructionsRetired());
        long measuredInterpreterFallbacks = counterDelta(
                nativeMetrics.interpreterFallbackCount(), warmupMetrics.interpreterFallbackCount());
        long measuredExternalRamWrites = counterDelta(
                nativeMetrics.externalRamWriteCount(), warmupMetrics.externalRamWriteCount());
        long measuredExternalRamWriteBytes = counterDelta(
                nativeMetrics.externalRamWriteBytes(), warmupMetrics.externalRamWriteBytes());
        System.out.printf("nativeOptIn=%s%n"
                        + "nativeEngineAvailable=%s%n"
                        + "nativeMetricTotalScope=lifetime-including-warmup-and-measurement%n"
                        + "nativeHookCallsTotal=%d%n"
                        + "nativeRunsTotal=%d%n"
                        + "nativeInstructionsRetiredTotal=%d%n"
                        + "interpreterFallbacksTotal=%d%n"
                        + "fallbackRateTotal=%.6f%n"
                        + "nativeExternalRamWritesTotal=%d%n"
                        + "nativeExternalRamWriteBytesTotal=%d%n"
                        + "nativeMetricMeasuredScope=measurement-only%n"
                        + "nativeHookCallsMeasured=%d%n"
                        + "nativeRunsMeasured=%d%n"
                        + "nativeInstructionsRetiredMeasured=%d%n"
                        + "interpreterFallbacksMeasured=%d%n"
                        + "fallbackRateMeasured=%.6f%n"
                        + "nativeExternalRamWritesMeasured=%d%n"
                        + "nativeExternalRamWriteBytesMeasured=%d%n"
                        + "nativeCachedBlocks=%d%n"
                        + "nativePeakCachedBlocks=%d%n"
                        + "nativeLastExitReason=%s%n"
                        + "nativeLastFaultPc=0x%x%n"
                        + "nativeLastFaultValue=0x%x%n"
                        + "nativeLastFaultCause=%d%n",
                nativeMetrics.optInEnabled(), nativeMetrics.engineAvailable(),
                nativeMetrics.nativeHookCount(), nativeMetrics.nativeRunCount(),
                nativeMetrics.nativeInstructionsRetired(), nativeMetrics.interpreterFallbackCount(),
                nativeMetrics.fallbackRate(), nativeMetrics.externalRamWriteCount(),
                nativeMetrics.externalRamWriteBytes(), measuredNativeHooks, measuredNativeRuns,
                measuredNativeRetired, measuredInterpreterFallbacks,
                measuredNativeHooks == 0 ? 0.0
                        : (double) measuredInterpreterFallbacks / measuredNativeHooks,
                measuredExternalRamWrites, measuredExternalRamWriteBytes,
                nativeMetrics.cachedBlockCount(), nativeMetrics.peakCachedBlockCount(),
                nativeMetrics.lastExitReason(), nativeMetrics.lastFaultPc(),
                nativeMetrics.lastFaultValue(), nativeMetrics.lastFaultCause());
        return mips;
    }

    private static long counterDelta(long after, long before) {
        return after >= before ? after - before : 0L;
    }

    private static void reportStatistics(double[] values) {
        double[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        double sum = 0.0;
        for (double value : values) sum += value;
        double mean = sum / values.length;
        double squared = 0.0;
        for (double value : values) {
            double delta = value - mean;
            squared += delta * delta;
        }
        double median = values.length % 2 == 0
                ? (sorted[values.length / 2 - 1] + sorted[values.length / 2]) / 2.0
                : sorted[values.length / 2];
        double standardDeviation = Math.sqrt(squared / values.length);
        double coefficientOfVariationPercent = mean <= 0.0
                ? 0.0 : standardDeviation / mean * 100.0;
        System.out.printf("statisticsSamples=%d%nstatisticsMeanMips=%.6f%n"
                        + "statisticsMedianMips=%.6f%nstatisticsStdDevMips=%.6f%n"
                        + "statisticsCoefficientOfVariationPercent=%.3f%n"
                        + "statisticsStdDevKind=population%n"
                        + "statisticsMinMips=%.6f%nstatisticsMaxMips=%.6f%n",
                values.length, mean, median, standardDeviation,
                coefficientOfVariationPercent, sorted[0], sorted[sorted.length - 1]);
    }

    private static void verifyMultiplyPaired(long[] actual, long[] expected) {
        java.math.BigInteger signedA = java.math.BigInteger.valueOf(0xf123456789abcdefL);
        java.math.BigInteger signedB = java.math.BigInteger.valueOf(0x123456789abcdefL);
        java.math.BigInteger unsignedA = new java.math.BigInteger("17375808098319191535");
        java.math.BigInteger unsignedB = signedB;
        java.math.BigInteger mask64 = java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE);
        java.math.BigInteger mask32 = java.math.BigInteger.ONE.shiftLeft(32).subtract(java.math.BigInteger.ONE);
        expected[3] = signedA.multiply(signedB).shiftRight(64).longValue();
        expected[4] = signedA.multiply(signedB).and(mask64).longValue();
        expected[5] = signedA.multiply(unsignedB).shiftRight(64).longValue();
        expected[6] = signedA.multiply(unsignedB).and(mask64).longValue();
        expected[7] = unsignedA.multiply(unsignedB).shiftRight(64).longValue();
        expected[8] = unsignedA.multiply(unsignedB).and(mask64).longValue();
        expected[9] = (long) (int) ((0xf123456789abcdefL & 0xffffffffL)
                * (0x123456789abcdefL & 0xffffffffL));
        for (int register = 3; register <= 9; register++) {
            if (actual[register] != expected[register]) {
                throw new IllegalStateException("RV64M reference mismatch x" + register
                        + ": expected " + expected[register] + " got " + actual[register]);
            }
        }
    }

    private static void verifyMultiplySeparate(long[] actual, long[] expected) {
        java.math.BigInteger signedA = java.math.BigInteger.valueOf(0xf123456789abcdefL);
        java.math.BigInteger signedB = java.math.BigInteger.valueOf(0x123456789abcdefL);
        java.math.BigInteger signedC = java.math.BigInteger.valueOf(0x8000000000001234L);
        java.math.BigInteger unsignedD = new java.math.BigInteger("1311768467463790320");
        java.math.BigInteger unsignedE = new java.math.BigInteger("16045690984503098046");
        java.math.BigInteger unsignedF = new java.math.BigInteger("81985529216486895");
        java.math.BigInteger unsignedG = new java.math.BigInteger("9305357566071262703");
        java.math.BigInteger unsignedH = new java.math.BigInteger("9223372036854775807");
        java.math.BigInteger mask64 = java.math.BigInteger.ONE.shiftLeft(64).subtract(java.math.BigInteger.ONE);
        expected[3] = signedA.multiply(signedB).shiftRight(64).longValue();
        expected[4] = signedC.multiply(unsignedD).and(mask64).longValue();
        expected[7] = signedC.multiply(unsignedD).shiftRight(64).longValue();
        expected[8] = unsignedE.multiply(unsignedF).and(mask64).longValue();
        expected[11] = unsignedE.multiply(unsignedF).shiftRight(64).longValue();
        expected[12] = unsignedG.multiply(unsignedH).and(mask64).longValue();
        for (int register : new int[]{3, 4, 7, 8, 11, 12}) {
            if (actual[register] != expected[register]) {
                throw new IllegalStateException("RV64M separate reference mismatch x" + register
                        + ": expected " + expected[register] + " got " + actual[register]);
            }
        }
    }

    private static void verifyMixed(long[] actual, long iterations) {
        long[] expected = new long[32];
        expected[31] = 0L;
        for (long i = 0; i < iterations; i++) {
            expected[1] += 1L;
            expected[2] = expected[1] + 3L;
            expected[3] = expected[2] ^ expected[1];
            expected[4] = expected[3] << 2;
            expected[5] = expected[4] + expected[2];
            expected[6] = expected[5] >>> 1;
            expected[7] = expected[6] & expected[3];
            expected[8] = expected[7] | expected[1];
            expected[9] = expected[8] - expected[2];
            expected[10] = expected[9] + 7L;
            expected[11] = expected[10] ^ expected[5];
            expected[12] = expected[11] << 1;
            expected[13] = expected[12] + expected[6];
            expected[14] = expected[13] + 5L;
        }
        for (int i = 1; i < 32; i++) {
            if (actual[i] != expected[i]) {
                throw new IllegalStateException("Mixed workload register x" + i
                        + " mismatch: expected " + expected[i] + " but got " + actual[i]);
            }
        }
    }

    private static byte[] program(String workload) {
        if ("--memory".equals(workload)) {
            return words(
                    encI(1, 1, 0, 1),
                    encS(0, 1, 2, 3),
                    encLoad(0, 2, 3, 3),
                    encI(1, 3, 0, 4),
                    encI(0xfff, 31, 0, 31),
                    encB(-20, 0, 31, 1));
        }
        if ("--m-mul-paired".equals(workload)) {
            return words(
                    encR(1, 2, 1, 1, 3),
                    encR(1, 2, 1, 0, 4),
                    encR(1, 2, 1, 2, 5),
                    encR(1, 2, 1, 0, 6),
                    encR(1, 2, 1, 3, 7),
                    encR(1, 2, 1, 0, 8),
                    encR(1, 2, 1, 0, 9) | 0x08,
                    encI(0xfff, 31, 0, 31),
                    encB(-32, 0, 31, 1));
        }
        if ("--m-mul-separate".equals(workload)) {
            return words(
                    encR(1, 2, 1, 1, 3),
                    encR(1, 6, 5, 0, 4),
                    encR(1, 6, 5, 2, 7),
                    encR(1, 10, 9, 0, 8),
                    encR(1, 10, 9, 3, 11),
                    encR(1, 14, 13, 0, 12),
                    encI(0xfff, 31, 0, 31),
                    encB(-28, 0, 31, 1));
        }
        if ("--integer".equals(workload)) {
            return words(0x00108093, 0x00110113, 0x00118193, 0xff5ff06f);
        }
        if ("--mixed".equals(workload)) {
            return words(
                    encI(1, 1, 0, 1), encI(3, 1, 0, 2), encR(0, 1, 2, 4, 3),
                    encI(2, 3, 1, 4), encR(0, 2, 4, 0, 5), encI(1, 5, 5, 6),
                    encR(0, 3, 6, 7, 7), encR(0, 1, 7, 6, 8),
                    encR(0x20, 2, 8, 0, 9), encI(7, 9, 0, 10),
                    encR(0, 5, 10, 4, 11), encI(1, 11, 1, 12),
                    encR(0, 6, 12, 0, 13), encI(0xfff, 31, 0, 31),
                    encI(5, 13, 0, 14), encB(-60, 0, 31, 1));
        }
        if ("--region".equals(workload)) {
            return words(
                    encI(1, 1, 0, 1), encI(0xfff, 31, 0, 31),
                    encB(12, 0, 31, 1), encI(3, 1, 0, 2),
                    encJ(-16, 0), encI(5, 1, 0, 2), encJ(-24, 0));
        }
        throw new IllegalArgumentException("unsupported parity benchmark workload: " + workload);
    }

    private static byte[] words(int... instructions) {
        byte[] result = new byte[instructions.length * 4];
        for (int i = 0; i < instructions.length; i++) {
            int value = instructions[i];
            for (int b = 0; b < 4; b++) result[i * 4 + b] = (byte) (value >>> (b * 8));
        }
        return result;
    }

    private static int encS(int imm, int rs2, int rs1, int funct3) {
        int value = imm & 0xfff;
        return (((value >>> 5) & 0x7f) << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | ((value & 0x1f) << 7) | 0x23;
    }

    private static int encLoad(int imm, int rs1, int funct3, int rd) {
        return ((imm & 0xfff) << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x03;
    }

    private static int encI(int imm, int rs1, int funct3, int rd) {
        return ((imm & 0xfff) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | 0x13;
    }

    private static int encR(int funct7, int rs2, int rs1, int funct3, int rd) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x33;
    }

    private static int encB(int imm, int rs2, int rs1, int funct3) {
        int value = imm & 0x1fff;
        return (((value >>> 12) & 1) << 31) | (((value >>> 5) & 0x3f) << 25)
                | (rs2 << 20) | (rs1 << 15) | (funct3 << 12)
                | (((value >>> 1) & 0xf) << 8) | (((value >>> 11) & 1) << 7) | 0x63;
    }

    private static int encJ(int imm, int rd) {
        int value = imm & 0x1fffff;
        return (((value >>> 20) & 1) << 31) | (((value >>> 1) & 0x3ff) << 21)
                | (((value >>> 11) & 1) << 20) | (((value >>> 12) & 0xff) << 12)
                | (rd << 7) | 0x6f;
    }

    private static int blockSize(String workload) {
        if ("--integer".equals(workload)) return 4;
        if ("--mixed".equals(workload)) return 16;
        if ("--region".equals(workload)) return 5;
        if ("--memory".equals(workload)) return 6;
        if ("--m-mul-paired".equals(workload)) return 9;
        if ("--m-mul-separate".equals(workload)) return 8;
        throw new IllegalArgumentException("Unknown workload: " + workload);
    }

    private static void validateCounts(int warmup, int measure, int batch, int blockSize) {
        if (warmup <= 0 || measure <= 0 || batch < blockSize
                || warmup % blockSize != 0 || measure % blockSize != 0) {
            throw new IllegalArgumentException("Warmup and measurement counts must be positive "
                    + "multiples of " + blockSize + "; batch must be at least " + blockSize + ".");
        }
    }

    private static void requireExact(long expected, long actual) {
        if (actual != expected) {
            throw new IllegalStateException("Expected " + expected + " retired instructions, got " + actual);
        }
    }

    private static String workloadName(String workload) {
        if ("--integer".equals(workload)) return "integer-loop";
        if ("--mixed".equals(workload)) return "mixed-dependent-alu-branch";
        if ("--region".equals(workload)) return "multi-block-ssa-diamond-loop";
        if ("--memory".equals(workload)) return "ram-load-store-loop";
        if ("--m-mul-separate".equals(workload)) return "rv64m-mulh-mulhsu-mulhu-independent-operands";
        return "rv64m-mulh-mulhsu-mulhu-mulw-paired";
    }

    private static String argument(String[] args, int index, String fallback) {
        return args.length > index ? args[index] : fallback;
    }

    private static int integerArgument(String[] args, int index, int fallback) {
        return args.length > index ? Integer.parseInt(args[index]) : fallback;
    }
}
