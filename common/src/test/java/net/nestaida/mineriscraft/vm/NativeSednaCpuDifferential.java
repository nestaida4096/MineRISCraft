package net.nestaida.mineriscraft.vm;

import li.cil.sedna.Sedna;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.device.serial.UART16550A;
import li.cil.sedna.memory.MemoryMaps;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5Board;
import li.cil.sedna.riscv.R5CPUBase;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;
import java.util.UUID;

/**
 * Manual differential test for the opt-in NativeR5Cpu adapter.
 * Run with :common:testNativeSednaCpu after building the JNI library.
 */
public final class NativeSednaCpuDifferential {
    private static final long RAM_BASE = 0x80000000L;
    private static volatile long inFlightInterruptPc = -1L;
    private static volatile long inFlightNativeInstructionsRetired;

    private NativeSednaCpuDifferential() {
    }

    public static void main(String[] args) throws Exception {
        Sedna.initialize();
        final List<String> failures = new ArrayList<>();

        runCheck("primary interpreter/native differential", () -> {
            final Snapshot reference = execute(false);
            final Snapshot accelerated = execute(true);
            requireRegistersEqual(reference.registers(), accelerated.registers(),
                    reference, accelerated);
            // Native may retire additional instructions after observing the patch;
            // compare architectural state rather than scheduler stopping boundaries.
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
                    "reference debugger single-step retires one patched instruction");
            require(accelerated.retired() > accelerated.beforePatch().retired(),
                    "native executes the patched instruction within its batch");
        }, failures);

        runCheck("stop request recovery", NativeSednaCpuDifferential::verifyStopRequestDoesNotPoisonNextNativeRun, failures);
        runCheck("CPU reset scheduler debt", NativeSednaCpuDifferential::verifyCpuResetClearsSchedulerDebt, failures);
        runCheck("pending interrupt delivery", NativeSednaCpuDifferential::verifyPendingInterruptDeliveryMatchesInterpreter, failures);
        runCheck("interrupt arrival during native execution", NativeSednaCpuDifferential::verifyInterruptArrivalDuringNativeExecutionMatchesInterpreter, failures);
        runCheck("breakpoint interpreter fallback", NativeSednaCpuDifferential::verifyBreakpointFallsBackToInterpreter, failures);
        runCheck("guest exception interpreter fallback", NativeSednaCpuDifferential::verifyGuestExceptionFallsBackToInterpreter, failures);
        runCheck("illegal instruction and fetch boundary", NativeSednaCpuDifferential::verifyIllegalInstructionAndFetchBoundaryFallback, failures);
        runCheck("legal unsupported instruction fallback", NativeSednaCpuDifferential::verifyLegalUnsupportedInstructionFallsBack, failures);
        runCheck("scheduler budget parity", NativeSednaCpuDifferential::verifyGeneratedSchedulerBudgetsMatchInterpreter, failures);
        runCheck("DMA code-write invalidation", NativeSednaCpuDifferential::verifyDmaCodeWriteInvalidatesNativeTranslations, failures);
        runCheck("DMA reservation invalidation", NativeSednaCpuDifferential::verifyDmaWriteInvalidatesReservation, failures);
        runCheck("native store reservation invalidation", NativeSednaCpuDifferential::verifyNativeStoreInvalidatesReservation, failures);
        runCheck("interpreter store reservation invalidation", NativeSednaCpuDifferential::verifyInterpreterStoreFallbackInvalidatesNativeReservation, failures);
        runCheck("debugger memory-write invalidation", NativeSednaCpuDifferential::verifyDebuggerMemoryWriteInvalidatesNativeTranslations, failures);
        runCheck("misaligned RAM fallback", NativeSednaCpuDifferential::verifyMisalignedRamAccessFallsBackToInterpreter, failures);
        runCheck("out-of-range RAM load fallback", NativeSednaCpuDifferential::verifyOutOfRangeRamLoadFallsBackToInterpreter, failures);
        runCheck("non-contiguous memory fallback", NativeSednaCpuDifferential::verifyNonContiguousMemoryFallback, failures);
        runCheck("UART MMIO in-JIT callback", NativeSednaCpuDifferential::verifyNativeUartMmioCallback, failures);
        runCheck("Sedna VM opt-in diagnostics", NativeSednaCpuDifferential::verifySednaVmOptInDiagnostics, failures);
        runCheck("MineRISCraft runtime workload parity", NativeSednaCpuDifferential::verifyMineRiscraftRuntimeWorkloadParity, failures);
        runCheck("native runtime lifecycle", NativeSednaCpuDifferential::verifyNativeRuntimeLifecycle, failures);
        runCheck("privilege and Sv39 interpreter handoff", NativeSednaCpuDifferential::verifyPrivilegeAndSv39InterpreterHandoff, failures);
        runCheck("native privilege gate", NativeSednaCpuDifferential::verifyNativePrivilegeGate, failures);

