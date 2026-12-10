package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.memory.MemoryAccessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GuestPointerDeviceTest {
    @Test
    void exposesAbsoluteCoordinatesButtonsAndSequence() throws Exception {
        GuestPointerDevice device = new GuestPointerDevice();

        assertEquals(Integer.toUnsignedLong(GuestPointerDevice.DEVICE_ID), device.load(0, 2));
        device.update(999, -10, 5);

        assertEquals(639, device.load(4, 2));
        assertEquals(0, device.load(8, 2));
        assertEquals(5, device.load(12, 2));
        assertEquals(1, device.load(16, 2));
        assertEquals(2, device.load(5, 0));
    }

    @Test
    void guestCannotChangeHostOwnedPointerState() throws Exception {
        GuestPointerDevice device = new GuestPointerDevice();
        device.update(12, 34, 1);

        device.store(4, 500, 2);
        device.store(12, 0, 2);

        assertEquals(12, device.load(4, 2));
        assertEquals(34, device.load(8, 2));
        assertEquals(1, device.load(12, 2));
    }

    @Test
    void rejectsAccessOutsideMmioWindow() {
        GuestPointerDevice device = new GuestPointerDevice();
        assertThrows(MemoryAccessException.class,
                () -> device.load(GuestPointerDevice.LENGTH - 1, 2));
    }
}
