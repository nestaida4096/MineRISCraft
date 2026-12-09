package net.nestaida.mineriscraft.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.nestaida.mineriscraft.network.VmControlPackets;

import java.util.UUID;

/** Dedicated UART console and opt-in VirtIO keyboard capture screen. */
public final class VmConsoleScreen extends Screen {
    private final UUID guestId;
    private final Screen parent;
    private EditBox input;
    private boolean keyboardCapture;

    public VmConsoleScreen(UUID guestId, Screen parent) {
        super(Component.literal("VM Console"));
        this.guestId = guestId;
        this.parent = parent;
    }

    @Override
    protected void init() {
        input = new EditBox(font, 12, height - 30, Math.max(100, width - 112), 20,
                Component.literal("UART input"));
        input.setMaxLength(256);
        addRenderableWidget(input);
        addRenderableWidget(Button.builder(Component.literal("Send"), button -> sendInput())
                .bounds(width - 92, height - 30, 80, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Keyboard: Off"), button -> {
                    keyboardCapture = !keyboardCapture;
                    button.setMessage(Component.literal(keyboardCapture ? "Keyboard: On" : "Keyboard: Off"));
                })
                .bounds(width - 112, 12, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Back"), button -> onClose())
                .bounds(12, 12, 70, 20).build());
    }

    private void sendInput() {
        String value = input.getValue();
        if (!value.isBlank()) {
            VmControlPackets.requestConsoleInput(guestId, value);
            input.setValue("");
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics, mouseX, mouseY, partialTick);
        super.render(graphics, mouseX, mouseY, partialTick);
        graphics.drawCenteredString(font, "UART Console - " + guestId, width / 2, 18, 0xFFFFFF);
        String[] lines = VmConsoleBuffer.get(guestId).split("\\r?\\n", -1);
        int visible = Math.max(1, (height - 80) / 10);
        int first = Math.max(0, lines.length - visible);
        int y = 48;
        for (int i = first; i < lines.length; i++) {
            String line = lines[i];
            if (line.length() > 160) {
                line = line.substring(line.length() - 160);
            }
            graphics.drawString(font, line, 14, y, 0xB8E8B8, false);
            y += 10;
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (input != null && input.isFocused()) {
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        int evdev = toEvdevKey(keyCode);
        if (keyboardCapture && evdev >= 0) {
            VmControlPackets.requestKeyboardInput(guestId, evdev, true);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        if (input != null && input.isFocused()) {
            return super.keyReleased(keyCode, scanCode, modifiers);
        }
        int evdev = toEvdevKey(keyCode);
        if (keyboardCapture && evdev >= 0) {
            VmControlPackets.requestKeyboardInput(guestId, evdev, false);
            return true;
        }
        return super.keyReleased(keyCode, scanCode, modifiers);
    }

    private static int toEvdevKey(int keyCode) {
        if (keyCode >= 65 && keyCode <= 90) {
            char key = (char) (keyCode + 32);
            String row1 = "qwertyuiop";
            String row2 = "asdfghjkl";
            String row3 = "zxcvbnm";
            int index = row1.indexOf(key);
            if (index >= 0) return 16 + index;
            index = row2.indexOf(key);
            if (index >= 0) return 30 + index;
            index = row3.indexOf(key);
            if (index >= 0) return 44 + index;
        }
        if (keyCode >= 49 && keyCode <= 57) return keyCode - 47;
        if (keyCode == 48) return 11;
        return switch (keyCode) {
            case 32 -> 57;
            case 257 -> 28;
            case 258 -> 15;
            case 259 -> 14;
            case 260 -> 110;
            case 261 -> 111;
            case 262 -> 106;
            case 263 -> 105;
            case 264 -> 108;
            case 265 -> 103;
            case 266 -> 104;
            case 267 -> 109;
            case 268 -> 102;
            case 269 -> 107;
            case 340 -> 42;
            case 341 -> 29;
            case 342 -> 56;
            case 344 -> 54;
            case 345 -> 97;
            case 346 -> 100;
            default -> -1;
        };
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }
}
