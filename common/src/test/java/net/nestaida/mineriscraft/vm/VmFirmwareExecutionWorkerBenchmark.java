package net.nestaida.mineriscraft.vm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

import net.nestaida.mineriscraft.firmware.RiscVFirmwareBundle;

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

        // Enable expensive flash-read timing only for this benchmark process.
        // The timer is disabled immediately after the first guest instruction retires.
        System.setProperty("mineriscraft.benchmark.firmwareFlashReadTiming", "true");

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
                long createToFirstInstructionNanos = firstInstructionNanos >= 0L
                        ? System.nanoTime() - preparationStarted : -1L;
                SednaVm.FirmwareFlashTimingSnapshot firstBootFlashTiming =
                        vm.firmwareFlashTimingSnapshot();
                vm.setFirmwareFlashReadTimingEnabled(false);

                RiscVFirmwareBundle.LoadMetrics firmwareLoad = vm.firmwareLoadMetrics()
                        .orElseThrow(() -> new IllegalStateException("Firmware load metrics were not recorded."));
                SednaVm.FirmwareInstallMetrics firmwareInstall = vm.firmwareInstallMetrics()
                        .orElseThrow(() -> new IllegalStateException("Firmware install metrics were not recorded."));

                long initialInstructions = vm.instructionsRetired();
                Thread.sleep(10_000L);
                long warmupRetired = Math.max(0L, vm.instructionsRetired() - initialInstructions);
                SednaVm.ExecutionAccountingSnapshot beforeAccounting =
                        vm.executionAccountingSnapshot();
                long beforePc = vm.programCounter();
                NativeR5Cpu.NativeExecutionMetrics beforeNative = beforeAccounting.nativeMetrics();
                long started = System.nanoTime();
                Thread.sleep(durationMillis);
                // Acquiring the VM monitor waits for any in-flight execution batch
                // to finish. Capture the wall-clock endpoint only after that boundary,
                // otherwise boardStepNanos can include the tail of a batch that started
                // before the nominal deadline but completed after it.
                SednaVm.ExecutionAccountingSnapshot afterAccounting =
                        vm.executionAccountingSnapshot();
                long elapsedNanos = System.nanoTime() - started;
                long retired = Math.max(0L,
                        afterAccounting.instructionsRetired() - beforeAccounting.instructionsRetired());
                long boardStepElapsedNanos = Math.max(0L,
                        afterAccounting.boardStepNanos() - beforeAccounting.boardStepNanos());
                double execMips = VmExecutionWorker.calculateMips(retired, boardStepElapsedNanos);
                long afterPc = vm.programCounter();
                NativeR5Cpu.NativeExecutionMetrics afterNative = afterAccounting.nativeMetrics();
                long nativeRunDelta = delta(afterNative.nativeRunCount(), beforeNative.nativeRunCount());
                long nativeRetiredDelta = delta(
                        afterNative.nativeInstructionsRetired(), beforeNative.nativeInstructionsRetired());
                long fallbackDelta = delta(
                        afterNative.interpreterFallbackCount(), beforeNative.interpreterFallbackCount());
                long guestSystemResetDelta = delta(
                        afterAccounting.guestSystemResetCount(), beforeAccounting.guestSystemResetCount());
                long guestSystemPowerOffDelta = delta(
                        afterAccounting.guestSystemPowerOffCount(), beforeAccounting.guestSystemPowerOffCount());
                boolean nativeAccountingConsistent = !afterNative.optInEnabled()
                        || nativeRetiredDelta <= retired;
                long nonNativeRetired = nativeAccountingConsistent
                        ? retired - nativeRetiredDelta : -1L;
                boolean executionTimeValid = (retired == 0L || boardStepElapsedNanos > 0L)
                        && boardStepElapsedNanos <= elapsedNanos && Double.isFinite(execMips);
                boolean bootProgress = warmupRetired > 0L || retired > 0L;
                boolean pcObserved = afterPc != 0L;
                String validation = !bootProgress || !pcObserved
                        ? "NO_FIRMWARE_PROGRESS"
                        : !nativeAccountingConsistent ? "COUNTER_ACCOUNTING_MISMATCH"
                        : !executionTimeValid ? "INVALID_EXECUTION_TIME_WINDOW"
                        : retired > 0L ? "PASS" : "PASS_BOOTED_IDLE";

                System.out.printf("MineRISCraft actual firmware ExecutionWorker benchmark%n"
                                + "minecraftStarted=false%n"
                                + "worker=production-VmExecutionWorker%n"
                                + "vmCreation=production-VmRuntimeManager.createPrepared%n"
                                + "guestRamMiB=512%n"
                                + "guestProgram=OpenSBI-fw_jump+EDK2-RISCV_VIRT%n"
                                + "firmwareInstalled=%s%n"
                                + "firmwareDirectory=%s%n"
                                + "firmwareLoadSource=%s%n"
                                + "firmwareInputBytes=%d%n"
                                + "opensbiLoadMillis=%.3f%n"
                                + "edk2CodeLoadMillis=%.3f%n"
                                + "edk2VariablesLoadMillis=%.3f%n"
                                + "firmwareBundleLoadMillis=%.3f%n"
                                + "vmPreparationNanos=%d%n"
                                + "vmPreparationMillis=%.3f%n"
                                + "opensbiRamPlacementMillis=%.3f%n"
                                + "flashDeviceRegistrationMillis=%.3f%n"
                                + "boardInitializationMillis=%.3f%n"
                                + "workerToFirstInstructionNanos=%d%n"
                                + "workerToFirstInstructionMillis=%.3f%n"
                                + "createToFirstInstructionMillis=%.3f%n"
                                + "firstBootCodeFlashTimedReads=%d%n"
                                + "firstBootCodeFlashReadMillis=%.3f%n"
                                + "firstBootVariablesFlashTimedReads=%d%n"
                                + "firstBootVariablesFlashReadMillis=%.3f%n"
                                + "firstBootFlashTimedReadsTotal=%d%n"
                                + "firstBootFlashReadMillisTotal=%.3f%n"
                                + "programCounterBefore=0x%x%n"
                                + "programCounterAfter=0x%x%n"
                                + "halted=%s%n"
                                + "warmupDurationMillis=10000%n"
                                + "warmupInstructionsRetired=%d%n"
                                + "durationMillis=%d%n"
                                + "elapsedNanos=%d%n"
                                + "boardStepElapsedNanos=%d%n"
                                + "instructionsRetired=%d%n"
                                + "execMips=%.6f%n"
                                + "nativeInstructionsRetiredMeasured=%d%n"
                                + "nonNativeInstructionsRetiredMeasured=%d%n"
                                + "nativeAccountingConsistent=%s%n"
                                + "executionTimeWindowValid=%s%n"
                                + "guestSystemResetCountDelta=%d%n"
                                + "guestSystemPowerOffCountDelta=%d%n"
                                + "mips=%.6f%n"
                                + "nativeOptIn=%s%n"
                                + "nativeEngineAvailable=%s%n"
                                + "nativeRunsMeasured=%d%n"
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
                        firmwareLoad.source(), firmwareLoad.totalBytes(),
                        firmwareLoad.opensbiLoadNanos() / 1_000_000.0,
                        firmwareLoad.edk2CodeLoadNanos() / 1_000_000.0,
                        firmwareLoad.edk2VariablesLoadNanos() / 1_000_000.0,
                        firmwareLoad.totalLoadNanos() / 1_000_000.0,
                        preparationNanos, preparationNanos / 1_000_000.0,
                        firmwareInstall.opensbiRamPlacementNanos() / 1_000_000.0,
                        firmwareInstall.flashDeviceRegistrationNanos() / 1_000_000.0,
                        firmwareInstall.boardInitializationNanos() / 1_000_000.0,
                        firstInstructionNanos,
                        firstInstructionNanos >= 0L ? firstInstructionNanos / 1_000_000.0 : -1.0,
                        createToFirstInstructionNanos >= 0L
                                ? createToFirstInstructionNanos / 1_000_000.0 : -1.0,
                        firstBootFlashTiming.codeTimedReads(),
                        firstBootFlashTiming.codeReadNanos() / 1_000_000.0,
                        firstBootFlashTiming.variablesTimedReads(),
                        firstBootFlashTiming.variablesReadNanos() / 1_000_000.0,
                        firstBootFlashTiming.totalTimedReads(),
                        firstBootFlashTiming.totalReadNanos() / 1_000_000.0,
                        beforePc, afterPc, vm.isHalted(),
                        warmupRetired, durationMillis, elapsedNanos, boardStepElapsedNanos,
                        retired, execMips, nativeRetiredDelta, nonNativeRetired, nativeAccountingConsistent,
                        executionTimeValid, guestSystemResetDelta, guestSystemPowerOffDelta,
                        VmExecutionWorker.calculateMips(retired, elapsedNanos),
                        afterNative.optInEnabled(), afterNative.engineAvailable(),
                        nativeRunDelta, fallbackDelta,
                        afterNative.lastExitReason(), afterNative.lastFallbackReason(),
                        afterNative.lastFaultPc(), afterNative.lastFaultValue(), afterNative.lastFaultCause(),
                        afterNative.lastFaultInstruction(),
                        delta(afterNative.interpreterRequiredCount(), beforeNative.interpreterRequiredCount()),
                        afterNative.lastInterpreterRequiredPc(), afterNative.lastInterpreterRequiredValue(),
                        afterNative.lastInterpreterRequiredInstruction(), validation);
                if (!bootProgress || !pcObserved || !nativeAccountingConsistent || !executionTimeValid) {
                    SednaVm.ExecutionSnapshot snapshot = vm.executionSnapshot();
                    throw new IllegalStateException("Actual firmware benchmark validation failed: "
                            + "retired=" + retired + ", nativeRetired=" + nativeRetiredDelta
                            + ", guestResets=" + guestSystemResetDelta
                            + ", guestPowerOffs=" + guestSystemPowerOffDelta
                            + ", boardStepElapsedNanos=" + boardStepElapsedNanos
                            + ", elapsedNanos=" + elapsedNanos
                            + ", pc=0x" + Long.toUnsignedString(afterPc, 16)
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
