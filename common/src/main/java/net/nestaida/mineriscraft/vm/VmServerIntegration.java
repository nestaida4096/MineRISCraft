package net.nestaida.mineriscraft.vm;

import dev.architectury.event.events.common.LifecycleEvent;
import dev.architectury.event.events.common.TickEvent;
import net.minecraft.server.MinecraftServer;
import net.nestaida.mineriscraft.MineRISCraft;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.WeakHashMap;

/** Owns one VM runtime per logical Minecraft server. */
public final class VmServerIntegration {
    private static final Map<MinecraftServer, ServerState> SERVERS = new WeakHashMap<>();
    private static boolean initialized;

    private VmServerIntegration() {
    }

    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;
        LifecycleEvent.SERVER_BEFORE_START.register(VmServerIntegration::onServerStart);
        TickEvent.SERVER_POST.register(VmServerIntegration::onServerTick);
        LifecycleEvent.SERVER_STOPPING.register(VmServerIntegration::onServerStopping);
    }

    private static void onServerStart(MinecraftServer server) {
        Path configRoot = server.getServerDirectory().resolve("config").resolve("mineriscraft");
        Path firmwareDirectory = configRoot.resolve("firmware");
        Path isoDirectory = configRoot.resolve("isos");
        Path configFile = configRoot.resolve("server.properties");
        try {
            Files.createDirectories(firmwareDirectory);
            Files.createDirectories(isoDirectory);
        } catch (IOException exception) {
            MineRISCraft.LOGGER.error("Could not create MineRISCraft server data directories.", exception);
        }

        VmServerConfig config;
        try {
            config = VmServerConfig.loadOrCreate(configFile);
        } catch (IOException exception) {
            MineRISCraft.LOGGER.error("Invalid MineRISCraft server configuration; VM creation is disabled.", exception);
            config = VmServerConfig.disabledDefaults();
        }

        synchronized (SERVERS) {
            VmRuntimeManager manager = new VmRuntimeManager(
                    config.limits(), configRoot.resolve("vm-data"));
            VmExecutionWorker worker = new VmExecutionWorker(manager, config.limits());
            SERVERS.put(server, new ServerState(
                    manager, worker, firmwareDirectory, isoDirectory, config));
        }
        MineRISCraft.LOGGER.info("MineRISCraft VM runtime attached to the dedicated/integrated server.");
    }

    private static void onServerTick(MinecraftServer server) {
        ServerState state = get(server);
        if (state == null) {
            return;
        }
        state.tick++;
        try {
            net.nestaida.mineriscraft.network.VmControlPackets.pollConsoleOutput(server, state.tick);
            net.nestaida.mineriscraft.network.VmControlPackets.pollFramebuffer(server, state.tick);
            net.nestaida.mineriscraft.network.VmControlPackets.pollAudio(server);
        } catch (RuntimeException exception) {
            MineRISCraft.LOGGER.error("MineRISCraft VM scheduler failed during server tick {}.", state.tick, exception);
        }
    }

    private static void onServerStopping(MinecraftServer server) {
        ServerState state;
        synchronized (SERVERS) {
            state = SERVERS.remove(server);
        }
        if (state != null) {
            try {
                state.worker.close();
            } catch (RuntimeException exception) {
                MineRISCraft.LOGGER.error("Failed to stop the MineRISCraft VM worker.", exception);
            }
            try {
                state.manager.close();
            } catch (RuntimeException exception) {
                MineRISCraft.LOGGER.error(
                        "Failed to close MineRISCraft VMs or persist their UEFI variables.", exception);
            }
        }
    }

    public static ServerState get(MinecraftServer server) {
        synchronized (SERVERS) {
            return SERVERS.get(server);
        }
    }

    public static final class ServerState {
        private final VmRuntimeManager manager;
        private final VmExecutionWorker worker;
        private final Path firmwareDirectory;
        private final Path isoDirectory;
        private final VmServerConfig config;
        private long tick;

        private ServerState(VmRuntimeManager manager, VmExecutionWorker worker,
                            Path firmwareDirectory, Path isoDirectory, VmServerConfig config) {
            this.manager = manager;
            this.worker = worker;
            this.firmwareDirectory = firmwareDirectory;
            this.isoDirectory = isoDirectory;
            this.config = config;
        }

        public VmRuntimeManager manager() {
            return manager;
        }

        public VmExecutionWorker worker() {
            return worker;
        }

        public Path firmwareDirectory() {
            return firmwareDirectory;
        }

        public Path isoDirectory() {
            return isoDirectory;
        }

        public VmServerConfig config() {
            return config;
        }
    }
}
