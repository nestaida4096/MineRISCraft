package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VmSerialOutputTimingTest {
    private static VmResourceLimits limits() {
        return new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
    }

    @Test
    void timedSednaSerialReadSeparatesMonitorWaitAndDrainTime() {
        try (SednaVm vm = new SednaVm(16, limits())) {
            SednaVm.SerialOutputRead result = vm.readSerialOutputTimed(16);

            assertNotNull(result);
            assertArrayEquals(new byte[0], result.bytes());
            assertTrue(result.monitorWaitNanos() >= 0L);
            assertTrue(result.readNanos() >= 0L);
        }
    }

    @Test
    void timedManagerSerialReadSeparatesRegistryAndVmMonitorWait() {
        try (VmRuntimeManager manager = new VmRuntimeManager(limits())) {
            VmRuntimeManager.GuestHandle guest =
                    manager.create(UUID.randomUUID(), 16).orElseThrow();

            VmRuntimeManager.TimedSerialOutput result =
                    manager.readSerialOutputTimed(guest.id(), 16);

            assertNotNull(result);
            assertArrayEquals(new byte[0], result.bytes());
            assertTrue(result.managerWaitNanos() >= 0L);
            assertTrue(result.vmMonitorWaitNanos() >= 0L);
            assertTrue(result.readNanos() >= 0L);
        }
    }

    @Test
    void timedManagerSerialReadReturnsEmptyWhenGuestIsMissing() {
        try (VmRuntimeManager manager = new VmRuntimeManager(limits())) {
            VmRuntimeManager.TimedSerialOutput result =
                    manager.readSerialOutputTimed(UUID.randomUUID(), 16);

            assertArrayEquals(new byte[0], result.bytes());
            assertTrue(result.managerWaitNanos() >= 0L);
            assertTrue(result.vmMonitorWaitNanos() >= 0L);
            assertTrue(result.readNanos() >= 0L);
        }
    }
}
