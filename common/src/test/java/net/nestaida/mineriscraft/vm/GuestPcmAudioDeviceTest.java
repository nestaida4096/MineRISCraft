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
    @Test
    void concurrentProducerAndHostDrainKeepPcmQueueConsistent() throws Exception {
    
            GuestPcmAudioDevice device = new GuestPcmAudioDevice();
            var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var producer = executor.submit(() -> {
                    for (int i = 0; i < 20_000; i++) {
                        device.store(GuestPcmAudioDevice.BASE_SIZE, 0x44332211L, 2);
                    }
                });
                var consumer = executor.submit(() -> {
                    long drained = 0L;
                    while (!producer.isDone() || device.queuedBytes() > 0) {
                        byte[] chunk = device.drain(4096);
                        assertEquals(0, chunk.length % GuestPcmAudioDevice.BYTES_PER_FRAME);
                        drained += chunk.length;
                        Thread.yield();
                    }
                    return drained;
                });
                producer.get(10, java.util.concurrent.TimeUnit.SECONDS);
                long drained = consumer.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(drained > 0L);
                assertEquals(0, device.queuedBytes());
                assertTrue(device.queuedBytes() <= GuestPcmAudioDevice.FIFO_CAPACITY);
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
            }
    
    }

}
