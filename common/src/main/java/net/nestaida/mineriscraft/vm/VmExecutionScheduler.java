package net.nestaida.mineriscraft.vm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded round-robin scheduler for guest CPUs. The background VM worker calls
 * it in short slices; the accounting interval is independent of Minecraft ticks.
 *
 * <p>The Sedna adapter must implement InstructionExecutor by executing exactly
 * one instruction. Device I/O must reserve bytes through VmTickBudget before
 * touching the backing storage or network.</p>
 */
public final class VmExecutionScheduler {
    private final VmTickBudget budget;
    private final Map<UUID, Guest> guests = new LinkedHashMap<>();
    private int roundRobinCursor;

    public VmExecutionScheduler(VmResourceLimits limits) {
        this.budget = new VmTickBudget(Objects.requireNonNull(limits, "limits"));
    }

    public boolean register(UUID guestId, InstructionExecutor executor) {
        Objects.requireNonNull(guestId, "guestId");
        Objects.requireNonNull(executor, "executor");
        if (guests.containsKey(guestId)) {
            return false;
        }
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

    /**
     * Runs a bounded round-robin slice. Guest callbacks must not perform
     * blocking host I/O; callers serialize access to this scheduler.
     */
    public TickResult tick(long serverTick) {
        return tick(serverTick, Long.MAX_VALUE);
    }

    /** Runs one bounded execution slice without exceeding the shared interval budget. */
    public TickResult tick(long serverTick, long maximumInstructions) {
        if (maximumInstructions < 1) {
            throw new IllegalArgumentException("Maximum instructions per slice must be positive.");
        }
        budget.beginTick(serverTick);
        if (guests.isEmpty()) {
            return new TickResult(0, List.of(), List.of());
        }

        List<Guest> active = new ArrayList<>(guests.values());
        List<UUID> halted = new ArrayList<>();
        List<GuestFailure> failures = new ArrayList<>();
        long executed = 0;
        long attempted = 0;
        int idleVisits = 0;

        while (attempted < maximumInstructions && budget.remainingInstructions() > 0 && !active.isEmpty()
                && idleVisits < active.size()) {
            if (roundRobinCursor >= active.size()) {
                roundRobinCursor = 0;
            }
            Guest guest = active.get(roundRobinCursor++);
            if (!guest.active) {
                idleVisits++;
                continue;
            }
            if (!budget.tryConsumeInstructions(1)) {
                break;
            }
            attempted++;

            try {
                StepResult result = Objects.requireNonNull(guest.executor.executeOneInstruction(),
                        "InstructionExecutor returned null");
                idleVisits = 0;
                if (result == StepResult.HALTED) {
                    guest.active = false;
                    guests.remove(guest.id);
                    halted.add(guest.id);
                } else {
                    executed++;
                }
            } catch (Exception exception) {
                guest.active = false;
                guests.remove(guest.id);
                failures.add(new GuestFailure(guest.id, exception.getClass().getSimpleName(),
                        exception.getMessage() == null ? "" : exception.getMessage()));
            }
            if (guests.isEmpty()) {
                break;
            }
        }
        return new TickResult(executed, List.copyOf(halted), List.copyOf(failures));
    }

    @FunctionalInterface
    public interface InstructionExecutor {
        StepResult executeOneInstruction() throws Exception;
    }

    public enum StepResult {
        EXECUTED,
        HALTED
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
