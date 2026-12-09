package net.nestaida.mineriscraft.net;

import li.cil.sedna.device.virtio.VirtIONetworkDevice;
import li.cil.sedna.memory.SimpleMemoryMap;
import net.nestaida.mineriscraft.vm.VmResourceLimits;
import net.nestaida.mineriscraft.vm.VmTickBudget;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GuestNetworkBridgeTest {
    @Test
    void chargesInboundFrameBytesAgainstSharedTickBudget() {
        VmTickBudget budget = new VmTickBudget(
                new VmResourceLimits(1, 1, 64, 64, 10, 1024, 64));
        budget.beginTick(1);
        VirtIONetworkDevice device = new VirtIONetworkDevice(new SimpleMemoryMap());
        GuestNetworkBridge bridge = new GuestNetworkBridge(device, budget, frame -> fail("No outbound frame expected."));

        assertTrue(bridge.receiveFromHost(new byte[64]));
        assertFalse(bridge.receiveFromHost(new byte[1]));
        assertEquals(0, budget.remainingNetworkBytes());
    }

    @Test
    void boundsOutboundPumpWork() {
        VmTickBudget budget = new VmTickBudget(VmResourceLimits.multiplayerDefaults());
        budget.beginTick(1);
        VirtIONetworkDevice device = new VirtIONetworkDevice(new SimpleMemoryMap());
        GuestNetworkBridge bridge = new GuestNetworkBridge(device, budget, frame -> {
        });

        assertEquals(0, assertDoesNotThrow(() -> bridge.pumpOutbound(0)));
        assertThrows(IllegalArgumentException.class, () -> bridge.pumpOutbound(257));
    }
}