        if (!failures.isEmpty()) {
            throw new AssertionError("Native Sedna differential suite failed "
                    + failures.size() + " scenario(s):\n - " + String.join("\n - ", failures));
        }
        System.out.println("Native Sedna CPU differential test: PASS (all scenarios)");
    }

    @FunctionalInterface
    private interface CheckedScenario {
        void run() throws Exception;
    }

    /**
     * Run independent scenarios even after an earlier assertion fails, so one CI run
     * reports the complete failure set instead of forcing serial fix/re-run cycles.
     */
    private static void runCheck(final String name, final CheckedScenario scenario,
                                 final List<String> failures) {
        try {
            scenario.run();
            System.out.println("[PASS] " + name);
        } catch (final Exception | AssertionError error) {
            final String detail = error.getMessage() == null
                    ? error.getClass().getSimpleName()
                    : error.getClass().getSimpleName() + ": " + error.getMessage();
            failures.add(name + " -> " + detail);
            System.err.println("[FAIL] " + name + " -> " + detail);
            error.printStackTrace(System.err);
        }
    }

    /**
     * VirtIO descriptor writes use MemoryMap/MemoryMaps to DMA into guest RAM.
     * Verify that a RAM code write between scheduler ticks cannot leave a stale
     * Native translation executable on the next tick.
     */
    private static void verifyDmaCodeWriteInvalidatesNativeTranslations() throws Exception {
        final R5Board board = new R5Board(NativeR5Cpu::new);
        final CoherentPhysicalMemory ram =
                new CoherentPhysicalMemory(Memory.create(4096), board.getCpu());
        try {
            require(board.addDevice(RAM_BASE, ram), "map DMA coherence RAM");
            final ByteBuffer code = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00100513); // addi a0, zero, 1
            code.putInt(0xffdff06f); // jal zero, -4
            code.flip();
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(1);

            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            require(cpu.isNativeEngineAvailable(), "Native engine initialized for DMA coherence test");
            require(board.getCpu().getDebugInterface().getGeneralRegisters()[10] == 1,
                    "initial translated code writes a0=1");
            require(cpu.executionMetrics().cachedBlockCount() > 0,
                    "coherent RAM retains its first Native translation across the scheduler boundary");

            // Native now obeys the exact Sedna scheduler budget. The first one-cycle
            // step retires only ADDI, leaving PC at the loop's JAL. Retire that JAL in
            // its own scheduler slice so the next slice starts at the code we will patch.
            board.step(1);
            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE,
                    "scheduler slice returns to the code address before the DMA write");
            require(readIntField("cycleDebt", board.getCpu()) == 0,
                    "exact Native scheduler budget leaves no cycle debt");
            require(cpu.executionMetrics().cachedBlockCount() > 0,
                    "Native translations are reused across consecutive scheduler windows");

            // This is the same physical-memory write route used by VirtIO descriptor chains.
            final ByteBuffer dmaCode = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            dmaCode.putInt(0x00200513); // addi a0, zero, 2
            dmaCode.flip();
            final NativeR5Cpu.NativeExecutionMetrics beforeDma = cpu.executionMetrics();
            final long cachedBeforeDma = beforeDma.cachedBlockCount();
            require(cachedBeforeDma > 0,
                    "Native translations exist before the coherent DMA code write");

            // VirtIO DescriptorChain.put(ByteBuffer) uses this exact bulk-copy path.
            MemoryMaps.store(board.getMemoryMap(), RAM_BASE, dmaCode);

            final NativeR5Cpu.NativeExecutionMetrics afterDma = cpu.executionMetrics();
            require(afterDma.externalRamWriteCount() == beforeDma.externalRamWriteCount() + 1,
                    "coherent DMA write is reported through the external RAM write contract");
            require(afterDma.externalRamWriteBytes() == beforeDma.externalRamWriteBytes() + Integer.BYTES,
                    "coherent DMA write reports the exact modified byte range");
            require(afterDma.cachedBlockCount() < cachedBeforeDma,
                    "coherent DMA write removes overlapping Native translations while preserving "
                            + "unrelated cached blocks (before=" + cachedBeforeDma
                            + ", after=" + afterDma.cachedBlockCount() + ")");
            board.step(1);

            require(board.getCpu().getDebugInterface().getGeneralRegisters()[10] == 2,
                    "DMA code write is visible after the next Native scheduler boundary");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    /** External DMA to an LR/SC reservation set must invalidate it for both engines. */
    private static void verifyDmaWriteInvalidatesReservation() throws Exception {
        for (final boolean nativeCpu : new boolean[]{false, true}) {
            final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
            final CoherentPhysicalMemory ram =
                    new CoherentPhysicalMemory(Memory.create(4096), board.getCpu());
            try {
                require(board.addDevice(RAM_BASE, ram), "map coherent LR/SC RAM");
                final ByteBuffer code = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
                code.putInt(encodeAtomic(0x02, 0, 1, 3, 2)); // lr.d x2,(x1)
                code.putInt(encodeAtomic(0x03, 4, 1, 3, 3)); // sc.d x3,x4,(x1)
                code.putInt(0x0000006f); // jal zero,0
                code.flip();
                ram.store(0, code);

                final ByteBuffer initial = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                initial.putLong(1L).flip();
                ram.store(0x800, initial);

                board.getCpu().setXLEN(R5.XLEN_64);
                final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
                registers[1] = RAM_BASE + 0x800;
                registers[4] = 0x1122334455667788L;
                board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
                board.setRunning(true);
                // Sedna's interpreter may finish its current trace after the requested
                // cycle budget. Use the debugger's exact single-step for the reference
                // engine; the Native scheduler path has an instruction-bounded exit.
                if (nativeCpu) {
                    board.step(1);
                } else {
                    board.getCpu().getDebugInterface().step();
                }

                require(registers[2] == 1L,
                        "LR.D must retire and load the initial value before DMA (nativeCpu="
                                + nativeCpu + ", pc=0x"
                                + Long.toHexString(board.getCpu().getDebugInterface().getProgramCounter())
                                + ", retired=" + board.getCpu().getInstructionsRetired() + ")");
                require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 4,
                        "single-step must stop after LR.D (nativeCpu=" + nativeCpu
                                + ", pc=0x" + Long.toHexString(
                                board.getCpu().getDebugInterface().getProgramCounter()) + ")");
                if (nativeCpu) {
                    final NativeR5Cpu nativeAdapter = (NativeR5Cpu) board.getCpu();
                    require(nativeAdapter.hasNativeReservation()
                                    && nativeAdapter.nativeReservationAddress() == RAM_BASE + 0x800,
                            "Native LR.D must establish the expected reservation before DMA");
                } else {
                    require(readLongField("reservation_set", board.getCpu()) == RAM_BASE + 0x800,
                            "Interpreter LR.D must establish the expected reservation before DMA");
                }

                if (nativeCpu) {
                    require(((NativeR5Cpu) board.getCpu()).isNativeEngineAvailable(),
                            "Native engine initializes before DMA reservation test");
                }

                final ByteBuffer dma = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                dma.putLong(0x8877665544332211L).flip();
                // This is the MemoryMaps bulk-copy path used by VirtIO DescriptorChain.put().
                MemoryMaps.store(board.getMemoryMap(), RAM_BASE + 0x800, dma);
                if (nativeCpu) {
                    require(!((NativeR5Cpu) board.getCpu()).hasNativeReservation(),
                            "MemoryMaps DMA write must clear the Native reservation before guest resumes");
                } else {
                    require(readLongField("reservation_set", board.getCpu()) == -1L,
                            "MemoryMaps DMA write must clear the Interpreter reservation before guest resumes");
                }
                if (nativeCpu) {
                    board.step(1);
                } else {
                    board.getCpu().getDebugInterface().step();
                }

                require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 8,
                        "single-step must retire SC.D after DMA (nativeCpu=" + nativeCpu
                                + ", pc=0x" + Long.toHexString(
                                board.getCpu().getDebugInterface().getProgramCounter()) + ")");
                require(registers[3] == 1L,
                        "DMA invalidates the LR/SC reservation before SC.D (nativeCpu="
                                + nativeCpu + ", scResult=" + registers[3] + ")");
                require(ram.load(0x800, 3) == 0x8877665544332211L,
                        "DMA data remains visible after the failed SC.D (nativeCpu="
                                + nativeCpu + ")");
            } finally {
                if (board.getCpu() instanceof NativeR5Cpu cpu) {
                    cpu.close();
                }
                ram.close();
            }
        }
    }

    /** Native guest stores must invalidate an overlapping LR/SC reservation. */
    private static void verifyNativeStoreInvalidatesReservation() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map Native store LR/SC RAM");
            final ByteBuffer code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(encodeAtomic(0x02, 0, 1, 3, 2)); // lr.d x2,(x1)
            code.putInt(encodeS(0, 4, 1, 3)); // sd x4,0(x1)
            code.putInt(encodeAtomic(0x03, 4, 1, 3, 3)); // sc.d x3,x4,(x1)
            code.putInt(0x0000006f); // jal zero,0
            code.flip();
            ram.store(0, code);

            final ByteBuffer initial = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            initial.putLong(1L).flip();
            ram.store(0x800, initial);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[1] = RAM_BASE + 0x800;
            registers[4] = 0x5566778899aabbccL;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(1); // LR.D
            board.step(1); // Native SD exits through CodeWrite and invalidates the reservation.
            board.step(1); // SC.D must fail.

            require(registers[3] == 1L,
                    "Native SD invalidates the reservation before SC.D");
            require(ram.load(0x800, 3) == 0x5566778899aabbccL,
                    "Native SD value remains after the failed SC.D");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    /** Interpreter fallback stores must invalidate Native reservations before Native resumes. */
    private static void verifyInterpreterStoreFallbackInvalidatesNativeReservation() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map fallback-store LR/SC RAM");
            final ByteBuffer code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(encodeAtomic(0x02, 0, 1, 3, 2)); // lr.d x2,(x1)
            code.putInt(encodeS(0, 4, 1, 3)); // sd x4,0(x1)
            code.putInt(encodeAtomic(0x03, 4, 1, 3, 3)); // sc.d x3,x4,(x1)
            code.putInt(0x0000006f); // jal zero,0
            code.flip();
            ram.store(0, code);

            final ByteBuffer initial = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            initial.putLong(1L).flip();
            ram.store(0x800, initial);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[1] = RAM_BASE + 0x800;
            registers[4] = 0x1020304050607080L;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(1); // LR.D is retired by Native.
            require(((NativeR5Cpu) board.getCpu()).isNativeEngineAvailable(),
                    "Native engine initialized before interpreter-store fallback");

            board.getCpu().getDebugInterface().step(); // Execute SD through Sedna's interpreter hook.
            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 8,
                    "interpreter fallback store advances to SC.D");

            board.step(1); // Resume Native at SC.D.
            require(registers[3] == 1L,
                    "interpreter-side SD invalidates the Native reservation");
            require(ram.load(0x800, 3) == 0x1020304050607080L,
                    "interpreter-side SD value remains after the failed Native SC.D");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    /** Debugger memory writes bypass guest stores and must still serialize/invalidate Native RAM. */
    private static void verifyDebuggerMemoryWriteInvalidatesNativeTranslations() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map debugger-write RAM");
            final ByteBuffer code = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00100513); // addi a0, zero, 1
            code.putInt(0xffdff06f); // jal zero, -4
            code.flip();
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(1);

            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            final NativeRv64Dbt engine = readNativeEngine(cpu);
            require(engine.cachedBlockCount() > 0,
                    "Native translation exists before debugger code patch");
            require(board.getCpu().getDebugInterface().getGeneralRegisters()[10] == 1,
                    "original translated code executes before debugger patch");

            final ByteBuffer replacement = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            replacement.putInt(0x00200513); // addi a0, zero, 2
            final int written = board.getCpu().getDebugInterface()
                    .storeDebug(RAM_BASE, replacement.array());
            require(written == 4, "debugger writes the complete replacement instruction");
            require(engine.cachedBlockCount() == 0,
                    "debugger RAM write serializes and invalidates Native translations");

            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.step(1);
            require(board.getCpu().getDebugInterface().getGeneralRegisters()[10] == 2,
                    "Native executes the debugger-replaced instruction");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    /** Misaligned RAM accesses are deliberately re-executed by Sedna's interpreter. */
    private static void verifyMisalignedRamAccessFallsBackToInterpreter() throws Exception {
        final PhysicalMemory referenceRam = Memory.create(8192);
        final PhysicalMemory nativeRam = Memory.create(8192);
        final R5Board referenceBoard = new R5Board();
        final R5Board nativeBoard = new R5Board(NativeR5Cpu::new);
        try {
            require(referenceBoard.addDevice(RAM_BASE, referenceRam), "map misaligned reference RAM");
            require(nativeBoard.addDevice(RAM_BASE, nativeRam), "map misaligned Native RAM");

            final ByteBuffer program = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            program.putInt(0x0000b103); // ld x2, 0(x1)
            program.putInt(0x05a00193); // addi x3, x0, 0x5a
            program.putInt(encodeS(8, 3, 1, 3)); // sd x3, 8(x1), also misaligned
            program.putInt(0x0000006f); // jal zero, 0
            program.flip();
            referenceRam.store(0, program.duplicate());
            nativeRam.store(0, program.duplicate());

            final ByteBuffer initialData = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            initialData.putLong(0x8877665544332211L).flip();
            referenceRam.store(0xffd, initialData.duplicate());
            nativeRam.store(0xffd, initialData.duplicate());

            referenceBoard.getCpu().setXLEN(R5.XLEN_64);
            nativeBoard.getCpu().setXLEN(R5.XLEN_64);
            referenceBoard.getCpu().getDebugInterface().getGeneralRegisters()[1] = RAM_BASE + 0xffd;
            nativeBoard.getCpu().getDebugInterface().getGeneralRegisters()[1] = RAM_BASE + 0xffd;
            referenceBoard.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            nativeBoard.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            referenceBoard.setRunning(true);
            nativeBoard.setRunning(true);
            referenceBoard.step(3);
            nativeBoard.step(3);

            final long[] reference = referenceBoard.getCpu().getDebugInterface().getGeneralRegisters();
            final long[] accelerated = nativeBoard.getCpu().getDebugInterface().getGeneralRegisters();
            require(reference[2] == 0x8877665544332211L && accelerated[2] == reference[2],
                    "misaligned LD is re-executed by Sedna and matches the interpreter");
            require(reference[3] == 0x5a && accelerated[3] == reference[3],
                    "integer state remains equal after misaligned load/store fallback");
            require(referenceRam.load(0x1005, 3) == 0x5a && nativeRam.load(0x1005, 3) == 0x5a,
                    "misaligned SD is committed identically by the interpreter fallback");
            final NativeR5Cpu cpu = (NativeR5Cpu) nativeBoard.getCpu();
            final NativeR5Cpu.NativeExecutionMetrics metrics = cpu.executionMetrics();
            require(metrics.nativeRunCount() >= 1,
                    "Native DBT is exercised before the misaligned-access fallback");
            // One Native exit hands control to Sedna's trace interpreter. That trace can
            // execute both the faulting LD and the later misaligned SD before returning,
            // so fallbackCount measures the handoff, not the number of misaligned accesses.
            require(metrics.interpreterFallbackCount() >= 1,
                    "Native yields the misaligned RAM trace to Sedna");
            require(cpu.isNativeEngineAvailable(),
                    "misaligned memory fallback does not disable the Native engine");
        } finally {
            if (nativeBoard.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            referenceRam.close();
            nativeRam.close();
        }
    }

    /** A native RAM-end data fault must be re-executed by Sedna for precise trap delivery. */
    private static void verifyOutOfRangeRamLoadFallsBackToInterpreter() throws Exception {
        final ExceptionSnapshot reference = executeOutOfRangeRamLoadScenario(false);
        final ExceptionSnapshot accelerated = executeOutOfRangeRamLoadScenario(true);
        require(Arrays.equals(reference.registers(), accelerated.registers()),
                "RAM-end load fallback preserves the complete interpreter architectural state");
        require(reference.pc() == accelerated.pc(),
                "RAM-end load fallback reaches the same trap-handler PC");
        require(reference.registers()[10] == 5,
                "RAM-end load is delivered as a load access fault");
        require(reference.registers()[11] == RAM_BASE + 4096,
                "interpreter reports the first unmapped byte in mtval");
        require(reference.registers()[12] == RAM_BASE + 0x20,
                "RAM-end load trap retains the faulting instruction PC");
        require(reference.registers()[13] == 1,
                "interpreter trap handler completes after the RAM-end load fault");
    }

    private static ExceptionSnapshot executeOutOfRangeRamLoadScenario(final boolean nativeCpu)
            throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map RAM-end load test memory");
            final ByteBuffer code = ByteBuffer.allocate(0x114).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // csrrw x0, mtvec, x5
            code.putInt(0x20, 0x0000b103); // ld x2,0(x1): starts at the first unmapped byte
            code.putInt(0x24, 0x0000006f); // jal zero,0
            code.putInt(0x100, encodeCsrrs(10, 0x342)); // read mcause
            code.putInt(0x104, encodeCsrrs(11, 0x343)); // read mtval
            code.putInt(0x108, encodeCsrrs(12, 0x341)); // read mepc
            code.putInt(0x10c, 0x00100693); // addi x13, x0, 1
            code.putInt(0x110, 0x0000006f); // jal zero,0
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[5] = RAM_BASE + 0x100;
            // Keep the access naturally aligned so this test exercises access-fault
            // handling rather than the higher-priority misaligned-load path.
            registers[1] = RAM_BASE + 4096;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.getCpu().getDebugInterface().step(); // configure mtvec through Sedna
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 0x20);

            if (nativeCpu) {
                board.step(1); // Native detects the range fault, Sedna delivers the architectural trap.
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(),
                        "Native engine initialized before RAM-end data fallback");
                final NativeRv64Dbt.GuestException fault = cpu.lastNativeGuestException();
                require(cpu.lastNativeExitReason() == NativeRv64Dbt.ExitReason.INTERPRETER_REQUIRED,
                        "Native hands the RAM-boundary access to Sedna for platform-specific trap delivery"
                                + " (exit=" + cpu.lastNativeExitReason() + ", fault=" + fault + ")");
                require(fault == null,
                        "Native does not pre-empt Sedna's precise load access-fault construction: " + fault);
            } else {
                board.getCpu().getDebugInterface().step();
            }

            for (int i = 0; i < 5 && registers[13] != 1; i++) {
                board.getCpu().getDebugInterface().step();
            }
            require(registers[13] == 1,
                    "interpreter trap handler completes after RAM-end load fallback");
            return new ExceptionSnapshot(registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()), 1, 1,
                    board.getCpu().getInstructionsRetired());
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyNonContiguousMemoryFallback() throws Exception {
        final long deviceBase = 0x10000000L;
        for (final boolean nativeCpu : new boolean[]{false, true}) {
            final PhysicalMemory ram = Memory.create(4096);
            final ProbeMmioDevice device = new ProbeMmioDevice();
            final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
            try {
                require(board.addDevice(RAM_BASE, ram), "map contiguous guest RAM");
                require(board.addDevice(deviceBase, device), "map MMIO outside contiguous guest RAM");
                final ByteBuffer code = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
                code.putInt(0x100000b7); // lui x1, 0x10000
                code.putInt(0x05a00113); // addi x2, x0, 0x5a
                code.putInt(0x0020b023); // sd x2, 0(x1): mapped MMIO store
                code.putInt(encodeAtomic(0x00, 2, 1, 3, 4)); // amoadd.d x4,x2,(x1): MMIO atomic fallback
                code.putInt(0x0000b183); // ld x3, 0(x1): mapped MMIO load
                code.putInt(0x0000006f); // jal x0, 0
                code.flip();
                ram.store(0, code);

                board.getCpu().setXLEN(R5.XLEN_64);
                board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
                board.setRunning(true);
                board.step(16);

                final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
                require(registers[3] == 0xb4,
                        "MMIO load observes the result of the preceding AMOADD.D (nativeCpu="
                                + nativeCpu + ", x3=0x" + Long.toHexString(registers[3]) + ")");
                require(registers[4] == 0x5a,
                        "AMOADD.D returns the original MMIO value (nativeCpu="
                                + nativeCpu + ", x4=0x" + Long.toHexString(registers[4]) + ")");
                require(device.value() == 0xb4,
                        "ordinary MMIO store and AMOADD.D are both handled by Sedna");
                if (nativeCpu) {
                    final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                    require(cpu.isNativeEngineAvailable(),
                            "Native engine remains available after memory fallback");
                    require(cpu.executionMetrics().lastFallbackReason().equals("NATIVE_INTERPRETER_REQUIRED"),
                            "MMIO AMO must yield to Sedna without being misreported as a guest exception: "
                                    + cpu.executionMetrics().lastFallbackReason());
                }
            } finally {
                if (board.getCpu() instanceof NativeR5Cpu cpu) {
                    cpu.close();
                }
                ram.close();
            }
        }
    }

    private static void verifyNativeUartMmioCallback() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        final UART16550A uart = new UART16550A();
        try {
            require(board.addDevice(RAM_BASE, ram), "map UART callback test RAM");
            require(board.addDevice(0x10000000L, uart), "map 16550A UART at the platform address");

            final ByteBuffer code = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x100000b7); // LUI x1,0x10000 -> UART base
            code.putInt(0x00508293); // ADDI x5,x1,5 -> LSR
            code.putInt(0x00028103); // LB x2,0(x5) -> LSR (sticky BI clear-on-read)
            code.putInt(0x00028203); // LB x4,0(x5) -> LSR (volatile direct fast path)
            code.putInt(0x04100193); // ADDI x3,x0,0x41
            code.putInt(0x00308023); // SB x3,0(x1) -> THR
            code.flip();
            ram.store(0, code);
            uart.putBreak();

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(6);

            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            require(registers[2] == 0x71,
                    "Native UART LSR read preserves BI clear-on-read semantics");
            require(registers[4] == 0x61,
                    "Native UART LSR subsequent read sees the live status after BI clears");
            require(uart.read() == 0x41,
                    "Native UART THR write reaches the real Sedna UART transmit register");

            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            require(cpu.isNativeEngineAvailable(), "Native engine initializes for the UART callback test");
            require(cpu.executionMetrics().nativeInstructionsRetired() >= 5,
                    "Native JIT retires the program across live UART load/store callbacks");
            require(cpu.executionMetrics().interpreterRequiredCount() == 0,
                    "handled UART byte accesses do not fall back one instruction at a time");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifySednaVmOptInDiagnostics() throws Exception {
        final String previous = System.getProperty("mineriscraft.nativeDbt");
        final VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64,
                100_000, 4096, 4096);
        try {
            System.setProperty("mineriscraft.nativeDbt", "false");
            try (SednaVm vm = new SednaVm(16, limits)) {
                require(!vm.nativeExecutionMetrics().optInEnabled(),
                        "Native remains disabled by default in the MineRISCraft VM");
                vm.writePhysicalMemory(RAM_BASE, wordsForVm(0x02a00093, 0x0000006f));
                vm.debugInterface().setProgramCounter(RAM_BASE);
                vm.executeInstructions(4);
                require(vm.generalRegisters()[1] == 42,
                        "default MineRISCraft VM executes through the Sedna interpreter");
            }

            System.setProperty("mineriscraft.nativeDbt", "true");
            try (SednaVm vm = new SednaVm(16, limits)) {
                // The UART RBR load is serviced through the live Sedna MemoryMap callback.
                vm.writePhysicalMemory(RAM_BASE,
                        wordsForVm(0x100000b7, 0x00008103, 0x00700193, 0x0000006f));
                vm.debugInterface().setProgramCounter(RAM_BASE);
                vm.executeInstructions(8);
                vm.executeInstructions(8);
                final NativeR5Cpu.NativeExecutionMetrics metrics = vm.nativeExecutionMetrics();
                require(metrics.optInEnabled() && metrics.engineAvailable(),
                        "opt-in MineRISCraft VM exposes an available Native engine");
                require(metrics.nativeHookCount() > 0 && metrics.nativeRunCount() > 0
                                && metrics.nativeInstructionsRetired() > 0,
                        "MineRISCraft VM reports Native hook, run, and retired-instruction counters");
                require(metrics.interpreterRequiredCount() == 0,
                        "UART byte loads are handled through the in-JIT Sedna MemoryMap callback");
                require(metrics.peakCachedBlockCount() > 0
                                && metrics.peakCachedBlockCount() >= metrics.cachedBlockCount(),
                        "Native translation cache growth and peak size are observable");
                require(vm.generalRegisters()[3] == 7,
                        "Native execution continues after the callback-handled UART read");
            }

            try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
                final UUID owner = UUID.randomUUID();
                final UUID guestId = manager.create(owner, 16).orElseThrow().id();
                final SednaVm vm = manager.getVm(guestId).orElseThrow();
                vm.writePhysicalMemory(RAM_BASE,
                        wordsForVm(0x100000b7, 0x00008103, 0x00700193, 0x0000006f));
                vm.debugInterface().setProgramCounter(RAM_BASE);
                manager.tick(1, 8);
                manager.tick(2, 8);
                final VmRuntimeManager.GuestInfo info = manager.getGuestInfo(guestId).orElseThrow();
                require(info.nativeExecutionMetrics().optInEnabled()
                                && info.nativeExecutionMetrics().nativeRunCount() > 0
                                && info.nativeExecutionMetrics().interpreterRequiredCount() == 0,
                        "runtime-manager GuestInfo confirms UART accesses stay in the Native path");
                require(vm.generalRegisters()[3] == 7,
                        "Native runtime-manager scheduler continues after the callback-handled UART read");
            }
        } finally {
            if (previous == null) {
                System.clearProperty("mineriscraft.nativeDbt");
            } else {
                System.setProperty("mineriscraft.nativeDbt", previous);
            }
        }
    }

    /**
     * Compares a platform-facing guest workload through the real MineRISCraft
     * runtime-manager scheduler with Native disabled and enabled. The program
     * performs RAM stores/loads and an MMIO UART read through the live callback.
     */

    /**
     * Exercises MPRV, SATP/SFENCE.VMA, MRET, SRET, Sv39 S/U mappings and a U-mode
     * ECALL trap through Sedna while the Native adapter is enabled. Native must
     * execute only the initial M-mode physical-RAM prefix, then yield every
     * privileged/MMU-sensitive boundary to the reference interpreter.
     */
    private static void verifyPrivilegeAndSv39InterpreterHandoff() throws Exception {
        final PrivilegeSnapshot reference = runPrivilegeAndSv39Scenario(false);
        final PrivilegeSnapshot accelerated = runPrivilegeAndSv39Scenario(true);
        require(Arrays.equals(reference.registers(), accelerated.registers()),
                "Sv39 S/U privilege-transition integer registers differ");
        require(reference.pc() == accelerated.pc(),
                "Sv39 privilege-transition PC differs: reference=0x"
                        + Long.toHexString(reference.pc()) + " native=0x"
                        + Long.toHexString(accelerated.pc()));
        require(reference.retired() == accelerated.retired(),
                "Sv39 privilege-transition retired count differs");
        require(reference.mcycle() == accelerated.mcycle(),
                "Sv39 privilege-transition mcycle differs");
        require(reference.cycleDebt() == accelerated.cycleDebt(),
                "Sv39 privilege-transition cycle debt differs");
        require(reference.privilege() == 0 && accelerated.privilege() == 0,
                "U-mode ECALL must return to U-mode after the M-mode trap handler");
        require(reference.satp() == accelerated.satp()
                        && (accelerated.satp() >>> 60) == 8,
                "both engines must retain the same Sv39 SATP state");
        require(reference.mcause() == 8 && accelerated.mcause() == 8,
                "U-mode ECALL must be delivered as machine cause 8");
        require(reference.dataPte() == accelerated.dataPte()
                        && (accelerated.dataPte() & 0xc0L) == 0xc0L,
                "U-mode store must set both Sv39 leaf PTE accessed and dirty bits identically");
        require(accelerated.registers()[5] == 42 && accelerated.registers()[7] == 99
                        && accelerated.registers()[9] == 1 && accelerated.registers()[11] == 77,
                "S-mode, U-mode, and M-mode trap-handler code must all complete");
        require(accelerated.registers()[13] == 0,
                "S-mode load from a U=1 page must page-fault without modifying rd");
        require(accelerated.registers()[12] == 0x4000133702a00293L,
                "MPRV S-mode load must translate through Sv39 to the mapped physical code page");
        require(accelerated.nativeRuns() > 0 && accelerated.nativeRetired() > 0,
                "Native must execute the initial safe M-mode physical-RAM prefix");
        require(accelerated.fallbacks() > 0,
                "CSR, SFENCE.VMA, MRET/SRET, MPRV, S/U-mode, and trap boundaries must fall back");
        require("INTERPRETER_REQUIRED".equals(accelerated.lastExitReason()),
                "privileged SYSTEM instructions must produce an explicit interpreter-required exit");
    }

    private static PrivilegeSnapshot runPrivilegeAndSv39Scenario(final boolean nativeCpu) throws Exception {
        final PhysicalMemory ram = Memory.create(0x10000);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map privilege/Sv39 test RAM");
            board.getCpu().setXLEN(R5.XLEN_64);

            // Three-level Sv39 page tables:
            // VA 0x40000000 -> supervisor RX page at PA 0x80004000 (U=0).
            // VA 0x40001000 -> user RX page at PA 0x80005000 (U=1).
            final ByteBuffer pte = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            pte.putLong((0x80002L << 10) | 0x1L).flip();
            ram.store(0x1008, pte);
            pte.clear();
            pte.putLong((0x80003L << 10) | 0x1L).flip();
            ram.store(0x2000, pte);
            pte.clear();
            pte.putLong((0x80004L << 10) | 0x4bL).flip();
            ram.store(0x3000, pte);
            pte.clear();
            pte.putLong((0x80005L << 10) | 0x5bL).flip();
            ram.store(0x3008, pte);
            pte.clear();
            pte.putLong((0x80007L << 10) | 0x17L).flip(); // U-mode RW data page, A/D initially clear.
            ram.store(0x3010, pte);

            final ByteBuffer boot = ByteBuffer.allocate(0x100).order(ByteOrder.LITTLE_ENDIAN);
            boot.putInt(0x80000137); // lui x2,0x80000
            boot.putInt(0x02011113); // slli x2,x2,32 -> SATP Sv39 mode bit
            boot.putInt(0x000801b7); // lui x3,0x80 -> PPN high bits
            boot.putInt(0x00118193); // addi x3,x3,1 -> root PPN 0x80001
            boot.putInt(encodeR(0, 3, 2, 6, 2, 0x33)); // or x2,x2,x3
            boot.putInt(encodeCsrrw(0x180, 2)); // csrw satp,x2
            boot.putInt(0x12000073); // sfence.vma x0,x0
            boot.putInt(0x00000417); // auipc x8,0 at PC 0x8000001c
            boot.putInt(0x000064b7); // lui x9,6
            boot.putInt(encodeI(-28, 9, 0, 9, 0x13)); // addi x9,x9,-28
            boot.putInt(encodeR(0, 9, 8, 0, 8, 0x33)); // add x8,x8,x9 -> PA 0x80006000
            boot.putInt(encodeCsrrw(0x305, 8)); // csrw mtvec,x8
            boot.putInt(0x40000237); // lui x4,0x40000 -> virtual S-mode entry
            boot.putInt(encodeCsrrw(0x341, 4)); // csrw mepc,x4
            boot.putInt(0x000210b7); // lui x1,0x21
            boot.putInt(encodeI(-2048, 1, 0, 1, 0x13)); // x1=MPP(S)|MPRV
            boot.putInt(encodeCsrrw(0x300, 1)); // csrw mstatus,x1
            boot.putInt(encodeI(0, 4, 3, 12, 0x03)); // ld x12,0(x4), MPRV S-mode translation
            boot.putInt(0x30200073); // mret -> S-mode Sv39 virtual address
            boot.flip();
            ram.store(0, boot);

            final ByteBuffer supervisor = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
            supervisor.putInt(encodeI(42, 0, 0, 5, 0x13)); // addi x5,x0,42
            supervisor.putInt(0x40001337); // lui x6,0x40001 -> U-mode page
            supervisor.putInt(encodeI(0, 6, 3, 13, 0x03)); // ld x13,0(x6): S->U page permission fault
            supervisor.putInt(encodeCsrrw(0x141, 6)); // csrw sepc,x6
            supervisor.putInt(0x10200073); // sret -> U-mode
            supervisor.flip();
            ram.store(0x4000, supervisor);

            final ByteBuffer user = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN);
            user.putInt(encodeI(99, 0, 0, 7, 0x13)); // addi x7,x0,99
            user.putInt(0x00000073); // ecall -> M-mode trap
            user.putInt(encodeI(77, 0, 0, 11, 0x13)); // addi x11,x0,77 after mret
            user.putInt(0x40002337); // lui x6,0x40002 -> U-mode data page
            user.putInt(encodeI(0x5a, 0, 0, 8, 0x13)); // addi x8,x0,0x5a
            user.putInt(encodeS(0, 8, 6, 3)); // sd x8,0(x6), sets PTE.D
            user.putInt(0x0000006f); // jal x0,0
            user.flip();
            ram.store(0x5000, user);

            final ByteBuffer trap = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            trap.putInt(encodeCsrrs(8, 0x342)); // csrrs x8,mcause,x0
            trap.putInt(encodeI(1, 0, 0, 9, 0x13)); // addi x9,x0,1
            trap.putInt(encodeCsrrs(10, 0x341)); // csrrs x10,mepc,x0
            trap.putInt(encodeI(4, 10, 0, 10, 0x13)); // addi x10,x10,4
            trap.putInt(encodeCsrrw(0x341, 10)); // csrw mepc,x10
            trap.putInt(0x30200073); // mret -> resume U-mode after ecall
            trap.flip();
            ram.store(0x6000, trap);

            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.step(256);

            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters().clone();
            final int privilege = readIntField("priv", board.getCpu());
            final long satp = readLongField("satp", board.getCpu());
            final long mcause = readLongField("mcause", board.getCpu());
            final long dataPte = ram.load(0x3010, 3);
            if (!nativeCpu) {
                return new PrivilegeSnapshot(registers,
                        board.getCpu().getDebugInterface().getProgramCounter(),
                        board.getCpu().getInstructionsRetired(),
                        readLongField("mcycle", board.getCpu()),
                        readIntField("cycleDebt", board.getCpu()), privilege, satp, mcause,
                        dataPte, 0, 0, 0, "DISABLED");
            }

            final NativeR5Cpu.NativeExecutionMetrics metrics =
                    ((NativeR5Cpu) board.getCpu()).executionMetrics();
            return new PrivilegeSnapshot(registers,
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()), privilege, satp, mcause,
                    dataPte, metrics.nativeRunCount(), metrics.nativeInstructionsRetired(),
                    metrics.interpreterFallbackCount(), metrics.lastExitReason());
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }


    /** Native eligibility must reject S/U mode and MPRV, but not a dormant SATP in M-mode. */
    private static void verifyNativePrivilegeGate() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map privilege-gate RAM");
            final ByteBuffer code = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00500093); // addi x1,x0,5
            code.putInt(0xffdff06f); // jal x0,-4
            code.flip();
            ram.store(0, code);

            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            cpu.setXLEN(R5.XLEN_64);
            cpu.getDebugInterface().setProgramCounter(RAM_BASE);
            writeIntField("priv", cpu, R5.PRIVILEGE_M);
            writeLongField("mstatus", cpu, 0);
            writeLongField("cycleLimit", cpu, 1);
            require(cpu.tryStepNative(),
                    "RV64 M-mode with MPRV clear enters the Native physical-RAM subset");
            require(cpu.getDebugInterface().getGeneralRegisters()[1] == 5,
                    "Native M-mode prefix commits the expected register result");

            // SATP is ignored by M-mode instruction/data accesses while MPRV is clear.
            writeLongField("satp", cpu, 0x8000000000080001L);
            cpu.getDebugInterface().setProgramCounter(RAM_BASE + 4);
            writeLongField("cycleLimit", cpu, 2);
            require(cpu.tryStepNative(),
                    "M-mode remains physical when SATP contains an Sv39 root");

            // S-mode with SATP.MODE=Bare still uses physical addresses and may enter
            // the Native RAM subset. Reset PC/registers to prove this is a real execution.
            writeLongField("satp", cpu, 0L);
            writeIntField("priv", cpu, R5.PRIVILEGE_S);
            cpu.getDebugInterface().setProgramCounter(RAM_BASE);
            cpu.getDebugInterface().getGeneralRegisters()[1] = 0L;
            writeLongField("cycleLimit", cpu, 3);
            require(cpu.tryStepNative(),
                    "RV64 S-mode with SATP.MODE=Bare enters the Native physical-RAM subset");
            require(cpu.getDebugInterface().getGeneralRegisters()[1] == 5,
                    "Native S-mode Bare execution commits the expected register result");
            final long nativeRunsBeforeFallback = cpu.executionMetrics().nativeRunCount();

            writeLongField("satp", cpu, 0x8000000000080001L);
            writeLongField("cycleLimit", cpu, 4);
            require(!cpu.tryStepNative(), "S-mode with Sv39 enabled must use Sedna's interpreter");
            writeLongField("satp", cpu, 0L);
            writeIntField("priv", cpu, R5.PRIVILEGE_U);
            require(!cpu.tryStepNative(), "U-mode must use Sedna's interpreter");
            writeIntField("priv", cpu, R5.PRIVILEGE_M);
            writeLongField("mstatus", cpu, 1L << 17); // MPRV=1
            require(!cpu.tryStepNative(), "M-mode with MPRV set must use Sedna's interpreter");

            final NativeR5Cpu.NativeExecutionMetrics metrics = cpu.executionMetrics();
            require(metrics.nativeRunCount() == nativeRunsBeforeFallback,
                    "Sv39, U-mode and MPRV rejection must not invoke the Native engine");
            require(metrics.interpreterFallbackCount() >= 3,
                    "Sv39, U-mode and MPRV rejection must be visible in fallback diagnostics");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyMineRiscraftRuntimeWorkloadParity() throws Exception {
        final RuntimeWorkloadSnapshot reference = runMineRiscraftRuntimeWorkload(false);
        final RuntimeWorkloadSnapshot accelerated = runMineRiscraftRuntimeWorkload(true);
        require(Arrays.equals(reference.registers(), accelerated.registers()),
                "MineRISCraft runtime workload integer registers differ");
        require(reference.pc() == accelerated.pc(),
                "MineRISCraft runtime workload PC differs: reference=0x"
                        + Long.toHexString(reference.pc()) + " native=0x"
                        + Long.toHexString(accelerated.pc()));
        require(reference.retired() == accelerated.retired(),
                "MineRISCraft runtime workload retired count differs");
        require(reference.ramWord() == accelerated.ramWord() && accelerated.ramWord() == 0x55L,
                "MineRISCraft runtime workload RAM store/load result differs: reference=0x"
                        + Long.toHexString(reference.ramWord()) + " native=0x"
                        + Long.toHexString(accelerated.ramWord())
                        + " referenceX1=0x" + Long.toHexString(reference.registers()[1])
                        + " referenceX2=0x" + Long.toHexString(reference.registers()[2])
                        + " nativeX1=0x" + Long.toHexString(accelerated.registers()[1])
                        + " nativeX2=0x" + Long.toHexString(accelerated.registers()[2])
                        + " referencePC=0x" + Long.toHexString(reference.pc())
                        + " nativePC=0x" + Long.toHexString(accelerated.pc())
                        + " referenceRetired=" + reference.retired()
                        + " nativeRetired=" + accelerated.retired());
        require(!reference.nativeMetrics().optInEnabled()
                        && reference.nativeMetrics().nativeRunCount() == 0,
                "reference runtime workload remains on the default interpreter");
        require(accelerated.nativeMetrics().optInEnabled()
                        && accelerated.nativeMetrics().nativeRunCount() > 0
                        && accelerated.nativeMetrics().interpreterFallbackCount() > 0,
                "Native runtime workload records execution and remaining interpreter handoff activity");
        require(accelerated.nativeMetrics().peakCachedBlockCount() > 0,
                "Native runtime workload records translated-block cache growth");
        require(!"NONE".equals(accelerated.nativeMetrics().lastExitReason())
                        && !"DISABLED".equals(accelerated.nativeMetrics().lastExitReason()),
                "Native runtime workload exposes its last exit reason for diagnostics");
    }

    private static RuntimeWorkloadSnapshot runMineRiscraftRuntimeWorkload(boolean nativeEnabled)
            throws Exception {
        final String previous = System.getProperty("mineriscraft.nativeDbt");
        try {
            System.setProperty("mineriscraft.nativeDbt", Boolean.toString(nativeEnabled));
            final VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64,
                    100_000, 4096, 4096);
            try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
                final UUID guestId = manager.create(UUID.randomUUID(), 16).orElseThrow().id();
                final SednaVm vm = manager.getVm(guestId).orElseThrow();
                vm.writePhysicalMemory(RAM_BASE, wordsForVm(
                        0x00000297, // auipc x5, 0 (current guest RAM address)
                        0x05500093, // addi x1, x0, 85
                        0x0412b023, // sd x1, 64(x5)
                        0x0402b103, // ld x2, 64(x5)
                        0x10000337, // lui x6, 0x10000 (16550A UART)
                        0x00030183, // lb x3, 0(x6), handled by the Native UART MemoryMap callback
                        0x00710213, // addi x4, x2, 7
                        0x10500073  // wfi
                ));
                vm.debugInterface().setProgramCounter(RAM_BASE);
                for (long interval = 1; interval <= 8 && !vm.isHalted(); interval++) {
                    final VmExecutionScheduler.TickResult tick = manager.tick(interval, 64);
                    require(tick.failures().isEmpty() && tick.haltedGuests().isEmpty(),
                            "MineRISCraft runtime workload remains registered");
                }
                final VmRuntimeManager.GuestInfo info = manager.getGuestInfo(guestId).orElseThrow();
                final byte[] stored = vm.debugInterface().loadDebug(RAM_BASE + 64, Long.BYTES);
                final long word = ByteBuffer.wrap(stored).order(ByteOrder.LITTLE_ENDIAN).getLong();
                return new RuntimeWorkloadSnapshot(vm.generalRegisters(), vm.programCounter(),
                        vm.instructionsRetired(), word, info.nativeExecutionMetrics());
            }
        } finally {
            if (previous == null) {
                System.clearProperty("mineriscraft.nativeDbt");
            } else {
                System.setProperty("mineriscraft.nativeDbt", previous);
            }
        }
    }

    /**
     * Exercises the runtime-manager lifecycle against a long-running Native
     * guest: many scheduler ticks, pause/resume, hard reset and recovery after
     * Sedna delivers a guest breakpoint exception.
     */
    private static void verifyNativeRuntimeLifecycle() throws Exception {
        final String previous = System.getProperty("mineriscraft.nativeDbt");
        try {
            System.setProperty("mineriscraft.nativeDbt", "true");
            final VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64,
                    100_000, 4096, 4096);
            try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
                final UUID guestId = manager.create(UUID.randomUUID(), 16).orElseThrow().id();
                final SednaVm vm = manager.getVm(guestId).orElseThrow();
                vm.writePhysicalMemory(RAM_BASE, wordsForVm(
                        0x00108093, // addi x1, x1, 1
                        0xffdff06f  // jal x0, -4
                ));
                vm.debugInterface().setProgramCounter(RAM_BASE);

                for (long interval = 1; interval <= 128; interval++) {
                    final VmExecutionScheduler.TickResult tick = manager.tick(interval, 64);
                    require(tick.failures().isEmpty() && tick.haltedGuests().isEmpty()
                                    && tick.executedInstructions() > 0,
                            "long-running Native guest survives scheduler tick " + interval);
                }
                final VmRuntimeManager.GuestInfo running = manager.getGuestInfo(guestId).orElseThrow();
                require(running.nativeExecutionMetrics().nativeRunCount() > 0
                                && running.nativeExecutionMetrics().nativeInstructionsRetired() > 0,
                        "long-running runtime guest records Native execution");

                final long beforePause = vm.instructionsRetired();
                require(manager.pauseGuest(guestId), "runtime manager pauses an active guest");
                final VmExecutionScheduler.TickResult pausedTick = manager.tick(129, 64);
                require(pausedTick.executedInstructions() == 0
                                && vm.instructionsRetired() == beforePause
                                && manager.getGuestInfo(guestId).orElseThrow().paused(),
                        "paused guest remains registered without retiring instructions");
                require(manager.resumeGuest(guestId), "runtime manager resumes a paused guest");
                final VmExecutionScheduler.TickResult resumedTick = manager.tick(130, 64);
                require(resumedTick.executedInstructions() > 0
                                && vm.instructionsRetired() > beforePause,
                        "guest resumes Native execution after pause");

                final long beforeResetRetired = vm.instructionsRetired();
                require(beforeResetRetired > 0,
                        "runtime lifecycle reaches reset with a non-zero VM-lifetime retired count");
                require(manager.resetGuest(guestId), "runtime manager resets the active guest");
                final VmRuntimeManager.GuestInfo reset = manager.getGuestInfo(guestId).orElseThrow();
                require(reset.resetCount() == 1 && !reset.paused()
                                && reset.instructionsRetired() >= beforeResetRetired
                                && reset.instructionsRetired() == vm.instructionsRetired()
                                && vm.generalRegisters()[1] == 0,
                        "hard reset clears architectural CPU state, preserves monotonic VM-lifetime retirement accounting, and keeps guest registration"
                                + " (beforeRetired=" + beforeResetRetired
                                + ", afterRetired=" + reset.instructionsRetired()
                                + ", x1=" + vm.generalRegisters()[1] + ")");
                final byte[] resetProgram = vm.debugInterface().loadDebug(RAM_BASE, 8);
                require(resetProgram.length == 8,
                        "hard reset preserves guest RAM and its loaded program");

                // Exercise a guest exception, then let the debugger redirect to a
                // known continuation point so the scheduler can resume the same VM.
                vm.writePhysicalMemory(RAM_BASE, wordsForVm(
                        0x02a00093, // addi x1, x0, 42
                        0x00100073, // ebreak
                        0x00700113, // addi x2, x0, 7
                        0x0000006f  // jal x0, 0
                ));
                vm.debugInterface().setProgramCounter(RAM_BASE);
                vm.debugInterface().step();
                vm.debugInterface().step();
                vm.debugInterface().setProgramCounter(RAM_BASE + 8);
                final long nativeRunsBeforeRecovery = vm.nativeExecutionMetrics().nativeRunCount();
                final VmExecutionScheduler.TickResult recovered = manager.tick(131, 64);
                require(recovered.failures().isEmpty() && recovered.haltedGuests().isEmpty()
                                && vm.generalRegisters()[1] == 42 && vm.generalRegisters()[2] == 7,
                        "runtime guest resumes at a debugger-selected continuation after exception delivery");
                final VmRuntimeManager.GuestInfo afterRecovery =
                        manager.getGuestInfo(guestId).orElseThrow();
                require(afterRecovery.nativeExecutionMetrics().nativeRunCount() > nativeRunsBeforeRecovery
                                && afterRecovery.resetCount() == 1,
                        "Native execution and lifecycle diagnostics remain available after recovery");
            }
        } finally {
            if (previous == null) {
                System.clearProperty("mineriscraft.nativeDbt");
            } else {
                System.setProperty("mineriscraft.nativeDbt", previous);
            }
        }
    }

    private record RuntimeWorkloadSnapshot(long[] registers, long pc, long retired,
                                           long ramWord,
                                           NativeR5Cpu.NativeExecutionMetrics nativeMetrics) {
        private RuntimeWorkloadSnapshot {
            registers = registers.clone();
        }

        @Override
        public long[] registers() {
            return registers.clone();
        }
    }

    private static byte[] wordsForVm(int... instructions) {
        final ByteBuffer bytes = ByteBuffer.allocate(instructions.length * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int instruction : instructions) {
            bytes.putInt(instruction);
        }
        return bytes.array();
    }

    private static final class ProbeMmioDevice implements MemoryMappedDevice {
        private long value;

        @Override
        public int getLength() {
            return 4096;
        }

        @Override
        public long load(final int offset, final int sizeLog2) throws MemoryAccessException {
            if (offset != 0 || sizeLog2 != 3) {
                throw new MemoryAccessException();
            }
            return value;
        }

        @Override
        public void store(final int offset, final long nextValue, final int sizeLog2)
                throws MemoryAccessException {
            if (offset != 0 || sizeLog2 != 3) {
                throw new MemoryAccessException();
            }
            value = nextValue;
        }

        long value() {
            return value;
        }
    }

    private static void verifyCpuResetClearsSchedulerDebt() {
        final R5Board board = new R5Board();
        writeIntField("cycleDebt", board.getCpu(), 17);
        board.getCpu().reset(true, RAM_BASE);
        require(readIntField("cycleDebt", board.getCpu()) == 0,
                "hard CPU reset clears pending scheduler cycle debt");
        require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE,
                "hard CPU reset applies the requested reset PC");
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
            final long initialRetired = engine.instructionsRetired();
            require(initialRetired > 0,
                    "initial native batch makes architectural progress");

            // Native batches may exceed the scheduler window and leave cycleDebt.
            // Drain that debt before requesting a stop so the next step reaches the
            // Native boundary instead of merely paying previously accumulated debt.
            final int initialDebt = readIntField("cycleDebt", board.getCpu());
            if (initialDebt > 0) {
                board.step(initialDebt);
            }
            require(readIntField("cycleDebt", board.getCpu()) == 0,
                    "scheduler debt is drained before the stop request");

            // No interrupt is enabled, so the stop request must yield the current
            // Native boundary to Sedna's interpreter without becoming permanently latched.
            cpu.raiseInterrupts(1);
            board.step(1);
            cpu.lowerInterrupts(1);

            final long retiredAfterFallback = engine.instructionsRetired();
            board.step(1);
            require(engine.instructionsRetired() > retiredAfterFallback,
                    "native execution resumes after the stop-request fallback");
            require(engine.exitReason() == NativeRv64Dbt.ExitReason.BUDGET_EXHAUSTED,
                    "resumed multi-block native run exits at its bounded instruction budget");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyBreakpointFallsBackToInterpreter() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map breakpoint test RAM");
            final ByteBuffer code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x0040006f); // jal x0, +4 (end the native block)
            code.putInt(0x00300193); // addi x3, x0, 3
            code.putInt(0x00200113); // addi x2, x0, 2
            code.putInt(0x0000006f); // jal x0, 0
            code.flip();
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);

            board.step(1);
            final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
            require(cpu.isNativeEngineAvailable(), "native engine initialized before breakpoint is added");
            final NativeRv64Dbt engine = readNativeEngine(cpu);
            require(engine.instructionsRetired() == 1, "native engine retires the setup control-flow instruction");
            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 4,
                    "native setup block yields at the interpreter continuation");

            final int[] breakpointHits = {0};
            board.getCpu().getDebugInterface().addBreakpointListener(address -> {
                require(address == RAM_BASE + 8, "breakpoint callback reports the instruction address");
                breakpointHits[0]++;
            });
            board.getCpu().getDebugInterface().addBreakpoint(RAM_BASE + 8);

            board.step(1);

            require(breakpointHits[0] == 1, "Sedna interpreter observes the native-bypassing breakpoint");
            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 8,
                    "breakpoint leaves the PC on the unexecuted instruction");
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            require(registers[3] == 3, "instruction before the breakpoint executes through the interpreter");
            require(registers[2] == 0, "breakpoint instruction is not executed");
            require(board.getCpu().getInstructionsRetired() == 2,
                    "only the native setup and interpreter instruction retire");
            require(engine.instructionsRetired() == 1,
                    "native DBT does not execute through an active breakpoint");
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyGuestExceptionFallsBackToInterpreter() throws Exception {
        final ExceptionSnapshot reference = executeGuestExceptionScenario(false);
        final ExceptionSnapshot accelerated = executeGuestExceptionScenario(true);

        require(Arrays.equals(reference.registers(), accelerated.registers()),
                "guest-exception integer registers differ: reference="
                        + Arrays.toString(reference.registers()) + " native="
                        + Arrays.toString(accelerated.registers()));
        require(reference.pc() == accelerated.pc(),
                "guest-exception PC mismatch: reference=0x" + Long.toHexString(reference.pc())
                        + " native=0x" + Long.toHexString(accelerated.pc()));
        // This scenario intentionally enters the trap through board.step(), then advances
        // the handler with DebugInterface.step(). Sedna's debugger single-step bypasses
        // scheduler cycle-debt accounting, while the Native adapter may have paid debt in
        // the trap-delivery slice. Compare architectural state and trap CSRs below; counter
        // parity is covered by the dedicated scheduler-budget tests using equivalent paths.
        require(accelerated.registers()[1] == 42,
                "native instruction before the fault remains committed");
        require(accelerated.registers()[10] == 3,
                "interpreter trap handler observes breakpoint mcause");
        require(accelerated.registers()[12] == RAM_BASE + 0x28,
                "interpreter trap handler observes the precise C.EBREAK faulting PC in mepc");
        require(accelerated.registers()[13] == 1,
                "interpreter continues executing after guest exception delivery");
    }

    private static ExceptionSnapshot executeGuestExceptionScenario(final boolean nativeCpu) throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map guest-exception differential test RAM");
            final ByteBuffer code = ByteBuffer.allocate(0x118).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // csrrw x0, mtvec, x5
            code.putInt(0x20, 0x02a00093); // addi x1, x0, 42
            code.putInt(0x24, 0x0040006f); // jal x0, +4: end the ADDI block
            code.putShort(0x28, (short) 0x9002); // c.ebreak
            code.putInt(0x100, encodeCsrrs(10, 0x342)); // csrrs x10, mcause, x0
            code.putInt(0x104, encodeCsrrs(11, 0x343)); // csrrs x11, mtval, x0
            code.putInt(0x108, encodeCsrrs(12, 0x341)); // csrrs x12, mepc, x0
            code.putInt(0x10c, 0x00100693); // addi x13, x0, 1
            code.putInt(0x110, 0x0040006f); // jal x0, +4: expose the completed-handler boundary.
            code.putInt(0x114, 0x0000006f); // jal x0, 0: stable sentinel after the handler.
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[5] = RAM_BASE + 0x100;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);

            // Configure mtvec through the interpreter before comparing the faulting run.
            board.getCpu().getDebugInterface().step();
            final long setupRetired = board.getCpu().getInstructionsRetired();
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 0x20);
            // Align both engines at the exact C.EBREAK address before comparing exception
            // delivery. The Native adapter now respects Sedna's scheduler cycle budget, so
            // request two cycles to retire the ADDI and JAL that lead to the faulting address.
            // The interpreter reference uses two debugger single-steps for the same boundary.
            if (nativeCpu) {
                board.step(2);
            } else {
                board.getCpu().getDebugInterface().step(); // addi x1, x0, 42
                board.getCpu().getDebugInterface().step(); // jal x0, +4
            }
            final long blockRetired = board.getCpu().getInstructionsRetired();
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(), "native engine initialized before guest exception");
                require(registers[1] == 42, "native ADDI commits before the guest exception");
                final long cachedBeforeGuestException = cpu.executionMetrics().cachedBlockCount();
                require(cachedBeforeGuestException > 0,
                        "translated code exists before the precise EBREAK exception");
                require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 0x28,
                        "native execution yields before the C.EBREAK instruction");
            } else {
                require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 0x28,
                        "interpreter reference reaches the same C.EBREAK instruction boundary");
            }
            // Deliver EBREAK through Sedna, then synchronize both engines at a visible
            // post-handler PC. The final JAL goes to a distinct sentinel instead of looping
            // at its own address, so an extra retired instruction cannot be hidden by an
            // unchanged PC in the differential snapshot.
            board.step(Math.max(1, readIntField("cycleDebt", board.getCpu()) + 1));
            final long handlerStart = RAM_BASE + 0x100;
            final long handlerEnd = RAM_BASE + 0x114;
            long handlerPc = board.getCpu().getDebugInterface().getProgramCounter();
            require(handlerPc >= handlerStart && handlerPc <= handlerEnd,
                    "EBREAK redirects to the expected trap-handler range: PC=0x"
                            + Long.toHexString(handlerPc));
            int handlerSteps = 0;
            while (handlerPc != handlerEnd && handlerSteps < 5) {
                board.getCpu().getDebugInterface().step();
                handlerSteps++;
                handlerPc = board.getCpu().getDebugInterface().getProgramCounter();
            }
            require(handlerPc == handlerEnd,
                    "trap handler reaches its visible completion boundary: PC=0x"
                            + Long.toHexString(handlerPc) + ", steps=" + handlerSteps);
            final long finalRetired = board.getCpu().getInstructionsRetired();

            NativeRv64Dbt.GuestException nativeFault = null;
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(), "native engine initialized before guest exception");
                nativeFault = readNativeEngine(cpu).guestException();
                require(nativeFault != null, "native DBT reports the EBREAK guest exception before fallback");
                require(nativeFault.pc() == RAM_BASE + 0x28,
                        "native guest exception retains the exact faulting PC");
                require(nativeFault.cause() == 3, "native guest exception reports breakpoint cause");
                require(nativeFault.instruction() == 0x9002,
                        "native guest exception retains the original 16-bit C.EBREAK instruction");
            }

            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 0x114,
                    "Sedna interpreter delivers the breakpoint and reaches the handler completion sentinel");
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.executionMetrics().cachedBlockCount() > 0,
                        "precise guest exception preserves unrelated Native translations");
            }
            require(registers[1] == 42,
                    "instruction before the guest exception commits exactly once");
            require(registers[10] == 3,
                    "interpreter trap handler observes breakpoint mcause");
            require(registers[12] == RAM_BASE + 0x28,
                    "interpreter trap handler observes the precise faulting PC in mepc"
                            + " (nativeCpu=" + nativeCpu
                            + ", expected=0x" + Long.toHexString(RAM_BASE + 0x28)
                            + ", actual=0x" + Long.toHexString(registers[12])
                            + ", handlerPC=0x" + Long.toHexString(
                                    board.getCpu().getDebugInterface().getProgramCounter())
                            + ", mcause=" + registers[10] + ")");
            require(registers[13] == 1,
                    "interpreter continues executing after guest exception delivery");
            if (nativeFault != null) {
                require(registers[11] == nativeFault.value(),
                        "Sedna mtval matches the native guest-exception value");
            }

            return new ExceptionSnapshot(
                    registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()),
                    setupRetired,
                    blockRetired,
                    finalRetired);
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyLegalUnsupportedInstructionFallsBack() throws Exception {
        final long reference = executeLegalUnsupportedInstruction(false);
        final long accelerated = executeLegalUnsupportedInstruction(true);
        require(reference == 0x40000000L,
                "Sedna interpreter executes the legal F/D instruction sequence: x10=0x"
                        + Long.toHexString(reference));
        require(accelerated == reference,
                "Native falls back for legal unsupported F/D instructions: reference=0x"
                        + Long.toHexString(reference) + " native=0x"
                        + Long.toHexString(accelerated));
    }

    private static long executeLegalUnsupportedInstruction(final boolean nativeCpu) throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map legal-unsupported instruction RAM");
            final ByteBuffer code = ByteBuffer.allocate(0x30).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x300, 5)); // Enable FS=Initial in mstatus.
            code.putInt(0x20, 0x0000a007); // flw f0, 0(x1)
            code.putInt(0x24, 0x000000d3); // fadd.s f1, f0, f0
            code.putInt(0x28, 0xe0008553); // fmv.x.w x10, f1
            code.putInt(0x2c, 0x0000006f); // jal x0, 0
            // The instructions above use absolute puts, which do not advance position().
            // flip() would therefore set limit to zero and store no program bytes.
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);
            final ByteBuffer floatValue = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            floatValue.putInt(0x3f800000); // IEEE-754 single-precision 1.0
            floatValue.flip();
            ram.store(0x200, floatValue);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[1] = RAM_BASE + 0x200;
            registers[5] = 0x2000; // mstatus.FS = Initial
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.getCpu().getDebugInterface().step(); // configure mstatus via Sedna
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 0x20);
            board.step(8);

            if (nativeCpu) {
                require(((NativeR5Cpu) board.getCpu()).isNativeEngineAvailable(),
                        "Native engine initialized before legal unsupported instruction fallback");
            }
            return registers[10];
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyIllegalInstructionAndFetchBoundaryFallback() throws Exception {
        for (final boolean fetchBoundary : new boolean[]{false, true}) {
            final ExceptionSnapshot reference = executeIllegalFallbackScenario(false, fetchBoundary);
            final ExceptionSnapshot accelerated = executeIllegalFallbackScenario(true, fetchBoundary);
            final String scenario = fetchBoundary ? "cross-RAM-boundary instruction fetch"
                    : "unsupported 32-bit instruction";
            require(Arrays.equals(reference.registers(), accelerated.registers()),
                    scenario + " integer/CSR state differs: reference="
                            + Arrays.toString(reference.registers()) + " native="
                            + Arrays.toString(accelerated.registers()));
            require(reference.pc() == accelerated.pc(),
                    scenario + " handler PC mismatch: reference=0x"
                            + Long.toHexString(reference.pc()) + " native=0x"
                            + Long.toHexString(accelerated.pc()));
            require(reference.retired() == accelerated.retired(),
                    scenario + " minstret mismatch: reference=" + reference.retired()
                            + " native=" + accelerated.retired());
            require(reference.mcycle() == accelerated.mcycle(),
                    scenario + " mcycle mismatch: reference=" + reference.mcycle()
                            + " native=" + accelerated.mcycle());
            // This fallback scenario deliberately uses debugger single-step calls after
            // trap delivery. Those calls bypass R5CPUBase.step()'s cycleDebt payment and
            // accumulation, while the Native side first enters through board.step(1).
            // cycleDebt is scheduler bookkeeping (not architectural state), so comparing
            // it across these different stepping APIs would report an expected 0-vs-1 delta.
            // mcycle, minstret, PC, CSRs and the complete integer register file remain
            // compared above; scheduler debt is covered by the generated-budget scenario.
            require(accelerated.registers()[10] == (fetchBoundary ? 1 : 2),
                    scenario + " trap handler observes the expected mcause");
            // Sedna's RV64 interpreter records the illegal instruction bits in mtval.
            // The 32-bit 0xffffffff encoding is sign-extended to the XLEN-wide CSR.
            // For a 32-bit instruction straddling the RAM end, the second-halfword
            // fetch faults at the first unmapped address (RAM_BASE + 4096), while
            // mepc retains the original instruction start (RAM_BASE + 4094).
            final long expectedInterpreterMtval = fetchBoundary ? RAM_BASE + 4096 : -1L;
            require(reference.registers()[11] == expectedInterpreterMtval,
                    scenario + " interpreter trap handler observes the expected mtval: 0x"
                            + Long.toHexString(reference.registers()[11]));
            require(accelerated.registers()[11] == expectedInterpreterMtval,
                    scenario + " native fallback trap handler observes the interpreter mtval: 0x"
                            + Long.toHexString(accelerated.registers()[11]));
            require(accelerated.registers()[12] == (fetchBoundary ? RAM_BASE + 4094 : RAM_BASE + 0x20),
                    scenario + " trap handler observes the exact mepc");
            require(accelerated.registers()[13] == 1,
                    scenario + " interpreter continues in the trap handler");
        }
    }

    private static ExceptionSnapshot executeIllegalFallbackScenario(final boolean nativeCpu,
                                                                     final boolean fetchBoundary)
            throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map illegal/fetch fallback RAM");
            final ByteBuffer code = ByteBuffer.allocate(0x114).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // csrrw x0, mtvec, x5
            if (!fetchBoundary) {
                code.putInt(0x20, 0xffffffff); // unsupported/illegal 32-bit encoding
            }
            code.putInt(0x100, encodeCsrrs(10, 0x342)); // read mcause
            code.putInt(0x104, encodeCsrrs(11, 0x343)); // read mtval
            code.putInt(0x108, encodeCsrrs(12, 0x341)); // read mepc
            code.putInt(0x10c, 0x00100693); // addi x13, x0, 1
            code.putInt(0x110, 0x0000006f); // jal x0, 0
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);
            if (fetchBoundary) {
                final ByteBuffer tail = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN);
                tail.putShort((short) 0x0003); // 32-bit instruction prefix; upper halfword is unmapped
                tail.flip();
                ram.store(4094, tail);
            }

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[5] = RAM_BASE + 0x100;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            board.getCpu().getDebugInterface().step(); // configure mtvec through the interpreter

            final long faultPc = fetchBoundary ? RAM_BASE + 4094 : RAM_BASE + 0x20;
            board.getCpu().getDebugInterface().setProgramCounter(faultPc);
            if (nativeCpu) {
                board.step(1); // Native decode must yield to Sedna for precise trap delivery.
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(),
                        "Native engine initialized before illegal/fetch fallback");
                final NativeRv64Dbt.GuestException fault = readNativeEngine(cpu).guestException();
                if (fetchBoundary) {
                    // A fetch outside contiguous DBT RAM is an interpreter handoff,
                    // not a guest exception synthesized by Native. Sedna must fetch
                    // the instruction again and own the architectural access-fault trap.
                    require(fault == null,
                            "unsupported instruction fetch is not reported as a Native guest exception");
                    require(cpu.lastNativeExitReason() != NativeRv64Dbt.ExitReason.GUEST_EXCEPTION,
                            "unsupported instruction fetch uses the interpreter handoff path");
                } else {
                    require(fault != null, "Native decoder reports the illegal instruction fault");
                    require(fault.pc() == faultPc,
                            "Native decoder retains exact illegal instruction PC");
                    require(fault.cause() == 2,
                            "Native decoder reports the illegal-instruction cause");
                    require(fault.value() == 0xffffffffL,
                            "Native decoder retains the illegal instruction bits as mtval candidate");
                }
            } else {
                board.getCpu().getDebugInterface().step();
            }

            for (int i = 0; i < 5 && registers[13] != 1; i++) {
                board.getCpu().getDebugInterface().step();
            }
            require(registers[13] == 1,
                    "interpreter trap handler completes after unsupported/fetch fault");
            require(registers[10] == (fetchBoundary ? 1 : 2),
                    "interpreter delivers the expected instruction fault cause");
            // Sedna's RV64 interpreter sign-extends the illegal 32-bit instruction
            // value when writing the XLEN-wide mtval CSR.
            final long expectedInterpreterMtval = fetchBoundary ? RAM_BASE + 4096 : -1L;
            require(registers[11] == expectedInterpreterMtval,
                    "interpreter delivers the expected instruction fault value: 0x"
                            + Long.toHexString(registers[11]));
            require(registers[12] == faultPc,
                    "interpreter delivers the exact instruction fault PC");

            return new ExceptionSnapshot(registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()), 1, 1,
                    board.getCpu().getInstructionsRetired());
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyInterruptArrivalDuringNativeExecutionMatchesInterpreter() throws Exception {
        inFlightInterruptPc = -1L;
        inFlightNativeInstructionsRetired = 0;
        final InterruptSnapshot accelerated = executeInFlightInterruptScenario(true);
        require(inFlightInterruptPc >= RAM_BASE + 0x20,
                "Native in-flight interrupt records its interrupted PC");
        final InterruptSnapshot reference = executeInFlightInterruptScenario(false);
        // The reference side is deliberately advanced with DebugInterface.step() to reproduce
        // the exact interrupted PC. Debug single-step bypasses R5CPUBase.step()'s scheduler
        // cycle-debt accounting, while the Native side necessarily reaches that PC through
        // a scheduler slice that may overshoot its budget. cycleDebt is therefore not
        // comparable in this concurrency test; the scheduler-budget differential tests
        // below compare it on equivalent step() paths.
        requireInterruptSnapshotsEqual(reference, accelerated, "in-flight Native MSIP", false);
        require(accelerated.registers()[10] == 1,
                "in-flight MSIP reaches the machine trap handler");
        require(accelerated.registers()[11] == (R5.interrupt(R5.XLEN_64) | R5.MSIP_SHIFT),
                "in-flight MSIP trap handler observes the machine interrupt cause");
        require(accelerated.registers()[12] == reference.registers()[12],
                "in-flight MSIP records the same interrupted PC as the interpreter");
    }

    private static InterruptSnapshot executeInFlightInterruptScenario(final boolean nativeCpu)
            throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map in-flight interrupt RAM");
            final ByteBuffer code = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // mtvec
            code.putInt(4, encodeCsrrw(0x304, 6)); // mie
            code.putInt(8, encodeCsrrw(0x300, 7)); // mstatus
            final int instructionCount = 180;
            for (int i = 0; i < instructionCount; i++) {
                // A long, single straight-line block gives the host thread an in-flight
                // native execution window. x2 is a non-zero divisor.
                code.putInt(0x20 + i * 4, encodeR(1, 2, 3, 4, 4, 0x33)); // div x4,x3,x2
            }
            final int terminalOffset = 0x20 + instructionCount * 4;
            code.putInt(terminalOffset, 0x0000006f); // jal x0, 0
            code.putInt(0x800, encodeCsrrs(11, 0x342)); // mcause
            code.putInt(0x804, encodeCsrrs(12, 0x341)); // mepc
            code.putInt(0x808, 0x00100513); // addi x10, x0, 1
            code.putInt(0x80c, 0x0040006f); // jal x0, +4: visible handler completion boundary.
            code.putInt(0x810, 0x0000006f); // jal x0, 0: stable sentinel after the handler.
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[2] = 7;
            registers[3] = 1000003;
            registers[5] = RAM_BASE + 0x800;
            registers[6] = R5.MSIP_MASK;
            registers[7] = R5.STATUS_MIE_MASK;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);
            // Program the interrupt CSRs through guest instructions before the measured block.
            board.getCpu().getDebugInterface().step();
            board.getCpu().getDebugInterface().step();
            board.getCpu().getDebugInterface().step();
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 0x20);

            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                final AtomicReference<Throwable> interruptFailure = new AtomicReference<>();
                final Thread interrupter = new Thread(() -> {
                    final long deadline = System.nanoTime() + 5_000_000_000L;
                    try {
                        while (!cpu.isNativeExecutionActive() && System.nanoTime() < deadline) {
                            Thread.onSpinWait();
                        }
                        require(cpu.isNativeExecutionActive(),
                                "host thread observes the Native JNI execution window");
                        // Let the native call enter its translated block before asserting MSIP.
                        Thread.sleep(1);
                        cpu.raiseInterrupts(R5.MSIP_MASK);
                    } catch (final Throwable error) {
                        interruptFailure.set(error);
                    }
                }, "MineRISCraft-MSIP-arrival");
                interrupter.start();
                final long nativeStartRetired = board.getCpu().getInstructionsRetired();
                board.step(1);
                interrupter.join(5000);
                require(!interrupter.isAlive(), "in-flight MSIP thread completes");
                if (interruptFailure.get() != null) {
                    throw new AssertionError("in-flight MSIP injection failed", interruptFailure.get());
                }
                require(cpu.isNativeEngineAvailable(), "Native engine initialized for in-flight MSIP");
                final NativeRv64Dbt engine = readNativeEngine(cpu);
                require(engine.exitReason() == NativeRv64Dbt.ExitReason.STOP_REQUESTED,
                        "Native DBT observes the asynchronous MSIP stop request");
                // The C++ host-thread regression separately proves a stop during guest
                // execution preserves partial architectural progress. At this Java boundary,
                // also accept a request that wins the final JNI-entry race and is consumed
                // before the first guest instruction; both cases must return precisely.
                // The DBT state reports the most recent JNI invocation only. Sedna may
                // invoke the hook again at the same scheduler boundary to consume a late stop
                // request, replacing that per-call count with zero. Its architectural minstret
                // delta across this board.step is cumulative for the whole scheduler entry.
                inFlightNativeInstructionsRetired =
                        board.getCpu().getInstructionsRetired() - nativeStartRetired;
                require(inFlightNativeInstructionsRetired < instructionCount + 2,
                        "Native stop request prevents unbounded straight-line execution");
                // Capture the interrupted guest PC before the next scheduler entry.
                // That next entry pays cycleDebt and delivers the pending MSIP, replacing
                // PC with mtvec; recording PC after it would capture the trap handler instead.
                final int debt = readIntField("cycleDebt", board.getCpu());
                board.step(Math.max(1, debt + 1));
            } else {
                // Match the exact Native interrupted instruction boundary with interpreter
                // single-steps, then inject MSIP at that same architectural PC.
                final long targetPc = inFlightInterruptPc;
                // The scheduler block may finish the final DIV and observe MSIP
                // at the following terminal JAL boundary. That PC is valid too: the
                // interrupt is taken before the terminal instruction executes.
                require(targetPc >= RAM_BASE + 0x20
                                && targetPc <= RAM_BASE + terminalOffset,
                        "interpreter receives a valid Native interrupted-PC target: mepc=0x"
                                + Long.toHexString(targetPc)
                                + ", terminal PC=0x" + Long.toHexString(RAM_BASE + terminalOffset)
                                + ", handler PC=0x"
                                + Long.toHexString(board.getCpu().getDebugInterface().getProgramCounter()));
                final long interpreterStartRetired = board.getCpu().getInstructionsRetired();
                final long interpreterTargetRetired =
                        interpreterStartRetired + inFlightNativeInstructionsRetired;
                while (board.getCpu().getInstructionsRetired() < interpreterTargetRetired) {
                    board.getCpu().getDebugInterface().step();
                }
                require(board.getCpu().getInstructionsRetired() == interpreterTargetRetired,
                        "interpreter retires the same number of in-flight instructions as Native");
                final long interpreterPc = board.getCpu().getDebugInterface().getProgramCounter();
                require(interpreterPc == targetPc,
                        "interpreter reaches the exact Native interrupted instruction boundary"
                                + ": targetPC=0x" + Long.toHexString(targetPc)
                                + ", interpreterPC=0x" + Long.toHexString(interpreterPc)
                                + ", nativeRetired=" + inFlightNativeInstructionsRetired
                                + ", interpreterStartRetired=" + interpreterStartRetired
                                + ", interpreterTargetRetired=" + interpreterTargetRetired
                                + ", interpreterActualRetired="
                                + board.getCpu().getInstructionsRetired()
                                + ", interpreterMcycle=" + readLongField("mcycle", board.getCpu())
                                + ", interpreterCycleDebt=" + readIntField("cycleDebt", board.getCpu()));
                board.getCpu().raiseInterrupts(R5.MSIP_MASK);
                board.step(1);
            }

            final long handlerStart = RAM_BASE + 0x800;
            final long handlerEnd = handlerStart + 16;
            long handlerPc = board.getCpu().getDebugInterface().getProgramCounter();
            require(handlerPc >= handlerStart && handlerPc <= handlerEnd,
                    "in-flight MSIP redirects execution to the machine trap handler: PC=0x"
                            + Long.toHexString(handlerPc));
            int handlerSteps = 0;
            // The original self-loop left PC unchanged whether or not the loop JAL
            // retired, allowing a one-instruction accounting difference to pass as
            // an apparently identical architectural snapshot. Step to the distinct
            // sentinel so both paths retire the same visible handler sequence.
            while (handlerPc != handlerEnd && handlerSteps < 4) {
                board.getCpu().getDebugInterface().step();
                handlerSteps++;
                handlerPc = board.getCpu().getDebugInterface().getProgramCounter();
            }
            require(handlerPc == handlerEnd,
                    "in-flight MSIP handler reaches its visible completion boundary: PC=0x"
                            + Long.toHexString(handlerPc) + ", steps=" + handlerSteps);
            require(registers[10] == 1, "in-flight MSIP trap handler completes");
            if (nativeCpu) {
                // The trap handler reads mepc into x12. Capture it after trap delivery:
                // depending on the JNI-entry race, Sedna may arbitrate the request in
                // the same scheduler call or at the following scheduler boundary.
                inFlightInterruptPc = registers[12];
            }
            final InterruptSnapshot snapshot = new InterruptSnapshot(
                    registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()),
                    board.getCpu().getRaisedInterrupts());
            board.getCpu().lowerInterrupts(R5.MSIP_MASK);
            return snapshot;
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    private static void verifyPendingInterruptDeliveryMatchesInterpreter() throws Exception {
        final InterruptSnapshot referenceDelivered = executeInterruptScenario(false, true);
        final InterruptSnapshot nativeDelivered = executeInterruptScenario(true, true);
        requireInterruptSnapshotsEqual(referenceDelivered, nativeDelivered, "deliverable MSIP");
        require(nativeDelivered.registers()[10] == 1,
                "deliverable MSIP reaches the machine trap handler");
        require(nativeDelivered.registers()[11] == (R5.interrupt(R5.XLEN_64) | R5.MSIP_SHIFT),
                "machine trap handler observes the MSIP mcause");
        require(nativeDelivered.registers()[12] == RAM_BASE + 12,
                "machine trap handler observes the interrupted PC in mepc");

        final InterruptSnapshot referenceBlocked = executeInterruptScenario(false, false);
        final InterruptSnapshot nativeBlocked = executeInterruptScenario(true, false);
        requireInterruptSnapshotsEqual(referenceBlocked, nativeBlocked, "non-deliverable MSIP");
        require(nativeBlocked.pc() == RAM_BASE + 12,
                "non-deliverable pending MSIP does not redirect the PC");
        require(nativeBlocked.registers()[10] == 0,
                "non-deliverable pending MSIP does not enter the trap handler");
        require(nativeBlocked.pending() == R5.MSIP_MASK,
                "non-deliverable pending MSIP remains pending until lowered");
    }

    private static InterruptSnapshot executeInterruptScenario(final boolean nativeCpu,
                                                               final boolean deliverable) throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map interrupt differential test RAM");

            final ByteBuffer code = ByteBuffer.allocate(0x110).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // csrrw x0, mtvec, x5
            code.putInt(4, encodeCsrrw(0x304, 6)); // csrrw x0, mie, x6
            code.putInt(8, encodeCsrrw(0x300, 7)); // csrrw x0, mstatus, x7
            code.putInt(12, 0x0000006f); // jal x0, 0
            code.putInt(0x100, encodeCsrrs(11, 0x342)); // csrrs x11, mcause, x0
            code.putInt(0x104, encodeCsrrs(12, 0x341)); // csrrs x12, mepc, x0
            code.putInt(0x108, 0x00100513); // addi x10, x0, 1
            code.putInt(0x10c, 0x0000006f); // jal x0, 0
            code.position(0);
            code.limit(code.capacity());
            ram.store(0, code);

            board.getCpu().setXLEN(R5.XLEN_64);
            final long[] registers = board.getCpu().getDebugInterface().getGeneralRegisters();
            registers[5] = RAM_BASE + 0x100;
            registers[6] = R5.MSIP_MASK; // Pending is enabled in mie in both cases.
            registers[7] = deliverable ? R5.STATUS_MIE_MASK : 0;
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            board.setRunning(true);

            // Program the CSRs through guest instructions, not reflection or private-field writes.
            // Use debugger single-step only for setup: it does not create scheduler cycleDebt.
            board.getCpu().getDebugInterface().step();
            board.getCpu().getDebugInterface().step();
            board.getCpu().getDebugInterface().step();

            final long loopPc = RAM_BASE + 12;
            board.getCpu().getDebugInterface().setProgramCounter(loopPc);
            board.getCpu().raiseInterrupts(R5.MSIP_MASK);
            // This is the first scheduler step. In particular, there is no prior scheduler
            // slice whose cycleDebt could consume this one-cycle budget before arbitration.
            board.step(1);
            if (nativeCpu) {
                require(((NativeR5Cpu) board.getCpu()).isNativeEngineAvailable(),
                        "native engine initialized at the interrupt boundary");
            }

            if (deliverable) {
                final long handlerStart = RAM_BASE + 0x100;
                final long handlerEnd = handlerStart + 16;
                final long handlerPc = board.getCpu().getDebugInterface().getProgramCounter();
                require(handlerPc >= handlerStart && handlerPc < handlerEnd,
                        "deliverable MSIP redirects execution to the machine trap handler: PC=0x"
                                + Long.toHexString(handlerPc));
                for (int i = 0; i < 4 && registers[10] != 1; i++) {
                    board.getCpu().getDebugInterface().step();
                }
                require(registers[10] == 1, "machine trap handler completed");
            } else {
                require(board.getCpu().getDebugInterface().getProgramCounter() == loopPc,
                        "disabled MSIP leaves execution at the interrupted loop");
                require(registers[10] == 0, "disabled MSIP did not execute the trap handler");
            }

            final InterruptSnapshot snapshot = new InterruptSnapshot(
                    registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()),
                    board.getCpu().getRaisedInterrupts());
            board.getCpu().lowerInterrupts(R5.MSIP_MASK);
            return snapshot;
        } finally {
            if (board.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            ram.close();
        }
    }

    /**
     * Exercises a deterministic generated RV64I/M/A/C stream through Sedna's scheduler.
     * Each generated operation is followed by a taken branch, which creates a precise
     * interpreter trace boundary. Four fixed seeds exercise distinct register streams;
     * each seed runs enough varied scheduler budgets to reach the RV64I/M/A/C edge cases
     * at the end of the generated program and then continue through its terminal loop.
     */
    private static void verifyGeneratedSchedulerBudgetsMatchInterpreter() throws Exception {
        // Multiple fixed seeds make failures reproducible while exercising distinct
        // generated register dependencies and instruction streams in one test run.
        for (final int seed : new int[]{0x5eed1234, 0x13579bdf, 0x2468ace1, 0x7f4a7c15}) {
            verifyGeneratedSchedulerSeedMatchesInterpreter(seed);
        }
    }

    private static void verifyGeneratedSchedulerSeedMatchesInterpreter(final int seed) throws Exception {
        final PhysicalMemory referenceRam = Memory.create(4096);
        final PhysicalMemory nativeRam = Memory.create(4096);
        final R5Board referenceBoard = new R5Board();
        final R5Board nativeBoard = new R5Board(NativeR5Cpu::new);
        try {
            final ByteBuffer program = buildGeneratedDifferentialProgram(seed);
            require(referenceBoard.addDevice(RAM_BASE, referenceRam), "map generated reference RAM");
            require(nativeBoard.addDevice(RAM_BASE, nativeRam), "map generated native RAM");
            referenceRam.store(0, program.duplicate());
            nativeRam.store(0, program.duplicate());

            referenceBoard.getCpu().setXLEN(R5.XLEN_64);
            nativeBoard.getCpu().setXLEN(R5.XLEN_64);
            final long[] referenceRegisters =
                    referenceBoard.getCpu().getDebugInterface().getGeneralRegisters();
            final long[] nativeRegisters =
                    nativeBoard.getCpu().getDebugInterface().getGeneralRegisters();
            for (int i = 1; i < 32; i++) {
                final long initial = 0x1000L + (long) i * 0x101L;
                referenceRegisters[i] = initial;
                nativeRegisters[i] = initial;
            }
            referenceRegisters[2] = 3;
            nativeRegisters[2] = 3;
            referenceRegisters[20] = RAM_BASE + 0x800;
            nativeRegisters[20] = RAM_BASE + 0x800;
            referenceBoard.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            nativeBoard.getCpu().getDebugInterface().setProgramCounter(RAM_BASE);
            referenceBoard.setRunning(true);
            nativeBoard.setRunning(true);

            // Exercise varied scheduler budgets on Native, but align the interpreter reference
            // by architectural instruction count. Sedna's normal interpreter step() can run an
            // entire trace (many instructions) before returning, whereas Native deliberately
            // yields at each guest basic-block boundary. Comparing board.step(budget) on both
            // sides therefore compares different execution positions, not different engines.
            final int[] budgets = buildGeneratedBudgets(seed);
            long requestedCycles = 0;
            for (int i = 0; i < budgets.length; i++) {
                final int budget = budgets[i];
                requestedCycles += budget;
                nativeBoard.step(budget);
                final long nativeRetired = nativeBoard.getCpu().getInstructionsRetired();
                final long referenceRetired = referenceBoard.getCpu().getInstructionsRetired();
                require(nativeRetired >= referenceRetired,
                        "generated Native scheduler does not retire behind the interpreter reference"
                                + " (group=" + i + ", reference=" + referenceRetired
                                + ", native=" + nativeRetired + ")");
                while (referenceBoard.getCpu().getInstructionsRetired() < nativeRetired) {
                    referenceBoard.getCpu().getDebugInterface().step();
                }
                require(((NativeR5Cpu) nativeBoard.getCpu()).isNativeEngineAvailable(),
                        "generated differential initialized the native engine");
                assertGeneratedSchedulerStatesEqual(referenceBoard, nativeBoard,
                        referenceRam, nativeRam, "generated scheduler group " + i
                                + " (budget=" + budget + ")");
                final long nativeMcycle = readLongField("mcycle", nativeBoard.getCpu());
                final int nativeDebt = readIntField("cycleDebt", nativeBoard.getCpu());
                require(nativeMcycle - nativeDebt == requestedCycles,
                        "generated Native scheduler accounts for requested cycle budget"
                                + " (seed=0x" + Integer.toHexString(seed)
                                + ", group=" + i + ", requested=" + requestedCycles
                                + ", mcycle=" + nativeMcycle + ", cycleDebt=" + nativeDebt + ")");
            }

            final long[] finalRegisters = nativeBoard.getCpu().getDebugInterface()
                    .getGeneralRegisters();
            require(finalRegisters[26] == -1L && finalRegisters[27] == -1L
                            && finalRegisters[28] == -1L && finalRegisters[29] == -1L,
                    "generated RV64M division-by-zero results are executed for seed 0x"
                            + Integer.toHexString(seed));
            require(finalRegisters[5] == Long.MIN_VALUE && finalRegisters[6] == 0,
                    "generated RV64M signed-overflow results are executed for seed 0x"
                            + Integer.toHexString(seed));
            require(finalRegisters[10] == 0x123 && finalRegisters[11] == 128
                            && finalRegisters[12] == -128 && finalRegisters[13] == 0xff80
                            && finalRegisters[14] == -128 && finalRegisters[15] == 0xffffff80L,
                    "generated RV64I load sign/zero extension boundaries execute for seed 0x"
                            + Integer.toHexString(seed));
            require(finalRegisters[16] == 0 && finalRegisters[17] == 1
                            && finalRegisters[19] == 4,
                    "generated RV64I shift boundaries and taken/not-taken branches execute for seed 0x"
                            + Integer.toHexString(seed));
            require(finalRegisters[18] == 4 && finalRegisters[24] == 1,
                    "generated RV64C and failed LR/SC paths execute for seed 0x"
                            + Integer.toHexString(seed));
            require(nativeRam.load(0x880, 2) == 0x123,
                    "generated compressed store writes the expected data for seed 0x"
                            + Integer.toHexString(seed));
        } finally {
            if (nativeBoard.getCpu() instanceof NativeR5Cpu cpu) {
                cpu.close();
            }
            referenceRam.close();
            nativeRam.close();
        }
    }

    private static ByteBuffer buildGeneratedDifferentialProgram(final int seed) {
        final ByteBuffer code = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);

        // RV64A: successful LR.D / SC.D pair with no intervening store to the reservation.
        emitGeneratedPair(code, encodeAtomic(0x02, 0, 20, 3, 22));
        emitGeneratedPair(code, encodeI(1, 22, 0, 23, 0x13));
        emitGeneratedPair(code, encodeAtomic(0x03, 23, 20, 3, 24));

        int state = seed;
        for (int i = 0; i < 24; i++) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            final int rd = generatedRegister(state & 0x0f);
            final int rs1 = generatedRegister((state >>> 4) & 0x0f);
            final int rs2 = generatedRegister((state >>> 8) & 0x0f);
            final int offset = ((state >>> 12) & 0x0f) * 8;
            final int instruction;
            switch (i & 7) {
                case 0 -> {
                    instruction = encodeR(0, rs2, rs1, 0, rd, 0x33); // ADD
                    emitGeneratedPair(code, instruction);
                }
                case 1 -> {
                    instruction = encodeR(0, rs2, rs1, 4, rd, 0x33); // XOR
                    emitGeneratedPair(code, instruction);
                }
                case 2 -> {
                    instruction = encodeR(1, rs2, rs1, 0, rd, 0x33); // MUL
                    emitGeneratedPair(code, instruction);
                }
                case 3 -> {
                    instruction = encodeR(1, 2, rs1, 4, rd, 0x33); // DIV by initialized x2
                    emitGeneratedPair(code, instruction);
                }
                case 4 -> {
                    final int immediate = ((state >>> 16) & 0x1f) - 16;
                    instruction = encodeI(immediate, rs1, 0, rd, 0x13); // ADDI
                    emitGeneratedPair(code, instruction);
                }
                case 5 -> {
                    instruction = encodeS(offset, rs2, 20, 3); // SD
                    emitGeneratedPair(code, instruction);
                }
                case 6 -> {
                    instruction = encodeI(offset, 20, 3, rd, 0x03); // LD
                    emitGeneratedPair(code, instruction);
                }
                default -> {
                    // C.NOP is a real 16-bit instruction and must preserve the following
                    // 32-bit branch's halfword-aligned PC and retirement accounting.
                    code.putShort((short) 0x0001);
                    code.putInt(encodeB(8, 0, 0, 0)); // BEQ x0,x0,+8
                    code.putInt(0x00000013); // skipped NOP forces a real trace boundary
                }
            }
        }

        // RV64I shift-immediate boundaries and both conditional-branch outcomes.
        emitGeneratedPair(code, encodeI(1, 0, 0, 16, 0x13)); // x16 = 1
        emitGeneratedPair(code, encodeI(0, 16, 1, 16, 0x13)); // SLLI by zero
        emitGeneratedPair(code, encodeI(63, 16, 1, 16, 0x13)); // SLLI by 63 -> INT64_MIN
        emitGeneratedPair(code, encodeI(63, 16, 5, 16, 0x13)); // SRLI by 63 -> 1
        emitGeneratedPair(code, encodeI(0x43f, 16, 5, 16, 0x13)); // SRAI by 63 -> 0

        emitGeneratedPair(code, encodeI(0, 0, 0, 19, 0x13)); // x19 = 0
        emitGeneratedPair(code, encodeI(0, 0, 0, 17, 0x13)); // x17 = 0
        code.putInt(encodeB(8, 0, 17, 0)); // BEQ x17,x0,+8: taken
        code.putInt(encodeI(1, 0, 0, 19, 0x13)); // skipped on taken branch
        code.putInt(encodeI(2, 0, 0, 19, 0x13)); // taken target
        emitGeneratedPair(code, encodeI(1, 0, 0, 17, 0x13)); // x17 = 1
        code.putInt(encodeB(8, 0, 17, 0)); // BEQ x17,x0,+8: not taken
        code.putInt(encodeI(3, 0, 0, 19, 0x13)); // fallthrough
        code.putInt(encodeI(4, 0, 0, 19, 0x13)); // next sequential instruction

        // RV64M corner cases: division by zero and signed overflow. These are
        // architecturally defined results and are particularly useful for catching
        // host-language division/shift assumptions in a translated block.
        emitGeneratedPair(code, encodeI(-1, 0, 0, 25, 0x13)); // ADDI x25,x0,-1
        emitGeneratedPair(code, encodeR(1, 0, 25, 4, 26, 0x33)); // DIV x26,x25,x0 -> -1
        emitGeneratedPair(code, encodeR(1, 0, 25, 5, 27, 0x33)); // DIVU -> UINT64_MAX
        emitGeneratedPair(code, encodeR(1, 0, 25, 6, 28, 0x33)); // REM -> -1
        emitGeneratedPair(code, encodeR(1, 0, 25, 7, 29, 0x33)); // REMU -> UINT64_MAX
        emitGeneratedPair(code, encodeI(1, 0, 0, 30, 0x13));
        emitGeneratedPair(code, encodeI(63, 30, 1, 30, 0x13)); // SLLI -> INT64_MIN
        emitGeneratedPair(code, encodeI(-1, 0, 0, 31, 0x13));
        emitGeneratedPair(code, encodeR(1, 31, 30, 4, 5, 0x33)); // INT64_MIN / -1
        emitGeneratedPair(code, encodeR(1, 31, 30, 6, 6, 0x33)); // INT64_MIN % -1

        // RV64I memory sign-extension and byte/halfword/word boundary cases.
        emitGeneratedPair(code, encodeI(-128, 0, 0, 9, 0x13));
        emitGeneratedPair(code, encodeS(255, 9, 20, 0)); // SB
        emitGeneratedPair(code, encodeI(255, 20, 0, 10, 0x03)); // LB
        emitGeneratedPair(code, encodeI(255, 20, 4, 11, 0x03)); // LBU
        emitGeneratedPair(code, encodeS(254, 9, 20, 1)); // SH
        emitGeneratedPair(code, encodeI(254, 20, 1, 12, 0x03)); // LH
        emitGeneratedPair(code, encodeI(254, 20, 5, 13, 0x03)); // LHU
        emitGeneratedPair(code, encodeS(252, 9, 20, 2)); // SW
        emitGeneratedPair(code, encodeI(252, 20, 2, 14, 0x03)); // LW
        emitGeneratedPair(code, encodeI(252, 20, 6, 15, 0x03)); // LWU

        // RV64A failed SC path: an ordinary store invalidates the reservation
        // between LR.D and SC.D. The earlier generated pair covers successful SC.D.
        emitGeneratedPair(code, encodeI(8, 20, 0, 21, 0x13)); // x21 = x20 + 8
        emitGeneratedPair(code, encodeAtomic(0x02, 0, 20, 3, 22)); // LR.D at x20
        emitGeneratedPair(code, encodeAtomic(0x03, 23, 21, 3, 24)); // SC.D at a different address must fail

        // RV64C arithmetic and compact-register memory operations. Each compressed
        // instruction is followed by a 32-bit taken branch at a halfword boundary.
        emitGeneratedPair(code, encodeI(1, 0, 0, 18, 0x13)); // initialize x18
        emitGeneratedCompressedPair(code, 0x0905); // C.ADDI x18,1
        emitGeneratedCompressedPair(code, 0x0906); // C.SLLI x18,1
        emitGeneratedPair(code, encodeI(128, 20, 0, 8, 0x13)); // x8 = data + 128
        emitGeneratedPair(code, encodeI(0x123, 0, 0, 9, 0x13)); // x9 = test word
        emitGeneratedCompressedPair(code, 0xc004); // C.SW x9,0(x8)
        emitGeneratedCompressedPair(code, 0x4008); // C.LW x10,0(x8)

        code.putInt(0x0000006f); // JAL x0,0: valid terminal loop if the schedule is extended.
        code.flip();
        return code;
    }

    private static int[] buildGeneratedBudgets(final int seed) {
        final int[] budgets = new int[64];
        int state = seed ^ 0x9e3779b9;
        for (int i = 0; i < budgets.length; i++) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            budgets[i] = 3 + ((state >>> 1) & 7);
        }
        return budgets;
    }

    private static int generatedRegister(final int value) {
        final int register = 1 + (value % 15);
        return register == 2 ? 3 : register; // x2 remains the non-zero DIV divisor.
    }

    private static void emitGeneratedPair(final ByteBuffer code, final int instruction) {
        code.putInt(instruction);
        code.putInt(encodeB(8, 0, 0, 0)); // BEQ x0,x0,+8: skip one instruction and end the trace.
        code.putInt(0x00000013); // skipped NOP; next generated operation is the branch target.
    }

    private static void emitGeneratedCompressedPair(final ByteBuffer code, final int instruction) {
        code.putShort((short) instruction);
        code.putInt(encodeB(8, 0, 0, 0)); // branch starts at the next halfword-aligned PC.
        code.putInt(0x00000013); // skipped NOP; next operation remains halfword-aligned.
    }

    private static int encodeR(final int funct7, final int rs2, final int rs1,
                               final int funct3, final int rd, final int opcode) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeI(final int immediate, final int rs1, final int funct3,
                               final int rd, final int opcode) {
        return ((immediate & 0xfff) << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeS(final int immediate, final int rs2, final int rs1,
                               final int funct3) {
        return (((immediate >>> 5) & 0x7f) << 25) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | ((immediate & 0x1f) << 7) | 0x23;
    }

    private static int encodeB(final int immediate, final int rs2, final int rs1,
                               final int funct3) {
        return (((immediate >>> 12) & 1) << 31)
                | (((immediate >>> 5) & 0x3f) << 25)
                | (rs2 << 20) | (rs1 << 15) | (funct3 << 12)
                | (((immediate >>> 1) & 0x0f) << 8)
                | (((immediate >>> 11) & 1) << 7) | 0x63;
    }

    private static int encodeAtomic(final int funct5, final int rs2, final int rs1,
                                    final int funct3, final int rd) {
        return (funct5 << 27) | (rs2 << 20) | (rs1 << 15)
                | (funct3 << 12) | (rd << 7) | 0x2f;
    }

    private static void logGeneratedSchedulerSlice(final String scenario,
                                                    final R5Board referenceBoard,
                                                    final R5Board nativeBoard) {
        System.err.printf("%s: reference[pc=0x%x,mcycle=%d,minstret=%d,cycleDebt=%d] "
                        + "native[pc=0x%x,mcycle=%d,minstret=%d,cycleDebt=%d]%n",
                scenario,
                referenceBoard.getCpu().getDebugInterface().getProgramCounter(),
                readLongField("mcycle", referenceBoard.getCpu()),
                referenceBoard.getCpu().getInstructionsRetired(),
                readIntField("cycleDebt", referenceBoard.getCpu()),
                nativeBoard.getCpu().getDebugInterface().getProgramCounter(),
                readLongField("mcycle", nativeBoard.getCpu()),
                nativeBoard.getCpu().getInstructionsRetired(),
                readIntField("cycleDebt", nativeBoard.getCpu()));
    }

    private static void assertGeneratedSchedulerStatesEqual(final R5Board referenceBoard,
                                                              final R5Board nativeBoard,
                                                              final PhysicalMemory referenceRam,
                                                              final PhysicalMemory nativeRam,
                                                              final String scenario) throws Exception {
        final long referencePc = referenceBoard.getCpu().getDebugInterface().getProgramCounter();
        final long nativePc = nativeBoard.getCpu().getDebugInterface().getProgramCounter();
        require(referencePc == nativePc,
                scenario + " PC mismatch: reference=0x" + Long.toHexString(referencePc)
                        + " native=0x" + Long.toHexString(nativePc));
        require(referenceBoard.getCpu().getInstructionsRetired()
                        == nativeBoard.getCpu().getInstructionsRetired(),
                scenario + " minstret mismatch: reference="
                        + referenceBoard.getCpu().getInstructionsRetired()
                        + " native=" + nativeBoard.getCpu().getInstructionsRetired());
        require(readLongField("mcycle", referenceBoard.getCpu())
                        == readLongField("mcycle", nativeBoard.getCpu()),
                scenario + " mcycle mismatch: reference="
                        + readLongField("mcycle", referenceBoard.getCpu())
                        + " native=" + readLongField("mcycle", nativeBoard.getCpu()));
        // cycleDebt is scheduler bookkeeping, not architectural state. The two engines
        // intentionally yield at different boundaries, so it is validated against the
        // Native requested-cycle accounting by the caller rather than compared directly.
        final long[] reference = referenceBoard.getCpu().getDebugInterface()
                .getGeneralRegisters().clone();
        final long[] accelerated = nativeBoard.getCpu().getDebugInterface()
                .getGeneralRegisters().clone();
        require(Arrays.equals(reference, accelerated),
                scenario + " integer registers differ: reference=" + Arrays.toString(reference)
                        + " native=" + Arrays.toString(accelerated));
        for (int offset = 0x800; offset < 0x900; offset += 8) {
            require(referenceRam.load(offset, 3) == nativeRam.load(offset, 3),
                    scenario + " RAM mismatch at offset 0x" + Integer.toHexString(offset));
        }
    }

    private static int encodeCsrrw(final int csr, final int rs1) {
        return (csr << 20) | (rs1 << 15) | (1 << 12) | 0x73;
    }

    private static int encodeCsrrs(final int rd, final int csr) {
        return (csr << 20) | (2 << 12) | (rd << 7) | 0x73;
    }

    private static void requireInterruptSnapshotsEqual(final InterruptSnapshot reference,
                                                       final InterruptSnapshot accelerated,
                                                       final String scenario) {
        requireInterruptSnapshotsEqual(reference, accelerated, scenario, true);
    }

    private static void requireInterruptSnapshotsEqual(final InterruptSnapshot reference,
                                                       final InterruptSnapshot accelerated,
                                                       final String scenario,
                                                       final boolean compareCycleDebt) {
        require(Arrays.equals(reference.registers(), accelerated.registers()),
                scenario + " integer registers differ: reference=" + Arrays.toString(reference.registers())
                        + " native=" + Arrays.toString(accelerated.registers()));
        require(reference.pc() == accelerated.pc(),
                scenario + " PC mismatch: reference=0x" + Long.toHexString(reference.pc())
                        + " native=0x" + Long.toHexString(accelerated.pc()));
        if (compareCycleDebt) {
            require(reference.retired() == accelerated.retired(),
                    scenario + " minstret mismatch: reference=" + reference.retired()
                            + " native=" + accelerated.retired()
                            + "; reference[pc=0x" + Long.toHexString(reference.pc())
                            + ",mcycle=" + reference.mcycle()
                            + ",cycleDebt=" + reference.cycleDebt()
                            + "]; native[pc=0x" + Long.toHexString(accelerated.pc())
                            + ",mcycle=" + accelerated.mcycle()
                            + ",cycleDebt=" + accelerated.cycleDebt() + "]");
            require(reference.mcycle() == accelerated.mcycle(),
                    scenario + " mcycle mismatch: reference=" + reference.mcycle()
                            + " native=" + accelerated.mcycle());
            require(reference.cycleDebt() == accelerated.cycleDebt(),
                    scenario + " cycleDebt mismatch: reference=" + reference.cycleDebt()
                            + " native=" + accelerated.cycleDebt());
        }
        require(reference.pending() == accelerated.pending(),
                scenario + " mip mismatch: reference=0x" + Integer.toHexString(reference.pending())
                        + " native=0x" + Integer.toHexString(accelerated.pending()));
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

            // Simulate a host-side code patch between scheduler slices. Range invalidation
            // must remove the translated block covering +8 while retaining unrelated blocks.
            final ByteBuffer replacement = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            replacement.putInt(0x00700213); // addi x4, x0, 7
            replacement.flip();
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                final NativeRv64Dbt engine = readNativeEngine(cpu);
                final long cachedBeforeWrite = engine.cachedBlockCount();
                require(cachedBeforeWrite > 0,
                        "Native translation exists before serialized external RAM write");
                final int replacementSize = replacement.remaining();
                cpu.withExternalRamWrite(RAM_BASE + 8, replacementSize, () -> {
                    try {
                        ram.store(8, replacement);
                    } catch (final Exception error) {
                        throw new IllegalStateException("external guest RAM write failed", error);
                    }
                });
                final long cachedAfterWrite = engine.cachedBlockCount();
                require(cachedAfterWrite < cachedBeforeWrite,
                        "serialized external RAM write removes overlapping translations while "
                                + "preserving unrelated cached blocks (before=" + cachedBeforeWrite
                                + ", after=" + cachedAfterWrite + ")");
            } else {
                ram.store(8, replacement);
            }
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 8);
            if (nativeCpu) {
                // Pay the scheduler debt carried by the previous native batch, then
                // allow the patched instruction to execute in the next cycle window.
                board.step(Math.max(1, beforePatch.cycleDebt() + 1));
            } else {
                // Sedna's debugger single-step executes exactly one interpreter instruction,
                // independent of cycleDebt and trace batching.
                board.getCpu().getDebugInterface().step();
            }

            final Snapshot afterPatch = snapshot(board, ram);
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                final NativeRv64Dbt engine = readNativeEngine(cpu);
                require(engine.cachedBlockCount() > 0,
                        "patched Native instruction is translated before explicit cache invalidation");
                cpu.invalidateCaches();
                require(engine.cachedBlockCount() == 0,
                        "Sedna invalidateCaches clears Native translations");
            }
            require(afterPatch.registers()[4] == 7,
                    "code-patch phase executes the replacement instruction: x4="
                            + afterPatch.registers()[4]);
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

    private static void writeIntField(final String name, final Object target, final int value) {
        try {
            final Field field = R5CPUBase.class.getDeclaredField(name);
            field.setAccessible(true);
            field.setInt(target, value);
        } catch (final ReflectiveOperationException error) {
            throw new AssertionError("Unable to update Sedna " + name, error);
        }
    }

    private static void writeLongField(final String name, final Object target, final long value) {
        try {
            final Field field = R5CPUBase.class.getDeclaredField(name);
            field.setAccessible(true);
            field.setLong(target, value);
        } catch (final ReflectiveOperationException error) {
            throw new AssertionError("Unable to update Sedna " + name, error);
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

    private record PrivilegeSnapshot(long[] registers, long pc, long retired, long mcycle,
                                     int cycleDebt, int privilege, long satp, long mcause,
                                     long dataPte, long nativeRuns, long nativeRetired, long fallbacks,
                                     String lastExitReason) {
    }

    private record ExceptionSnapshot(long[] registers, long pc, long retired, long mcycle, int cycleDebt,
                                     long setupRetired, long blockRetired, long finalRetired) {
    }

    private record InterruptSnapshot(long[] registers, long pc, long retired,
                                     long mcycle, int cycleDebt, int pending) {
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