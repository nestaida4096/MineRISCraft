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
    private EditBox consoleInputField;
    private String status = "Select a VM to inspect its details.";
    private UUID selectedVm;
    private boolean keyboardCaptureEnabled;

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
        VmControlPackets.requestList();

        int navWidth = Math.min(150, Math.max(82, (width - 24) / Math.max(1, definition.tabs().size())));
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

        int formWidth = Math.min(320, Math.max(190, width / 3));
        int formLeft = width >= 680 ? width / 2 + 18 : (width - formWidth) / 2;
        formWidth = Math.min(formWidth, width - formLeft - 12);
        int top = 112;

        ramField = new EditBox(font, formLeft, top + 24, formWidth, 20,
                Component.literal("Guest RAM MiB"));
        ramField.setMaxLength(4);
        ramField.setValue("512");
        addRenderableWidget(ramField);

        isoField = new EditBox(font, formLeft, top + 66, formWidth, 20,
                Component.literal("ISO file name"));
        isoField.setMaxLength(128);
        addRenderableWidget(isoField);

        addRenderableWidget(Button.builder(Component.literal("Create VM"), button -> createVm())
                .bounds(formLeft, top + 94, formWidth, 20).build());

        guestIdField = new EditBox(font, formLeft, top + 150, formWidth, 20,
                Component.literal("Guest UUID"));
        guestIdField.setMaxLength(36);
        addRenderableWidget(guestIdField);

        addRenderableWidget(Button.builder(Component.literal("Delete / Stop VM"), button -> deleteVm())
                .bounds(formLeft, top + 178, (formWidth - 6) / 2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Refresh"), button -> {
                    VmControlPackets.requestList();
                    status = "VM list refresh requested.";
                })
                .bounds(formLeft + (formWidth + 6) / 2, top + 178, (formWidth - 6) / 2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Attach ISO"), button -> attachIso())
                .bounds(formLeft, top + 208, (formWidth - 6) / 2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Eject ISO"), button -> detachIso())
                .bounds(formLeft + (formWidth + 6) / 2, top + 208, (formWidth - 6) / 2, 20).build());
        int consoleY = Math.max(top + 238, height - 56);
        consoleInputField = new EditBox(font, 18, consoleY, Math.max(100, width - 112), 20,
                Component.literal("UART console input"));
        consoleInputField.setMaxLength(256);
        addRenderableWidget(consoleInputField);
        addRenderableWidget(Button.builder(Component.literal("Send"), button -> sendConsoleInput())
                .bounds(width - 86, consoleY, 68, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Keyboard: Off"), button -> {
                    keyboardCaptureEnabled = !keyboardCaptureEnabled;
                    button.setMessage(Component.literal(keyboardCaptureEnabled ? "Keyboard: On" : "Keyboard: Off"));
                    status = keyboardCaptureEnabled
                            ? "Keyboard input is captured for the selected VM."
                            : "Keyboard capture is disabled.";
                })
                .bounds(width - 178, consoleY, 86, 20).build());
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

    private UUID selectedOrEnteredVm() {
        String value = guestIdField.getValue().trim();
        return value.isBlank() ? selectedVm : UUID.fromString(value);
    }

    private void attachIso() {
        try {
            UUID guestId = selectedOrEnteredVm();
            if (guestId == null) {
                status = "Select a VM first.";
                return;
            }
            VmControlPackets.requestAttachIso(guestId, isoField.getValue().trim());
            status = "ISO attach request sent.";
        } catch (IllegalArgumentException exception) {
            status = "Enter or select a valid guest UUID.";
        }
    }

    private void detachIso() {
        UUID guestId = selectedVm;
        if (guestId == null) {
            status = "Select a VM first.";
            return;
        }
        VmControlPackets.requestDetachIso(guestId);
        status = "ISO eject request sent.";
    }

    private void sendConsoleInput() {
        if (selectedVm == null) {
            status = "Select a VM before sending UART input.";
            return;
        }
        String value = consoleInputField.getValue();
        if (value.isBlank()) {
            return;
        }
        VmControlPackets.requestConsoleInput(selectedVm, value);
        consoleInputField.setValue("");
        status = "UART input sent to " + selectedVm;
    }

    private void deleteVm() {
        try {
            UUID guestId = selectedOrEnteredVm();
            if (guestId == null) {
                status = "Select a VM first.";
                return;
            }
            VmControlPackets.requestClose(guestId);
            status = "VM stop and removal request sent.";
        } catch (IllegalArgumentException exception) {
            status = "Enter a valid guest UUID.";
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics, mouseX, mouseY, partialTick);
        super.render(graphics, mouseX, mouseY, partialTick);

        graphics.drawCenteredString(font, title, width / 2, 22, 0xFFFFFF);
        int listLeft = 18;
        int listWidth = Math.max(180, width >= 680 ? width / 2 - 42 : width - 36);
        graphics.drawString(font, "Registered virtual machines", listLeft, 88, 0xFFFFFF);
        graphics.fill(listLeft, 103, listLeft + listWidth, 104, 0xFF707070);

        String list = VmControlPackets.lastVmList();
        if (list == null || list.isBlank()) {
            graphics.drawString(font, "Waiting for server VM list...", listLeft, 116, 0xA0A0A0);
        } else {
            String[] entries = list.split("\\n");
            int y = 116;
            for (int i = 0; i < entries.length && i < 7; i++) {
                String[] fields = entries[i].split("\\|", -1);
                if (fields.length >= 9) {
                    graphics.drawString(font, fields[2] + "  " + fields[1] + " MiB",
                            listLeft, y, fields[2].equals("RUNNING") ? 0x55FF55 : 0xAAAAAA);
                    graphics.drawString(font, fields[0], listLeft, y + 12, 0xD0D0D0);
                    graphics.drawString(font, "PC " + fields[3] + "  insn " + fields[4],
                            listLeft, y + 24, 0x909090);
                    graphics.drawString(font, "Uptime " + formatUptime(fields[5]) + "  "
                                    + fields[6] + "  " + fields[7] + "  " + fields[8],
                            listLeft, y + 34, 0x909090);
                    y += 48;
                } else {
                    graphics.drawString(font, entries[i], listLeft, y, 0xA0A0A0);
                    y += 16;
                }
            }
        }

        int formWidth = Math.min(320, Math.max(190, width / 3));
        int formLeft = width >= 680 ? width / 2 + 18 : (width - formWidth) / 2;
        int top = 112;
        graphics.drawString(font, "Create virtual machine", formLeft, top - 2, 0xFFFFFF);
        graphics.drawString(font, "RAM (MiB)", formLeft, top + 12, 0xA0A0A0);
        graphics.drawString(font, "ISO file name on the server", formLeft, top + 54, 0xA0A0A0);
        graphics.drawString(font, "Guest UUID to delete / stop", formLeft, top + 138, 0xA0A0A0);
        if (selectedVm != null) {
            net.minecraft.resources.ResourceLocation thumbnail = VmThumbnailCache.texture(selectedVm);
            if (thumbnail != null) {
                graphics.blit(thumbnail, formLeft + formWidth - 104, top + 238,
                        100, 75, 0.0f, 0.0f, 160, 120, 160, 120);
            } else {
                graphics.fill(formLeft + formWidth - 104, top + 238,
                        formLeft + formWidth - 4, top + 313, 0xFF202020);
                graphics.drawCenteredString(font, "No display signal",
                        formLeft + formWidth - 54, top + 270, 0xFFAAAAAA);
            }
            graphics.drawString(font, "Selected VM details", formLeft, top + 238, 0xFFFFFF);
            String[] selected = findSelectedEntry(VmControlPackets.lastVmList());
            if (selected != null && selected.length >= 9) {
                graphics.drawString(font, "UUID: " + selected[0], formLeft, top + 252, 0xD0D0D0);
                graphics.drawString(font, "State: " + selected[2] + " / RAM: " + selected[1] + " MiB",
                        formLeft, top + 264, 0xD0D0D0);
                graphics.drawString(font, "Uptime: " + formatUptime(selected[5]),
                        formLeft, top + 276, 0xD0D0D0);
                graphics.drawString(font, "Firmware: " + selected[6] + " / Disk: " + selected[7],
                        formLeft, top + 288, 0xD0D0D0);
                graphics.drawString(font, "Network: " + selected[8], formLeft, top + 300, 0xD0D0D0);
                if (selected.length >= 16) {
                    graphics.drawString(font, "Devices:", formLeft, top + 312, 0xFFFFFF);
                    graphics.drawString(font, selected[9] + " / " + selected[10],
                            formLeft, top + 324, 0x909090);
                    graphics.drawString(font, selected[11] + " / " + selected[12] + " / " + selected[13] + " / " + selected[14] + " / " + selected[15],
                            formLeft, top + 336, 0x909090);
                }
            } else {
                graphics.drawString(font, "VM details are no longer available.",
                        formLeft, top + 252, 0xA0A0A0);
            }
        }
        graphics.drawCenteredString(font, VmControlPackets.lastStatusOr(status),
                width / 2, Math.min(height - 12, top + 340), 0xFFFFFF);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int listLeft = 18;
        int listWidth = Math.max(180, width >= 680 ? width / 2 - 42 : width - 36);
        if (button == 0 && mouseX >= listLeft && mouseX <= listLeft + listWidth
                && mouseY >= 116 && mouseY < 116 + 7 * 48) {
            int row = (int) ((mouseY - 116) / 48);
            String[] lines = VmControlPackets.lastVmList().split("\\n");
            if (row >= 0 && row < lines.length) {
                String[] fields = lines[row].split("\\|", -1);
                if (fields.length >= 9) {
                    try {
                        selectedVm = UUID.fromString(fields[0]);
                        status = "Selected VM " + selectedVm;
                        return true;
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed server list entries.
                    }
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private String[] findSelectedEntry(String list) {
        if (list == null || selectedVm == null) {
            return null;
        }
        for (String line : list.split("\\n")) {
            String[] fields = line.split("\\|", -1);
            if (fields.length >= 9 && selectedVm.toString().equals(fields[0])) {
                return fields;
            }
        }
        return null;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (isTextFieldFocused() || !keyboardCaptureEnabled || selectedVm == null) {
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        int evdev = toEvdevKey(keyCode);
        if (selectedVm != null && evdev >= 0) {
            VmControlPackets.requestKeyboardInput(selectedVm, evdev, true);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
        if (consoleInputField != null && consoleInputField.isFocused()) {
            return super.keyReleased(keyCode, scanCode, modifiers);
        }
        int evdev = toEvdevKey(keyCode);
        if (selectedVm != null && evdev >= 0) {
            VmControlPackets.requestKeyboardInput(selectedVm, evdev, false);
            return true;
        }
        return super.keyReleased(keyCode, scanCode, modifiers);
    }

    private boolean isTextFieldFocused() {
        return (ramField != null && ramField.isFocused())
                || (isoField != null && isoField.isFocused())
                || (guestIdField != null && guestIdField.isFocused())
                || (consoleInputField != null && consoleInputField.isFocused());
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

    private static String formatUptime(String value) {
        try {
            long seconds = Long.parseLong(value);
            long hours = seconds / 3600;
            long minutes = (seconds % 3600) / 60;
            return hours + "h " + minutes + "m " + (seconds % 60) + "s";
        } catch (NumberFormatException ignored) {
            return "unknown";
        }
    }
}
