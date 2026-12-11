package net.nestaida.mineriscraft.vm;

import jdk.jfr.Recording;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Separates Sedna's long straight-line trace throughput from frequent-branch throughput.
 * This is a diagnostic benchmark, not a prediction of Linux guest performance.
 */
public final class SednaVmTraceBenchmark {
    private static final int PAGE_BYTES = 4096;
    private static final int INSTRUCTIONS_PER_TRACE = 256;
    private static final int ADDI_INSTRUCTIONS_PER_TRACE = INSTRUCTIONS_PER_TRACE - 1;
    private static final int DEFAULT_BATCH_SIZE = 262_144;
    private static final int DEFAULT_WARMUP_INSTRUCTIONS = 20_971_520;
    private static final int DEFAULT_MEASURE_INSTRUCTIONS = 50_331_648;

    private SednaVmTraceBenchmark() {
    }

    public static void main(String[] args) throws IOException {
        int warmupInstructions = argument(args, 0, DEFAULT_WARMUP_INSTRUCTIONS);
        int measureInstructions = argument(args, 1, DEFAULT_MEASURE_INSTRUCTIONS);
        int batchSize = argument(args, 2, DEFAULT_BATCH_SIZE);
        if (warmupInstructions < INSTRUCTIONS_PER_TRACE
                || measureInstructions < INSTRUCTIONS_PER_TRACE || batchSize < 4
                || warmupInstructions % INSTRUCTIONS_PER_TRACE != 0
                || measureInstructions % INSTRUCTIONS_PER_TRACE != 0
                || (batchSize & 3) != 0) {
            throw new IllegalArgumentException(
                    "Warmup and measurement counts must be positive multiples of the trace length; "
                            + "batch size must be a positive multiple of four.");
        }

        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            byte[] program = createProgram();
            vm.writePhysicalMemory(SednaVm.RAM_BASE, program);
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            runInstructions(vm, warmupInstructions, batchSize);
            long measuredStart = vm.instructionsRetired();
            long started;
            long elapsedNanos;
            if (args.length > 3) {
                Path profileFile = Path.of(args[3]).toAbsolutePath();
                Path parent = profileFile.getParent();
                if (parent != null) {
                    java.nio.file.Files.createDirectories(parent);
                }
                try (Recording recording = new Recording()) {
                    recording.enable("jdk.ExecutionSample")
                            .withPeriod(Duration.ofMillis(1))
                            .withStackTrace();
                    recording.enable("jdk.ObjectAllocationSample").withStackTrace();
                    recording.enable("jdk.JavaExceptionThrow").withStackTrace();
                    recording.start();
                    started = System.nanoTime();
                    runInstructions(vm, measureInstructions, batchSize);
                    elapsedNanos = System.nanoTime() - started;
                    recording.stop();
                    recording.dump(profileFile);
                }
                System.out.println("jfrFile=" + profileFile);
                System.out.println("jfrWindow=measured-instruction-loop-only");
                System.out.println("jfrEvents=ExecutionSample,ObjectAllocationSample,JavaExceptionThrow");
            } else {
                started = System.nanoTime();
                runInstructions(vm, measureInstructions, batchSize);
                elapsedNanos = System.nanoTime() - started;
            }
            long measuredRetired = vm.instructionsRetired() - measuredStart;

            long totalRetired = warmupInstructions + measuredRetired;
            long expectedAddiCount = totalRetired - totalRetired / INSTRUCTIONS_PER_TRACE;
            long actualAddiCount = vm.generalRegisters()[1];
            long expectedPc = SednaVm.RAM_BASE
                    + (totalRetired % INSTRUCTIONS_PER_TRACE) * Integer.BYTES;
            double mips = measuredRetired / (elapsedNanos / 1_000_000_000.0) / 1_000_000.0;

            System.out.printf(
                    "Sedna RV64 long-trace benchmark%n"
                            + "traceInstructions=%d%n"
                            + "addiInstructionsPerTrace=%d%n"
                            + "warmupInstructions=%d%n"
                            + "measuredInstructions=%d%n"
                            + "elapsedMs=%.3f%n"
                            + "mips=%.3f%n"
                            + "x1=%d expectedX1=%d%n"
                            + "pc=0x%x expectedPc=0x%x halted=false%n",
                    INSTRUCTIONS_PER_TRACE,
                    ADDI_INSTRUCTIONS_PER_TRACE,
                    warmupInstructions,
                    measuredRetired,
                    elapsedNanos / 1_000_000.0,
                    mips,
                    actualAddiCount,
                    expectedAddiCount,
                    vm.programCounter(),
                    expectedPc);

            if (measuredRetired != measureInstructions
                    || actualAddiCount != expectedAddiCount
                    || vm.programCounter() != expectedPc) {
                throw new IllegalStateException("Long-trace benchmark guest state mismatch.");
            }
        }
    }

    private static byte[] createProgram() {
        ByteBuffer buffer = ByteBuffer.allocate(PAGE_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        // addi x1, x1, 1
        for (int i = 0; i < ADDI_INSTRUCTIONS_PER_TRACE; i++) {
            buffer.putInt(0x00108093);
        }
        // jal x0, -1020: return from the end of this 256-instruction trace.
        buffer.putInt(0xc05ff06f);
        return buffer.array();
    }

    private static void runInstructions(SednaVm vm, int instructionCount, int batchSize) {
        long start = vm.instructionsRetired();
        while (vm.instructionsRetired() - start < instructionCount) {
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(batchSize);
            if (result.halted() || result.instructionsRetired() == 0) {
                throw new IllegalStateException(
                        "Guest stopped during benchmark at PC 0x"
                                + Long.toHexString(vm.programCounter()));
            }
        }
        long actual = vm.instructionsRetired() - start;
        if (actual != instructionCount) {
            throw new IllegalStateException(
                    "Expected " + instructionCount + " instructions but executed " + actual);
        }
    }

    private static int argument(String[] args, int index, int fallback) {
        return args.length > index ? Integer.parseInt(args[index]) : fallback;
    }
}
