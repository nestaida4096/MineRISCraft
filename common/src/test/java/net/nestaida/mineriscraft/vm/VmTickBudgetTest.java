package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VmTickBudgetTest {
    @Test
    void enforcesIndependentCpuDiskAndNetworkBudgets() {
        VmTickBudget budget = new VmTickBudget(new VmResourceLimits(1, 1, 64, 64, 10, 100, 50));
        budget.beginTick(4);
        assertTrue(budget.tryConsumeInstructions(10));
        assertFalse(budget.tryConsumeInstructions(1));
        assertTrue(budget.tryConsumeDiskBytes(100));
        assertFalse(budget.tryConsumeDiskBytes(1));
        assertTrue(budget.tryConsumeNetworkBytes(50));
        assertFalse(budget.tryConsumeNetworkBytes(1));

        budget.beginTick(5);
        assertEquals(10, budget.remainingInstructions());
        assertEquals(100, budget.remainingDiskBytes());
        assertEquals(50, budget.remainingNetworkBytes());
    }

    @Test
    void doesNotAllowTimeToMoveBackwards() {
        VmTickBudget budget = new VmTickBudget(VmResourceLimits.multiplayerDefaults());
        budget.beginTick(8);
        assertThrows(IllegalArgumentException.class, () -> budget.beginTick(7));
    }
}
