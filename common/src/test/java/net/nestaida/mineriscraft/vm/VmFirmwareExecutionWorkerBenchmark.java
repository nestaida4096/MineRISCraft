package net.nestaida.mineriscraft.vm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

/**
 * Headless boot-path benchmark using the exact OpenSBI/EDK2 images built for
 * the mod. The guest is created through VmRuntimeManager.createPrepared and
 * executed by the production VmExecutionWorker; Minecraft is never started.
 */
public final class VmFirmwareExecutionWorkerBenchmark {
    private VmFirmwareExecutionWorkerBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: <firmware-directory> [durationMillis]");
        }
        Path firmwareDirectory = Path.of(args[0]).toAbsolutePath().normalize();
        long durationMillis = args.length > 1 ? Long.parseLong(args[1]) : 30_000L;
        if (durationMillis < 5_000L || durationMillis > 180_000L) {
            throw new IllegalArgumentException("durationMillis must be in 5000..180000");
        }
        for (String image : new String[] {
                "fw_jump.bin", "RISCV_VIRT_CODE.fd", "RISCV_VIRT_VARS.fd"
        }) {
            if (!Files.isRegularFile(firmwareDirectory.resolve(image))) {
                throw new IllegalStateException("Required firmware image is missing: "
                        + firmwareDirectory.resolve(image));
            }
        }

        long firmwareBytes = 0L;
        for (String image : new String[] {
                "fw_jump.bin", "RISCV_VIRT_CODE.fd", "RISCV_VIRT_VARS.fd"
        }) {
            firmwareBytes += Files.size(firmwareDirectory.resolve(image));
        }

        VmResourceLimits limits = VmResourceLimits.multiplayerDefaults();
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            UUID owner = UUID.randomUUID();
            long preparationStarted = System.nanoTime();
            Optional<VmRuntimeManager.GuestHandle> created = manager.createPrepared(
                    owner, 512, "default", firmwareDirectory, null, 0L);
            long preparationNanos = System.nanoTime() - preparationStarted;
            if (created.isEmpty()) {
                throw new IllegalStateException("Could not reserve 512 MiB firmware benchmark guest.");
            }
            UUID guestId = created.get().id();
            SednaVm vm = manager.getVm(guestId)
                    .orElseThrow(() -> new IllegalStateException("Firmware benchmark guest disappeared."));
            if (!vm.hasFirmwareInstalled()) {
                throw new IllegalStateException("VmRuntimeManager did not install the supplied firmware.");
            }

            try (VmExecutionWorker worker = new VmExecutionWorker(manager, limits)) {
                long workerStarted = System.nanoTime();
                long firstInstructionNanos = -1L;
                long firstInstructionDeadline = workerStarted + 30_000_000_000L;
                while (System.nanoTime() < firstInstructionDeadline) {
                    if (vm.instructionsRetired() > 0L) {
                        firstInstructionNanos = System.nanoTime() - workerStarted;
                        break;
                    }
                    if (vm.isHalted()) {
                        break;
                    }
                    Thread.sleep(1L);
                }
                long initialInstructions = vm.instructionsRetired();
                Thread.sleep(10_000L);
                long warmupRetired = Math.max(0L, vm.instructionsRetired() - initialInstructions);
                long beforeInstructions = vm.instructionsRetired();
                long beforePc = vm.programCounter();
                NativeR5Cpu.NativeExecutionMetrics beforeNative = vm.nativeExecutionMetrics();
                long started = System.nanoTime();
                Thread.sleep(durationMillis);
                long elapsedNanos = System.nanoTime() - started;
                long retired = Math.max(0L, vm.instructionsRetired() - beforeInstructions);
                long afterPc = vm.programCounter();
                NativeR5Cpu.NativeExecutionMetrics afterNative = vm.nativeExecutionMetrics();
                boolean bootProgress = warmupRetired > 0L || retired > 0L;
                boolean pcObserved = afterPc != 0L;
                String validation = !bootProgress || !pcObserved
                        ? "NO_FIRMWARE_PROGRESS"
                        : retired > 0L ? "PASS" : "PASS_BOOTED_IDLE";

                System.out.printf("MineRISCraft actual firmware ExecutionWorker benchmark%n"
                                + "minecraftStarted=false%n"
                                + "worker=production-VmExecutionWorker%n"
                                + "vmCreation=production-VmRuntimeManager.createPrepared%n"
                                + "guestRamMiB=512%n"
                                + "guestProgram=OpenSBI-fw_jump+EDK2-RISCV_VIRT%n"
                                + "firmwareInstalled=%s%n"
                                + "firmwareDirectory=%s%n"
                                + "firmwareInputBytes=%d%n"
                                + "vmPreparationNanos=%d%n"
                                + "vmPreparationMillis=%.3f%n"
                                + "vmPreparationMiBPerSecond=%.3f%n"
                                + "workerToFirstInstructionNanos=%d%n"
                                + "workerToFirstInstructionMillis=%.3f%n"
                                + "programCounterBefore=0x%x%n"
                                + "programCounterAfter=0x%x%n"
                                + "halted=%s%n"
                                + "warmupDurationMillis=10000%n"
                                + "warmupInstructionsRetired=%d%n"
                                + "durationMillis=%d%n"
                                + "elapsedNanos=%d%n"
                                + "instructionsRetired=%d%n"
                                + "mips=%.6f%n"
                                + "nativeOptIn=%s%n"
                                + "nativeEngineAvailable=%s%n"
                                + "nativeRunsMeasured=%d%n"
                                + "nativeInstructionsRetiredMeasured=%d%n"
                                + "interpreterFallbacksMeasured=%d%n"
                                + "nativeLastExitReason=%s%n"
                                + "nativeLastFallbackReason=%s%n"
                                + "nativeLastFaultPc=0x%016x%n"
                                 + "nativeLastFaultValue=0x%016x%n"
                                 + "nativeLastFaultCause=%d%n"
                                 + "nativeLastFaultInstruction=0x%08x%n"
                                + "interpreterRequiredCount=%d%n"
                                + "lastInterpreterRequiredPc=0x%016x%n"
                                + "lastInterpreterRequiredValue=0x%016x%n"
                                + "lastInterpreterRequiredInstruction=0x%08x%n"
                                + "validation=%s%n",
                        vm.hasFirmwareInstalled(), firmwareDirectory,
                        firmwareBytes, preparationNanos, preparationNanos / 1_000_000.0,
                        preparationNanos > 0L
                                ? firmwareBytes * 1_000_000_000.0 / preparationNanos / (1024.0 * 1024.0)
                                : 0.0,
                        firstInstructionNanos,
                        firstInstructionNanos >= 0L ? firstInstructionNanos / 1_000_000.0 : -1.0,
                        beforePc, afterPc, vm.isHalted(),
                        warmupRetired, durationMillis, elapsedNanos, retired,
                        VmExecutionWorker.calculateMips(retired, elapsedNanos),
                        afterNative.optInEnabled(), afterNative.engineAvailable(),
                        delta(afterNative.nativeRunCount(), beforeNative.nativeRunCount()),
                        delta(afterNative.nativeInstructionsRetired(), beforeNative.nativeInstructionsRetired()),
                        delta(afterNative.interpreterFallbackCount(), beforeNative.interpreterFallbackCount()),
                        afterNative.lastExitReason(), afterNative.lastFallbackReason(),
                        afterNative.lastFaultPc(), afterNative.lastFaultValue(), afterNative.lastFaultCause(),
                        afterNative.lastFaultInstruction(),
                        delta(afterNative.interpreterRequiredCount(), beforeNative.interpreterRequiredCount()),
                        afterNative.lastInterpreterRequiredPc(), afterNative.lastInterpreterRequiredValue(),
                        afterNative.lastInterpreterRequiredInstruction(), validation);
                if (!bootProgress || !pcObserved) {
                    SednaVm.ExecutionSnapshot snapshot = vm.executionSnapshot();
                    throw new IllegalStateException("Actual firmware did not make measurable progress: "
                            + "retired=" + retired + ", pc=0x" + Long.toUnsignedString(afterPc, 16)
                            + ", fetch=" + snapshot.fetchStatus()
                            + ", instruction=" + snapshot.instructionText()
                            + ", halted=" + vm.isHalted());
                }
            }
        }
    }

    private static long delta(long after, long before) {
        return after >= before ? after - before : 0L;
    }
}
