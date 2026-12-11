package net.nestaida.mineriscraft.vm;

import jdk.jfr.Recording;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Manual, deterministic interpreter/JIT warm-up benchmark.
 *
 * <p>This deliberately uses only RV64I integer instructions and a tight loop.
 * It is a repeatable baseline, not a prediction of Linux/UEFI guest throughput.</p>
 */
public final class SednaVmBenchmark {
    private static final int DEFAULT_WARMUP_INSTRUCTIONS = 20_000_000;
    private static final int DEFAULT_MEASURE_INSTRUCTIONS = 50_000_000;
    private static final int DEFAULT_BATCH_SIZE = 250_000;

    private SednaVmBenchmark() {
    }

    public static void main(String[] args) throws IOException {
        int warmupInstructions = argument(args, 0, DEFAULT_WARMUP_INSTRUCTIONS);
        int measureInstructions = argument(args, 1, DEFAULT_MEASURE_INSTRUCTIONS);
        int batchSize = argument(args, 2, DEFAULT_BATCH_SIZE);
        if (warmupInstructions < 4 || measureInstructions < 4 || batchSize < 4
                || (warmupInstructions & 3) != 0 || (measureInstructions & 3) != 0
                || (batchSize & 3) != 0) {
            throw new IllegalArgumentException(
                    "Warmup, measurement and batch sizes must be positive multiples of four.");
        }

        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            // Four-instruction RV64I loop:
            //   addi x1, x1, 1
            //   addi x2, x2, 1
            //   addi x3, x3, 1
            //   jal  x0, -12
            // The loop has no memory traffic, MMIO, traps, or privilege transitions.
            byte[] program = {
                    (byte) 0x93, (byte) 0x80, 0x10, 0x00,
                    0x13, 0x01, 0x11, 0x00,
                    (byte) 0x93, (byte) 0x81, 0x11, 0x00,
                    0x6f, (byte) 0xf0, 0x5f, (byte) 0xff
            };
            vm.writePhysicalMemory(SednaVm.RAM_BASE, program);
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);

            long warmupStart = vm.instructionsRetired();
            runInstructions(vm, warmupInstructions, batchSize);
            long warmupRetired = vm.instructionsRetired() - warmupStart;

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
                    // Distinguish a real MemoryAccessException from a source-line
                    // attribution artifact in interpretTrace64's catch block.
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

            double seconds = elapsedNanos / 1_000_000_000.0;
            double mips = measuredRetired / seconds / 1_000_000.0;
            long[] registers = vm.generalRegisters();

            System.out.printf(
                    "Sedna RV64 integer-loop benchmark%n"
                            + "warmupInstructions=%d%n"
                            + "measuredInstructions=%d%n"
                            + "elapsedMs=%.3f%n"
                            + "mips=%.3f%n"
                            + "x1=%d x2=%d x3=%d%n"
                            + "pc=0x%x halted=false%n",
                    warmupRetired,
                    measuredRetired,
                    elapsedNanos / 1_000_000.0,
                    mips,
                    registers[1],
                    registers[2],
                    registers[3],
                    vm.programCounter());

            long expectedLoops = (warmupRetired + measuredRetired) / 4;
            if (registers[1] != expectedLoops || registers[2] != expectedLoops
                    || registers[3] != expectedLoops) {
                throw new IllegalStateException(
                        "Benchmark guest state mismatch; expected each counter to be "
                                + expectedLoops + " but got x1=" + registers[1]
                                + ", x2=" + registers[2] + ", x3=" + registers[3]);
            }
        }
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
