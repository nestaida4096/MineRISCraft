package net.nestaida.mineriscraft.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Optional;

/** Strict Ethernet-II IPv4/IPv6 destination parser for guest egress policy. */
public final class EthernetFrameParser {
    private static final int ETHERTYPE_IPV4 = 0x0800;
    private static final int ETHERTYPE_IPV6 = 0x86DD;
    private static final int ETHERTYPE_VLAN = 0x8100;
    private static final int ETHERTYPE_QINQ = 0x88A8;

    private EthernetFrameParser() {
    }

    public static Optional<InetAddress> destinationAddress(byte[] frame) {
        if (frame == null || frame.length < 14) {
            return Optional.empty();
        }

        int networkOffset = 14;
        int etherType = unsignedShort(frame, 12);
        if (etherType == ETHERTYPE_VLAN || etherType == ETHERTYPE_QINQ) {
            if (frame.length < 18) {
                return Optional.empty();
            }
            etherType = unsignedShort(frame, 16);
            networkOffset = 18;
        }

        try {
            if (etherType == ETHERTYPE_IPV4) {
                return parseIpv4Destination(frame, networkOffset);
            }
            if (etherType == ETHERTYPE_IPV6) {
                return parseIpv6Destination(frame, networkOffset);
            }
        } catch (UnknownHostException ignored) {
            return Optional.empty();
        }
        // ARP, DHCP bootstrap and other non-IP frames are reserved for the
        // internal virtual-network services and must not be forwarded directly.
        return Optional.empty();
    }

    private static Optional<InetAddress> parseIpv4Destination(byte[] frame, int offset)
            throws UnknownHostException {
        if (frame.length < offset + 20 || ((frame[offset] & 0xF0) >>> 4) != 4) {
            return Optional.empty();
        }
        int headerLength = (frame[offset] & 0x0F) * 4;
        int totalLength = unsignedShort(frame, offset + 2);
        if (headerLength < 20 || totalLength < headerLength
                || totalLength > frame.length - offset || frame.length < offset + headerLength) {
            return Optional.empty();
        }
        byte[] destination = new byte[4];
        System.arraycopy(frame, offset + 16, destination, 0, destination.length);
        return Optional.of(InetAddress.getByAddress(destination));
    }

    private static Optional<InetAddress> parseIpv6Destination(byte[] frame, int offset)
            throws UnknownHostException {
        if (frame.length < offset + 40 || ((frame[offset] & 0xF0) >>> 4) != 6) {
            return Optional.empty();
        }
        int payloadLength = unsignedShort(frame, offset + 4);
        if (payloadLength > frame.length - offset - 40) {
            return Optional.empty();
        }
        byte[] destination = new byte[16];
        System.arraycopy(frame, offset + 24, destination, 0, destination.length);
        return Optional.of(InetAddress.getByAddress(destination));
    }

    private static int unsignedShort(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }
}
