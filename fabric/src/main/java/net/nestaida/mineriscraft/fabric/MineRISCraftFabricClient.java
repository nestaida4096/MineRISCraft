package net.nestaida.mineriscraft.fabric;

import net.fabricmc.api.ClientModInitializer;
import net.nestaida.mineriscraft.client.MineRISCraftClient;

public final class MineRISCraftFabricClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        MineRISCraftClient.initialize();
    }
}
