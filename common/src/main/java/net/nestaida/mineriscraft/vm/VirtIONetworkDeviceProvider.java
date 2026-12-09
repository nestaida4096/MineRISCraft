package net.nestaida.mineriscraft.vm;

import li.cil.sedna.api.device.Device;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.devicetree.DeviceTreeProvider;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryMap;

import java.util.Optional;

/** Places the VirtIO network transport below /soc in the guest DTB. */
public final class VirtIONetworkDeviceProvider implements DeviceTreeProvider {
    @Override
    public Optional<String> getName(Device device) {
        return Optional.of("virtio");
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
        node.addProp("compatible", "virtio,mmio");
    }
}
