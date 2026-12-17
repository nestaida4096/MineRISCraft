package net.nestaida.mineriscraft.vm;

import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5Board;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Verifies that a missing bundled JNI runtime cleanly falls back to Sedna. */
public final class NativeRuntimeFallbackSmoke {
    private static final long RAM_BASE = 0x80000000L;

    private NativeRuntimeFallbackSmoke() {
    }

    private static volatile String stage = "startup";
    private static volatile boolean completed;

    public static void main(String[] args) throws Exception {
        final Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(60_000L);
            } catch (final InterruptedException ignored) {
                return;
            }
            if (!completed) {
                System.err.println("Native runtime fallback smoke timed out at stage: " + stage);
                Runtime.getRuntime().halt(124);
            }
        }, "native-runtime-fallback-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        stage = "create-board";
        final R5Board board = new R5Board(NativeR5Cpu::new);
        final CoherentPhysicalMemory ram =
                new CoherentPhysicalMemory(Memory.create(4096), board.getCpu());
        final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
        try (ram; cpu) {
            stage = "map-ram";
            if (!board.addDevice(RAM_BASE, ram)) {
                throw new AssertionError("Could not map fallback test RAM.");
            }

            final ByteBuffer code = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x02a00093); // addi x1, x0, 42
            code.putInt(0x0000006f); // jal x0, 0
            code.flip();
            stage = "write-test-code";
            ram.store(0, code);

            cpu.setXLEN(R5.XLEN_64);
            cpu.getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            stage = "execute-fallback-instruction";
            board.step(1);

            stage = "validate-fallback-state";
            if (cpu.isNativeEngineAvailable()) {
                throw new AssertionError("Native engine unexpectedly loaded without a bundled runtime.");
            }
            if (cpu.getDebugInterface().getGeneralRegisters()[1] != 42) {
                throw new AssertionError("Sedna did not execute the instruction after Native load failure.");
            }
            if (cpu.executionMetrics().interpreterFallbackCount() == 0) {
                throw new AssertionError("Native load failure was not recorded as an interpreter fallback.");
            }
        }

        stage = "complete";
        completed = true;
        System.out.println("Native runtime fallback smoke test: PASS");
        // This is a standalone JavaExec smoke process. Exit explicitly so an
        // unrelated non-daemon logger/host thread cannot keep Gradle alive.
        System.exit(0);
    }
}
