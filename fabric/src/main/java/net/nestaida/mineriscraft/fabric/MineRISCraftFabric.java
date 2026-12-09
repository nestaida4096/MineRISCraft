package net.nestaida.mineriscraft.fabric;

import net.fabricmc.api.ModInitializer;
import net.nestaida.mineriscraft.MineRISCraft;

public final class MineRISCraftFabric implements ModInitializer {
    @Override
    public void onInitialize() {
        MineRISCraft.initialize();
    }
}
