package net.nestaida.mineriscraft.vm;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-side reservation ledger. It prevents VM creation from exceeding the
 * configured count, memory and vCPU ceilings before a VM engine is allocated.
 */
public final class VmReservationManager {
    private final VmResourceLimits limits;
    private final Map<UUID, Reservation> reservations = new HashMap<>();
    private int reservedRamMiB;
    private int reservedVcpus;

    public VmReservationManager(VmResourceLimits limits) {
        this.limits = limits;
    }

    public synchronized Optional<Reservation> reserve(UUID ownerId, int requestedRamMiB) {
        return reserve(ownerId, requestedRamMiB, 1);
    }

    public synchronized Optional<Reservation> reserve(
            UUID ownerId, int requestedRamMiB, int requestedVcpus) {
        if (ownerId == null || requestedRamMiB < 1
                || requestedRamMiB > limits.maxGuestRamMiB()
                || requestedVcpus < 1 || requestedVcpus > limits.maxGuestVcpus()
                || reservations.size() >= limits.maxActiveVms()
                || requestedRamMiB > limits.maxTotalGuestRamMiB() - reservedRamMiB
                || requestedVcpus > limits.maxTotalGuestVcpus() - reservedVcpus) {
            return Optional.empty();
        }

        long ownedCount = reservations.values().stream()
                .filter(reservation -> reservation.ownerId().equals(ownerId))
                .count();
        if (ownedCount >= limits.maxVmsPerOwner()) {
            return Optional.empty();
        }

        Reservation reservation = new Reservation(
                UUID.randomUUID(), ownerId, requestedRamMiB, requestedVcpus);
        reservations.put(reservation.id(), reservation);
        reservedRamMiB += requestedRamMiB;
        reservedVcpus += requestedVcpus;
        return Optional.of(reservation);
    }

    public synchronized boolean release(UUID reservationId) {
        Reservation removed = reservations.remove(reservationId);
        if (removed == null) {
            return false;
        }
        reservedRamMiB -= removed.ramMiB();
        reservedVcpus -= removed.vcpuCount();
        return true;
    }

    public synchronized int activeCount() {
        return reservations.size();
    }

    public synchronized int reservedRamMiB() {
        return reservedRamMiB;
    }

    public synchronized int reservedVcpus() {
        return reservedVcpus;
    }

    public record Reservation(UUID id, UUID ownerId, int ramMiB, int vcpuCount) {
        public Reservation(UUID id, UUID ownerId, int ramMiB) {
            this(id, ownerId, ramMiB, 1);
        }
    }
}
