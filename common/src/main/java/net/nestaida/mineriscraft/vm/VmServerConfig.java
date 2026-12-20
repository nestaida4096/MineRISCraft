package net.nestaida.mineriscraft.vm;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;

/** Validated, server-local policy for VM creation and resource ceilings. */
public final class VmServerConfig {
    private final boolean enabled;
    private final boolean requireOperator;
    private final VmResourceLimits limits;
    private final long maxIsoBytes;

    public VmServerConfig(boolean enabled, boolean requireOperator,
                          VmResourceLimits limits, long maxIsoBytes) {
        this.limits = Objects.requireNonNull(limits, "limits");
        if (maxIsoBytes < 64L * 1024 * 1024 || maxIsoBytes > 8L * 1024 * 1024 * 1024) {
            throw new IllegalArgumentException("ISO size limit must be between 64 MiB and 8 GiB.");
        }
        if (limits.maxActiveVms() > 4 || limits.maxVmsPerOwner() > 2
                || limits.maxGuestRamMiB() < 64 || limits.maxGuestRamMiB() > 1024
                || limits.maxGuestRamMiB() % 64 != 0
                || limits.maxTotalGuestRamMiB() > 2048
                || limits.maxTotalGuestRamMiB() % 64 != 0
                || limits.maxGuestVcpus() > 4 || limits.maxTotalGuestVcpus() > 16
                || limits.maxDiskBytesPerTick() > 8L * 1024 * 1024
                || limits.maxNetworkBytesPerTick() > 2L * 1024 * 1024) {
            throw new IllegalArgumentException("Configured VM limits exceed MineRISCraft's hard safety ceilings.");
        }
        this.enabled = enabled;
        this.requireOperator = requireOperator;
        this.maxIsoBytes = maxIsoBytes;
    }

    public static VmServerConfig defaults() {
        return new VmServerConfig(true, true, VmResourceLimits.multiplayerDefaults(),
                2L * 1024 * 1024 * 1024);
    }

    public static VmServerConfig disabledDefaults() {
        VmServerConfig defaults = defaults();
        return new VmServerConfig(false, true, defaults.limits, defaults.maxIsoBytes);
    }

    public static VmServerConfig loadOrCreate(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            VmServerConfig defaults = defaults();
            defaults.save(path);
            return defaults;
        }

        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        }

        try {
            int maxActiveVms = integer(properties, "maxActiveVms", 1);
            int maxVmsPerOwner = integer(properties, "maxVmsPerOwner", 1);
            int maxGuestRamMiB = integer(properties, "maxGuestRamMiB", 512);
            int maxTotalGuestRamMiB = integer(properties, "maxTotalGuestRamMiB", 512);
            int maxGuestVcpus = integer(properties, "maxGuestVcpus", 4);
            int maxTotalGuestVcpus = integer(properties, "maxTotalGuestVcpus", 4);
            long maxDiskBytesPerTick = longValue(properties, "maxDiskBytesPerTick", 2L * 1024 * 1024);
            long maxNetworkBytesPerTick = longValue(properties, "maxNetworkBytesPerTick", 256L * 1024);
            long maxIsoBytes = longValue(properties, "maxIsoBytes", 2L * 1024 * 1024 * 1024);

            return new VmServerConfig(
                    booleanValue(properties, "enabled", true),
                    booleanValue(properties, "requireOperator", true),
                    new VmResourceLimits(maxActiveVms, maxVmsPerOwner, maxGuestRamMiB,
                            maxTotalGuestRamMiB, Long.MAX_VALUE,
                            maxDiskBytesPerTick, maxNetworkBytesPerTick,
                            maxGuestVcpus, maxTotalGuestVcpus),
                    maxIsoBytes);
        } catch (IllegalArgumentException exception) {
            throw new IOException("Invalid MineRISCraft server.properties: " + exception.getMessage(), exception);
        }
    }

    public void save(Path path) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("enabled", Boolean.toString(enabled));
        properties.setProperty("requireOperator", Boolean.toString(requireOperator));
        properties.setProperty("maxActiveVms", Integer.toString(limits.maxActiveVms()));
        properties.setProperty("maxVmsPerOwner", Integer.toString(limits.maxVmsPerOwner()));
        properties.setProperty("maxGuestRamMiB", Integer.toString(limits.maxGuestRamMiB()));
        properties.setProperty("maxTotalGuestRamMiB", Integer.toString(limits.maxTotalGuestRamMiB()));
        properties.setProperty("maxGuestVcpus", Integer.toString(limits.maxGuestVcpus()));
        properties.setProperty("maxTotalGuestVcpus", Integer.toString(limits.maxTotalGuestVcpus()));
        properties.setProperty("maxDiskBytesPerTick", Long.toString(limits.maxDiskBytesPerTick()));
        properties.setProperty("maxNetworkBytesPerTick", Long.toString(limits.maxNetworkBytesPerTick()));
        properties.setProperty("maxIsoBytes", Long.toString(maxIsoBytes));
        try (Writer writer = Files.newBufferedWriter(path)) {
            properties.store(writer, "MineRISCraft server resource policy. Restart the server after changes.");
        }
    }

    private static boolean booleanValue(Properties properties, String key, boolean fallback) {
        String value = properties.getProperty(key, Boolean.toString(fallback)).trim();
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException(key + " must be true or false.");
        }
        return Boolean.parseBoolean(value);
    }

    private static int integer(Properties properties, String key, int fallback) {
        return Integer.parseInt(properties.getProperty(key, Integer.toString(fallback)).trim());
    }

    private static long longValue(Properties properties, String key, long fallback) {
        return Long.parseLong(properties.getProperty(key, Long.toString(fallback)).trim());
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean requireOperator() {
        return requireOperator;
    }

    public VmResourceLimits limits() {
        return limits;
    }

    public long maxIsoBytes() {
        return maxIsoBytes;
    }
}
