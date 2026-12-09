package net.nestaida.mineriscraft;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MineRISCraft {
    public static final String MOD_ID = "mineriscraft";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static boolean initialized;

    private MineRISCraft() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;
        LOGGER.info("MineRISCraft initialized (Minecraft 1.21.1, Sedna 2.0.10).");
    }
}
