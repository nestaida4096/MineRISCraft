package net.nestaida.mineriscraft.client;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded cache of periodic PNG snapshots received from guest framebuffers. */
public final class VmThumbnailCache {
    private static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_GUESTS = 16;
    private static final Map<UUID, byte[]> FRAMES = new LinkedHashMap<>();

    private VmThumbnailCache() {
    }

    public static synchronized void accept(UUID guestId, byte[] png) {
        if (guestId == null || png == null || png.length == 0 || png.length > MAX_FRAME_BYTES) {
            return;
        }
        FRAMES.put(guestId, png.clone());
        while (FRAMES.size() > MAX_GUESTS) {
            FRAMES.remove(FRAMES.keySet().iterator().next());
        }
    }

    public static synchronized byte[] get(UUID guestId) {
        byte[] frame = FRAMES.get(guestId);
        return frame == null ? new byte[0] : frame.clone();
    }

    public static synchronized void remove(UUID guestId) {
        FRAMES.remove(guestId);
    }
}
