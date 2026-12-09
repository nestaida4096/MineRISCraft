package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.debug.CPUDebugInterface;
import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.device.memory.Memory;
import li.cil.sedna.memory.SimpleMemoryMap;
import li.cil.sedna.riscv.R5;
import li.cil.sedna.riscv.R5CPU;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * A single-hart RV64GC Sedna machine with bounded guest RAM.
 *
 * <p>This is the CPU/RAM core only. Platform devices, SBI, firmware setup,
 * VirtIO storage/network and device-tree generation are supplied by later
 * machine-platform layers.</p>
 */
public final class SednaVm implements VmExecutionScheduler.InstructionExecutor, AutoCloseable {
    public static final long RAM_BASE = 0x80000000L;
    private final PhysicalMemory ram;
    private final MemoryMap memoryMap;
    private final R5CPU cpu;
    private boolean closed;

    public SednaVm(int ramMiB, VmResourceLimits limits) {
        Objects.requireNonNull(limits, "limits");
        if (ramMiB < 1 || ramMiB > limits.maxGuestRamMiB()) {
            throw new IllegalArgumentException("Guest RAM exceeds the configured per-VM limit.");
        }
        long bytes = (long) ramMiB * 1024L * 1024L;
        if (bytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Sedna physical memory must fit in a signed Java int.");
        }

        ram = Memory.create((int) bytes);
        memoryMap = new SimpleMemoryMap();
        if (!memoryMap.addDevice(RAM_BASE, ram)) {
            try {
                ram.close();
            } catch (Exception ignored) {
            }
            throw new IllegalStateException("Could not map guest RAM at the RISC-V physical memory base.");
        }

        cpu = R5CPU.create(memoryMap);
        cpu.setXLEN(R5.XLEN_64);
        cpu.reset(true, RAM_BASE);
    }

    /**
     * Loads a bounded firmware or test payload into guest RAM. The caller must
     * validate the image format and choose a platform-correct load address.
     */
    public synchronized void writePhysicalMemory(long address, byte[] data) {
        ensureOpen();
        Objects.requireNonNull(data, "data");
        long offset = address - RAM_BASE;
        if (address < RAM_BASE || offset > ram.getLength()
                || data.length > ram.getLength() - offset) {
            throw new IllegalArgumentException("Guest memory write is outside mapped RAM.");
        }
        try {
            ram.store((int) offset, ByteBuffer.wrap(data));
            cpu.invalidateCaches();
        } catch (IOException exception) {
            throw new IllegalStateException("Could not write guest physical memory.", exception);
        }
    }

    @Override
    public synchronized VmExecutionScheduler.StepResult executeOneInstruction() {
        if (closed || cpu.isHalted()) {
            return VmExecutionScheduler.StepResult.HALTED;
        }
        // Sedna's debug single-step path executes one instruction. Steppable.step(1)
        // is intentionally not used: its trace interpreter may run ahead and repay
        // cycle debt on later calls, which would defeat a strict instruction budget.
        cpu.getDebugInterface().step();
        return cpu.isHalted()
                ? VmExecutionScheduler.StepResult.HALTED
                : VmExecutionScheduler.StepResult.EXECUTED;
    }

    public synchronized long instructionsRetired() {
        ensureOpen();
        return cpu.getInstructionsRetired();
    }

    public synchronized long programCounter() {
        ensureOpen();
        return cpu.getDebugInterface().getProgramCounter();
    }

    public synchronized long[] generalRegisters() {
        ensureOpen();
        return cpu.getGeneralRegisters().clone();
    }

    public synchronized CPUDebugInterface debugInterface() {
        ensureOpen();
        return cpu.getDebugInterface();
    }

    public synchronized boolean isHalted() {
        return closed || cpu.isHalted();
    }

    public MemoryMap memoryMap() {
        ensureOpen();
        return memoryMap;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Guest VM is closed.");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            ram.close();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to release guest RAM.", exception);
        }
    }
}
