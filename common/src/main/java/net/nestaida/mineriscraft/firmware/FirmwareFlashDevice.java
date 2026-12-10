package net.nestaida.mineriscraft.firmware;

import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.MemoryMappedDevice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Memory-mapped firmware flash storage for the RISC-V virt address map.
 *
 * <p>This is a byte-addressable backing store, not a complete CFI command
 * emulator. It is sufficient for firmware image mapping and read/fetch tests;
 * persistent UEFI variable writes still require full CFI command semantics.</p>
 */
public final class FirmwareFlashDevice implements MemoryMappedDevice {
    public static final int IMAGE_SIZE = 32 * 1024 * 1024;

    private final ByteBuffer data;
    private final boolean readOnly;
    private long readCount;
    private long writeAttempts;
    private long writeCount;
    private long lastReadOffset = -1L;
    private long lastReadValue;
    private int lastReadSizeLog2 = -1;
    private long lastWriteOffset = -1L;
    private long lastWriteValue;
    private int lastWriteSizeLog2 = -1;

    public FirmwareFlashDevice(byte[] image, boolean readOnly) {
        this(ByteBuffer.wrap(Objects.requireNonNull(image, "image")), readOnly);
    }

    public FirmwareFlashDevice(ByteBuffer image, boolean readOnly) {
        Objects.requireNonNull(image, "image");
        if (image.remaining() != IMAGE_SIZE) {
            throw new IllegalArgumentException("RISC-V virt flash images must be exactly 32 MiB.");
        }
        this.data = image.slice().order(ByteOrder.LITTLE_ENDIAN);
        this.readOnly = readOnly;
    }

    @Override
    public boolean supportsFetch() {
        return true;
    }

    @Override
    public int getLength() {
        return data.capacity();
    }

    @Override
    public int getSupportedSizes() {
        return (1 << Sizes.SIZE_8_LOG2) | (1 << Sizes.SIZE_16_LOG2)
                | (1 << Sizes.SIZE_32_LOG2) | (1 << Sizes.SIZE_64_LOG2);
    }

    @Override
    public synchronized long load(int offset, int sizeLog2) {
        readCount++;
        lastReadOffset = offset;
        lastReadSizeLog2 = sizeLog2;
        if (!isValidRange(offset, sizeLog2)) {
            lastReadValue = 0L;
            return 0L;
        }
        long value = switch (sizeLog2) {
            case Sizes.SIZE_8_LOG2 -> Byte.toUnsignedInt(data.get(offset));
            case Sizes.SIZE_16_LOG2 -> Short.toUnsignedInt(data.getShort(offset));
            case Sizes.SIZE_32_LOG2 -> Integer.toUnsignedLong(data.getInt(offset));
            case Sizes.SIZE_64_LOG2 -> data.getLong(offset);
            default -> throw new IllegalArgumentException("Unsupported flash access size.");
        };
        lastReadValue = value;
        return value;
    }

    @Override
    public synchronized void store(int offset, long value, int sizeLog2) {
        writeAttempts++;
        lastWriteOffset = offset;
        lastWriteValue = value;
        lastWriteSizeLog2 = sizeLog2;
        if (readOnly || !isValidRange(offset, sizeLog2)) {
            return;
        }
        switch (sizeLog2) {
            case Sizes.SIZE_8_LOG2 -> data.put(offset, (byte) value);
            case Sizes.SIZE_16_LOG2 -> data.putShort(offset, (short) value);
            case Sizes.SIZE_32_LOG2 -> data.putInt(offset, (int) value);
            case Sizes.SIZE_64_LOG2 -> data.putLong(offset, value);
            default -> throw new IllegalArgumentException("Unsupported flash access size.");
        }
        writeCount++;
    }

    public synchronized AccessSnapshot accessSnapshot() {
        return new AccessSnapshot(readCount, writeAttempts, writeCount,
                lastReadOffset, lastReadSizeLog2, lastReadValue,
                lastWriteOffset, lastWriteSizeLog2, lastWriteValue, readOnly);
    }

    public record AccessSnapshot(long reads, long writeAttempts, long writes,
                                 long lastReadOffset, int lastReadSizeLog2, long lastReadValue,
                                 long lastWriteOffset, int lastWriteSizeLog2, long lastWriteValue,
                                 boolean readOnly) {
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    private boolean isValidRange(int offset, int sizeLog2) {
        int bytes = 1 << sizeLog2;
        return offset >= 0 && offset <= data.capacity() - bytes;
    }
}
