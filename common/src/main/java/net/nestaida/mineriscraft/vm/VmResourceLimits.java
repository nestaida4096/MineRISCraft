package net.nestaida.mineriscraft.vm;

/**
 * Hard resource ceilings for guest VMs. Execution, storage, network and vCPU
 * schedulers must enforce these values at their respective boundaries.
 * The *PerTick fields are retained for config compatibility; the VM worker
 * applies them to each 50 ms accounting interval rather than a game tick.
 */
public record VmResourceLimits(
        int maxActiveVms,
        int maxVmsPerOwner,
        int maxGuestRamMiB,
        int maxTotalGuestRamMiB,
        long maxInstructionsPerTick,
        long maxDiskBytesPerTick,
        long maxNetworkBytesPerTick,
        int maxGuestVcpus,
        int maxTotalGuestVcpus) {

    /** Backwards-compatible constructor for callers that still use one vCPU per guest. */
    public VmResourceLimits(int maxActiveVms, int maxVmsPerOwner,
                            int maxGuestRamMiB, int maxTotalGuestRamMiB,
                            long maxInstructionsPerTick, long maxDiskBytesPerTick,
                            long maxNetworkBytesPerTick) {
        this(maxActiveVms, maxVmsPerOwner, maxGuestRamMiB, maxTotalGuestRamMiB,
                maxInstructionsPerTick, maxDiskBytesPerTick, maxNetworkBytesPerTick, 1, 1);
    }

    public VmResourceLimits {
        if (maxActiveVms < 1 || maxVmsPerOwner < 1
                || maxGuestRamMiB < 1 || maxTotalGuestRamMiB < maxGuestRamMiB
                || maxInstructionsPerTick < 1 || maxDiskBytesPerTick < 1
                || maxNetworkBytesPerTick < 1
                || maxGuestVcpus < 1 || maxTotalGuestVcpus < maxGuestVcpus) {
            throw new IllegalArgumentException("All VM limits must be positive and internally consistent.");
        }
    }

    /**
     * High-throughput defaults for a single guest on a dedicated execution worker.
     * Native execution is still opt-in and single-vCPU until SMP coherence is validated.
     */
    public static VmResourceLimits multiplayerDefaults() {
        return new VmResourceLimits(1, 1, 512, 512,
                Long.MAX_VALUE, 2L * 1024 * 1024, 256L * 1024, 4, 4);
    }
}
