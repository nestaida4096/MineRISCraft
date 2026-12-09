package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SednaVmTest {
    @Test
    void createsSednaCpuAndExecutesExactlyOneInstruction() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (SednaVm vm = new SednaVm(16, limits)) {
            // addi x1, x0, 42 (0x02A00093), little-endian in guest RAM.
            vm.writePhysicalMemory(SednaVm.RAM_BASE,
                    new byte[]{(byte) 0x93, 0x00, (byte) 0xA0, 0x02});

            long before = vm.instructionsRetired();
            assertEquals(VmExecutionScheduler.StepResult.EXECUTED, vm.executeOneInstruction());
            assertEquals(before + 1, vm.instructionsRetired());
            assertEquals(42, vm.generalRegisters()[1]);
            assertEquals(SednaVm.RAM_BASE + 4, vm.programCounter());
        }
    }

    @Test
    void rejectsRamLargerThanConfiguredLimit() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 16, 16, 100, 4096, 4096);
        assertThrows(IllegalArgumentException.class, () -> new SednaVm(17, limits));
    }
}
