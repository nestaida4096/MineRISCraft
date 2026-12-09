package net.nestaida.mineriscraft.net;

import net.nestaida.mineriscraft.vm.VmTickBudget;

import java.net.InetAddress;
import java.util.Objects;

/**
 * Authorization and byte-accounting gate for guest-originated outbound data.
 * The actual transport must call this for every resolved destination and
 * every payload immediately before sending it.
 */
public final class GuestEgressGuard {
    private final VmTickBudget budget;

    public GuestEgressGuard(VmTickBudget budget) {
        this.budget = Objects.requireNonNull(budget, "budget");
    }

    public boolean authorize(InetAddress resolvedDestination, int payloadBytes) {
        if (payloadBytes < 0 || !GuestEgressPolicy.isAllowed(resolvedDestination)) {
            return false;
        }
        return budget.tryConsumeNetworkBytes(payloadBytes);
    }
}
