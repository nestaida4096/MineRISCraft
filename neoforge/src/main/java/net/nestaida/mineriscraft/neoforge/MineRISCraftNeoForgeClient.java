package net.nestaida.mineriscraft.neoforge;

import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.nestaida.mineriscraft.MineRISCraft;
import net.nestaida.mineriscraft.client.MineRISCraftClient;

@EventBusSubscriber(modid = MineRISCraft.MOD_ID, bus = EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class MineRISCraftNeoForgeClient {
    private MineRISCraftNeoForgeClient() {
    }

    @SubscribeEvent
    public static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(MineRISCraftClient::initialize);
    }
}
