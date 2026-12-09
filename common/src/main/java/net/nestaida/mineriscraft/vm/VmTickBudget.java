package net.nestaida.mineriscraft.vm;

/**
 * Shared accounting for guest CPU, storage and network work.
 * The VM worker advances this budget in monotonic 50 ms intervals, independent
 * of Minecraft server ticks. Multiple CPU slices within one interval share it.
 */
public final class VmTickBudget {
    private final VmResourceLimits limits;
    private long currentTick = Long.MIN_VALUE;
    private long instructions;
    private long diskBytes;
    private long networkBytes;

    public VmTickBudget(VmResourceLimits limits) {
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
    }

    public synchronized void beginTick(long tick) {
        if (tick < 0 || (currentTick != Long.MIN_VALUE && tick < currentTick)) {
            throw new IllegalArgumentException("Accounting interval must be non-negative and monotonic.");
        }
        if (tick == currentTick) {
            return;
        }
        currentTick = tick;
        instructions = 0;
        diskBytes = 0;
        networkBytes = 0;
    }

    public synchronized boolean tryConsumeInstructions(long amount) {
        if (amount < 0 || amount > limits.maxInstructionsPerTick() - instructions) {
            return false;
        }
        instructions += amount;
        return true;
    }

    /** Releases an unused part of a previously reserved execution batch. */
    /** Records actual retired instructions, including Sedna's bounded trace overrun. */
    public synchronized void recordExecutedInstructions(long amount) {
        if (amount < 0) {
            throw new IllegalArgumentException("Executed instruction count must not be negative.");
        }
        instructions = Math.addExact(instructions, amount);
    }

    public synchronized boolean tryConsumeDiskBytes(long amount) {
        if (amount < 0 || amount > limits.maxDiskBytesPerTick() - diskBytes) {
            return false;
        }
        diskBytes += amount;
        return true;
    }

    public synchronized boolean tryConsumeNetworkBytes(long amount) {
        if (amount < 0 || amount > limits.maxNetworkBytesPerTick() - networkBytes) {
            return false;
        }
        networkBytes += amount;
        return true;
    }

    public synchronized long remainingInstructions() {
        return limits.maxInstructionsPerTick() - instructions;
    }

    public synchronized long remainingDiskBytes() {
        return limits.maxDiskBytesPerTick() - diskBytes;
    }

    public synchronized long remainingNetworkBytes() {
        return limits.maxNetworkBytesPerTick() - networkBytes;
    }
}
