package net.nestaida.mineriscraft.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.nestaida.mineriscraft.network.VmControlPackets;

import java.util.UUID;

/** Small operator screen for starting and stopping a server-owned guest VM. */
public final class VmControlScreen extends Screen {
    private EditBox ramField;
    private EditBox isoField;
    private EditBox guestIdField;

    public VmControlScreen() {
        super(Component.literal("MineRISCraft"));
    }

    @Override
    protected void init() {
        int center = width / 2;
        int top = Math.max(32, height / 2 - 92);

        ramField = new EditBox(font, center - 100, top + 18, 200, 20,
                Component.literal("Guest RAM MiB"));
        ramField.setMaxLength(3);
        ramField.setValue("512");
        addRenderableWidget(ramField);

        isoField = new EditBox(font, center - 100, top + 62, 200, 20,
                Component.literal("ISO file name"));
        isoField.setMaxLength(128);
        isoField.setHint(Component.literal("example.iso"));
        addRenderableWidget(isoField);

        addRenderableWidget(Button.builder(Component.literal("Create VM"), button -> createVm())
                .bounds(center - 100, top + 91, 200, 20).build());

        guestIdField = new EditBox(font, center - 100, top + 139, 200, 20,
                Component.literal("Guest UUID"));
        guestIdField.setMaxLength(36);
        guestIdField.setHint(Component.literal("UUID of a running VM"));
        addRenderableWidget(guestIdField);

        addRenderableWidget(Button.builder(Component.literal("Stop VM"), button -> stopVm())
                .bounds(center - 100, top + 166, 96, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), button -> onClose())
                .bounds(center + 4, top + 166, 96, 20).build());
    }

    private void createVm() {
        try {
            int ramMiB = Integer.parseInt(ramField.getValue());
            VmControlPackets.requestCreate(ramMiB, isoField.getValue().trim());
            status = "VM request sent to server.";
        } catch (NumberFormatException exception) {
            status = "RAM must be a number from 64 to 512.";
        }
    }

    private void stopVm() {
        try {
            VmControlPackets.requestClose(UUID.fromString(guestIdField.getValue().trim()));
            status = "Stop request sent to server.";
        } catch (IllegalArgumentException exception) {
            status = "Enter a valid guest UUID.";
        }
    }

    private String status = "Server files: config/mineriscraft/{firmware,isos}";

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, partialTick);
        int center = width / 2;
        int top = Math.max(32, height / 2 - 92);
        graphics.drawCenteredString(font, title, center, top - 18, 0xFFFFFF);
        graphics.drawString(font, "RAM (MiB)", center - 100, top + 6, 0xA0A0A0);
        graphics.drawString(font, "ISO file name on the server", center - 100, top + 50, 0xA0A0A0);
        graphics.drawString(font, "Guest UUID to stop", center - 100, top + 127, 0xA0A0A0);
        graphics.drawCenteredString(font, VmControlPackets.lastStatusOr(status), center, Math.min(height - 18, top + 198), 0xFFFFFF);
    }
}
