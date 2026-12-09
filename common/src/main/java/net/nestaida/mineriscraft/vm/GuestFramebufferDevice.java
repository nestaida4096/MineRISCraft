package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.memory.MemoryAccessException;

/**
 * Guest-visible linear XRGB8888 framebuffer.
 *
 * <p>This is a software framebuffer transport, not a hardware GPU. A firmware
 * GOP driver or guest OS driver must configure it before firmware/OS display
 * output can be expected.</p>
 */
public final class GuestFramebufferDevice implements MemoryMappedDevice {
    public static final int WIDTH = 640;
    public static final int HEIGHT = 480;
    public static final int BYTES_PER_PIXEL = 4;
    public static final int STRIDE = WIDTH * BYTES_PER_PIXEL;
    public static final int LENGTH = STRIDE * HEIGHT;

    private final byte[] pixels = new byte[LENGTH];

    @Override
    public int getLength() {
        return LENGTH;
    }

    @Override
    public synchronized long load(int offset, int sizeLog2) throws MemoryAccessException {
        int size = 1 << sizeLog2;
        checkRange(offset, size);
        long value = 0;
        for (int i = 0; i < size; i++) {
            value |= (long) (pixels[offset + i] & 0xff) << (i * 8);
        }
        return value;
    }

    @Override
    public synchronized void store(int offset, long value, int sizeLog2) throws MemoryAccessException {
        int size = 1 << sizeLog2;
        checkRange(offset, size);
        for (int i = 0; i < size; i++) {
            pixels[offset + i] = (byte) (value >>> (i * 8));
        }
    }

    public synchronized byte[] snapshot() {
        return pixels.clone();
    }

    private static void checkRange(int offset, int size) throws MemoryAccessException {
        if (offset < 0 || size <= 0 || offset > LENGTH - size) {
            throw new MemoryAccessException();
        }
    }
}
