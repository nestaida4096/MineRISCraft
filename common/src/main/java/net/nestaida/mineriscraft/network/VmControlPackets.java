package net.nestaida.mineriscraft.network;

import dev.architectury.networking.NetworkManager;
import dev.architectury.platform.Platform;
import dev.architectury.utils.Env;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.chat.Component;
import net.nestaida.mineriscraft.MineRISCraft;
import net.nestaida.mineriscraft.vm.VmRuntimeManager;
import net.nestaida.mineriscraft.vm.VmServerIntegration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Multiplayer VM control protocol. Clients send only RAM values, ISO file
 * names and guest UUIDs; they can never submit host filesystem paths.
 */
public final class VmControlPackets {
    private static final CustomPacketPayload.Type<CreateVmPayload> CREATE_VM =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "create_vm"));
    private static final CustomPacketPayload.Type<CloseVmPayload> CLOSE_VM =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "close_vm"));
    private static final CustomPacketPayload.Type<AttachIsoPayload> ATTACH_ISO =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "attach_iso"));
    private static final CustomPacketPayload.Type<DetachIsoPayload> DETACH_ISO =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "detach_iso"));
    private static final CustomPacketPayload.Type<KeyboardInputPayload> KEYBOARD_INPUT =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "keyboard_input"));
    private static final CustomPacketPayload.Type<PointerInputPayload> POINTER_INPUT =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "pointer_input"));
    private static final CustomPacketPayload.Type<ConsoleInputPayload> CONSOLE_INPUT =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "console_input"));
    private static final CustomPacketPayload.Type<PcmAudioPayload> PCM_AUDIO =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "pcm_audio"));
    private static final CustomPacketPayload.Type<FramebufferFramePayload> FRAMEBUFFER_FRAME =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "framebuffer_frame"));
    private static final CustomPacketPayload.Type<ConsoleOutputPayload> CONSOLE_OUTPUT =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "console_output"));
    private static final CustomPacketPayload.Type<ListVmsPayload> LIST_VMS =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "list_vms"));
    private static final CustomPacketPayload.Type<VmListPayload> VM_LIST =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "vm_list"));
    private static final CustomPacketPayload.Type<VmStatusPayload> VM_STATUS =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(MineRISCraft.MOD_ID, "vm_status"));

    private static final StreamCodec<RegistryFriendlyByteBuf, CreateVmPayload> CREATE_VM_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeVarInt(payload.ramMiB());
                        buffer.writeVarInt(payload.vcpuCount());
                        buffer.writeUtf(payload.profileName(), 32);
                        buffer.writeUtf(payload.isoFileName(), 128);
                    },
                    buffer -> new CreateVmPayload(
                            buffer.readVarInt(), buffer.readVarInt(), buffer.readUtf(32), buffer.readUtf(128)));

    private static final StreamCodec<RegistryFriendlyByteBuf, CloseVmPayload> CLOSE_VM_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                    },
                    buffer -> new CloseVmPayload(new UUID(buffer.readLong(), buffer.readLong())));

    private static final StreamCodec<RegistryFriendlyByteBuf, AttachIsoPayload> ATTACH_ISO_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeUtf(payload.isoFileName(), 128);
                    },
                    buffer -> new AttachIsoPayload(
                            new UUID(buffer.readLong(), buffer.readLong()), buffer.readUtf(128)));
    private static final StreamCodec<RegistryFriendlyByteBuf, DetachIsoPayload> DETACH_ISO_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                    },
                    buffer -> new DetachIsoPayload(new UUID(buffer.readLong(), buffer.readLong())));

    private static final StreamCodec<RegistryFriendlyByteBuf, KeyboardInputPayload> KEYBOARD_INPUT_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeVarInt(payload.keyCode());
                        buffer.writeBoolean(payload.pressed());
                    },
                    buffer -> new KeyboardInputPayload(new UUID(buffer.readLong(), buffer.readLong()),
                            buffer.readVarInt(), buffer.readBoolean()));
    private static final StreamCodec<RegistryFriendlyByteBuf, PointerInputPayload> POINTER_INPUT_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeVarInt(payload.x());
                        buffer.writeVarInt(payload.y());
                        buffer.writeByte(payload.buttons());
                    },
                    buffer -> new PointerInputPayload(new UUID(buffer.readLong(), buffer.readLong()),
                            buffer.readVarInt(), buffer.readVarInt(), buffer.readUnsignedByte()));
    private static final StreamCodec<RegistryFriendlyByteBuf, ConsoleInputPayload> CONSOLE_INPUT_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeUtf(payload.text(), 256);
                    },
                    buffer -> new ConsoleInputPayload(new UUID(buffer.readLong(), buffer.readLong()), buffer.readUtf(256)));
    private static final StreamCodec<RegistryFriendlyByteBuf, PcmAudioPayload> PCM_AUDIO_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> buffer.writeByteArray(payload.pcm()),
                    buffer -> new PcmAudioPayload(buffer.readByteArray(12288)));
    private static final StreamCodec<RegistryFriendlyByteBuf, FramebufferFramePayload> FRAMEBUFFER_FRAME_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeByteArray(payload.png());
                    },
                    buffer -> new FramebufferFramePayload(new UUID(buffer.readLong(), buffer.readLong()),
                            buffer.readByteArray(1024 * 1024)));
    private static final StreamCodec<RegistryFriendlyByteBuf, ConsoleOutputPayload> CONSOLE_OUTPUT_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> {
                        buffer.writeLong(payload.guestId().getMostSignificantBits());
                        buffer.writeLong(payload.guestId().getLeastSignificantBits());
                        buffer.writeUtf(payload.text(), 1024);
                    },
                    buffer -> new ConsoleOutputPayload(new UUID(buffer.readLong(), buffer.readLong()), buffer.readUtf(1024)));
    private static final StreamCodec<RegistryFriendlyByteBuf, ListVmsPayload> LIST_VMS_CODEC =
            StreamCodec.unit(new ListVmsPayload());
    private static final StreamCodec<RegistryFriendlyByteBuf, VmListPayload> VM_LIST_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> buffer.writeUtf(payload.entries(), 4096),
                    buffer -> new VmListPayload(buffer.readUtf(4096)));

    private static final StreamCodec<RegistryFriendlyByteBuf, VmStatusPayload> VM_STATUS_CODEC =
            StreamCodec.of(
                    (buffer, payload) -> buffer.writeUtf(payload.message(), 256),
                    buffer -> new VmStatusPayload(buffer.readUtf(256)));

    private static boolean initialized;
    private static boolean clientInitialized;
    private static volatile String lastStatus = "";
    private static volatile String lastVmList = "";

    private VmControlPackets() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;

        // The client registers this payload together with its receiver in initializeClient().
        // Register it here only on a dedicated server, where no client receiver exists.
        if (Platform.getEnvironment() == Env.SERVER) {
            NetworkManager.registerS2CPayloadType(VM_STATUS, VM_STATUS_CODEC);
            NetworkManager.registerS2CPayloadType(VM_LIST, VM_LIST_CODEC);
            NetworkManager.registerS2CPayloadType(CONSOLE_OUTPUT, CONSOLE_OUTPUT_CODEC);
            NetworkManager.registerS2CPayloadType(FRAMEBUFFER_FRAME, FRAMEBUFFER_FRAME_CODEC);
            NetworkManager.registerS2CPayloadType(PCM_AUDIO, PCM_AUDIO_CODEC);
        }
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, ATTACH_ISO, ATTACH_ISO_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> attachIso(player, payload.guestId(), payload.isoFileName()));
        });
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, DETACH_ISO, DETACH_ISO_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> detachIso(player, payload.guestId()));
        });

        NetworkManager.registerReceiver(NetworkManager.Side.C2S, KEYBOARD_INPUT, KEYBOARD_INPUT_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> keyboardInput(player, payload.guestId(), payload.keyCode(), payload.pressed()));
        });
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, POINTER_INPUT, POINTER_INPUT_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> pointerInput(player, payload.guestId(), payload.x(), payload.y(), payload.buttons()));
        });
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, CONSOLE_INPUT, CONSOLE_INPUT_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> consoleInput(player, payload.guestId(), payload.text()));
        });
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, LIST_VMS, LIST_VMS_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> listVms(player));
        });

        NetworkManager.registerReceiver(NetworkManager.Side.C2S, CREATE_VM, CREATE_VM_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> createVm(player, payload.ramMiB(), payload.vcpuCount(),
                    payload.profileName(), payload.isoFileName()));
        });

        NetworkManager.registerReceiver(NetworkManager.Side.C2S, CLOSE_VM, CLOSE_VM_CODEC, (payload, context) -> {
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> closeVm(player, payload.guestId()));
        });
    }

    public static synchronized void initializeClient() {
        if (clientInitialized) {
            return;
        }
        clientInitialized = true;
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, VM_LIST, VM_LIST_CODEC,
                (payload, context) -> context.queue(() -> lastVmList = payload.entries()));
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, VM_STATUS, VM_STATUS_CODEC,
                (payload, context) -> context.queue(() -> lastStatus = payload.message()));
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, PCM_AUDIO, PCM_AUDIO_CODEC,
                (payload, context) -> context.queue(() ->
                        net.nestaida.mineriscraft.client.VmPcmPlayback.submit(payload.pcm())));
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, FRAMEBUFFER_FRAME, FRAMEBUFFER_FRAME_CODEC,
                (payload, context) -> context.queue(() ->
                        net.nestaida.mineriscraft.client.VmThumbnailCache.accept(payload.guestId(), payload.png())));
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, CONSOLE_OUTPUT, CONSOLE_OUTPUT_CODEC,
                (payload, context) -> context.queue(() ->
                        net.nestaida.mineriscraft.client.VmConsoleBuffer.append(payload.guestId(), payload.text())));
    }

    public static void requestKeyboardInput(UUID guestId, int keyCode, boolean pressed) {
        if (guestId != null && keyCode >= 0 && keyCode <= 0x2ff) {
            NetworkManager.sendToServer(new KeyboardInputPayload(guestId, keyCode, pressed));
        }
    }

    public static void requestPointerInput(UUID guestId, int x, int y, int buttons) {
        if (guestId != null && x >= 0 && x < 640 && y >= 0 && y < 480 && buttons >= 0 && buttons <= 7) {
            NetworkManager.sendToServer(new PointerInputPayload(guestId, x, y, buttons));
        }
    }

    public static void requestConsoleInput(UUID guestId, String text) {
        if (guestId != null && text != null && !text.isBlank() && text.length() <= 256) {
            NetworkManager.sendToServer(new ConsoleInputPayload(guestId, text));
        }
    }

    public static void pollAudio(MinecraftServer server) {
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) return;
        for (VmRuntimeManager.GuestHandle handle : state.manager().listHandles()) {
            ServerPlayer owner = server.getPlayerList().getPlayer(handle.ownerId());
            if (owner == null) continue;
            int queued = Math.min(state.worker().queuedAudioBytes(handle.id()), 12288);
            queued -= queued % 4;
            if (queued <= 0 || !state.manager().tryConsumeNetworkBytes(queued)) continue;
            byte[] pcm = state.worker().drainAudio(handle.id(), queued);
            if (pcm.length > 0) NetworkManager.sendToPlayer(owner, new PcmAudioPayload(pcm));
        }
    }

    public static void pollFramebuffer(MinecraftServer server, long tick) {
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) return;
        for (VmRuntimeManager.GuestHandle handle : state.manager().listHandles()) {
            ServerPlayer owner = server.getPlayerList().getPlayer(handle.ownerId());
            if (owner == null) continue;
            byte[] png = state.worker().takeFramebuffer(handle.id());
            if (png.length == 0 || png.length > 1024 * 1024
                    || !state.manager().tryConsumeNetworkBytes(png.length)) continue;
            NetworkManager.sendToPlayer(owner, new FramebufferFramePayload(handle.id(), png));
        }
    }

    public static void pollConsoleOutput(MinecraftServer server, long tick) {
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) return;
        for (VmRuntimeManager.GuestHandle handle : state.manager().listHandles()) {
            ServerPlayer owner = server.getPlayerList().getPlayer(handle.ownerId());
            if (owner == null) continue;
            int queued = Math.min(state.worker().queuedSerialBytes(handle.id()), 256);
            if (queued <= 0 || !state.manager().tryConsumeNetworkBytes(queued)) continue;
            byte[] bytes = state.worker().drainSerial(handle.id(), queued);
            if (bytes.length > 0) {
                NetworkManager.sendToPlayer(owner, new ConsoleOutputPayload(handle.id(),
                        new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
            }
        }
    }

    public static void requestList() {
        NetworkManager.sendToServer(new ListVmsPayload());
    }

    public static void requestAttachIso(UUID guestId, String isoFileName) {
        NetworkManager.sendToServer(new AttachIsoPayload(guestId, isoFileName));
    }

    public static void requestDetachIso(UUID guestId) {
        NetworkManager.sendToServer(new DetachIsoPayload(guestId));
    }

    public static String lastVmList() {
        return lastVmList;
    }

    public static String lastStatusOr(String fallback) {
        String value = lastStatus;
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void report(ServerPlayer player, String message) {
        String boundedMessage = message == null ? "MineRISCraft request failed."
                : message.substring(0, Math.min(message.length(), 256));
        player.sendSystemMessage(Component.literal(boundedMessage));
        NetworkManager.sendToPlayer(player, new VmStatusPayload(boundedMessage));
    }

    /** Client entry point for the create-VM control packet. */
    public static void requestCreate(int ramMiB, String isoFileName) {
        requestCreate(ramMiB, 1, "default", isoFileName);
    }

    public static void requestCreate(int ramMiB, String profileName, String isoFileName) {
        requestCreate(ramMiB, 1, profileName, isoFileName);
    }

    public static void requestCreate(int ramMiB, int vcpuCount, String profileName, String isoFileName) {
        if (vcpuCount < 1 || vcpuCount > 4) {
            lastStatus = "Guest vCPU count must be between 1 and 4.";
            return;
        }
        if (profileName == null || !profileName.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) {
            lastStatus = "VM profile name must be 1-32 ASCII letters, digits, dots, underscores or hyphens.";
            return;
        }
        NetworkManager.sendToServer(new CreateVmPayload(ramMiB, vcpuCount, profileName, isoFileName));
    }

    /** Client entry point for the close-VM control packet. */
    public static void requestClose(UUID guestId) {
        NetworkManager.sendToServer(new CloseVmPayload(guestId));
    }

    private static void listVms(net.minecraft.world.entity.player.Player player) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            report(serverPlayer, "MineRISCraft server runtime is not available.");
            return;
        }
        boolean operator = server.getPlayerList().isOp(serverPlayer.getGameProfile());
        StringBuilder entries = new StringBuilder();
        for (VmRuntimeManager.GuestHandle handle : state.manager().listHandles()) {
            if (!operator && !handle.ownerId().equals(serverPlayer.getUUID())) {
                continue;
            }
            VmRuntimeManager.GuestInfo info = state.manager().getGuestInfo(handle.id()).orElse(null);
            if (info == null) {
                continue;
            }
            if (entries.length() > 0) {
                entries.append('\n');
            }
            entries.append(handle.id()).append('|')
                    .append(handle.ramMiB()).append('|')
                    .append(info.halted() ? "HALTED" : "RUNNING").append('|')
                    .append(Long.toUnsignedString(info.programCounter(), 16)).append('|')
                    .append(info.instructionsRetired()).append('|')
                    .append(info.uptimeSeconds()).append('|')
                    .append(info.firmwareInstalled() ? "FW" : "NO-FW").append('|')
                    .append(info.isoAttached() ? "ISO" : "NO-ISO").append('|')
                    .append(info.networkAttached() ? "NET" : "NO-NET").append('|')
                    .append("UART@0x10000000/IRQ10").append('|')
                    .append(info.isoAttached() ? "VIRTIO-BLOCK@0x10001000/IRQ1" : "NO-BLOCK").append('|')
                    .append(info.networkAttached() ? "VIRTIO-NET@0x10002000/IRQ2" : "NO-NET-DEVICE").append('|')
                    .append(info.firmwareInstalled() ? "PFLASH@0x20000000+0x02000000" : "NO-PFLASH").append('|')
                    .append(info.keyboardAttached() ? "VIRTIO-KEYBOARD@0x10003000/IRQ3" : "NO-KEYBOARD").append('|')
                    .append(info.framebufferAttached() ? "FRAMEBUFFER@0x30000000/640x480/XRGB8888" : "NO-FRAMEBUFFER").append('|')
                    .append(info.audioAttached() ? "PCM@0x10005000/S16LE/48kHz/stereo" : "NO-AUDIO").append('|')
                    .append(handle.vcpuCount());
        }
        String value = entries.length() == 0 ? "No virtual machines are registered." : entries.toString();
        NetworkManager.sendToPlayer(serverPlayer,
                new VmListPayload(value.substring(0, Math.min(value.length(), 4096))));
    }

    private static void keyboardInput(net.minecraft.world.entity.player.Player player,
                                      UUID guestId, int keyCode, boolean pressed) {
        if (!(player instanceof ServerPlayer serverPlayer) || keyCode < 0 || keyCode > 0x2ff) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            return;
        }
        VmRuntimeManager.GuestHandle guest = state.manager().getHandle(guestId).orElse(null);
        if (guest == null || (!server.getPlayerList().isOp(serverPlayer.getGameProfile())
                && !guest.ownerId().equals(serverPlayer.getUUID()))) {
            return;
        }
        state.manager().sendKeyboardEvent(guestId, keyCode, pressed);
    }

    private static void pointerInput(net.minecraft.world.entity.player.Player player,
                                     UUID guestId, int x, int y, int buttons) {
        if (!(player instanceof ServerPlayer serverPlayer)
                || x < 0 || x >= 640 || y < 0 || y >= 480 || buttons < 0 || buttons > 7) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            return;
        }
        VmRuntimeManager.GuestHandle guest = state.manager().getHandle(guestId).orElse(null);
        if (guest == null || (!server.getPlayerList().isOp(serverPlayer.getGameProfile())
                && !guest.ownerId().equals(serverPlayer.getUUID()))) {
            return;
        }
        state.manager().sendPointerEvent(guestId, x, y, buttons);
    }

    private static void consoleInput(net.minecraft.world.entity.player.Player player,
                                     UUID guestId, String text) {
        if (!(player instanceof ServerPlayer serverPlayer) || text == null || text.length() > 256) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            return;
        }
        VmRuntimeManager.GuestHandle guest = state.manager().getHandle(guestId).orElse(null);
        if (guest == null) {
            report(serverPlayer, "MineRISCraft: VM not found.");
            return;
        }
        if (!server.getPlayerList().isOp(serverPlayer.getGameProfile())
                && !guest.ownerId().equals(serverPlayer.getUUID())) {
            report(serverPlayer, "MineRISCraft: You do not own this VM.");
            return;
        }
        byte[] input = (text + "\r").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (input.length > 257 || !state.manager().writeSerialInput(guestId, input)) {
            report(serverPlayer, "MineRISCraft: UART input buffer is not ready.");
        }
    }

    private static void attachIso(net.minecraft.world.entity.player.Player player,
                                   UUID guestId, String isoFileName) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            report(serverPlayer, "MineRISCraft server runtime is not available.");
            return;
        }
        Optional<VmRuntimeManager.GuestHandle> guest = state.manager().getHandle(guestId);
        if (guest.isEmpty()) {
            report(serverPlayer, "MineRISCraft: VM not found.");
            return;
        }
        if (!server.getPlayerList().isOp(serverPlayer.getGameProfile())
                && !guest.get().ownerId().equals(serverPlayer.getUUID())) {
            report(serverPlayer, "MineRISCraft: You do not own this VM.");
            return;
        }
        try {
            Path isoPath = resolveIso(state.isoDirectory(), isoFileName);
            if (!Files.isRegularFile(isoPath) || Files.size(isoPath) > state.config().maxIsoBytes()) {
                throw new IOException("ISO file is missing or exceeds the configured server limit.");
            }
            if (!state.manager().attachIso(guestId, isoPath, state.config().maxIsoBytes())) {
                report(serverPlayer, "MineRISCraft: ISO could not be attached.");
                return;
            }
            report(serverPlayer, "MineRISCraft: ISO attached to " + guestId + ".");
        } catch (IOException | RuntimeException exception) {
            report(serverPlayer, "MineRISCraft: " + exception.getMessage());
        }
    }

    private static void detachIso(net.minecraft.world.entity.player.Player player, UUID guestId) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            return;
        }
        Optional<VmRuntimeManager.GuestHandle> guest = state.manager().getHandle(guestId);
        if (guest.isEmpty()) {
            report(serverPlayer, "MineRISCraft: VM not found.");
            return;
        }
        if (!server.getPlayerList().isOp(serverPlayer.getGameProfile())
                && !guest.get().ownerId().equals(serverPlayer.getUUID())) {
            report(serverPlayer, "MineRISCraft: You do not own this VM.");
            return;
        }
        if (!state.manager().detachIso(guestId)) {
            report(serverPlayer, "MineRISCraft: ISO cannot be detached after guest firmware execution has started.");
            return;
        }
        report(serverPlayer, "MineRISCraft: ISO detached from " + guestId + ".");
    }

    private static void createVm(net.minecraft.world.entity.player.Player player,
                                 int ramMiB, int vcpuCount, String profileName, String isoFileName) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            report(serverPlayer, "MineRISCraft server runtime is not available.");
            return;
        }
        if (!state.config().enabled()) {
            report(serverPlayer, "MineRISCraft VM creation is disabled by the server administrator.");
            return;
        }
        int maxRamMiB = state.config().limits().maxGuestRamMiB();
        if (ramMiB < 64 || ramMiB > maxRamMiB || ramMiB % 64 != 0) {
            report(serverPlayer, "MineRISCraft: RAM must be 64–" + maxRamMiB + " MiB in 64 MiB increments.");
            return;
        }
        int maxGuestVcpus = state.config().limits().maxGuestVcpus();
        if (vcpuCount < 1 || vcpuCount > maxGuestVcpus) {
            report(serverPlayer, "MineRISCraft: vCPU count must be 1–" + maxGuestVcpus + ".");
            return;
        }
        if (state.config().requireOperator()
                && !server.getPlayerList().isOp(serverPlayer.getGameProfile())) {
            report(serverPlayer, "MineRISCraft VM creation requires operator permission.");
            return;
        }
        if (profileName == null || !profileName.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")) {
            report(serverPlayer, "MineRISCraft: VM profile name must be 1-32 ASCII letters, digits, dots, underscores or hyphens.");
            return;
        }

        Path isoPath = null;
        if (isoFileName != null && !isoFileName.isBlank()) {
            try {
                isoPath = resolveIso(state.isoDirectory(), isoFileName);
                if (!Files.isRegularFile(isoPath) || Files.size(isoPath) > state.config().maxIsoBytes()) {
                    throw new IOException("ISO file is missing or exceeds the 2 GiB server limit.");
                }
            } catch (IOException | RuntimeException exception) {
                report(serverPlayer, "MineRISCraft: " + exception.getMessage());
                return;
            }
        }

        VmRuntimeManager manager = state.manager();
        Optional<VmRuntimeManager.GuestHandle> created;
        try {
            created = manager.createPrepared(
                    serverPlayer.getUUID(),
                    ramMiB,
                    profileName,
                    state.firmwareDirectory(),
                    isoPath,
                    state.config().maxIsoBytes(),
                    vcpuCount);
        } catch (RuntimeException exception) {
            MineRISCraft.LOGGER.warn("Could not create MineRISCraft VM profile '{}' for {}.",
                    profileName, serverPlayer.getGameProfile().getName(), exception);
            report(serverPlayer, "MineRISCraft: VM creation failed: " + exception.getMessage());
            return;
        }
        if (created.isEmpty()) {
            report(serverPlayer, "MineRISCraft: VM, RAM or vCPU quota reached.");
            return;
        }

        VmRuntimeManager.GuestHandle guest = created.get();
        report(serverPlayer,
                "MineRISCraft VM created: " + guest.id() + " (" + guest.ramMiB()
                        + " MiB RAM, " + guest.vcpuCount() + " vCPUs).");
    }

    private static Path resolveIso(Path isoDirectory, String fileName) throws IOException {
        if (fileName == null || fileName.isBlank() || fileName.length() > 128
                || fileName.equals(".") || fileName.equals("..")
                || fileName.contains("/") || fileName.contains("\\")
                || fileName.contains(":")) {
            throw new IOException("Select an ISO by its file name only.");
        }
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".iso")) {
            throw new IOException("Only .iso files are accepted.");
        }
        Path root = isoDirectory.toRealPath();
        Path candidate = root.resolve(fileName).normalize();
        if (!root.equals(candidate.getParent())) {
            throw new IOException("ISO path is outside the configured server image directory.");
        }
        Path realCandidate = candidate.toRealPath();
        if (!root.equals(realCandidate.getParent()) || !Files.isRegularFile(realCandidate)) {
            throw new IOException("ISO must be a regular file inside the configured server image directory.");
        }
        return realCandidate;
    }

    private static void closeVm(net.minecraft.world.entity.player.Player player, UUID guestId) {
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return;
        }
        MinecraftServer server = serverPlayer.serverLevel().getServer();
        VmServerIntegration.ServerState state = VmServerIntegration.get(server);
        if (state == null) {
            return;
        }

        VmRuntimeManager manager = state.manager();
        Optional<VmRuntimeManager.GuestHandle> guest = manager.getHandle(guestId);
        if (guest.isEmpty()) {
            report(serverPlayer, "MineRISCraft: VM not found.");
            return;
        }
        boolean operator = server.getPlayerList().isOp(serverPlayer.getGameProfile());
        if (!operator && !guest.get().ownerId().equals(serverPlayer.getUUID())) {
            report(serverPlayer, "MineRISCraft: You do not own this VM.");
            return;
        }
        try {
            manager.closeGuest(guestId);
            report(serverPlayer, "MineRISCraft VM stopped: " + guestId);
        } catch (RuntimeException exception) {
            MineRISCraft.LOGGER.error("Could not cleanly stop MineRISCraft VM {}.", guestId, exception);
            report(serverPlayer, "MineRISCraft: VM shutdown reported an error: "
                    + exception.getMessage());
        }
    }

    private record AttachIsoPayload(UUID guestId, String isoFileName) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ATTACH_ISO;
        }
    }

    private record DetachIsoPayload(UUID guestId) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return DETACH_ISO;
        }
    }

    private record KeyboardInputPayload(UUID guestId, int keyCode, boolean pressed) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return KEYBOARD_INPUT;
        }
    }

    private record PointerInputPayload(UUID guestId, int x, int y, int buttons) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return POINTER_INPUT;
        }
    }

    private record PcmAudioPayload(byte[] pcm) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return PCM_AUDIO;
        }
    }

    private record FramebufferFramePayload(UUID guestId, byte[] png) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return FRAMEBUFFER_FRAME;
        }
    }

    private record ConsoleInputPayload(UUID guestId, String text) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CONSOLE_INPUT;
        }
    }

    private record ConsoleOutputPayload(UUID guestId, String text) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CONSOLE_OUTPUT;
        }
    }

    private record ListVmsPayload() implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return LIST_VMS;
        }
    }

    private record VmListPayload(String entries) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return VM_LIST;
        }
    }

    private record CreateVmPayload(int ramMiB, int vcpuCount,
                                   String profileName, String isoFileName) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CREATE_VM;
        }
    }

    private record CloseVmPayload(UUID guestId) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return CLOSE_VM;
        }
    }

    private record VmStatusPayload(String message) implements CustomPacketPayload {
        @Override
        public Type<? extends CustomPacketPayload> type() {
            return VM_STATUS;
        }
    }
}
