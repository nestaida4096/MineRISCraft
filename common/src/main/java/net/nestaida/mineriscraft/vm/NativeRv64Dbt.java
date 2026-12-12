package net.nestaida.mineriscraft.vm;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Owns one native RV64 DBT instance over caller-owned direct guest RAM.
 *
 * <p>The RAM buffer must remain alive and must not be modified concurrently with
 * {@link #run(long)}. External writes require an explicit invalidation call.
 * This class is an opt-in execution primitive; it does not replace Sedna or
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
        System.loadLibrary("mineriscraft_rv64_dbt_jni");
    }

    private final ByteBuffer ram;
    private final long ramBase;
    private final long[] state = new long[STATE_LENGTH];
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile long handle;

    public NativeRv64Dbt(ByteBuffer guestRam, long guestRamBase) {
        Objects.requireNonNull(guestRam, "guestRam");
        if (!guestRam.isDirect() || guestRam.isReadOnly() || !guestRam.hasRemaining()) {
            throw new IllegalArgumentException("Guest RAM must be a non-empty, writable direct ByteBuffer.");
        }
        this.ram = guestRam.slice().order(ByteOrder.LITTLE_ENDIAN);
        this.ramBase = guestRamBase;
        if (ram.capacity() > 0 && guestRamBase > Long.MAX_VALUE - ram.capacity()) {
            throw new IllegalArgumentException("Guest RAM address range overflows.");
        }
        long created = nativeCreate();
        if (created == 0) {
            throw new IllegalStateException("Could not create the native RV64 DBT.");
        }
        handle = created;
    }

    public synchronized long run(long instructionBudget) {
        ensureOpen();
        if (instructionBudget < 0) {
            throw new IllegalArgumentException("Instruction budget must not be negative.");
        }
        return nativeRun(handle, state, ram, ramBase, instructionBudget);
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

    public synchronized long instructionsRetired() {
        ensureOpen();
        return state[RETIRED];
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

    public void requestStop() {
        lifecycle.readLock().lock();
        try {
            long current = handle;
            if (current != 0) nativeRequestStop(current);
        } finally {
            lifecycle.readLock().unlock();
        }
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
        nativeInvalidateRange(handle, address, size);
    }

    public synchronized void invalidateAllCode() {
        ensureOpen();
        nativeInvalidateAll(handle);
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
                                         long ramBase, long instructionBudget);
    private static native void nativeRequestStop(long handle);
    private static native void nativeClearStop(long handle);
    private static native void nativeInvalidateRange(long handle, long address, long size);
    private static native void nativeInvalidateAll(long handle);
    private static native long nativeCachedBlockCount(long handle);

    public enum ExitReason {
        NONE, BUDGET_EXHAUSTED, STOP_REQUESTED, UNTRANSLATED_TARGET,
        GUEST_EXCEPTION, CODE_WRITE, FENCE_I, FENCE, ATOMIC, UNKNOWN
    }

    public record GuestException(long pc, long value, int cause, int instruction) {
    }
}
