package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.Device;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.devicetree.DevicePropertyNames;
import li.cil.sedna.api.devicetree.DeviceTreeProvider;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.device.serial.UART16550A;

import java.util.Optional;

/**
 * Overrides Sedna's generic root-level UART node placement so the 16550A is
 * described under /soc, matching the RISC-V virt DTB layout.
 */
public final class RiscVVirtUartProvider implements DeviceTreeProvider {\n    private static final int UART_CLOCK_FREQUENCY = 1_843_200;
    @Override
    public Optional<String> getName(Device device) {
        return Optional.of("uart");
    }

    @Override
    public Optional<DeviceTree> createNode(DeviceTree root, MemoryMap memoryMap,
                                           Device device, String deviceName) {
        Optional<MappedMemoryRange> range =
                memoryMap.getMemoryRange((MemoryMappedDevice) device);
        return range.map(mapped -> root.find("/soc").getChild(deviceName, mapped.address()));
    }

    @Override
    public void visit(DeviceTree node, MemoryMap memoryMap, Device device) {
        node.addProp(DevicePropertyNames.COMPATIBLE, "ns16550a")
                .addProp("clock-frequency", UART_CLOCK_FREQUENCY);
        // MemoryMappedDeviceProvider contributes the reg property.
    }
}
