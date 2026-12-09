package net.nestaida.mineriscraft.client;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.ArrayBlockingQueue;

/** Bounded PCM playback sink for guest audio packets. */
public final class VmPcmPlayback {
    private static final int MAX_PACKET_BYTES = 12288;
    private static final ArrayBlockingQueue<byte[]> QUEUE = new ArrayBlockingQueue<>(16);
    private static volatile boolean started;

    private VmPcmPlayback() {
    }

    public static void submit(byte[] pcm) {
        if (pcm == null || pcm.length == 0 || pcm.length > MAX_PACKET_BYTES
                || pcm.length % 4 != 0) {
            return;
        }
        startWorker();
        if (!QUEUE.offer(pcm.clone())) {
            QUEUE.poll();
            QUEUE.offer(pcm.clone());
        }
    }

    private static synchronized void startWorker() {
        if (started) {
            return;
        }
        started = true;
        Thread worker = new Thread(VmPcmPlayback::playLoop, "MineRISCraft-PCM");
        worker.setDaemon(true);
        worker.start();
    }

    private static void playLoop() {
        AudioFormat format = new AudioFormat(48_000.0f, 16, 2, true, false);
        SourceDataLine line = null;
        try {
            DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
            line = (SourceDataLine) AudioSystem.getLine(info);
            line.open(format, 32 * 1024);
            line.start();
            while (!Thread.currentThread().isInterrupted()) {
                byte[] packet = QUEUE.take();
                int offset = 0;
                while (offset < packet.length) {
                    offset += line.write(packet, offset, packet.length - offset);
                }
            }
        } catch (Exception ignored) {
            QUEUE.clear();
        } finally {
            if (line != null) {
                line.drain();
                line.stop();
                line.close();
            }
            started = false;
        }
    }
}
