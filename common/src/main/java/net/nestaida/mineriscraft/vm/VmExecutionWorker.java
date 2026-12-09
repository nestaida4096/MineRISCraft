package net.nestaida.mineriscraft.vm;

import net.nestaida.mineriscraft.MineRISCraft;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs bounded guest CPU slices independently of Minecraft's tick loop.
 *
 * <p>Twenty slices share one 50 ms accounting interval. The VM budget is
 * therefore still bounded to the configured per-tick instruction, disk and
 * network ceilings, while Minecraft server stalls no longer pause guest CPU
 * execution.</p>
 */
public final class VmExecutionWorker implements AutoCloseable {
    private static final long ACCOUNTING_INTERVAL_NANOS = 50_000_000L;
    private static final long SLICE_DELAY_NANOS = 2_500_000L;

    private final VmRuntimeManager manager;
    private final long maximumInstructionsPerSlice;
    private final long startedAtNanos = System.nanoTime();
    private final ScheduledExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    public VmExecutionWorker(VmRuntimeManager manager, VmResourceLimits limits) {
        this.manager = Objects.requireNonNull(manager, "manager");
        Objects.requireNonNull(limits, "limits");
        maximumInstructionsPerSlice = Math.max(1L, limits.maxInstructionsPerTick() / 20L);
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "MineRISCraft-VM-CPU");
            thread.setDaemon(true);
            return thread;
        };
        executor = Executors.newSingleThreadScheduledExecutor(factory);
        executor.scheduleWithFixedDelay(this::runSlice, 0L,
                SLICE_DELAY_NANOS, TimeUnit.NANOSECONDS);
    }

    private void runSlice() {
        if (closed.get()) {
            return;
        }
        long interval = Math.max(0L, (System.nanoTime() - startedAtNanos)
                / ACCOUNTING_INTERVAL_NANOS);
        try {
            manager.tick(interval, maximumInstructionsPerSlice);
        } catch (RuntimeException exception) {
            MineRISCraft.LOGGER.error("MineRISCraft background VM execution slice failed.", exception);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(2L, TimeUnit.SECONDS)) {
                MineRISCraft.LOGGER.warn("MineRISCraft VM worker did not stop within two seconds.");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            MineRISCraft.LOGGER.warn("Interrupted while stopping the MineRISCraft VM worker.");
        }
    }
}
