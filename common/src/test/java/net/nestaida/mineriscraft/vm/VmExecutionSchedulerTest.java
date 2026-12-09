package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VmExecutionSchedulerTest {
    @Test
    void executesBatchesFairlyAndEnforcesSharedInstructionLimit() {
        VmResourceLimits limits = new VmResourceLimits(2, 2, 128, 256, 50_000, 1024, 1024);
        VmExecutionScheduler scheduler = new VmExecutionScheduler(limits);
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        assertTrue(scheduler.register(UUID.randomUUID(), maximum -> {
            first.addAndGet(maximum);
            return new VmExecutionScheduler.BatchResult(maximum, false);
        }));
        assertTrue(scheduler.register(UUID.randomUUID(), maximum -> {
            second.addAndGet(maximum);
            return new VmExecutionScheduler.BatchResult(maximum, false);
        }));

        var result = scheduler.tick(10, 50_000);
        assertEquals(50_000, result.executedInstructions());
        assertEquals(50_000, first.get() + second.get());
        assertEquals(0, scheduler.budget().remainingInstructions());
        assertEquals(25_000, first.get());
        assertEquals(25_000, second.get());

        assertEquals(0, scheduler.tick(10, 50_000).executedInstructions());
        assertEquals(50_000, scheduler.tick(11, 50_000).executedInstructions());
    }

    @Test
    void boundsEachWorkerSliceWithoutResettingTheSharedIntervalBudget() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 128, 128, 5, 1024, 1024);
        VmExecutionScheduler scheduler = new VmExecutionScheduler(limits);
        AtomicInteger steps = new AtomicInteger();
        assertTrue(scheduler.register(UUID.randomUUID(), maximum -> {
            steps.addAndGet(maximum);
            return new VmExecutionScheduler.BatchResult(maximum, false);
        }));

        assertEquals(2, scheduler.tick(20, 2).executedInstructions());
        assertEquals(3, scheduler.tick(20, 3).executedInstructions());
        assertEquals(0, scheduler.tick(20, 2).executedInstructions());
        assertEquals(5, steps.get());
        assertEquals(5, scheduler.tick(21, 5).executedInstructions());
    }

    @Test
    void refundsUnusedQuotaWhenGuestIsWaitingAndRemovesHaltedOrFaultedGuests() {
        VmExecutionScheduler scheduler = new VmExecutionScheduler(
                new VmResourceLimits(3, 3, 128, 384, 20, 1024, 1024));
        UUID waitingId = UUID.randomUUID();
        UUID haltedId = UUID.randomUUID();
        UUID runningId = UUID.randomUUID();
        UUID failedId = UUID.randomUUID();
        assertTrue(scheduler.register(waitingId, maximum ->
                new VmExecutionScheduler.BatchResult(0, false)));
        assertTrue(scheduler.register(haltedId, maximum ->
                new VmExecutionScheduler.BatchResult(0, true)));
        AtomicInteger steps = new AtomicInteger();
        assertTrue(scheduler.register(runningId, maximum -> {
            steps.addAndGet(maximum);
            return new VmExecutionScheduler.BatchResult(maximum, false);
        }));
        assertTrue(scheduler.register(failedId, maximum -> {
            throw new IOExceptionForTest();
        }));

        var result = scheduler.tick(1, 20);
        assertTrue(result.haltedGuests().contains(haltedId));
        assertEquals(1, result.failures().size());
        assertEquals(failedId, result.failures().get(0).guestId());
        assertEquals(2, scheduler.guestCount());
        assertEquals(steps.get(), result.executedInstructions());
        assertTrue(steps.get() > 0);
        assertEquals(20 - steps.get() - 5, scheduler.budget().remainingInstructions());
    }

    private static final class IOExceptionForTest extends Exception {
    }
}
