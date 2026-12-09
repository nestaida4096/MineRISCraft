package net.nestaida.mineriscraft.firmware;

import li.cil.sedna.api.Sizes;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FirmwareFlashDeviceTest {
    @Test
    void mapsFirmwareBytesAndHonorsReadOnlyMode() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0] = 0x12;
        image[1] = 0x34;
        FirmwareFlashDevice code = new FirmwareFlashDevice(image, true);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(new byte[FirmwareFlashDevice.IMAGE_SIZE], false);

        assertTrue(code.supportsFetch());
        assertEquals(FirmwareFlashDevice.IMAGE_SIZE, code.getLength());
        assertEquals(0x3412, code.load(0, Sizes.SIZE_16_LOG2));

        code.store(0, 0x7F, Sizes.SIZE_8_LOG2);
        assertEquals(0x12, code.load(0, Sizes.SIZE_8_LOG2));

        variables.store(0, 0x7F, Sizes.SIZE_8_LOG2);
        assertEquals(0x7F, variables.load(0, Sizes.SIZE_8_LOG2));
    }

    @Test
    void requiresQemuVirtFlashGeometry() {
        assertThrows(IllegalArgumentException.class,
                () -> new FirmwareFlashDevice(new byte[1024], true));
    }
}
