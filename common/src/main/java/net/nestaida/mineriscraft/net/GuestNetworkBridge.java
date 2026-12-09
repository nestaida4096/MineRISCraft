package net.nestaida.mineriscraft.net;

import li.cil.sedna.device.virtio.VirtIONetworkDevice;
import net.nestaida.mineriscraft.vm.VmTickBudget;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded frame bridge between a guest VirtIO NIC and a future host egress
 * backend. It deliberately does not open host sockets or create OS routes.
 */
public final class GuestNetworkBridge {
    private static final int MAX_FRAMES_PER_PUMP = 256;
    private static final int MAX_FRAME_BYTES = 9018;

    private final VirtIONetworkDevice device;
    private final GuestEgressGuard egressGuard;
    private final VmTickBudget budget;
    private final FrameSink sink;

    public GuestNetworkBridge(VirtIONetworkDevice device, VmTickBudget budget, FrameSink sink) {
        this.device = Objects.requireNonNull(device, "device");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.egressGuard = new GuestEgressGuard(budget);
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Pulls a bounded number of guest frames. Only valid public-IP destinations
     * reach the host sink; local/special destinations are rejected here.
     */
    public int pumpOutbound(int maximumFrames) throws IOException {
        if (maximumFrames < 0 || maximumFrames > MAX_FRAMES_PER_PUMP) {
            throw new IllegalArgumentException("Frame pump limit must be between 0 and 256.");
        }

        int forwarded = 0;
        for (int i = 0; i < maximumFrames; i++) {
            byte[] frame = device.readEthernetFrame();
            if (frame == null) {
                break;
            }
            if (frame.length < 14 || frame.length > MAX_FRAME_BYTES) {
                continue;
            }
            Optional<InetAddress> destination = EthernetFrameParser.destinationAddress(frame);
            if (destination.isEmpty()
                    || !egressGuard.authorize(destination.get(), frame.length)) {
                continue;
            }
            sink.send(frame.clone());
            forwarded++;
        }
        return forwarded;
    }

    /**
     * Enqueues a host-side frame for the guest after charging the same
     * per-tick network byte budget.
     */
    public boolean receiveFromHost(byte[] frame) {
        if (frame == null || frame.length < 14 || frame.length > MAX_FRAME_BYTES
                || !budget.tryConsumeNetworkBytes(frame.length)) {
            return false;
        }
        device.writeEthernetFrame(frame.clone());
        return true;
    }

    @FunctionalInterface
    public interface FrameSink {
        void send(byte[] ethernetFrame) throws IOException;
    }
}
