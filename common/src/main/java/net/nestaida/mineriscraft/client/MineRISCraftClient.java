package net.nestaida.mineriscraft.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.architectury.event.events.client.ClientTickEvent;
import dev.architectury.registry.client.keymappings.KeyMappingRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.nestaida.mineriscraft.network.VmControlPackets;
import org.lwjgl.glfw.GLFW;

/** Client-only keybind and status packet registration. */
public final class MineRISCraftClient {
    private static boolean initialized;

    private MineRISCraftClient() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;

        VmControlPackets.initializeClient();
        KeyMapping mapping = new KeyMapping(
                "key.mineriscraft.open_vm_control",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_O,
                "category.mineriscraft");
        KeyMappingRegistry.register(mapping);

        ClientTickEvent.CLIENT_POST.register(client -> {
            while (mapping.consumeClick()) {
                if (client.screen == null) {
                    client.setScreen(new VmControlScreen());
                }
            }
        });
    }
}
