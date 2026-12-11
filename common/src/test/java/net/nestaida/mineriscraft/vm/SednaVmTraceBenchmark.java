package net.nestaida.mineriscraft.vm;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Separates Sedna's long straight-line trace throughput from frequent-branch throughput.
 * This is a diagnostic benchmark, not a prediction of Linux guest performance.
 */
public final class SednaVmTraceBenchmark {
    private static final int PAGE_BYTES = 4096;
    private static final int INSTRUCTIONS_PER_TRACE = PAGE_BYTES / 4;
    private static final int ADDI_INSTRUCTIONS_PER_TRACE = INSTRUCTIONS_PER_TRACE - 1;
    private static final int BATCH_SIZE = 262_144;
    private static final int WARMUP_INSTRUCTIONS = 20_971_520;
    private static final int MEASURE_INSTRUCTIONS = 50_331_648;

    private SednaVmTraceBenchmark() {
    }

    public static void main(String[] args) {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            byte[] program = createProgram();
            vm.writePhysicalMemory(SednaVm.RAM_BASE, program);
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            runInstructions(vm, WARMUP_INSTRUCTIONS);
            long measuredStart = vm.instructionsRetired();
            long started = System.nanoTime();
            runInstructions(vm, MEASURE_INSTRUCTIONS);
            long elapsedNanos = System.nanoTime() - started;
            long measuredRetired = vm.instructionsRetired() - measuredStart;

            long loops = (WARMUP_INSTRUCTIONS + MEASURE_INSTRUCTIONS) / INSTRUCTIONS_PER_TRACE;
            long expectedAddiCount = loops * ADDI_INSTRUCTIONS_PER_TRACE;
            long actualAddiCount = vm.generalRegisters()[1];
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
                            + "pc=0x%x halted=false%n",
                    INSTRUCTIONS_PER_TRACE,
                    ADDI_INSTRUCTIONS_PER_TRACE,
                    WARMUP_INSTRUCTIONS,
                    measuredRetired,
                    elapsedNanos / 1_000_000.0,
                    mips,
                    actualAddiCount,
                    expectedAddiCount,
                    vm.programCounter());

            if (measuredRetired != MEASURE_INSTRUCTIONS
                    || actualAddiCount != expectedAddiCount
                    || vm.programCounter() != SednaVm.RAM_BASE) {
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
        // jal x0, -4092: return from the end of this page to its first instruction.
        buffer.putInt(0x804ff06f);
        return buffer.array();
    }

    private static void runInstructions(SednaVm vm, int instructionCount) {
        long start = vm.instructionsRetired();
        while (vm.instructionsRetired() - start < instructionCount) {
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(BATCH_SIZE);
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
}
