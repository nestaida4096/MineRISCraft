package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Owns one native RV64 DBT instance over caller-owned direct guest RAM or Sedna physical memory.
 *
 * <p>The RAM buffer must remain alive and must not be modified concurrently with
 * {@link #run(long)}. External writes require an explicit invalidation call.
 * A Sedna PhysicalMemory allocation is retained until this DBT is closed; close the DBT before
 * closing that memory. This class is an execution primitive; it does not replace Sedna or
 * perform architectural trap delivery.</p>
 */
public final class NativeRv64Dbt implements AutoCloseable {
    private static final int STATE_LENGTH = 46;
    private static final int PC = 32;
    private static final int RETIRED = 33;
    private static final int HALTED = 34;
    private static final int EXIT_REASON = 35;
    private static final int FAULT_PC = 36;
    private static final int FAULT_VALUE = 37;
    private static final int EXCEPTION_CAUSE = 38;
    private static final int FAULT_INSTRUCTION = 39;
    private static final int MEMORY_WRITE_ADDRESS = 40;
    private static final int MEMORY_WRITE_SIZE = 41;
    private static final int RESERVATION_VALID = 42;
    private static final int RESERVATION_WIDTH = 43;
    private static final int RESERVATION_ADDRESS = 44;
    private static final int RESERVATION_EPOCH = 45;

    static {
        NativeRuntimeLoader.load();
    }

    private final ByteBuffer ram;
    // Strong reference keeps Sedna's native backing allocation alive while JNI uses its address.
    private final Object ramOwner;
    private final long ramAddress;
    private final long ramSize;
    private final long ramBase;
    private final Object mmioCallbackTarget;
    private final long[] state = new long[STATE_LENGTH];
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private final AtomicLong activeNativeRunStartedAtNanos = new AtomicLong();
    private final AtomicLong stopRequestedAtNanos = new AtomicLong();
    private volatile long handle;

    public NativeRv64Dbt(ByteBuffer guestRam, long guestRamBase) {
        this(guestRam, guestRamBase, null);
    }

    public NativeRv64Dbt(ByteBuffer guestRam, long guestRamBase, Object mmioCallbackTarget) {
        Objects.requireNonNull(guestRam, "guestRam");
        if (!guestRam.isDirect() || guestRam.isReadOnly() || !guestRam.hasRemaining()) {
            throw new IllegalArgumentException("Guest RAM must be a non-empty, writable direct ByteBuffer.");
        }
        this.ram = guestRam.slice().order(ByteOrder.LITTLE_ENDIAN);
        this.ramOwner = this.ram;
        this.ramAddress = 0;
        this.ramSize = this.ram.capacity();
        this.ramBase = guestRamBase;
        this.mmioCallbackTarget = mmioCallbackTarget;
        validateGuestRange(guestRamBase, ramSize);
        long created = nativeCreate();
        if (created == 0) {
            throw new IllegalStateException("Could not create the native RV64 DBT.");
        }
        handle = created;
    }

    /**
     * Creates a DBT over Sedna physical memory without copying or wrapping its native allocation.
     * The PhysicalMemory object is retained until this DBT is closed; close the DBT before closing
     * or unmapping the memory.
     */
    public NativeRv64Dbt(PhysicalMemory guestRam, long guestRamBase) {
        this(guestRam, guestRamBase, null);
    }

    public NativeRv64Dbt(PhysicalMemory guestRam, long guestRamBase, Object mmioCallbackTarget) {
        Objects.requireNonNull(guestRam, "guestRam");
        long address = guestRam.getHostAddress();
        int size = guestRam.getLength();
        if (address == 0 || size <= 0) {
            throw new IllegalArgumentException("Guest RAM must expose a non-empty contiguous native allocation.");
        }
        this.ram = null;
        this.ramOwner = guestRam;
        this.ramAddress = address;
        this.ramSize = size;
        this.ramBase = guestRamBase;
        this.mmioCallbackTarget = mmioCallbackTarget;
        validateGuestRange(guestRamBase, ramSize);
        long created = nativeCreate();
        if (created == 0) {
            throw new IllegalStateException("Could not create the native RV64 DBT.");
        }
        handle = created;
    }

    private static void validateGuestRange(long base, long size) {
        // The public Java API represents guest physical addresses as signed longs.
        // Reject negative bases and ranges that cross Long.MAX_VALUE rather than
        // silently reinterpreting them as unsigned addresses in JNI.
        if (base < 0 || size <= 0 || base > Long.MAX_VALUE - size) {
            throw new IllegalArgumentException("Guest RAM address range is outside the supported signed-long range.");
        }
    }

    public synchronized long run(long instructionBudget) {
        ensureOpen();
        if (instructionBudget < 0) {
            throw new IllegalArgumentException("Instruction budget must not be negative.");
        }
        return executeNative(instructionBudget, false);
    }

    /** Executes one decoded guest basic block for Sedna scheduler parity. */
    public synchronized long runSchedulerBlock(long instructionBudget) {
        ensureOpen();
        if (instructionBudget < 0) {
            throw new IllegalArgumentException("Instruction budget must not be negative.");
        }
        return executeNative(instructionBudget, true);
    }

    private long executeNative(long instructionBudget, boolean schedulerBlock) {
        final long startedAtNanos = NativeDbtLockDiagnostics.startTimer();
        if (startedAtNanos != 0L) {
            stopRequestedAtNanos.set(0L);
            activeNativeRunStartedAtNanos.set(startedAtNanos);
        }
        try {
            if (ram != null) {
                return nativeRun(handle, state, ram, ramBase, instructionBudget, schedulerBlock, mmioCallbackTarget);
            }
            return nativeRunAddress(handle, state, ramAddress, ramSize, ramBase,
                    instructionBudget, schedulerBlock, mmioCallbackTarget);
        } finally {
            if (startedAtNanos != 0L) {
                final long finishedAtNanos = System.nanoTime();
                activeNativeRunStartedAtNanos.compareAndSet(startedAtNanos, 0L);
                NativeDbtLockDiagnostics.recordNativeRun(
                        Math.max(0L, finishedAtNanos - startedAtNanos));
                if (ram == null) {
                    NativeDbtLockDiagnostics.recordNativeRunAddress(
                            Math.max(0L, finishedAtNanos - startedAtNanos));
                }
                final long stopAtNanos = stopRequestedAtNanos.getAndSet(0L);
                final long requestOffsetNanos = stopAtNanos - startedAtNanos;
                final long stopToReturnNanos = finishedAtNanos - stopAtNanos;
                if (stopAtNanos != 0L && requestOffsetNanos >= 0L
                        && stopToReturnNanos >= 0L) {
                    NativeDbtLockDiagnostics.recordStopRequestLatency(stopToReturnNanos);
                }
            }
        }
    }

    public synchronized void setProgramCounter(long value) {
        ensureOpen();
        state[PC] = value;
    }

    public synchronized long programCounter() {
        ensureOpen();
        return state[PC];
    }

    public synchronized void setRegister(int index, long value) {
        ensureOpen();
        if (index < 0 || index >= 32) throw new IndexOutOfBoundsException(index);
        if (index != 0) state[index] = value;
    }

    public synchronized long register(int index) {
        ensureOpen();
        if (index < 0 || index >= 32) throw new IndexOutOfBoundsException(index);
        return index == 0 ? 0 : state[index];
    }

    /**
     * Copies the architectural integer registers into the DBT state in one synchronized call.
     * Register x0 is always forced to zero, matching the RISC-V architectural invariant.
     */
    public synchronized void setRegisters(long[] registers) {
        ensureOpen();
        Objects.requireNonNull(registers, "registers");
        if (registers.length < 32) {
            throw new IllegalArgumentException("Register array must contain at least 32 longs.");
        }
        System.arraycopy(registers, 1, state, 1, 31);
        state[0] = 0;
    }

    /**
     * Copies the DBT integer registers into the supplied array in one synchronized call.
     * Register x0 is always returned as zero.
     */
    public synchronized void copyRegistersTo(long[] destination) {
        ensureOpen();
        Objects.requireNonNull(destination, "destination");
        if (destination.length < 32) {
            throw new IllegalArgumentException("Register array must contain at least 32 longs.");
        }
        System.arraycopy(state, 0, destination, 0, 32);
        destination[0] = 0;
    }

    /** Sets the integer registers and PC atomically at one Java synchronization boundary. */
    public synchronized void setCpuState(long[] registers, long programCounter) {
        ensureOpen();
        Objects.requireNonNull(registers, "registers");
        if (registers.length < 32) {
            throw new IllegalArgumentException("Register array must contain at least 32 longs.");
        }
        System.arraycopy(registers, 1, state, 1, 31);
        state[0] = 0;
        state[PC] = programCounter;
    }

    /**
     * Copies the integer registers and returns the PC at one Java synchronization boundary.
     */
    public synchronized long copyCpuStateTo(long[] destination) {
        ensureOpen();
        Objects.requireNonNull(destination, "destination");
        if (destination.length < 32) {
            throw new IllegalArgumentException("Register array must contain at least 32 longs.");
        }
        System.arraycopy(state, 0, destination, 0, 32);
        destination[0] = 0;
        return state[PC];
    }

    public synchronized long instructionsRetired() {
        ensureOpen();
        return state[RETIRED];
    }

    /** Whether the most recently executed Native state holds an LR/SC reservation. */
    public synchronized boolean hasReservation() {
        ensureOpen();
        return state[RESERVATION_VALID] != 0;
    }

    /** Physical address of the current Native LR/SC reservation. */
    public synchronized long reservationAddress() {
        ensureOpen();
        return state[RESERVATION_ADDRESS];
    }

    public synchronized boolean isHalted() {
        ensureOpen();
        return state[HALTED] != 0;
    }

    public synchronized ExitReason exitReason() {
        ensureOpen();
        int value = (int) state[EXIT_REASON];
        return value >= 0 && value < ExitReason.values().length
                ? ExitReason.values()[value] : ExitReason.UNKNOWN;
    }

    public synchronized GuestException guestException() {
        ensureOpen();
        if (state[EXIT_REASON] != 4) return null;
        return new GuestException(state[FAULT_PC], state[FAULT_VALUE],
                (int) state[EXCEPTION_CAUSE], (int) state[FAULT_INSTRUCTION]);
    }

    /** Precise instruction boundary handed back to Sedna for platform-specific execution. */
    public synchronized InterpreterRequired interpreterRequired() {
        ensureOpen();
        if (state[EXIT_REASON] != 10) return null;
        return new InterpreterRequired(state[FAULT_PC], state[FAULT_VALUE],
                (int) state[FAULT_INSTRUCTION]);
    }

    public void requestStop() {
        lifecycle.readLock().lock();
        try {
            long current = handle;
            if (current != 0) {
                final long activeRunStartedAtNanos = activeNativeRunStartedAtNanos.get();
                if (activeRunStartedAtNanos != 0L) {
                    stopRequestedAtNanos.compareAndSet(0L, System.nanoTime());
                }
                nativeRequestStop(current);
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    boolean isNativeRunActiveForDiagnostics() {
        return activeNativeRunStartedAtNanos.get() != 0L;
    }

    public void clearStop() {
        lifecycle.readLock().lock();
        try {
            long current = handle;
            if (current != 0) nativeClearStop(current);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public synchronized void invalidateCodeRange(long address, long size) {
        ensureOpen();
        if (size < 0) throw new IllegalArgumentException("Invalidation size must not be negative.");
        // A zero-byte range is reservation-only: Native clears LR/SC state while
        // retaining the entire translated-code cache for non-RAM/MMIO writes.
        nativeInvalidateRange(handle, address, size);
        clearReservationState();
    }

    /** Invalidates translated code only; an in-flight LR/SC reservation is preserved. */
    public synchronized void invalidateCodeTranslations() {
        ensureOpen();
        nativeInvalidateCodeTranslations(handle);
    }

    /** Call after an external guest RAM write; invalidates code and LR/SC reservations. */
    public synchronized void invalidateAllCode() {
        ensureOpen();
        nativeInvalidateAll(handle);
        clearReservationState();
    }

    private void clearReservationState() {
        state[RESERVATION_VALID] = 0;
        state[RESERVATION_WIDTH] = 0;
        state[RESERVATION_ADDRESS] = 0;
        state[RESERVATION_EPOCH] = 0;
    }

    public synchronized long cachedBlockCount() {
        ensureOpen();
        return nativeCachedBlockCount(handle);
    }

    private void ensureOpen() {
        if (handle == 0) throw new IllegalStateException("Native RV64 DBT is closed.");
    }

    @Override
    public synchronized void close() {
        lifecycle.writeLock().lock();
        try {
            long current = handle;
            if (current != 0) {
                handle = 0;
                nativeDestroy(current);
            }
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    private static native long nativeCreate();
    private static native void nativeDestroy(long handle);
    private static native long nativeRun(long handle, long[] state, ByteBuffer ram,
                                         long ramBase, long instructionBudget, boolean schedulerBlock,
                                         Object mmioCallbackTarget);
    private static native long nativeRunAddress(long handle, long[] state, long ramAddress,
                                                 long ramSize, long ramBase, long instructionBudget,
                                                 boolean schedulerBlock, Object mmioCallbackTarget);
    private static native void nativeRequestStop(long handle);
    private static native void nativeClearStop(long handle);
    private static native void nativeInvalidateRange(long handle, long address, long size);
    private static native void nativeInvalidateCodeTranslations(long handle);
    private static native void nativeInvalidateAll(long handle);
    private static native long nativeCachedBlockCount(long handle);

    public enum ExitReason {
        NONE, BUDGET_EXHAUSTED, STOP_REQUESTED, UNTRANSLATED_TARGET,
        GUEST_EXCEPTION, CODE_WRITE, FENCE_I, FENCE, ATOMIC, SCHEDULER_YIELD,
        INTERPRETER_REQUIRED, UNSUPPORTED_FETCH, COLD_REGION, UNKNOWN
    }

    public record GuestException(long pc, long value, int cause, int instruction) {
    }

    public record InterpreterRequired(long pc, long value, int instruction) {
    }
}
