package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VmExecutionSchedulerTest {
    @Test
    void enforcesSharedInstructionLimitPerTick() {
        VmResourceLimits limits = new VmResourceLimits(2, 2, 128, 256, 5, 1024, 1024);
        VmExecutionScheduler scheduler = new VmExecutionScheduler(limits);
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        assertTrue(scheduler.register(UUID.randomUUID(), () -> {
            first.incrementAndGet();
            return VmExecutionScheduler.StepResult.EXECUTED;
        }));
        assertTrue(scheduler.register(UUID.randomUUID(), () -> {
            second.incrementAndGet();
            return VmExecutionScheduler.StepResult.EXECUTED;
        }));

        var result = scheduler.tick(10);
        assertEquals(5, result.executedInstructions());
        assertEquals(5, first.get() + second.get());
        assertEquals(0, scheduler.budget().remainingInstructions());

        assertEquals(5, scheduler.tick(10).executedInstructions() + result.executedInstructions());
        assertEquals(5, scheduler.tick(11).executedInstructions());
    }

    @Test
    void boundsEachWorkerSliceWithoutResettingTheSharedIntervalBudget() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 128, 128, 5, 1024, 1024);
        VmExecutionScheduler scheduler = new VmExecutionScheduler(limits);
        AtomicInteger steps = new AtomicInteger();
        assertTrue(scheduler.register(UUID.randomUUID(), () -> {
            steps.incrementAndGet();
            return VmExecutionScheduler.StepResult.EXECUTED;
        }));

        assertEquals(2, scheduler.tick(20, 2).executedInstructions());
        assertEquals(3, scheduler.tick(20, 3).executedInstructions());
        assertEquals(0, scheduler.tick(20, 2).executedInstructions());
        assertEquals(5, steps.get());
        assertEquals(5, scheduler.tick(21, 5).executedInstructions());
    }

    @Test
    void removesHaltedAndFaultedGuestsWithoutStoppingOthers() {
        VmExecutionScheduler scheduler = new VmExecutionScheduler(
                new VmResourceLimits(3, 3, 128, 384, 20, 1024, 1024));
        UUID haltedId = UUID.randomUUID();
        UUID failedId = UUID.randomUUID();
        UUID runningId = UUID.randomUUID();
        assertTrue(scheduler.register(haltedId, () -> VmExecutionScheduler.StepResult.HALTED));
        assertTrue(scheduler.register(failedId, () -> {
            throw new IOExceptionForTest();
        }));
        AtomicInteger steps = new AtomicInteger();
        assertTrue(scheduler.register(runningId, () -> {
            steps.incrementAndGet();
            return VmExecutionScheduler.StepResult.EXECUTED;
        }));

        var result = scheduler.tick(1);
        assertTrue(result.haltedGuests().contains(haltedId));
        assertEquals(1, result.failures().size());
        assertEquals(failedId, result.failures().get(0).guestId());
        assertEquals(1, scheduler.guestCount());
        assertEquals(steps.get(), result.executedInstructions());
        assertTrue(steps.get() > 0);
    }

    private static final class IOExceptionForTest extends Exception {
    }
}
