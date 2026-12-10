package net.nestaida.mineriscraft.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.nestaida.mineriscraft.network.VmControlPackets;

import java.util.UUID;

/** Live guest display with absolute mouse and keyboard forwarding. */
public final class VmFirmwareScreen extends Screen {
    private static final int GUEST_WIDTH = 640;
    private static final int GUEST_HEIGHT = 480;
    private static final int FRAME_TEXTURE_WIDTH = 320;
    private static final int FRAME_TEXTURE_HEIGHT = 240;

    private final UUID guestId;
    private final Screen parent;
    private int buttons;
    private int lastX = -1;
    private int lastY = -1;
    private int displayX;
    private int displayY;
    private int displayWidth;
    private int displayHeight;

    public VmFirmwareScreen(UUID guestId, Screen parent) {
        super(Component.translatable("screen.mineriscraft.firmware"));
        this.guestId = guestId;
        this.parent = parent;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0xff080d18);
        graphics.drawString(font, Component.translatable("screen.mineriscraft.firmware.title"),
                16, 12, 0xffe7edf8, false);
        graphics.drawString(font, Component.literal(guestId.toString()),
                16, 28, 0xff8997ad, false);

        int availableWidth = Math.max(160, width - 32);
        int availableHeight = Math.max(120, height - 72);
        float scale = Math.min(availableWidth / (float) GUEST_WIDTH,
                availableHeight / (float) GUEST_HEIGHT);
        displayWidth = Math.max(1, Math.round(GUEST_WIDTH * scale));
        displayHeight = Math.max(1, Math.round(GUEST_HEIGHT * scale));
        displayX = (width - displayWidth) / 2;
        displayY = 52 + Math.max(0, (height - 64 - displayHeight) / 2);

        graphics.fill(displayX - 2, displayY - 2,
                displayX + displayWidth + 2, displayY + displayHeight + 2, 0xff29364a);
        ResourceLocation texture = VmThumbnailCache.texture(guestId);
        if (texture != null) {
            graphics.blit(texture, displayX, displayY, displayWidth, displayHeight,
                    0, 0, FRAME_TEXTURE_WIDTH, FRAME_TEXTURE_HEIGHT,
                    FRAME_TEXTURE_WIDTH, FRAME_TEXTURE_HEIGHT);
        } else {
            graphics.fill(displayX, displayY, displayX + displayWidth,
                    displayY + displayHeight, 0xff111827);
            graphics.drawCenteredString(font,
                    Component.translatable("screen.mineriscraft.firmware.waiting"),
                    width / 2, displayY + displayHeight / 2, 0xffd4dbea);
        }
        graphics.drawString(font,
                Component.translatable("screen.mineriscraft.firmware.hint"),
                16, height - 16, 0xff8997ad, false);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public void mouseMoved(double mouseX, double mouseY) {
        sendPointer(mouseX, mouseY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button >= 0 && button <= 2 && insideDisplay(mouseX, mouseY)) {
            buttons |= 1 << button;
            sendPointer(mouseX, mouseY);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (button >= 0 && button <= 2) {
            buttons &= ~(1 << button);
            if (insideDisplay(mouseX, mouseY)) {
                sendPointer(mouseX, mouseY);
            } else if (lastX >= 0 && lastY >= 0) {
                VmControlPackets.requestPointerInput(guestId, lastX, lastY, buttons);
                lastButtons = buttons;
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == 256) {
            onClose();
            return true;
        }
        int evdev = toEvdevKey(keyCode);
        if (evdev >= 0) {
            VmControlPackets.requestKeyboardInput(guestId, evdev, true);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        int evdev = toEvdevKey(keyCode);
        if (evdev >= 0) {
            VmControlPackets.requestKeyboardInput(guestId, evdev, false);
            return true;
        }
        return super.keyReleased(keyCode, scanCode, modifiers);
    }

    private boolean insideDisplay(double x, double y) {
        return displayWidth > 0 && x >= displayX && x < displayX + displayWidth
                && y >= displayY && y < displayY + displayHeight;
    }

    private void sendPointer(double mouseX, double mouseY) {
        if (!insideDisplay(mouseX, mouseY)) {
            return;
        }
        int x = Math.max(0, Math.min(GUEST_WIDTH - 1,
                (int) ((mouseX - displayX) * GUEST_WIDTH / displayWidth)));
        int y = Math.max(0, Math.min(GUEST_HEIGHT - 1,
                (int) ((mouseY - displayY) * GUEST_HEIGHT / displayHeight)));
        if (x != lastX || y != lastY || buttons != lastButtons) {
            VmControlPackets.requestPointerInput(guestId, x, y, buttons);
            lastX = x;
            lastY = y;
            lastButtons = buttons;
        }
    }

    private int lastButtons = -1;

    @Override
    public void onClose() {
        buttons = 0;
        VmControlPackets.requestPointerInput(guestId,
                lastX < 0 ? GUEST_WIDTH / 2 : lastX,
                lastY < 0 ? GUEST_HEIGHT / 2 : lastY, 0);
        minecraft.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static int toEvdevKey(int keyCode) {
        if (keyCode >= 65 && keyCode <= 90) {
            char key = (char) (keyCode + 32);
            String[] rows = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
            int[] bases = {16, 30, 44};
            for (int i = 0; i < rows.length; i++) {
                int index = rows[i].indexOf(key);
                if (index >= 0) return bases[i] + index;
            }
        }
        if (keyCode >= 49 && keyCode <= 57) return keyCode - 47;
        if (keyCode == 48) return 11;
        return switch (keyCode) {
            case 32 -> 57; case 257 -> 28; case 258 -> 15; case 259 -> 14;
            case 262 -> 106; case 263 -> 105; case 264 -> 108; case 265 -> 103;
            case 266 -> 104; case 267 -> 109; case 268 -> 102; case 269 -> 107;
            case 340 -> 42; case 341 -> 29; case 342 -> 56; case 344 -> 54;
            case 345 -> 97; case 346 -> 100; default -> -1;
        };
    }
}
