package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.memory.MemoryAccessException;

/**
 * Small polling PCM output endpoint for guest audio drivers.
 *
 * <p>Format is signed 16-bit little-endian stereo at 48 kHz. Guest software
 * writes PCM bytes to the data window at 0x100; the host drains a bounded
 * queue. This is a MineRISCraft-specific device, not a VirtIO-Sound device.</p>
 */
public final class GuestPcmAudioDevice implements MemoryMappedDevice {
    public static final int BASE_SIZE = 0x100;
    public static final int FIFO_CAPACITY = 64 * 1024;
    public static final int LENGTH = BASE_SIZE + FIFO_CAPACITY;
    public static final int SAMPLE_RATE = 48_000;
    public static final int CHANNELS = 2;
    public static final int BYTES_PER_FRAME = 4;

    private final byte[] fifo = new byte[FIFO_CAPACITY];
    private int readPosition;
    private int writePosition;
    private int size;

    @Override
    public int getLength() {
        return LENGTH;
    }

    @Override
    public synchronized long load(int offset, int sizeLog2) throws MemoryAccessException {
        int bytes = 1 << sizeLog2;
        checkRange(offset, bytes);
        if (offset == 0x00) return 0x4d525341L; // "MRSA"
        if (offset == 0x04) return SAMPLE_RATE;
        if (offset == 0x08) return CHANNELS;
        if (offset == 0x0c) return 16;
        if (offset == 0x10) return size;
        if (offset < BASE_SIZE) return 0;
        return readData(offset - BASE_SIZE, bytes);
    }

    @Override
    public synchronized void store(int offset, long value, int sizeLog2) throws MemoryAccessException {
        int bytes = 1 << sizeLog2;
        checkRange(offset, bytes);
        if (offset < BASE_SIZE) {
            return;
        }
        for (int i = 0; i < bytes; i++) {
            if (size == FIFO_CAPACITY) {
                break;
            }
            fifo[writePosition] = (byte) (value >>> (i * 8));
            writePosition = (writePosition + 1) % FIFO_CAPACITY;
            size++;
        }
    }

    public synchronized byte[] drain(int maximumBytes) {
        int count = Math.min(Math.max(0, maximumBytes), size);
        count -= count % BYTES_PER_FRAME;
        byte[] result = new byte[count];
        for (int i = 0; i < count; i++) {
            result[i] = fifo[readPosition];
            readPosition = (readPosition + 1) % FIFO_CAPACITY;
        }
        size -= count;
        return result;
    }

    public synchronized int queuedBytes() {
        return size;
    }

    private long readData(int relativeOffset, int bytes) {
        long value = 0;
        for (int i = 0; i < bytes; i++) {
            int index = (relativeOffset + i) % FIFO_CAPACITY;
            value |= (long) (fifo[index] & 0xff) << (i * 8);
        }
        return value;
    }

    private static void checkRange(int offset, int bytes) throws MemoryAccessException {
        if (offset < 0 || bytes <= 0 || offset > LENGTH - bytes) {
            throw new MemoryAccessException();
        }
    }
}
