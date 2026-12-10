package net.nestaida.mineriscraft.firmware;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FirmwareVariableStoreTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void savesAndRestoresIndependentNamedProfiles() throws Exception {
        FirmwareVariableStore store = new FirmwareVariableStore(temporaryDirectory);
        UUID owner = UUID.randomUUID();
        byte[] first = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        byte[] second = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(first, (byte) 0xff);
        Arrays.fill(second, (byte) 0x7f);
        first[0x100] = 0x12;
        second[0x100] = 0x34;

        store.save(owner, "linux", first);
        store.save(owner, "recovery", second);

        assertArrayEquals(first, store.load(owner, "linux"));
        assertArrayEquals(second, store.load(owner, "recovery"));
    }

    @Test
    void missingProfileReturnsNull() throws Exception {
        FirmwareVariableStore store = new FirmwareVariableStore(temporaryDirectory);
        assertNull(store.load(UUID.randomUUID(), "default"));
    }

    @Test
    void rejectsUnsafeProfileNamesAndWrongImageSizes() {
        FirmwareVariableStore store = new FirmwareVariableStore(temporaryDirectory);
        UUID owner = UUID.randomUUID();

        assertThrows(IllegalArgumentException.class,
                () -> store.save(owner, "../outside", new byte[FirmwareFlashDevice.IMAGE_SIZE]));
        assertThrows(IOException.class,
                () -> store.save(owner, "default", new byte[1024]));
    }
}
