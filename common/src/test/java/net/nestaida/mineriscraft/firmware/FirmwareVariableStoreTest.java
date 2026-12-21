package net.nestaida.mineriscraft.firmware;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    void concurrentSavesKeepTheProfileArchiveValid() throws Exception {
        FirmwareVariableStore store = new FirmwareVariableStore(temporaryDirectory);
        UUID owner = UUID.randomUUID();
        byte[] first = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        byte[] second = new byte[FirmwareFlashDevice.IMAGE_SIZE];
        Arrays.fill(first, (byte) 0x35);
        Arrays.fill(second, (byte) 0x6a);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var firstSave = executor.submit(() -> {
                start.await();
                store.save(owner, "default", first);
                return null;
            });
            var secondSave = executor.submit(() -> {
                start.await();
                store.save(owner, "default", second);
                return null;
            });
            start.countDown();
            firstSave.get(10, TimeUnit.SECONDS);
            secondSave.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        byte[] restored = store.load(owner, "default");
        assertTrue(Arrays.equals(first, restored) || Arrays.equals(second, restored));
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
