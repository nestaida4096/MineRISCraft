package net.nestaida.mineriscraft.net;

import net.nestaida.mineriscraft.vm.VmResourceLimits;
import net.nestaida.mineriscraft.vm.VmTickBudget;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class GuestEgressPolicyTest {
    @Test
    void permitsPublicInternetAddresses() throws Exception {
        assertTrue(GuestEgressPolicy.isAllowed(InetAddress.getByName("8.8.8.8")));
        assertTrue(GuestEgressPolicy.isAllowed(InetAddress.getByName("2606:4700:4700::1111")));
    }

    @Test
    void blocksLocalPrivateAndSpecialPurposeDestinations() throws Exception {
        for (String address : new String[]{
                "0.0.0.0", "10.0.0.1", "100.64.0.1", "127.0.0.1",
                "169.254.1.1", "172.16.0.1", "192.168.1.1",
                "198.18.0.1", "203.0.113.10", "224.0.0.1",
                "::", "::1", "fc00::1", "fe80::1", "2001:db8::1", "100::1"
        }) {
            assertFalse(GuestEgressPolicy.isAllowed(InetAddress.getByName(address)), address);
        }
    }

    @Test
    void chargesNetworkBudgetOnlyForAllowedDestinations() throws Exception {
        VmTickBudget budget = new VmTickBudget(new VmResourceLimits(1, 1, 64, 64, 10, 10, 8));
        budget.beginTick(1);
        GuestEgressGuard guard = new GuestEgressGuard(budget);

        assertFalse(guard.authorize(InetAddress.getByName("127.0.0.1"), 4));
        assertTrue(guard.authorize(InetAddress.getByName("8.8.8.8"), 8));
        assertFalse(guard.authorize(InetAddress.getByName("8.8.4.4"), 1));
    }
}
