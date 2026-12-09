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
}
