package net.nestaida.mineriscraft.vm;

import li.cil.sedna.Sedna;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5Board;
import li.cil.sedna.riscv.R5CPUBase;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.lang.reflect.Field;

/**
 * Manual differential test for the opt-in NativeR5Cpu adapter.
 * Run with :common:testNativeSednaCpu after building the JNI library.
 */
public final class NativeSednaCpuDifferential {
    private static final long RAM_BASE = 0x80000000L;

    private NativeSednaCpuDifferential() {
    }

    public static void main(String[] args) throws Exception {
        Sedna.initialize();
        final Snapshot reference = execute(false);
        final Snapshot accelerated = execute(true);

        requireRegistersEqual(reference.registers(), accelerated.registers(),
                reference, accelerated);
        require(reference.pc() == accelerated.pc(),
                "program counter mismatch: reference=0x" + Long.toHexString(reference.pc())
                        + " native=0x" + Long.toHexString(accelerated.pc()));
        require(reference.beforePatch().pc() == accelerated.beforePatch().pc(),
                "pre-patch PC mismatch: reference=0x"
                        + Long.toHexString(reference.beforePatch().pc()) + " native=0x"
                        + Long.toHexString(accelerated.beforePatch().pc()));
        require(reference.beforePatch().registers()[4] == accelerated.beforePatch().registers()[4],
                "pre-patch x4 mismatch");
        require(reference.dataWord() == accelerated.dataWord(),
                "RAM mismatch: reference=0x" + Long.toHexString(reference.dataWord())
                        + " native=0x" + Long.toHexString(accelerated.dataWord()));
        require(accelerated.registers()[4] == 7, "external code rewrite is observed");
        require(accelerated.dataWord() == 0x55, "native store/load round-trip");
        require(reference.retired() - reference.beforePatch().retired() == 1,
                "reference retires exactly one patched instruction");
        require(accelerated.retired() - accelerated.beforePatch().retired() == 1,
                "native retires exactly one patched instruction");

        verifyStopRequestDoesNotPoisonNextNativeRun();

        System.out.println("Native Sedna CPU differential test: PASS");
    }

