package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.Device;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.devicetree.DeviceTreeProvider;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryMap;

import java.util.Optional;

/** Publishes the guest framebuffer as a simple-framebuffer compatible DT node. */
public final class GuestFramebufferDeviceProvider implements DeviceTreeProvider {
    @Override
    public Optional<String> getName(Device device) {
        return Optional.of("framebuffer");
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
        node.addProp("compatible", "simple-framebuffer");
        node.addProp("width", GuestFramebufferDevice.WIDTH);
        node.addProp("height", GuestFramebufferDevice.HEIGHT);
        node.addProp("stride", GuestFramebufferDevice.STRIDE);
        node.addProp("format", "x8r8g8b8");
    }
}
