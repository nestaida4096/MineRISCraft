package net.nestaida.mineriscraft.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Bounded cache of periodic PNG snapshots received from guest framebuffers. */
public final class VmThumbnailCache {
    private static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_GUESTS = 16;
    private static final Map<UUID, byte[]> FRAMES = new LinkedHashMap<>();
    private static final Map<UUID, ResourceLocation> TEXTURES = new LinkedHashMap<>();

    private VmThumbnailCache() {
    }

    public static synchronized void accept(UUID guestId, byte[] png) {
        if (guestId == null || png == null || png.length == 0 || png.length > MAX_FRAME_BYTES) {
            return;
        }
        FRAMES.put(guestId, png.clone());
        try {
            NativeImage image = NativeImage.read(png);
            DynamicTexture texture = new DynamicTexture(image);
            ResourceLocation textureId = Minecraft.getInstance().getTextureManager()
                    .register("mineriscraft_vm_" + guestId.toString().replace('-', '_'), texture);
            ResourceLocation previous = TEXTURES.put(guestId, textureId);
            if (previous != null && !previous.equals(textureId)) {
                Minecraft.getInstance().getTextureManager().release(previous);
            }
        } catch (IOException ignored) {
            // Keep the bounded PNG bytes so a later frame can replace the invalid image.
        }
        while (FRAMES.size() > MAX_GUESTS) {
            UUID oldest = FRAMES.keySet().iterator().next();
            FRAMES.remove(oldest);
            ResourceLocation texture = TEXTURES.remove(oldest);
            if (texture != null) {
                Minecraft.getInstance().getTextureManager().release(texture);
            }
        }
    }

    public static synchronized byte[] get(UUID guestId) {
        byte[] frame = FRAMES.get(guestId);
        return frame == null ? new byte[0] : frame.clone();
    }

    public static synchronized ResourceLocation texture(UUID guestId) {
        return TEXTURES.get(guestId);
    }

    public static synchronized void remove(UUID guestId) {
        FRAMES.remove(guestId);
        ResourceLocation texture = TEXTURES.remove(guestId);
        if (texture != null) {
            Minecraft.getInstance().getTextureManager().release(texture);
        }
    }
}
