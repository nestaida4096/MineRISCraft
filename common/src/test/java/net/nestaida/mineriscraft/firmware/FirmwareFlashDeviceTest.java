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
    void recordsFlashReadsAndWriteAttemptsWithoutChangingReadOnlyFlash() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0x1234] = 0x5a;
        FirmwareFlashDevice device = new FirmwareFlashDevice(image, true);

        assertEquals(0x5a, device.load(0x1234, Sizes.SIZE_8_LOG2));
        device.store(0x2345, 0x7f, Sizes.SIZE_8_LOG2);

        FirmwareFlashDevice.AccessSnapshot snapshot = device.accessSnapshot();
        assertEquals(1L, snapshot.reads());
        assertEquals(1L, snapshot.writeAttempts());
        assertEquals(0L, snapshot.writes());
        assertEquals(0x1234L, snapshot.lastReadOffset());
        assertEquals(0x5aL, snapshot.lastReadValue());
        assertEquals(0x2345L, snapshot.lastWriteOffset());
        assertEquals(0x7fL, snapshot.lastWriteValue());
        assertTrue(snapshot.readOnly());
        assertEquals(0, device.load(0x2345, Sizes.SIZE_8_LOG2));
    }

    @Test
    void recordsSuccessfulWritesToWritableVariableFlash() {
        FirmwareFlashDevice device = new FirmwareFlashDevice(
                new byte[FirmwareFlashDevice.IMAGE_SIZE], false);
        device.store(0x3456, 0x1234, Sizes.SIZE_16_LOG2);

        FirmwareFlashDevice.AccessSnapshot snapshot = device.accessSnapshot();
        assertEquals(1L, snapshot.writeAttempts());
        assertEquals(1L, snapshot.writes());
        assertEquals(0x1234, device.load(0x3456, Sizes.SIZE_16_LOG2));
    }


    @Test
    void p30StatusCommandReturnsReadyForBothSixteenBitDevices() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0] = 0x12;
        image[1] = 0x34;
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, 0x00700070L, Sizes.SIZE_32_LOG2);

        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, 0x00ff00ffL, Sizes.SIZE_32_LOG2);
        assertEquals(0x12, variables.load(0, Sizes.SIZE_8_LOG2));
        assertEquals(0x34, variables.load(1, Sizes.SIZE_8_LOG2));
    }


    @Test
    void p30DeviceIdQueryReportsVariableBlocksUnlocked() {
        FirmwareFlashDevice variables = new FirmwareFlashDevice(
                new byte[FirmwareFlashDevice.IMAGE_SIZE], false);

        variables.store(0, 0x00900090L, Sizes.SIZE_32_LOG2);

        assertEquals(0L, variables.load(8, Sizes.SIZE_32_LOG2));
    }

    @Test
    void p30UnlockSequenceCompletesAndExposesReadyStatus() {
        FirmwareFlashDevice variables = new FirmwareFlashDevice(
                new byte[FirmwareFlashDevice.IMAGE_SIZE], false);

        variables.store(0, 0x00600060L, Sizes.SIZE_32_LOG2);
        variables.store(0, 0x00d000d0L, Sizes.SIZE_32_LOG2);

        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
    }

    @Test
    void p30ReadArrayCommandRestoresBackingImageReads() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0] = 0x5a;
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, 0x00700070L, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, 0x00ff00ffL, Sizes.SIZE_32_LOG2);

        assertEquals(0x5a, variables.load(0, Sizes.SIZE_8_LOG2));
    }

    @Test
    void requiresQemuVirtFlashGeometry() {
        assertThrows(IllegalArgumentException.class,
                () -> new FirmwareFlashDevice(new byte[1024], true));
    }
}
