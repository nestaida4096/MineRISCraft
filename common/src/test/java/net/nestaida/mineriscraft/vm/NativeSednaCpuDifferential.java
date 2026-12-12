package net.nestaida.mineriscraft.vm;

import li.cil.sedna.Sedna;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5Board;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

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

        require(Arrays.equals(reference.registers(), accelerated.registers()),
                "integer registers match Sedna reference");
        require(reference.pc() == accelerated.pc(), "program counter matches");
        require(reference.retired() == accelerated.retired(), "retired instruction count matches");
        require(reference.dataWord() == accelerated.dataWord(), "RAM contents match");
        require(accelerated.registers()[4] == 7, "external code rewrite is observed");
        require(accelerated.dataWord() == 0x55, "native store/load round-trip");
        require(accelerated.retired() == 6, "both engines retire exactly six instructions");

        System.out.println("Native Sedna CPU differential test: PASS");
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

            // Simulate a host-side code patch between scheduler slices. The native adapter
            // invalidates its code cache at the next cycle window before executing the patch.
            final ByteBuffer replacement = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            replacement.putInt(0x00700213); // addi x4, x0, 7
            replacement.flip();
            ram.store(16, replacement);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 16);
            board.step(1);

            return new Snapshot(
                    board.getCpu().getDebugInterface().getGeneralRegisters().clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    ram.load(64, 3));
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private record Snapshot(long[] registers, long pc, long retired, long dataWord) {
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
