package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    @Test
    void concurrentGuestWritesProduceCoherentFramebufferSnapshots() throws Exception {
    
            GuestFramebufferDevice device = new GuestFramebufferDevice();
            var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var writer = executor.submit(() -> {
                    for (int i = 0; i < 10_000; i++) {
                        device.store(0, (i & 1) == 0 ? 0x44332211L : 0x88776655L, 2);
                    }
                });
                int snapshots = 0;
                while (!writer.isDone() || snapshots < 100) {
                    byte[] frame = device.snapshot();
                    long pixel = (frame[0] & 0xffL)
                            | (frame[1] & 0xffL) << 8
                            | (frame[2] & 0xffL) << 16
                            | (frame[3] & 0xffL) << 24;
                    assertTrue(pixel == 0L || pixel == 0x44332211L || pixel == 0x88776655L);
                    assertEquals(GuestFramebufferDevice.LENGTH, frame.length);
                    snapshots++;
                }
                writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(snapshots >= 100);
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
            }
    
    }

}
