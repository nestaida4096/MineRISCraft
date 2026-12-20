package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.PhysicalMemory;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.riscv.R5CPU;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;

/**
 * Physical RAM wrapper that routes every Java-side write through the owning CPU's
 * external-memory synchronization and reservation/cache invalidation contract.
 *
 * <p>Native guest stores use the DBT's direct pointer and perform their own precise
 * code-write invalidation. Interpreter-side stores notify the CPU through Sedna's
 * store hook. External Java-side writes (debugger, VirtIO DMA and host writes) reach
 * this wrapper through Sedna's MemoryMap.</p>
 */
final class CoherentPhysicalMemory extends PhysicalMemory {
    @FunctionalInterface
    private interface MemoryWrite {
        void run() throws MemoryAccessException;
    }

    private final PhysicalMemory backing;
    private final List<R5CPU> cpus;
    private final Object executionLock;

    CoherentPhysicalMemory(final PhysicalMemory backing, final R5CPU cpu) {
        this(backing, List.of(Objects.requireNonNull(cpu, "cpu")), new Object());
    }

    CoherentPhysicalMemory(final PhysicalMemory backing, final List<R5CPU> cpus) {
        this(backing, cpus, new Object());
    }

    CoherentPhysicalMemory(
            final PhysicalMemory backing, final List<R5CPU> cpus, final Object executionLock) {
        this.backing = Objects.requireNonNull(backing, "backing");
        this.cpus = List.copyOf(Objects.requireNonNull(cpus, "cpus"));
        this.executionLock = Objects.requireNonNull(executionLock, "executionLock");
        if (this.cpus.isEmpty() || this.cpus.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("At least one non-null guest CPU is required.");
        }
    }

    @Override
    public int getLength() {
        return backing.getLength();
    }

    @Override
    public int getSupportedSizes() {
        return backing.getSupportedSizes();
    }

    @Override
    public boolean supportsFetch() {
        return backing.supportsFetch();
    }

    @Override
    public long getHostAddress() {
        return backing.getHostAddress();
    }

    @Override
    public long load(final int offset, final int sizeLog2) throws MemoryAccessException {
        return backing.load(offset, sizeLog2);
    }

    @Override
    public void load(final int offset, final ByteBuffer dst) throws MemoryAccessException {
        backing.load(offset, dst);
    }

    @Override
    public void store(final int offset, final long value, final int sizeLog2) throws MemoryAccessException {
        if (sizeLog2 < 0 || sizeLog2 > 3) {
            throw new IllegalArgumentException("Unsupported physical RAM write width: " + sizeLog2);
        }
        externalWrite(offset, 1L << sizeLog2, () -> backing.store(offset, value, sizeLog2));
    }

    @Override
    public void store(final int offset, final ByteBuffer src) throws MemoryAccessException {
        final int remaining = Objects.requireNonNull(src, "src").remaining();
        externalWrite(offset, remaining, () -> backing.store(offset, src));
    }

    private void externalWrite(final int offset, final long size,
                               final MemoryWrite write) throws MemoryAccessException {
        if (size == 0) {
            write.run();
            return;
        }
        if (cpus.size() == 1 && cpus.get(0) instanceof NativeR5Cpu nativeCpu) {
            final long guestAddress = NativeR5Cpu.RAM_BASE + Integer.toUnsignedLong(offset);
            final MemoryAccessException[] failure = new MemoryAccessException[1];
            nativeCpu.withExternalRamWrite(guestAddress, size, () -> {
                try {
                    write.run();
                } catch (final MemoryAccessException error) {
                    failure[0] = error;
                }
            });
            if (failure[0] != null) {
                throw failure[0];
            }
            return;
        }

        // The same lock encloses a complete VM execution batch. This prevents host/DMA
        // writes from interleaving with interpreter instructions without acquiring CPU
        // monitors in a conflicting order (which could deadlock against a running hart).
        synchronized (executionLock) {
            try {
                write.run();
            } finally {
                final long guestAddress =
                        NativeR5Cpu.RAM_BASE + Integer.toUnsignedLong(offset);
                for (final R5CPU cpu : cpus) {
                    if (cpu instanceof li.cil.sedna.riscv.R5CPUBase base) {
                        base.invalidateReservation(guestAddress, size);
                    } else {
                        cpu.invalidateReservation();
                    }
                }
            }
        }
    }

    @Override
    public void close() throws Exception {
        backing.close();
    }
}
