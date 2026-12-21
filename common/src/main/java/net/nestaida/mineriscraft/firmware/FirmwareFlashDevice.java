package net.nestaida.mineriscraft.firmware;

import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.MemoryMappedDevice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Memory-mapped Intel P30-compatible CFI flash for the RISC-V virt address map.
 *
 * <p>The device models the P30 command sequences used by EDK2's synchronous
 * variable-store path, including word programming, 128-byte buffered
 * programming, block erase, status, CFI signature, and unlocked block reads.
 * Commands are replicated in both halfwords of the 32-bit bus. This is not a
 * complete implementation of every P30 feature or protection mode.</p>
 */
public final class FirmwareFlashDevice implements MemoryMappedDevice {
    public static final int IMAGE_SIZE = 32 * 1024 * 1024;
    public static final int ERASE_BLOCK_SIZE = 256 * 1024;
    public static final int BUFFER_SIZE = 128;
    private static final int READY = 0x80;
    private static final int STATUS_PROGRAM_ERROR = 0x10;
    private static final int STATUS_ERASE_ERROR = 0x20;
    private static final int STATUS_BLOCK_LOCKED = 0x02;

    private enum PendingOperation {
        NONE,
        WORD_PROGRAM,
        BLOCK_ERASE_CONFIRM,
        BLOCK_UNLOCK_CONFIRM,
        BUFFER_COUNT,
        BUFFER_DATA,
        BUFFER_CONFIRM
    }

    private final ByteBuffer data;
    private final boolean readOnly;
    private boolean statusReadMode;
    private boolean deviceIdReadMode;
    private boolean cfiQueryMode;
    private int statusRegister = READY;
    private PendingOperation pendingOperation = PendingOperation.NONE;
    private int pendingBlockOffset = -1;
    private int bufferTargetOffset = -1;
    private int bufferWordCount;
    private int bufferWordsWritten;
    private final byte[] programBuffer = new byte[BUFFER_SIZE];
    private long readCount;
    private long writeAttempts;
    private long writeCount;
    private long lastReadOffset = -1L;
    private long lastReadValue;
    private int lastReadSizeLog2 = -1;
    private long lastWriteOffset = -1L;
    private long lastWriteValue;
    private int lastWriteSizeLog2 = -1;
    private volatile boolean readTimingEnabled;
    private long timedReadCount;
    private long timedReadNanos;
    private final AtomicLong readOnlyReadCount = new AtomicLong();
    private final AtomicLong readOnlyLastReadOffset = new AtomicLong(-1L);
    private final AtomicLong readOnlyLastReadValue = new AtomicLong();
    private final AtomicInteger readOnlyLastReadSizeLog2 = new AtomicInteger(-1);
    private final AtomicLong readOnlyTimedReadCount = new AtomicLong();
    private final AtomicLong readOnlyTimedReadNanos = new AtomicLong();

    public FirmwareFlashDevice(byte[] image, boolean readOnly) {
        this(ByteBuffer.wrap(Objects.requireNonNull(image, "image")), readOnly);
    }

    public FirmwareFlashDevice(ByteBuffer image, boolean readOnly) {
        this(image, readOnly, false);
    }

