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
    // Intel P30 status/unlock command state used by EDK2's variable-store driver.
    private boolean statusReadMode;
    private boolean deviceIdReadMode;
    private int command;
    private int writeCycle;
    private int statusRegister = 0x80;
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
        if (!readOnly && statusReadMode) {
            long value = replicatedStatus(sizeLog2);
            lastReadValue = value;
            return value;
        }
        if (!readOnly && deviceIdReadMode) {
            // QEMU's P30 model reports block-lock status as unlocked (zero).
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

        int norCommand = decodeP30Command(value, sizeLog2);
        if (writeCycle == 1 && command == 0x60) {
            // P30 block unlock: 0x60 followed by 0xD0 (or 0x01).
            if (norCommand == 0xD0 || norCommand == 0x01) {
                writeCycle = 0;
                statusRegister |= 0x80;
                statusReadMode = true;
                writeCount++;
                return;
            }
            if (norCommand == 0xFF) {
                writeCycle = 0;
                statusReadMode = false;
                deviceIdReadMode = false;
                command = 0;
                writeCount++;
                return;
            }
            // Unsupported lock sequence: return to array mode rather than
            // interpreting a command as ordinary variable-store contents.
            writeCycle = 0;
            statusReadMode = false;
            deviceIdReadMode = false;
            command = 0;
        } else if (norCommand == 0x70) {
            // READ STATUS REGISTER. P30 is two 16-bit devices on a 32-bit bus.
            statusReadMode = true;
            deviceIdReadMode = false;
            command = 0x70;
            writeCount++;
            return;
        } else if (norCommand == 0x60) {
            // BLOCK LOCK / UNLOCK setup; the following write confirms it.
            command = 0x60;
            writeCycle = 1;
            statusReadMode = false;
            deviceIdReadMode = false;
            writeCount++;
            return;
        } else if (norCommand == 0x90) {
            // READ DEVICE ID; lock-status words are zero (unlocked).
            statusReadMode = false;
            deviceIdReadMode = true;
            command = 0x90;
            writeCount++;
            return;
        } else if (norCommand == 0x50) {
            // CLEAR STATUS REGISTER also returns the device to array mode.
            statusRegister = 0;
            statusReadMode = false;
            deviceIdReadMode = false;
            command = 0;
            writeCycle = 0;
            writeCount++;
            return;
        } else if (norCommand == 0xFF || norCommand == 0x00) {
            // READ ARRAY / reset command.
            statusReadMode = false;
            deviceIdReadMode = false;
            command = 0;
            writeCycle = 0;
            writeCount++;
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

    /**
     * Decodes a P30 command replicated across the 16-bit devices on the
     * 32-bit RISC-V virt flash bus. Non-replicated values are ordinary data.
     */
    private static int decodeP30Command(long value, int sizeLog2) {
        int bytes = 1 << sizeLog2;
        if (bytes == 1) {
            return (int) value & 0xff;
        }
        int lanes = bytes / 2;
        int command = (int) value & 0xffff;
        for (int lane = 1; lane < lanes; lane++) {
            if (((value >>> (lane * 16)) & 0xffffL) != command) {
                return -1;
            }
        }
        return command & 0xff;
    }

    private long replicatedStatus(int sizeLog2) {
        int bytes = 1 << sizeLog2;
        long result = 0L;
        for (int lane = 0; lane < bytes / 2; lane++) {
            result |= (long) (statusRegister & 0xff) << (lane * 16);
        }
        if (bytes == 1) {
            return statusRegister & 0xff;
        }
        return result;
    }

    /** Returns an immutable copy of the complete flash image for persistence. */
    public synchronized byte[] snapshotImage() {
        byte[] image = new byte[data.capacity()];
        ByteBuffer copy = data.asReadOnlyBuffer();
        copy.position(0);
        copy.get(image);
        return image;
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
