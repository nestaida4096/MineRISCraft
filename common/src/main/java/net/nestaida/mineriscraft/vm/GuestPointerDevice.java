package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.memory.MemoryAccessException;

/**
 * MineRISCraft absolute pointer mailbox exposed as a small MMIO device.
 *
 * <p>Registers are little-endian 32-bit values: ID at 0x00, X at 0x04,
 * Y at 0x08, button mask at 0x0c, and monotonically increasing sequence
 * at 0x10. Button bits 0..2 are left, right, and middle.</p>
 */
public final class GuestPointerDevice implements MemoryMappedDevice {
    public static final int LENGTH = 0x1000;
    public static final int WIDTH = GuestFramebufferDevice.WIDTH;
    public static final int HEIGHT = GuestFramebufferDevice.HEIGHT;
    public static final int DEVICE_ID = 0x4d52504d; // "MRPM"

    private int x = WIDTH / 2;
    private int y = HEIGHT / 2;
    private int buttons;
    private int sequence;

    @Override
    public int getLength() {
        return LENGTH;
    }

    @Override
    public synchronized long load(int offset, int sizeLog2) throws MemoryAccessException {
        int bytes = 1 << sizeLog2;
        if (offset < 0 || bytes <= 0 || offset > LENGTH - bytes) {
            throw new MemoryAccessException();
        }
        int register = switch (offset & ~3) {
            case 0x00 -> DEVICE_ID;
            case 0x04 -> x;
            case 0x08 -> y;
            case 0x0c -> buttons;
            case 0x10 -> sequence;
            default -> 0;
        };
        int shift = (offset & 3) * 8;
        long value = Integer.toUnsignedLong(register) >>> shift;
        if (bytes >= 4) {
            return Integer.toUnsignedLong(register);
        }
        return value & ((1L << (bytes * 8)) - 1L);
    }

    @Override
    public void store(int offset, long value, int sizeLog2) throws MemoryAccessException {
        int bytes = 1 << sizeLog2;
        if (offset < 0 || bytes <= 0 || offset > LENGTH - bytes) {
            throw new MemoryAccessException();
        }
        // Input is host-owned. Guest writes are deliberately ignored.
    }

    public synchronized void update(int absoluteX, int absoluteY, int buttonMask) {
        x = Math.max(0, Math.min(WIDTH - 1, absoluteX));
        y = Math.max(0, Math.min(HEIGHT - 1, absoluteY));
        buttons = buttonMask & 0x7;
        sequence++;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(x, y, buttons, sequence);
    }

    public record Snapshot(int x, int y, int buttons, int sequence) {
    }
}
