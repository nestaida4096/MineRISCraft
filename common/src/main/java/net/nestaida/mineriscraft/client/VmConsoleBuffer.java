package net.nestaida.mineriscraft.client;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded per-guest UART text received from the server. */
public final class VmConsoleBuffer {
    private static final int MAX_CHARS_PER_GUEST = 8192;
    private static final int MAX_GUESTS = 32;
    private static final Map<UUID, StringBuilder> OUTPUT = new LinkedHashMap<>();

    private VmConsoleBuffer() {
    }

    public static synchronized void append(UUID guestId, String text) {
        if (guestId == null || text == null || text.isEmpty()) {
            return;
        }
        StringBuilder buffer = OUTPUT.computeIfAbsent(guestId, ignored -> new StringBuilder());
        buffer.append(text);
        if (buffer.length() > MAX_CHARS_PER_GUEST) {
            buffer.delete(0, buffer.length() - MAX_CHARS_PER_GUEST);
        }
        while (OUTPUT.size() > MAX_GUESTS) {
            OUTPUT.remove(OUTPUT.keySet().iterator().next());
        }
    }

    public static synchronized String get(UUID guestId) {
        StringBuilder buffer = OUTPUT.get(guestId);
        return buffer == null ? "" : buffer.toString();
    }

    public static synchronized void clear(UUID guestId) {
        OUTPUT.remove(guestId);
    }
}
