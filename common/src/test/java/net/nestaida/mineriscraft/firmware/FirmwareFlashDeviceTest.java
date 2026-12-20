package net.nestaida.mineriscraft.firmware;

import li.cil.sedna.api.Sizes;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class FirmwareFlashDeviceTest {
    private static final long P30_WORD_PROGRAM = 0x00400040L;
    private static final long P30_READ_STATUS = 0x00700070L;
    private static final long P30_READ_ARRAY = 0x00ff00ffL;

    @Test
    void mapsFirmwareBytesAndHonorsReadOnlyMode() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0] = 0x12;
        image[1] = 0x34;
        FirmwareFlashDevice code = new FirmwareFlashDevice(image, true);
        byte[] variableImage = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(variableImage, (byte) 0xff);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(variableImage, false);

        assertTrue(code.supportsFetch());
        assertEquals(FirmwareFlashDevice.IMAGE_SIZE, code.getLength());
        assertEquals(0x3412, code.load(0, Sizes.SIZE_16_LOG2));

        code.store(0, 0x7f, Sizes.SIZE_8_LOG2);
        assertEquals(0x12, code.load(0, Sizes.SIZE_8_LOG2));

        variables.store(0, P30_WORD_PROGRAM, Sizes.SIZE_32_LOG2);
        variables.store(0, 0xffffff7fL, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);
        assertEquals(0x7f, variables.load(0, Sizes.SIZE_8_LOG2));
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
    void measuresFlashReadTimingOnlyWhenExplicitlyEnabled() {
        FirmwareFlashDevice device = new FirmwareFlashDevice(
                ByteBuffer.wrap(new byte[FirmwareFlashDevice.IMAGE_SIZE]), true, true);

        assertEquals(0L, device.accessTimingSnapshot().timedReads());
        device.load(0, Sizes.SIZE_32_LOG2);

        FirmwareFlashDevice.AccessTimingSnapshot enabled = device.accessTimingSnapshot();
        assertEquals(1L, enabled.timedReads());
        assertTrue(enabled.readNanos() > 0L);

        device.setReadTimingEnabled(false);
        device.load(4, Sizes.SIZE_32_LOG2);
        FirmwareFlashDevice.AccessTimingSnapshot disabled = device.accessTimingSnapshot();
        assertEquals(enabled.timedReads(), disabled.timedReads());
        assertEquals(enabled.readNanos(), disabled.readNanos());
    }

    @Test
    void recordsSuccessfulWritesToWritableVariableFlash() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(image, (byte) 0xff);
        FirmwareFlashDevice device = new FirmwareFlashDevice(image, false);

        device.store(0x3454, P30_WORD_PROGRAM, Sizes.SIZE_32_LOG2);
        device.store(0x3454, 0xffff1234L, Sizes.SIZE_32_LOG2);
        device.store(0x3454, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);

        FirmwareFlashDevice.AccessSnapshot snapshot = device.accessSnapshot();
        assertEquals(3L, snapshot.writeAttempts());
        assertEquals(3L, snapshot.writes());
        assertEquals(0xffff1234L, device.load(0x3454, Sizes.SIZE_32_LOG2));
    }

    @Test
    void p30StatusCommandReturnsReadyForBothSixteenBitDevices() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0] = 0x12;
        image[1] = 0x34;
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);

        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);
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

        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);

        assertEquals(0x5a, variables.load(0, Sizes.SIZE_8_LOG2));
    }

    @Test
    void p30WordProgramChangesOnlyOneToZeroBits() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(image, (byte) 0xff);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, P30_WORD_PROGRAM, Sizes.SIZE_32_LOG2);
        variables.store(0, 0x12345678L, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);
        assertEquals(0x12345678L, variables.load(0, Sizes.SIZE_32_LOG2));

        variables.store(0, P30_WORD_PROGRAM, Sizes.SIZE_32_LOG2);
        variables.store(0, 0xffffffffL, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00900090L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);
        assertEquals(0x12345678L, variables.load(0, Sizes.SIZE_32_LOG2));
    }

    @Test
    void p30BlockEraseRestoresTheEntire256KiBBlockToOnes() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        image[0x1234] = 0x00;
        image[FirmwareFlashDevice.ERASE_BLOCK_SIZE - 1] = 0x00;
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, 0x00200020L, Sizes.SIZE_32_LOG2);
        variables.store(0, 0x00d000d0L, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);

        assertEquals(0xff, variables.load(0x1234, Sizes.SIZE_8_LOG2));
        assertEquals(0xff, variables.load(FirmwareFlashDevice.ERASE_BLOCK_SIZE - 1,
                Sizes.SIZE_8_LOG2));
    }

    @Test
    void p30BufferedProgramSupportsFull128ByteBufferAndReplicatedWordCount() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(image, (byte) 0xff);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, 0x00e800e8L, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, 0x001f001fL, Sizes.SIZE_32_LOG2); // 32 words = 128 bytes
        for (int index = 0; index < FirmwareFlashDevice.BUFFER_SIZE / Integer.BYTES; index++) {
            long word = (long) (index + 1) * 0x01010101L;
            variables.store(index * Integer.BYTES, word, Sizes.SIZE_32_LOG2);
        }
        variables.store(0, 0x00d000d0L, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);

        for (int index = 0; index < FirmwareFlashDevice.BUFFER_SIZE / Integer.BYTES; index++) {
            long expected = (long) (index + 1) * 0x01010101L;
            assertEquals(expected, variables.load(index * Integer.BYTES, Sizes.SIZE_32_LOG2));
        }
    }

    @Test
    void p30PartialBufferProgramSupportsFtwStateByteUpdateInNonzeroBlock() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(image, (byte) 0xff);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);
        int blockBase = 2 * FirmwareFlashDevice.ERASE_BLOCK_SIZE;

        // EDK2 writes a 128-byte aligned shadow-buffer chunk for a one-byte
        // FVB state update at block offset 0x14.
        variables.store(blockBase, 0x00e800e8L, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(blockBase, Sizes.SIZE_32_LOG2));
        variables.store(blockBase, 0x001f001fL, Sizes.SIZE_32_LOG2);
        for (int index = 0; index < FirmwareFlashDevice.BUFFER_SIZE / Integer.BYTES; index++) {
            long word = index == 5 ? 0xffffff7fL : 0xffffffffL;
            variables.store(blockBase + index * Integer.BYTES, word, Sizes.SIZE_32_LOG2);
        }

        // EDK2 sends BUFFERED_PROGRAM_CONFIRM to DeviceBaseAddress, not the
        // target block address.
        variables.store(0, 0x00d000d0L, Sizes.SIZE_32_LOG2);
        variables.store(0, P30_READ_STATUS, Sizes.SIZE_32_LOG2);
        assertEquals(0x00800080L, variables.load(0, Sizes.SIZE_32_LOG2));
        variables.store(0, P30_READ_ARRAY, Sizes.SIZE_32_LOG2);

        assertEquals(0x7f, variables.load(blockBase + 0x14, Sizes.SIZE_8_LOG2));
        assertEquals(0xff, variables.load(blockBase + 0x13, Sizes.SIZE_8_LOG2));
        assertEquals(0xff, variables.load(blockBase + 0x15, Sizes.SIZE_8_LOG2));
    }

    @Test
    void uncommandedWritesCannotBypassNorProgrammingRules() {
        byte[] image = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(image, (byte) 0xff);
        FirmwareFlashDevice variables = new FirmwareFlashDevice(image, false);

        variables.store(0, 0L, Sizes.SIZE_32_LOG2);

        assertEquals(0xffffffffL, variables.load(0, Sizes.SIZE_32_LOG2));
    }

    @Test
    void p30CfiQueryReturnsTheExpectedQuerySignature() {
        FirmwareFlashDevice variables = new FirmwareFlashDevice(
                new byte[FirmwareFlashDevice.IMAGE_SIZE], false);

        variables.store(0, 0x00980098L, Sizes.SIZE_32_LOG2);

        assertEquals(0x00595251L, variables.load(0x40, Sizes.SIZE_32_LOG2));
    }

    @Test
    void requiresQemuVirtFlashGeometry() {
        assertThrows(IllegalArgumentException.class,
                () -> new FirmwareFlashDevice(new byte[1024], true));
    }
}
