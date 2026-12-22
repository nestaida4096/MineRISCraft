package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.memory.UnsafeMemory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cross-platform JNI smoke test for Java monitor hold time and asynchronous stop latency.
 * Run through :common:testNativeDbtLockDiagnostics with lock diagnostics enabled.
 */
public final class NativeDbtLockDiagnosticsSmoke {
    private static final long RAM_BASE = 0x80000000L;

    private NativeDbtLockDiagnosticsSmoke() {
    }

    public static void main(String[] args) throws Exception {
        if (!NativeDbtLockDiagnostics.enabled()) {
            throw new IllegalStateException(
                    "Enable -Dmineriscraft.nativeDbt.lockDiagnostics=true for this smoke test.");
        }
        runSednaVmMonitorHoldSmoke();
        runNativeAddressStopSmoke();
        System.out.println("Native DBT lock diagnostics smoke: PASS");
    }

    private static void runSednaVmMonitorHoldSmoke() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            vm.writePhysicalMemory(RAM_BASE, new byte[]{
                    (byte) 0x93, 0x00, (byte) 0xa0, 0x02, // addi x1, x0, 42
                    0x6f, 0x00, 0x00, 0x00               // jal x0, 0
            });
            vm.debugInterface().setProgramCounter(RAM_BASE);
            VmExecutionScheduler.BatchResult result = vm.executeInstructions(1);
            require(result.instructionsRetired() == 1, "Sedna VM executed one guest instruction");
            require(vm.generalRegisters()[1] == 42, "Sedna VM guest register result");

            NativeR5Cpu.NativeExecutionMetrics fallbackMetrics = vm.nativeExecutionMetrics();
            require(fallbackMetrics.optInEnabled(), "Native CPU selected for fallback timing smoke");
            require(fallbackMetrics.interpreterFallbackCount() > 0,
                    "Native execution exercised an Interpreter fallback");
            require(fallbackMetrics.fallbackInterpreterNanosByReason().values().stream()
                            .mapToLong(Long::longValue).sum() > 0L,
                    "Cumulative Interpreter fallback nanoseconds were recorded");
            require(fallbackMetrics.fallbackInterpreterSamplesByReason().values().stream()
                            .mapToLong(Long::longValue).sum() > 0L,
                    "Cumulative Interpreter fallback samples were recorded");
            System.out.println("NativeR5Cpu cumulative Interpreter fallback timing: "
                    + fallbackMetrics.fallbackInterpreterNanosByReason() + " ns, samples="
                    + fallbackMetrics.fallbackInterpreterSamplesByReason());
        }
        System.out.println("SednaVm.executeInstructions monitor-hold smoke: PASS");
    }

    private static void runNativeAddressStopSmoke() throws Exception {
        PhysicalMemory ram = UnsafeMemory.create(4096);
        NativeRv64Dbt dbt = null;
        boolean safeToClose = true;
        try {
            ByteBuffer code = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x0000006f); // JAL x0, 0: deterministic guest loop for host-stop testing.
            code.flip();
            ram.store(0, code);

            dbt = new NativeRv64Dbt(ram, RAM_BASE);
            dbt.setProgramCounter(RAM_BASE);
            require(dbt.run(1) == 1, "native address-backed warm-up");
            dbt.setProgramCounter(RAM_BASE);

            CountDownLatch enteringRun = new CountDownLatch(1);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            NativeRv64Dbt target = dbt;
            Thread worker = new Thread(() -> {
                enteringRun.countDown();
                try {
                    target.run(Long.MAX_VALUE);
                } catch (Throwable error) {
                    workerFailure.set(error);
                }
            }, "MineRISCraft-Native-DBT-stop-smoke");
            worker.setDaemon(true);
            worker.start();

            require(enteringRun.await(2, TimeUnit.SECONDS), "native run worker started");
            final long activeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!dbt.isNativeRunActiveForDiagnostics()
                    && System.nanoTime() - activeDeadline < 0L) {
                Thread.yield();
            }
            if (!dbt.isNativeRunActiveForDiagnostics()) {
                dbt.requestStop();
                worker.join(1_000);
                safeToClose = !worker.isAlive();
                throw new AssertionError("Native JNI run did not enter before the smoke-test deadline.");
            }
            // Give the JNI call time to publish the active native state before
            // requesting stop, mirroring the native C API active-stop test.
            Thread.sleep(20);
            dbt.requestStop();
            worker.join(5_000);
            if (worker.isAlive()) {
                dbt.requestStop();
                worker.join(1_000);
                safeToClose = !worker.isAlive();
                throw new AssertionError(
                        "Native run did not return within 5 seconds after requestStop; workerAlive="
                                + worker.isAlive());
            }
            if (workerFailure.get() != null) {
                throw new AssertionError("Native run worker failed", workerFailure.get());
            }
            require(dbt.exitReason() == NativeRv64Dbt.ExitReason.STOP_REQUESTED,
                    "native address-backed run exits with STOP_REQUESTED");
        } finally {
            if (safeToClose) {
                if (dbt != null) dbt.close();
                ram.close();
            }
        }
        System.out.println("NativeRv64Dbt.nativeRunAddress stop-latency smoke: PASS");
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
