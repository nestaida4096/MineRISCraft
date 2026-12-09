package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuestPcmAudioDeviceTest {
    @Test
    void exposesPcmFormatAndDrainsOnlyCompleteStereoFrames() throws Exception {
        GuestPcmAudioDevice device = new GuestPcmAudioDevice();
        assertEquals(0x4d525341L, device.load(0, 2));
        assertEquals(48_000, device.load(4, 2));
        assertEquals(2, device.load(8, 2));
        assertEquals(16, device.load(12, 2));

        device.store(GuestPcmAudioDevice.BASE_SIZE, 0x44332211L, 2);
        device.store(GuestPcmAudioDevice.BASE_SIZE + 4, 0x88776655L, 2);
        byte[] drained = device.drain(7);
        assertEquals(4, drained.length);
        assertEquals(0x11, drained[0] & 0xff);
        assertEquals(0x44, drained[3] & 0xff);
        assertEquals(4, device.queuedBytes());
        assertTrue(device.drain(8).length <= 4);
    }
}
