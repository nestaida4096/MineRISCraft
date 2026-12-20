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
                3, 1, 512, 1024, Long.MAX_VALUE, 4096, 4096, 4, 6);
        VmReservationManager manager = new VmReservationManager(limits);
        UUID ownerA = UUID.randomUUID();
        UUID ownerB = UUID.randomUUID();
        UUID ownerC = UUID.randomUUID();

        var first = manager.reserve(ownerA, 512, 4).orElseThrow();
        assertEquals(4, first.vcpuCount());
        assertEquals(4, manager.reservedVcpus());
        assertTrue(manager.reserve(ownerA, 64, 1).isEmpty(),
                "per-owner VM limit must be enforced");
        var second = manager.reserve(ownerB, 256, 2).orElseThrow();
        assertEquals(6, manager.reservedVcpus());
        assertTrue(manager.reserve(ownerC, 64, 1).isEmpty(),
                "host-wide vCPU capacity must not be exceeded");

        assertTrue(manager.release(first.id()));
        assertEquals(2, manager.reservedVcpus());
        assertTrue(manager.reserve(ownerA, 64, 5).isEmpty(),
                "per-guest vCPU limit must be enforced");
        var replacement = manager.reserve(ownerA, 64, 4).orElseThrow();
        assertEquals(6, manager.reservedVcpus());
        assertTrue(manager.release(second.id()));
        assertTrue(manager.release(replacement.id()));
        assertEquals(0, manager.reservedVcpus());
    }


}
