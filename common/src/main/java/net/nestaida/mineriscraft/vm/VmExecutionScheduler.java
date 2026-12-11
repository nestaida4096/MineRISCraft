package net.nestaida.mineriscraft.vm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded round-robin scheduler for guest CPUs. Each callback executes a batch
 * of instructions in the emulator's native run loop instead of single-stepping
 * through the debugger interface.
 */
public final class VmExecutionScheduler {
    private static final int MAX_INSTRUCTIONS_PER_GUEST_BATCH = 250_000;

    private final VmTickBudget budget;
    private final Map<UUID, Guest> guests = new LinkedHashMap<>();
    private int roundRobinCursor;
    private long totalTickNanos;
    private long totalExecutorNanos;
    private long measuredTicks;

    public VmExecutionScheduler(VmResourceLimits limits) {
        this.budget = new VmTickBudget(Objects.requireNonNull(limits, "limits"));
    }

    public boolean register(UUID guestId, InstructionExecutor executor) {
        Objects.requireNonNull(guestId, "guestId");
        Objects.requireNonNull(executor, "executor");
        if (guests.containsKey(guestId)) return false;
        guests.put(guestId, new Guest(guestId, executor));
        return true;
    }

    public boolean unregister(UUID guestId) {
        return guests.remove(guestId) != null;
    }

    public int guestCount() {
        return guests.size();
    }

    public VmTickBudget budget() {
        return budget;
    }

    public TickResult tick(long serverTick) {
        return tick(serverTick, Long.MAX_VALUE);
    }

    /** Runs fair, bounded batches while sharing the accounting interval budget. */
    public TickResult tick(long serverTick, long maximumInstructions) {
        if (maximumInstructions < 1) {
            throw new IllegalArgumentException("Maximum instructions per slice must be positive.");
        }
        long tickStarted = System.nanoTime();
        budget.beginTick(serverTick);
        if (guests.isEmpty()) {
            recordTick(tickStarted);
            return new TickResult(0, List.of(), List.of());
        }

        List<Guest> active = new ArrayList<>(guests.values());
        List<UUID> halted = new ArrayList<>();
        List<GuestFailure> failures = new ArrayList<>();
        long executed = 0;
        long reserved = 0;
        int idleVisits = 0;

        while (reserved < maximumInstructions && budget.remainingInstructions() > 0
                && !active.isEmpty() && idleVisits < active.size()) {
            if (roundRobinCursor >= active.size()) roundRobinCursor = 0;
            Guest guest = active.get(roundRobinCursor++);
            if (!guest.active) {
                idleVisits++;
                continue;
            }

            long quota = Math.min(MAX_INSTRUCTIONS_PER_GUEST_BATCH,
                    Math.min(maximumInstructions - reserved, budget.remainingInstructions()));
            if (quota <= 0) break;
            try {
                long executorStarted = System.nanoTime();
                BatchResult result;
                try {
                    result = Objects.requireNonNull(
                            guest.executor.executeInstructions((int) quota),
                            "InstructionExecutor returned null");
                } finally {
                    totalExecutorNanos = Math.addExact(totalExecutorNanos,
                            Math.max(0L, System.nanoTime() - executorStarted));
                }
                budget.recordExecutedInstructions(result.instructionsRetired());
                executed += result.instructionsRetired();
                reserved += result.instructionsRetired();

                if (result.halted()) {
                    guest.active = false;
                    guests.remove(guest.id);
                    halted.add(guest.id);
                    idleVisits = 0;
                } else if (result.instructionsRetired() == 0) {
                    idleVisits++;
                } else {
                    idleVisits = 0;
                }
            } catch (Exception exception) {
                guest.active = false;
                guests.remove(guest.id);
                failures.add(new GuestFailure(guest.id, exception.getClass().getSimpleName(),
                        exception.getMessage() == null ? "" : exception.getMessage()));
                // Keep the requested quota charged on a fault: partial progress is unknown.
                budget.recordExecutedInstructions(quota);
                reserved += quota;
                idleVisits = 0;
            }
            if (guests.isEmpty()) break;
        }
        recordTick(tickStarted);
        return new TickResult(executed, List.copyOf(halted), List.copyOf(failures));
    }

    private void recordTick(long started) {
        totalTickNanos = Math.addExact(totalTickNanos,
                Math.max(0L, System.nanoTime() - started));
        measuredTicks++;
    }

    public Metrics metrics() {
        return new Metrics(measuredTicks, totalTickNanos, totalExecutorNanos);
    }

    public record Metrics(long ticks, long totalTickNanos, long totalExecutorNanos) {
    }

    @FunctionalInterface
    public interface InstructionExecutor {
        BatchResult executeInstructions(int maximumInstructions) throws Exception;
    }

    public record BatchResult(long instructionsRetired, boolean halted) {
        public BatchResult {
            if (instructionsRetired < 0) {
                throw new IllegalArgumentException("Retired instruction count must not be negative.");
            }
        }
    }

    public record GuestFailure(UUID guestId, String exceptionType, String message) {
    }

    public record TickResult(long executedInstructions, List<UUID> haltedGuests,
                             List<GuestFailure> failures) {
    }

    private static final class Guest {
        private final UUID id;
        private final InstructionExecutor executor;
        private boolean active = true;

        private Guest(UUID id, InstructionExecutor executor) {
            this.id = id;
            this.executor = executor;
        }
    }
}