    public FirmwareFlashDevice(ByteBuffer image, boolean readOnly, boolean measureReadTiming) {
        Objects.requireNonNull(image, "image");
        if (image.remaining() != IMAGE_SIZE) {
            throw new IllegalArgumentException("RISC-V virt flash images must be exactly 32 MiB.");
        }
        this.data = image.slice().order(ByteOrder.LITTLE_ENDIAN);
        this.readOnly = readOnly;
        this.readTimingEnabled = measureReadTiming;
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
    public long load(int offset, int sizeLog2) {
        if (readOnly) return loadReadOnly(offset, sizeLog2);
        synchronized (this) {
            boolean measure = readTimingEnabled;
            long started = measure ? System.nanoTime() : 0L;
            try {
                readCount++;
                lastReadOffset = offset;
                lastReadSizeLog2 = sizeLog2;
                if (!isValidRange(offset, sizeLog2)) {
                    lastReadValue = 0L;
                    return 0L;
                }
                long value = statusReadMode ? replicatedStatus(sizeLog2)
                        : deviceIdReadMode ? readDeviceId(offset, sizeLog2)
                        : cfiQueryMode ? readCfiQuery(offset, sizeLog2)
                        : readArray(offset, sizeLog2);
                lastReadValue = value;
                return value;
            } finally {
                if (measure) {
                    timedReadCount++;
                    timedReadNanos += System.nanoTime() - started;
                }
            }
        }
    }

    /** Immutable EDK2 code flash needs no monitor on its instruction-fetch path. */
    private long loadReadOnly(int offset, int sizeLog2) {
        boolean measure = readTimingEnabled;
        long started = measure ? System.nanoTime() : 0L;
        try {
            readOnlyReadCount.incrementAndGet();
            readOnlyLastReadOffset.set(offset);
            readOnlyLastReadSizeLog2.set(sizeLog2);
            if (!isValidRange(offset, sizeLog2)) {
                readOnlyLastReadValue.set(0L);
                return 0L;
            }
            long value = readArray(offset, sizeLog2);
            readOnlyLastReadValue.set(value);
            return value;
        } finally {
            if (measure) {
                readOnlyTimedReadCount.incrementAndGet();
                readOnlyTimedReadNanos.addAndGet(Math.max(0L, System.nanoTime() - started));
            }
        }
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

        // A pending P30 operation owns the next data/confirm writes. This
        // check must precede command decoding because arbitrary payload words
        // can coincidentally have identical 16-bit halves.
        if (consumePendingWrite(offset, value, sizeLog2)) {
            writeCount++;
            return;
        }

        int command = decodeP30Command(value, sizeLog2);
        switch (command) {
            case 0x70 -> {
                statusReadMode = true;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0x50 -> {
                statusRegister = READY;
                clearPendingOperation();
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0xff, 0x00 -> {
                clearPendingOperation();
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0x90 -> {
                clearPendingOperation();
                statusReadMode = false;
                deviceIdReadMode = true;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0x98 -> {
                clearPendingOperation();
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = true;
                writeCount++;
            }
            case 0x40, 0x10 -> {
                pendingOperation = PendingOperation.WORD_PROGRAM;
                pendingBlockOffset = offset;
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0x20 -> {
                pendingOperation = PendingOperation.BLOCK_ERASE_CONFIRM;
                pendingBlockOffset = blockStart(offset);
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0x60 -> {
                pendingOperation = PendingOperation.BLOCK_UNLOCK_CONFIRM;
                pendingBlockOffset = blockStart(offset);
                statusReadMode = false;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0xe8 -> {
                pendingOperation = PendingOperation.BUFFER_COUNT;
                bufferTargetOffset = offset;
                bufferWordCount = 0;
                bufferWordsWritten = 0;
                statusReadMode = true;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            case 0xb0 -> {
                // Suspend is not needed by EDK2's synchronous variable-store
                // path. Keep the device ready and expose the status register.
                statusReadMode = true;
                deviceIdReadMode = false;
                cfiQueryMode = false;
                writeCount++;
            }
            default -> {
                // Commands unsupported by this device model are ignored.
                // In particular, never treat an uncommanded write as a direct
                // byte-array overwrite: NOR contents change only via program
                // or erase operations.
            }
        }
    }

    private boolean consumePendingWrite(int offset, long value, int sizeLog2) {
        switch (pendingOperation) {
            case WORD_PROGRAM -> {
                if (sizeLog2 != Sizes.SIZE_32_LOG2) {
                    failProgram();
                } else {
                    programWord(offset, (int) value);
                }
                pendingOperation = PendingOperation.NONE;
                statusReadMode = true;
                return true;
            }
            case BLOCK_ERASE_CONFIRM -> {
                if (decodeP30Command(value, sizeLog2) == 0xd0
                        && blockStart(offset) == pendingBlockOffset) {
                    eraseBlock(pendingBlockOffset);
                } else {
                    statusRegister = READY | STATUS_ERASE_ERROR;
                }
                pendingOperation = PendingOperation.NONE;
                statusReadMode = true;
                return true;
            }
            case BLOCK_UNLOCK_CONFIRM -> {
                if (decodeP30Command(value, sizeLog2) != 0xd0
                        && decodeP30Command(value, sizeLog2) != 0x01) {
                    statusRegister = READY | STATUS_BLOCK_LOCKED;
                } else {
                    statusRegister = READY;
                }
                pendingOperation = PendingOperation.NONE;
                statusReadMode = true;
                return true;
            }
            case BUFFER_COUNT -> {
                int encodedWordCount = decodeP30Command(value, sizeLog2);
                int words = encodedWordCount + 1;
                if (encodedWordCount < 0 || words < 1
                        || words > BUFFER_SIZE / Integer.BYTES
                        || (bufferTargetOffset & (BUFFER_SIZE - 1)) != 0
                        || (bufferTargetOffset / BUFFER_SIZE)
                        != ((bufferTargetOffset + words * Integer.BYTES - 1) / BUFFER_SIZE)) {
                    statusRegister = READY | STATUS_PROGRAM_ERROR;
                    pendingOperation = PendingOperation.NONE;
                } else {
                    bufferWordCount = words;
                    bufferWordsWritten = 0;
                    pendingOperation = PendingOperation.BUFFER_DATA;
                }
                return true;
            }
            case BUFFER_DATA -> {
                if (sizeLog2 != Sizes.SIZE_32_LOG2 || offset != bufferTargetOffset
                        + bufferWordsWritten * Integer.BYTES
                        || bufferWordsWritten >= bufferWordCount) {
                    statusRegister = READY | STATUS_PROGRAM_ERROR;
                    pendingOperation = PendingOperation.NONE;
                } else {
                    ByteBuffer.wrap(programBuffer).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(bufferWordsWritten * Integer.BYTES, (int) value);
                    bufferWordsWritten++;
                    if (bufferWordsWritten == bufferWordCount) {
                        pendingOperation = PendingOperation.BUFFER_CONFIRM;
                    }
                }
                return true;
            }
            case BUFFER_CONFIRM -> {
                if (decodeP30Command(value, sizeLog2) == 0xd0
                        && bufferWordsWritten == bufferWordCount) {
                    programBuffer(bufferTargetOffset, bufferWordCount * Integer.BYTES);
                } else {
                    statusRegister = READY | STATUS_PROGRAM_ERROR;
                }
                pendingOperation = PendingOperation.NONE;
                statusReadMode = true;
                return true;
            }
            case NONE -> {
                return false;
            }
        }
        return false;
    }

    private void programWord(int offset, int value) {
        if ((offset & 3) != 0 || offset > data.capacity() - Integer.BYTES) {
            failProgram();
            return;
        }
        byte[] bytes = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(value).array();
        programBytes(offset, bytes, bytes.length);
    }

    private void programBuffer(int offset, int length) {
        programBytes(offset, programBuffer, length);
    }

    private void programBytes(int offset, byte[] source, int length) {
        if (offset < 0 || length < 1 || offset > data.capacity() - length) {
            failProgram();
            return;
        }
        for (int index = 0; index < length; index++) {
            int oldValue = Byte.toUnsignedInt(data.get(offset + index));
            int newValue = Byte.toUnsignedInt(source[index]);
            if ((oldValue & newValue) != newValue) {
                failProgram();
                return;
            }
        }
        for (int index = 0; index < length; index++) {
            data.put(offset + index, (byte) (data.get(offset + index) & source[index]));
        }
        statusRegister = READY;
    }

    private void eraseBlock(int blockOffset) {
        if (blockOffset < 0 || blockOffset > data.capacity() - ERASE_BLOCK_SIZE) {
            statusRegister = READY | STATUS_ERASE_ERROR;
            return;
        }
        for (int index = 0; index < ERASE_BLOCK_SIZE; index++) {
            data.put(blockOffset + index, (byte) 0xff);
        }
        statusRegister = READY;
    }

    private void failProgram() {
        statusRegister = READY | STATUS_PROGRAM_ERROR;
    }

    private int blockStart(int offset) {
        return offset & -ERASE_BLOCK_SIZE;
    }

    private void clearPendingOperation() {
        pendingOperation = PendingOperation.NONE;
        pendingBlockOffset = -1;
        bufferTargetOffset = -1;
        bufferWordCount = 0;
        bufferWordsWritten = 0;
    }

    private static int decodeP30Command(long value, int sizeLog2) {
        if (sizeLog2 != Sizes.SIZE_32_LOG2) {
            return -1;
        }
        int low = (int) value & 0xffff;
        int high = (int) (value >>> 16) & 0xffff;
        return low == high ? low & 0xff : -1;
    }

    private long replicatedStatus(int sizeLog2) {
        int bytes = 1 << sizeLog2;
        long result = 0L;
        for (int lane = 0; lane < bytes / 2; lane++) {
            result |= (long) (statusRegister & 0xff) << (lane * 16);
        }
        return bytes == 1 ? statusRegister & 0xffL : result;
    }

    private long readDeviceId(int offset, int sizeLog2) {
        // EDK2's P30 path only consumes the block-lock word (index 2).
        // Every variable-flash block is modelled as unlocked.
        return 0L;
    }

    private long readCfiQuery(int offset, int sizeLog2) {
        // CREATE_NOR_ADDRESS(base, index) scales CFI word indices by four.
        if (offset == 0x10 * Integer.BYTES) {
            return 0x00595251L; // "QRY", as defined by EDK2's P30 driver.
        }
        return 0L;
    }

    private long readArray(int offset, int sizeLog2) {
        return switch (sizeLog2) {
            case Sizes.SIZE_8_LOG2 -> Byte.toUnsignedInt(data.get(offset));
            case Sizes.SIZE_16_LOG2 -> Short.toUnsignedLong(data.getShort(offset));
            case Sizes.SIZE_32_LOG2 -> Integer.toUnsignedLong(data.getInt(offset));
            case Sizes.SIZE_64_LOG2 -> data.getLong(offset);
            default -> throw new IllegalArgumentException("Unsupported flash access size.");
        };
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
        return new AccessSnapshot(
                readOnly ? readOnlyReadCount.get() : readCount,
                writeAttempts, writeCount,
                readOnly ? readOnlyLastReadOffset.get() : lastReadOffset,
                readOnly ? readOnlyLastReadSizeLog2.get() : lastReadSizeLog2,
                readOnly ? readOnlyLastReadValue.get() : lastReadValue,
                lastWriteOffset, lastWriteSizeLog2, lastWriteValue, readOnly,
                statusRegister, pendingOperation.name(), bufferTargetOffset,
                bufferWordCount, bufferWordsWritten);
    }

    /** Enables or disables benchmark-only timing around subsequent flash reads. */
    public synchronized void setReadTimingEnabled(boolean enabled) {
        readTimingEnabled = enabled;
    }

    public synchronized AccessTimingSnapshot accessTimingSnapshot() {
        return readOnly
                ? new AccessTimingSnapshot(readOnlyTimedReadCount.get(), readOnlyTimedReadNanos.get())
                : new AccessTimingSnapshot(timedReadCount, timedReadNanos);
    }

    public record AccessTimingSnapshot(long timedReads, long readNanos) {
    }

    public record AccessSnapshot(long reads, long writeAttempts, long writes,
                                 long lastReadOffset, int lastReadSizeLog2, long lastReadValue,
                                 long lastWriteOffset, int lastWriteSizeLog2, long lastWriteValue,
                                 boolean readOnly, int statusRegister, String pendingOperation,
                                 int bufferTargetOffset, int bufferWordCount, int bufferWordsWritten) {
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    private boolean isValidRange(int offset, int sizeLog2) {
        if (sizeLog2 < Sizes.SIZE_8_LOG2 || sizeLog2 > Sizes.SIZE_64_LOG2) {
            return false;
        }
        int bytes = 1 << sizeLog2;
        return offset >= 0 && offset <= data.capacity() - bytes;
    }
}
