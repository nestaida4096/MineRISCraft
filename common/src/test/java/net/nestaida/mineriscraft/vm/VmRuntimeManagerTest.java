package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VmRuntimeManagerTest {
    @Test
    void createsRunsAndReleasesSednaGuest() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 1, 4096, 4096);
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            UUID owner = UUID.randomUUID();
            var handle = manager.create(owner, 16).orElseThrow();
            assertEquals(1, manager.activeCount());
            assertEquals(16, manager.reservedRamMiB());
            assertTrue(manager.getVm(handle.id()).orElseThrow().hasNetworkDevice());
            assertFalse(manager.getGuestInfo(handle.id()).orElseThrow()
                    .nativeExecutionMetrics().optInEnabled(),
                    "runtime diagnostics report the interpreter as the default engine");

            SednaVm vm = manager.getVm(handle.id()).orElseThrow();
            vm.writePhysicalMemory(SednaVm.RAM_BASE,
                    new byte[]{(byte) 0x93, 0x00, (byte) 0xA0, 0x02});
            // The board normally starts at Sedna's boot trampoline (0x1000).
            // This test exercises the payload directly, so select its entry explicitly.
            vm.debugInterface().setProgramCounter(SednaVm.RAM_BASE);
            long before = vm.instructionsRetired();
            var tick = manager.tick(1);
            assertTrue(tick.executedInstructions() >= 1);
            assertEquals(tick.executedInstructions(), vm.instructionsRetired() - before);
            assertEquals(42, vm.generalRegisters()[1]);

            assertTrue(manager.closeGuest(handle.id()));
            assertFalse(manager.closeGuest(handle.id()));
            assertEquals(0, manager.activeCount());
            assertEquals(0, manager.reservedRamMiB());
        }
    }

    @Test
    void createsConfigurableTwoVcpuGuestAndAdvancesBothHarts() {
        VmResourceLimits limits = new VmResourceLimits(
                1, 1, 64, 64, Long.MAX_VALUE, 4096, 4096, 4, 4);
        byte[] loop = {
                (byte) 0x93, (byte) 0x80, 0x10, 0x00,
                (byte) 0x6f, (byte) 0xf0, (byte) 0xdf, (byte) 0xff
        };
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            var handle = manager.create(UUID.randomUUID(), 16, 2).orElseThrow();
            assertEquals(2, handle.vcpuCount());
            assertEquals(2, manager.reservedVcpus());

            SednaVm vm = manager.getVm(handle.id()).orElseThrow();
            assertEquals(2, vm.vcpuCount());
            assertEquals(2, vm.instructionsRetiredPerHart().length);
            assertFalse(manager.getGuestInfo(handle.id()).orElseThrow()
                    .nativeExecutionMetrics().optInEnabled(),
                    "multi-vCPU guests use the interpreter until Native DBT has cross-hart coherence");

            vm.writePhysicalMemory(SednaVm.RAM_BASE, loop);
            for (int hartId = 0; hartId < vm.vcpuCount(); hartId++) {
                vm.debugInterface(hartId).setProgramCounter(SednaVm.RAM_BASE);
            }
            long[] before = vm.instructionsRetiredPerHart();
            vm.executeInstructions(2048);
            long[] after = vm.instructionsRetiredPerHart();
            assertEquals(2, after.length);
            for (int hartId = 0; hartId < after.length; hartId++) {
                assertTrue(after[hartId] > before[hartId],
                        "configured hart " + hartId + " must make forward progress");
            }

            assertTrue(manager.closeGuest(handle.id()));
            assertEquals(0, manager.reservedVcpus());
        }
    }

    @Test
    void timedSerialOutputSeparatesManagerAndVmMonitorWait() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            var handle = manager.create(UUID.randomUUID(), 16).orElseThrow();

            VmRuntimeManager.TimedSerialOutput result =
                    manager.readSerialOutputTimed(handle.id(), 16);

            assertNotNull(result);
            assertArrayEquals(new byte[0], result.bytes());
            assertTrue(result.managerWaitNanos() >= 0L);
            assertTrue(result.vmMonitorWaitNanos() >= 0L);
            assertTrue(result.readNanos() >= 0L);
        }
    }

    @Test
    void timedSerialOutputForMissingGuestReturnsEmptyWithoutVmWait() {
        VmResourceLimits limits = new VmResourceLimits(1, 1, 64, 64, 100, 4096, 4096);
        try (VmRuntimeManager manager = new VmRuntimeManager(limits)) {
            VmRuntimeManager.TimedSerialOutput result =
                    manager.readSerialOutputTimed(UUID.randomUUID(), 16);

            assertArrayEquals(new byte[0], result.bytes());
            assertTrue(result.managerWaitNanos() >= 0L);
            assertEquals(0L, result.vmMonitorWaitNanos());
            assertEquals(0L, result.readNanos());
        }
    }

    @Test
    void enforcesServerAndOwnerGuestCountLimits() {
        VmRuntimeManager manager = new VmRuntimeManager(VmResourceLimits.multiplayerDefaults());
        try {
            UUID owner = UUID.randomUUID();
            assertTrue(manager.create(owner, 128).isPresent());
            assertTrue(manager.create(owner, 128).isEmpty());
            assertTrue(manager.create(UUID.randomUUID(), 128).isEmpty());
        } finally {
            manager.close();
        }
    }
}
