package net.nestaida.mineriscraft.network;

import dev.architectury.networking.NetworkManager;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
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
    private static final ResourceLocation CREATE_VM =
            new ResourceLocation(MineRISCraft.MOD_ID, "create_vm");
    private static final ResourceLocation CLOSE_VM =
            new ResourceLocation(MineRISCraft.MOD_ID, "close_vm");
    private static final ResourceLocation VM_STATUS =
            new ResourceLocation(MineRISCraft.MOD_ID, "vm_status");

    private static boolean initialized;
    private static boolean clientInitialized;
    private static volatile String lastStatus = "";

    private VmControlPackets() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;

        NetworkManager.registerReceiver(NetworkManager.Side.C2S, CREATE_VM, (buffer, context) -> {
            int ramMiB = buffer.readVarInt();
            String isoName = buffer.readUtf(128);
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> createVm(player, ramMiB, isoName));
        });

        NetworkManager.registerReceiver(NetworkManager.Side.C2S, CLOSE_VM, (buffer, context) -> {
            UUID guestId = new UUID(buffer.readLong(), buffer.readLong());
            net.minecraft.world.entity.player.Player player = context.getPlayer();
            context.queue(() -> closeVm(player, guestId));
        });
    }


    public static synchronized void initializeClient() {
        if (clientInitialized) {
            return;
        }
        clientInitialized = true;
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, VM_STATUS, (buffer, context) -> {
            String message = buffer.readUtf(256);
            context.queue(() -> lastStatus = message);
        });
    }

    public static String lastStatusOr(String fallback) {
        String value = lastStatus;
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void report(ServerPlayer player, String message) {
        String boundedMessage = message == null ? "MineRISCraft request failed."
                : message.substring(0, Math.min(message.length(), 256));
        player.sendSystemMessage(Component.literal(boundedMessage));
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        buffer.writeUtf(boundedMessage, 256);
        NetworkManager.sendToPlayer(player, VM_STATUS, buffer);
    }

    /** Client entry point for the create-VM control packet. */
    public static void requestCreate(int ramMiB, String isoFileName) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        buffer.writeVarInt(ramMiB);
        buffer.writeUtf(isoFileName, 128);
        NetworkManager.sendToServer(CREATE_VM, buffer);
    }

    /** Client entry point for the close-VM control packet. */
    public static void requestClose(UUID guestId) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        buffer.writeLong(guestId.getMostSignificantBits());
        buffer.writeLong(guestId.getLeastSignificantBits());
        NetworkManager.sendToServer(CLOSE_VM, buffer);
    }

    private static void createVm(net.minecraft.world.entity.player.Player player,
                                 int ramMiB, String isoFileName) {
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
        if (state.config().requireOperator()
                && !server.getPlayerList().isOp(serverPlayer.getGameProfile())) {
            report(serverPlayer, "MineRISCraft VM creation requires operator permission.");
            return;
        }

        Path isoPath;
        try {
            isoPath = resolveIso(state.isoDirectory(), isoFileName);
            if (!Files.isRegularFile(isoPath) || Files.size(isoPath) > state.config().maxIsoBytes()) {
                throw new IOException("ISO file is missing or exceeds the 2 GiB server limit.");
            }
        } catch (IOException | RuntimeException exception) {
            report(serverPlayer, "MineRISCraft: " + exception.getMessage());
            return;
        }

        VmRuntimeManager manager = state.manager();
        Optional<VmRuntimeManager.GuestHandle> created = manager.create(serverPlayer.getUUID(), ramMiB);
        if (created.isEmpty()) {
            report(serverPlayer, "MineRISCraft: VM quota or RAM limit reached.");
            return;
        }

        VmRuntimeManager.GuestHandle guest = created.get();
        try {
            manager.installFirmware(guest.id(), state.firmwareDirectory());
            manager.attachIso(guest.id(), isoPath, state.config().maxIsoBytes());
            report(serverPlayer,
                    "MineRISCraft VM created: " + guest.id() + " (" + guest.ramMiB() + " MiB RAM).");
        } catch (IOException | RuntimeException exception) {
            manager.closeGuest(guest.id());
            MineRISCraft.LOGGER.warn("Rejected MineRISCraft VM boot request from {}.", serverPlayer.getGameProfile().getName(), exception);
            report(serverPlayer, "MineRISCraft: VM boot setup failed: " + exception.getMessage());
        }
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
        manager.closeGuest(guestId);
        report(serverPlayer, "MineRISCraft VM stopped: " + guestId);
    }
}
