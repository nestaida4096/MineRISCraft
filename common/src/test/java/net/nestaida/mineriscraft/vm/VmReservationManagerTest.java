package net.nestaida.mineriscraft.vm;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VmReservationManagerTest {
    @Test
    void multiplayerDefaultsAllowOnlyOneBoundedGuest() {
        VmReservationManager manager = new VmReservationManager(VmResourceLimits.multiplayerDefaults());
        var reservation = manager.reserve(UUID.randomUUID(), 512);
        assertTrue(reservation.isPresent());
        assertEquals(1, manager.activeCount());
        assertEquals(512, manager.reservedRamMiB());
        assertTrue(manager.reserve(UUID.randomUUID(), 1).isEmpty());
    }

    @Test
    void releaseReturnsTheReservedCapacity() {
        VmReservationManager manager = new VmReservationManager(VmResourceLimits.multiplayerDefaults());
        UUID owner = UUID.randomUUID();
        var reservation = manager.reserve(owner, 256).orElseThrow();
        assertTrue(manager.release(reservation.id()));
        assertFalse(manager.release(reservation.id()));
        assertEquals(0, manager.activeCount());
        assertEquals(0, manager.reservedRamMiB());
        assertTrue(manager.reserve(owner, 512).isPresent());
    }

    @Test
    void rejectsInvalidMemoryRequests() {
        VmReservationManager manager = new VmReservationManager(VmResourceLimits.multiplayerDefaults());
        assertTrue(manager.reserve(UUID.randomUUID(), 0).isEmpty());
        assertTrue(manager.reserve(UUID.randomUUID(), 513).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> new VmResourceLimits(1, 1, 512, 256, 1, 1, 1));
    }
    @Test
    void reservesAndReleasesPerGuestAndHostWideVcpuCapacity() {
        VmResourceLimits limits = new VmResourceLimits(
                2, 2, 512, 1024, Long.MAX_VALUE, 4096, 4096, 4, 6);
        VmReservationManager manager = new VmReservationManager(limits);
        UUID ownerA = UUID.randomUUID();
        UUID ownerB = UUID.randomUUID();

        var first = manager.reserve(ownerA, 512, 4).orElseThrow();
        assertEquals(4, first.vcpuCount());
        assertEquals(4, manager.reservedVcpus());
        assertTrue(manager.reserve(ownerB, 256, 3).isEmpty(),
                "host-wide vCPU limit must not be exceeded");
        assertTrue(manager.reserve(ownerB, 256, 2).isPresent());
        assertTrue(manager.reserve(ownerA, 64, 1).isEmpty(),
                "per-owner VM and host capacity limits must be enforced");
        assertTrue(manager.release(first.id()));
        assertEquals(2, manager.reservedVcpus());
        assertTrue(manager.reserve(ownerB, 64, 4).isEmpty(),
                "per-guest vCPU limit must be enforced");
    }


}
