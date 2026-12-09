package net.nestaida.mineriscraft.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.nestaida.mineriscraft.network.VmControlPackets;

import java.util.UUID;

/**
 * XML-driven VM manager shell. XML owns navigation labels and availability;
 * Minecraft widgets and all server operations remain implemented in Java.
 */
public final class VmControlScreen extends Screen {
    private final VmUiDefinition definition;
    private EditBox ramField;
    private EditBox isoField;
    private EditBox guestIdField;
    private String status = "VM operations are performed by the server.";

    public VmControlScreen() {
        this(VmUiDefinition.load());
    }

    private VmControlScreen(VmUiDefinition definition) {
        super(Component.literal(definition.title()));
        this.definition = definition;
    }

    @Override
    protected void init() {
        clearWidgets();
        int center = width / 2;
        int navWidth = Math.min(118, Math.max(82, (width - 24) / Math.max(1, definition.tabs().size())));
        int navTotal = navWidth * definition.tabs().size();
        int navLeft = (width - navTotal) / 2;

        for (int i = 0; i < definition.tabs().size(); i++) {
            VmUiDefinition.Tab tab = definition.tabs().get(i);
            addRenderableWidget(Button.builder(Component.literal(tab.label()), button -> {
                        status = tab.implemented()
                                ? "Virtual machine management"
                                : tab.label() + " is planned and is not available yet.";
                    })
                    .bounds(navLeft + i * navWidth, 42, navWidth - 3, 20)
                    .build());
        }

        int formWidth = Math.min(360, width - 32);
        int left = center - formWidth / 2;
        int top = Math.max(82, height / 2 - 104);

        ramField = new EditBox(font, left, top + 24, formWidth, 20,
                Component.literal("Guest RAM MiB"));
        ramField.setMaxLength(4);
        ramField.setValue("512");
        addRenderableWidget(ramField);

        isoField = new EditBox(font, left, top + 66, formWidth, 20,
                Component.literal("ISO file name"));
        isoField.setMaxLength(128);
        addRenderableWidget(isoField);

        addRenderableWidget(Button.builder(Component.literal("Create VM"), button -> createVm())
                .bounds(left, top + 94, formWidth, 20).build());

        guestIdField = new EditBox(font, left, top + 150, formWidth, 20,
                Component.literal("Guest UUID"));
        guestIdField.setMaxLength(36);
        addRenderableWidget(guestIdField);

        addRenderableWidget(Button.builder(Component.literal("Delete / Stop VM"), button -> deleteVm())
                .bounds(left, top + 178, (formWidth - 6) / 2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), button -> onClose())
                .bounds(left + (formWidth + 6) / 2, top + 178, (formWidth - 6) / 2, 20).build());
    }

    private void createVm() {
        try {
            int ramMiB = Integer.parseInt(ramField.getValue());
            VmControlPackets.requestCreate(ramMiB, isoField.getValue().trim());
            status = "VM creation request sent.";
        } catch (NumberFormatException exception) {
            status = "RAM must be a valid MiB value.";
        }
    }

    private void deleteVm() {
        try {
            VmControlPackets.requestClose(UUID.fromString(guestIdField.getValue().trim()));
            status = "VM stop and removal request sent.";
        } catch (IllegalArgumentException exception) {
            status = "Enter a valid guest UUID.";
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics, mouseX, mouseY, partialTick);
        super.render(graphics, mouseX, mouseY, partialTick);

        int center = width / 2;
        int formWidth = Math.min(360, width - 32);
        int left = center - formWidth / 2;
        int top = Math.max(82, height / 2 - 104);

        graphics.drawCenteredString(font, title, center, 22, 0xFFFFFF);
        graphics.drawString(font, "RAM (MiB)", left, top + 12, 0xA0A0A0);
        graphics.drawString(font, "ISO file name on the server", left, top + 54, 0xA0A0A0);
        graphics.drawString(font, "Guest UUID to delete / stop", left, top + 138, 0xA0A0A0);
        graphics.drawCenteredString(font, VmControlPackets.lastStatusOr(status),
                center, Math.min(height - 18, top + 214), 0xFFFFFF);
    }
}