    private static void verifyStopRequestDoesNotPoisonNextNativeRun() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map stop-request test RAM");
            final ByteBuffer code = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00000013); // nop
            code.putInt(0x0000006f); // jal x0, 0
            code.flip();
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);

            board.step(1);
            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            require(cpu.isNativeEngineAvailable(), "native engine initialized before stop request");
            final NativeRv64Dbt engine = readNativeEngine(cpu);
            require(engine.instructionsRetired() == 1,
                    "initial native run retires one instruction");

            // No interrupt is enabled, so Sedna must fall back for the current boundary.
            // The request still reaches the active DBT and must not remain latched forever.
            cpu.raiseInterrupts(1);
            board.step(1);
            cpu.lowerInterrupts(1);

            board.step(1);
            require(engine.instructionsRetired() == 2,
                    "native execution resumes after the stop-request fallback");
            require(engine.exitReason() == NativeRv64Dbt.ExitReason.BUDGET_EXHAUSTED,
                    "resumed native run exits on its instruction budget");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static NativeRv64Dbt readNativeEngine(final NativeR5Cpu cpu) throws Exception {
        final Field field = NativeR5Cpu.class.getDeclaredField("dbt");
        field.setAccessible(true);
        return (NativeRv64Dbt) field.get(cpu);
    }

    private static void requireRegistersEqual(final long[] reference, final long[] accelerated,
                                              final Snapshot referenceState,
                                              final Snapshot acceleratedState) {
        if (Arrays.equals(reference, accelerated)) return;
        final StringBuilder message = new StringBuilder("integer register mismatch:");
        for (int i = 0; i < Math.min(reference.length, accelerated.length); i++) {
            if (reference[i] != accelerated[i]) {
                message.append(" x").append(i)
                        .append(" reference=0x").append(Long.toHexString(reference[i]))
                        .append(" native=0x").append(Long.toHexString(accelerated[i]));
            }
        }
        message.append("; before patch: reference mcycle=").append(referenceState.beforePatch().mcycle())
                .append(" debt=").append(referenceState.beforePatch().cycleDebt())
                .append(" PC=0x").append(Long.toHexString(referenceState.beforePatch().pc()))
                .append(" retired=").append(referenceState.beforePatch().retired())
                .append(" x4=0x").append(Long.toHexString(referenceState.beforePatch().registers()[4]))
                .append("; native mcycle=").append(acceleratedState.beforePatch().mcycle())
                .append(" debt=").append(acceleratedState.beforePatch().cycleDebt())
                .append(" PC=0x").append(Long.toHexString(acceleratedState.beforePatch().pc()))
                .append(" retired=").append(acceleratedState.beforePatch().retired())
                .append(" x4=0x").append(Long.toHexString(acceleratedState.beforePatch().registers()[4]));
        message.append("; after patch: reference mcycle=").append(referenceState.mcycle())
                .append(" debt=").append(referenceState.cycleDebt())
                .append(" PC=0x").append(Long.toHexString(referenceState.pc()))
                .append(" retired=").append(referenceState.retired())
                .append("; native mcycle=").append(acceleratedState.mcycle())
                .append(" debt=").append(acceleratedState.cycleDebt())
                .append(" PC=0x").append(Long.toHexString(acceleratedState.pc()))
                .append(" retired=").append(acceleratedState.retired());
        throw new AssertionError(message.toString());
    }

    private static Snapshot execute(final boolean nativeCpu) throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map test RAM");
            final ByteBuffer code = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00000097); // auipc x1, 0
            code.putInt(0x05500113); // addi x2, x0, 0x55
            code.putInt(0x0420b023); // sd x2, 64(x1)
            code.putInt(0x0400b183); // ld x3, 64(x1)
            code.putInt(0x00118213); // addi x4, x3, 1
            code.putInt(0x0000006f); // jal x0, 0
            code.flip();
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(5);

            if (nativeCpu) {
                require(((NativeR5Cpu) board.getCpu()).isNativeEngineAvailable(),
                        "native engine initialized over mapped Sedna RAM");
            }

            // The interpreter may retire beyond board.step()'s cycle budget when it
            // finishes a trace. Do not try to synchronize engines by scheduler-cycle count;
            // compare the architectural state at this common instruction address instead.
            final Snapshot beforePatch = snapshot(board, ram);

            // Simulate a host-side code patch between scheduler slices. The native adapter
            // invalidates its code cache at the next cycle window before executing the patch.
            final ByteBuffer replacement = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            replacement.putInt(0x00700213); // addi x4, x0, 7
            replacement.flip();
            ram.store(16, replacement);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 16);
            if (nativeCpu) {
                board.step(1);
            } else {
                // Sedna's debugger single-step executes exactly one interpreter instruction,
                // independent of cycleDebt and trace batching.
                board.getCpu().getDebugInterface().step();
            }

            final Snapshot afterPatch = snapshot(board, ram);
            require(afterPatch.retired() - beforePatch.retired() == 1,
                    "code-patch phase executes exactly one instruction: retired before="
                            + beforePatch.retired() + " after=" + afterPatch.retired());
            return new Snapshot(afterPatch.registers(), afterPatch.pc(), afterPatch.retired(),
                    afterPatch.dataWord(), afterPatch.mcycle(), afterPatch.cycleDebt(), beforePatch);
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static Snapshot snapshot(final R5Board board, final PhysicalMemory ram) throws Exception {
        return new Snapshot(board.getCpu().getDebugInterface().getGeneralRegisters().clone(),
                board.getCpu().getDebugInterface().getProgramCounter(),
                board.getCpu().getInstructionsRetired(), ram.load(64, 3),
                readLongField("mcycle", board.getCpu()), readIntField("cycleDebt", board.getCpu()), null);
    }

    private static long readLongField(final String name, final Object target) {
        try {
            final Field field = R5CPUBase.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getLong(target);
        } catch (final ReflectiveOperationException error) {
            throw new AssertionError("Unable to inspect Sedna " + name, error);
        }
    }

    private static int readIntField(final String name, final Object target) {
        try {
            final Field field = R5CPUBase.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(target);
        } catch (final ReflectiveOperationException error) {
            throw new AssertionError("Unable to inspect Sedna " + name, error);
        }
    }

    private record Snapshot(long[] registers, long pc, long retired, long dataWord,
                            long mcycle, int cycleDebt, Snapshot beforePatch) {
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
