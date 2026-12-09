package net.nestaida.mineriscraft.iso;

import org.junit.jupiter.api.Test;
import net.nestaida.mineriscraft.vm.VmResourceLimits;
import net.nestaida.mineriscraft.vm.VmTickBudget;
import java.io.InputStream;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class Iso9660ImageTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void opensIsoAndFindsEfiElToritoBootEntry() throws Exception {
        Path path = createIso(true);
        try (Iso9660Image image = Iso9660Image.open(path, 1024 * 1024)) {
            assertEquals(32, image.sectorCount());
            Iso9660Image.ElToritoBootEntry entry = image.efiBootEntry().orElseThrow();
            assertEquals(0xEF, entry.platformId());
            assertTrue(entry.bootable());
            assertEquals(20, entry.imageLba());

            ByteBuffer block = ByteBuffer.allocate(Iso9660Image.SECTOR_SIZE);
            assertEquals(Iso9660Image.SECTOR_SIZE, image.readBlocks(20, 1, block));
            assertEquals((byte) 0x5A, block.get(0));
        }
    }

    @Test
    void rejectsCatalogWithInvalidChecksum() throws Exception {
        Path path = createIso(true);
        byte[] bytes = Files.readAllBytes(path);
        bytes[19 * Iso9660Image.SECTOR_SIZE + 28] ^= 0x01;
        Files.write(path, bytes);
        assertThrows(IOException.class, () -> Iso9660Image.open(path, 1024 * 1024));
    }

    @Test
    void rejectsReadsOutsideTheImage() throws Exception {
        Path path = createIso(false);
        try (Iso9660Image image = Iso9660Image.open(path, 1024 * 1024)) {
            assertTrue(image.efiBootEntry().isEmpty());
            assertThrows(IllegalArgumentException.class,
                    () -> image.readBlocks(image.sectorCount(), 1, ByteBuffer.allocate(2048)));
        }
    }



    @Test
    void exposesIsoAsReadOnlyVirtioSectorsAndChargesHostReads() throws Exception {
        Path path = createIso(false);
        VmTickBudget budget = new VmTickBudget(
                new VmResourceLimits(1, 1, 64, 64, 10, 2048, 1024));
        budget.beginTick(1);
        try (Iso9660Image image = Iso9660Image.open(path, 1024 * 1024);
             Iso9660BlockDevice block = new Iso9660BlockDevice(image, budget);
             InputStream input = block.getInputStream(512)) {
            assertTrue(block.isReadonly());
            assertEquals(32L * Iso9660Image.SECTOR_SIZE, block.getCapacity());
            assertEquals(0x21, input.read());
            assertEquals(0x22, input.read());
            assertEquals(0, budget.remainingDiskBytes());
            assertThrows(UnsupportedOperationException.class, () -> block.getOutputStream(0));
        }
    }

    @Test
    void budgetedBlockDeviceStopsReadsAfterThePerTickLimit() throws Exception {
        Path path = createIso(false);
        try (Iso9660Image image = Iso9660Image.open(path, 1024 * 1024)) {
            VmTickBudget budget = new VmTickBudget(
                    new VmResourceLimits(1, 1, 64, 64, 10, 2048, 1024));
            budget.beginTick(1);
            BudgetedIsoBlockDevice device = new BudgetedIsoBlockDevice(image, budget);
            ByteBuffer block = ByteBuffer.allocate(2048);
            assertEquals(2048, device.readBlocks(0, 1, block));
            assertThrows(IOException.class,
                    () -> device.readBlocks(1, 1, ByteBuffer.allocate(2048)));
            assertTrue(device.isReadOnly());
        }
    }

    private Path createIso(boolean withEfiBoot) throws IOException {
        int sectors = 32;
        byte[] bytes = new byte[sectors * Iso9660Image.SECTOR_SIZE];
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);

        int pvd = 16 * Iso9660Image.SECTOR_SIZE;
        data.put(pvd, (byte) 1);
        putCd001(data, pvd);
        data.put(pvd + 6, (byte) 1);
        data.putInt(pvd + 80, Integer.reverseBytes(sectors));
        data.putInt(pvd + 84, sectors);
        data.putShort(pvd + 128, Short.reverseBytes((short) Iso9660Image.SECTOR_SIZE));
        data.putShort(pvd + 130, (short) Iso9660Image.SECTOR_SIZE);

        if (withEfiBoot) {
            int boot = 17 * Iso9660Image.SECTOR_SIZE;
            data.put(boot, (byte) 0);
            putCd001(data, boot);
            data.put(boot + 6, (byte) 1);
            byte[] identifier = "EL TORITO SPECIFICATION".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(identifier, 0, bytes, boot + 7, identifier.length);
            data.putInt(boot + 71, Integer.reverseBytes(19));

            int catalog = 19 * Iso9660Image.SECTOR_SIZE;
            data.put(catalog, (byte) 1);
            data.put(catalog + 1, (byte) 0xEF);
            data.put(catalog + 30, (byte) 0x55);
            data.put(catalog + 31, (byte) 0xAA);
            data.order(ByteOrder.LITTLE_ENDIAN);
            int sum = 0;
            for (int offset = 0; offset < 32; offset += 2) {
                sum = (sum + Short.toUnsignedInt(data.getShort(catalog + offset))) & 0xFFFF;
            }
            data.putShort(catalog + 28, (short) (-sum));

            data.put(catalog + 32, (byte) 0x88);
            data.put(catalog + 33, (byte) 0);
            data.putShort(catalog + 34, (short) 0);
            data.put(catalog + 36, (byte) 0);
            data.putShort(catalog + 38, (short) 4);
            data.putInt(catalog + 40, 20);
            bytes[20 * Iso9660Image.SECTOR_SIZE] = 0x5A;
        }

        int terminator = (withEfiBoot ? 18 : 17) * Iso9660Image.SECTOR_SIZE;
        data.put(terminator, (byte) 255);
        putCd001(data, terminator);
        data.put(terminator + 6, (byte) 1);

        bytes[512] = 0x21;
        bytes[513] = 0x22;
        Path path = temporaryDirectory.resolve("test.iso");
        Files.write(path, bytes);
        return path;
    }

    private static void putCd001(ByteBuffer data, int offset) {
        byte[] id = "CD001".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < id.length; i++) {
            data.put(offset + 1 + i, id[i]);
        }
    }
}
