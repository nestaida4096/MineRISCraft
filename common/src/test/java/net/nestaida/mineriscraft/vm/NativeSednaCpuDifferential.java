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
        verifyPendingInterruptDeliveryMatchesInterpreter();
        verifyBreakpointFallsBackToInterpreter();
        verifyGuestExceptionFallsBackToInterpreter();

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

    private static void verifyBreakpointFallsBackToInterpreter() throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = new R5Board(NativeR5Cpu::new);
        try {
            require(board.addDevice(RAM_BASE, ram), "map breakpoint test RAM");
            final ByteBuffer code = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0x00100093); // addi x1, x0, 1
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
            require(engine.instructionsRetired() == 1, "native engine retires the setup instruction");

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
            require(registers[1] == 1, "native instruction before the breakpoint remains committed");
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
        require(reference.retired() == accelerated.retired(),
                "guest-exception minstret mismatch: reference=" + reference.retired()
                        + " native=" + accelerated.retired());
        require(reference.mcycle() == accelerated.mcycle(),
                "guest-exception mcycle mismatch: reference=" + reference.mcycle()
                        + " native=" + accelerated.mcycle());
        require(reference.cycleDebt() == accelerated.cycleDebt(),
                "guest-exception cycleDebt mismatch: reference=" + reference.cycleDebt()
                        + " native=" + accelerated.cycleDebt());
        require(accelerated.registers()[1] == 42,
                "native instruction before the fault remains committed");
        require(accelerated.registers()[10] == 3,
                "interpreter trap handler observes breakpoint mcause");
        require(accelerated.registers()[12] == RAM_BASE + 0x24,
                "interpreter trap handler observes the precise faulting PC in mepc");
        require(accelerated.registers()[13] == 1,
                "interpreter continues executing after guest exception delivery");
    }

    private static ExceptionSnapshot executeGuestExceptionScenario(final boolean nativeCpu) throws Exception {
        final PhysicalMemory ram = Memory.create(4096);
        final R5Board board = nativeCpu ? new R5Board(NativeR5Cpu::new) : new R5Board();
        try {
            require(board.addDevice(RAM_BASE, ram), "map guest-exception differential test RAM");
            final ByteBuffer code = ByteBuffer.allocate(0x110).order(ByteOrder.LITTLE_ENDIAN);
            code.putInt(0, encodeCsrrw(0x305, 5)); // csrrw x0, mtvec, x5
            code.putInt(0x20, 0x02a00093); // addi x1, x0, 42
            code.putShort(0x24, (short) 0x9002); // c.ebreak
            code.putInt(0x100, encodeCsrrs(10, 0x342)); // csrrs x10, mcause, x0
            code.putInt(0x104, encodeCsrrs(11, 0x343)); // csrrs x11, mtval, x0
            code.putInt(0x108, encodeCsrrs(12, 0x341)); // csrrs x12, mepc, x0
            code.putInt(0x10c, 0x00100693); // addi x13, x0, 1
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
            board.getCpu().getDebugInterface().setProgramCounter(RAM_BASE + 0x20);
            if (nativeCpu) {
                // DebugInterface.step() always invokes Sedna's interpreter directly; it never
                // calls tryStepNative(). Use one-cycle scheduler slices so the DBT executes the
                // ADDI, then encounters C.EBREAK at the next architectural boundary. A single
                // board.step(2) can continue beyond trap delivery and overwrite the trap CSRs.
                board.step(1);
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(), "native engine initialized before guest exception");
                require(registers[1] == 42, "native ADDI commits before the guest exception");
                require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 0x24,
                        "native execution stops at the C.EBREAK instruction boundary");
                board.step(1);
            } else {
                // The reference case uses debugger single-step to execute exactly ADDI + C.EBREAK.
                board.getCpu().getDebugInterface().step();
                board.getCpu().getDebugInterface().step();
            }

            NativeRv64Dbt.GuestException nativeFault = null;
            if (nativeCpu) {
                final NativeR5Cpu cpu = (NativeR5Cpu) board.getCpu();
                require(cpu.isNativeEngineAvailable(), "native engine initialized before guest exception");
                nativeFault = readNativeEngine(cpu).guestException();
                require(nativeFault != null, "native DBT reports the EBREAK guest exception before fallback");
                require(nativeFault.pc() == RAM_BASE + 0x24,
                        "native guest exception retains the exact faulting PC");
                require(nativeFault.cause() == 3, "native guest exception reports breakpoint cause");
                require(nativeFault.instruction() == 0x9002,
                        "native guest exception retains the original 16-bit C.EBREAK instruction");
            }

            require(board.getCpu().getDebugInterface().getProgramCounter() == RAM_BASE + 0x100,
                    "Sedna interpreter delivers the native guest exception to mtvec");
            require(registers[1] == 42,
                    "instruction before the guest exception commits exactly once");

            // Capture trap state before and after every handler instruction. This distinguishes
            // a bad initial trap from a later handler/fetch exception.
            final StringBuilder trace = new StringBuilder();
            trace.append("initial{pc=0x")
                    .append(Long.toHexString(board.getCpu().getDebugInterface().getProgramCounter()))
                    .append(",mcause=0x").append(Long.toHexString(readLongField("mcause", board.getCpu())))
                    .append(",mepc=0x").append(Long.toHexString(readLongField("mepc", board.getCpu())))
                    .append(",mtval=0x").append(Long.toHexString(readLongField("mtval", board.getCpu())))
                    .append('}');
            for (int i = 0; i < 4; i++) {
                trace.append(" step").append(i).append("-before{pc=0x")
                        .append(Long.toHexString(board.getCpu().getDebugInterface().getProgramCounter()))
                        .append(",mcause=0x").append(Long.toHexString(readLongField("mcause", board.getCpu())))
                        .append(",mepc=0x").append(Long.toHexString(readLongField("mepc", board.getCpu())))
                        .append(",x10=").append(registers[10]).append(",x11=").append(registers[11])
                        .append(",x12=0x").append(Long.toHexString(registers[12])).append('}');
                board.getCpu().getDebugInterface().step();
                trace.append(" step").append(i).append("-after{pc=0x")
                        .append(Long.toHexString(board.getCpu().getDebugInterface().getProgramCounter()))
                        .append(",mcause=0x").append(Long.toHexString(readLongField("mcause", board.getCpu())))
                        .append(",mepc=0x").append(Long.toHexString(readLongField("mepc", board.getCpu())))
                        .append(",mtval=0x").append(Long.toHexString(readLongField("mtval", board.getCpu())))
                        .append(",x10=").append(registers[10]).append(",x11=").append(registers[11])
                        .append(",x12=0x").append(Long.toHexString(registers[12]))
                        .append(",x13=").append(registers[13]).append('}');
            }
            require(registers[10] == 3,
                    "interpreter trap handler observes breakpoint mcause: nativeCpu=" + nativeCpu
                            + ", trace=" + trace);
            if (nativeFault != null) {
                require(registers[11] == nativeFault.value(),
                        "Sedna mtval matches the native guest-exception value");
            }

            return new ExceptionSnapshot(
                    registers.clone(),
                    board.getCpu().getDebugInterface().getProgramCounter(),
                    board.getCpu().getInstructionsRetired(),
                    readLongField("mcycle", board.getCpu()),
                    readIntField("cycleDebt", board.getCpu()));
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

    private static int encodeCsrrw(final int csr, final int rs1) {
        return (csr << 20) | (rs1 << 15) | (1 << 12) | 0x73;
    }

    private static int encodeCsrrs(final int rd, final int csr) {
        return (csr << 20) | (2 << 12) | (rd << 7) | 0x73;
    }

    private static void requireInterruptSnapshotsEqual(final InterruptSnapshot reference,
                                                       final InterruptSnapshot accelerated,
                                                       final String scenario) {
        require(Arrays.equals(reference.registers(), accelerated.registers()),
                scenario + " integer registers differ: reference=" + Arrays.toString(reference.registers())
                        + " native=" + Arrays.toString(accelerated.registers()));
        require(reference.pc() == accelerated.pc(),
                scenario + " PC mismatch: reference=0x" + Long.toHexString(reference.pc())
                        + " native=0x" + Long.toHexString(accelerated.pc()));
        require(reference.retired() == accelerated.retired(),
                scenario + " minstret mismatch: reference=" + reference.retired()
                        + " native=" + accelerated.retired());
        require(reference.mcycle() == accelerated.mcycle(),
                scenario + " mcycle mismatch: reference=" + reference.mcycle()
                        + " native=" + accelerated.mcycle());
        require(reference.cycleDebt() == accelerated.cycleDebt(),
                scenario + " cycleDebt mismatch: reference=" + reference.cycleDebt()
                        + " native=" + accelerated.cycleDebt());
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

    private record ExceptionSnapshot(long[] registers, long pc, long retired, long mcycle, int cycleDebt) {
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
