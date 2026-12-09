package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GuestFramebufferDeviceTest {
    @Test
    void exposesFixedXrgb8888FramebufferAndPreservesLittleEndianPixels() throws Exception {
        GuestFramebufferDevice device = new GuestFramebufferDevice();
        assertEquals(640 * 480 * 4, device.getLength());
        device.store(0, 0x44332211L, 2);
        assertEquals(0x44332211L, device.load(0, 2));
        byte[] snapshot = device.snapshot();
        assertEquals(0x11, snapshot[0] & 0xff);
        assertEquals(0x22, snapshot[1] & 0xff);
        assertEquals(0x33, snapshot[2] & 0xff);
        assertEquals(0x44, snapshot[3] & 0xff);
    }
}
