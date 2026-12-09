package net.nestaida.mineriscraft.net;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Conservative destination filter for guest-initiated internet egress.
 *
 * <p>Call this after resolving a destination and immediately before opening
 * the outbound connection. Apply it to every resolved address to prevent
 * DNS rebinding from bypassing the policy.</p>
 */
public final class GuestEgressPolicy {
    private GuestEgressPolicy() {
    }

    public static boolean isAllowed(InetAddress address) {
        if (address == null || address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }

        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return isPublicIpv4(bytes);
        }
        if (address instanceof Inet6Address) {
            if (isIpv4Mapped(bytes)) {
                try {
                    return isAllowed(InetAddress.getByAddress(new byte[]{
                            bytes[12], bytes[13], bytes[14], bytes[15]
                    }));
                } catch (UnknownHostException impossible) {
                    return false;
                }
            }
            if (isIpv6UniqueLocal(bytes) || isIpv6Documentation(bytes)
                    || isIpv6DiscardOnly(bytes) || isIpv6Benchmarking(bytes)) {
                return false;
            }
            // Only global-unicast 2000::/3 is eligible for outbound internet.
            return (bytes[0] & 0xE0) == 0x20;
        }
        return false;
    }

    private static boolean isPublicIpv4(byte[] a) {
        int first = a[0] & 0xFF;
        int second = a[1] & 0xFF;
        int third = a[2] & 0xFF;

        if (first == 0 || first == 10 || first == 127 || first >= 224) return false;
        if (first == 100 && second >= 64 && second <= 127) return false; // Shared address space.
        if (first == 169 && second == 254) return false;
        if (first == 172 && second >= 16 && second <= 31) return false;
        if (first == 192 && (second == 0 || second == 168)) return false;
        if (first == 192 && second == 88 && third == 99) return false;
        if (first == 198 && (second == 18 || second == 19 || second == 51 && third == 100)) return false;
        if (first == 203 && second == 0 && third == 113) return false;
        return true;
    }

    private static boolean isIpv4Mapped(byte[] a) {
        for (int i = 0; i < 10; i++) {
            if (a[i] != 0) return false;
        }
        return (a[10] & 0xFF) == 0xFF && (a[11] & 0xFF) == 0xFF;
    }

    private static boolean isIpv6UniqueLocal(byte[] a) {
        return (a[0] & 0xFE) == 0xFC;
    }

    private static boolean isIpv6Documentation(byte[] a) {
        return (a[0] & 0xFF) == 0x20 && (a[1] & 0xFF) == 0x01
                && (a[2] & 0xFF) == 0x0D && (a[3] & 0xFF) == 0xB8;
    }

    private static boolean isIpv6DiscardOnly(byte[] a) {
        if ((a[0] & 0xFF) != 0x01 || (a[1] & 0xFF) != 0x00) {
            return false;
        }
        for (int i = 2; i < 8; i++) {
            if (a[i] != 0) return false;
        }
        return true;
    }

    private static boolean isIpv6Benchmarking(byte[] a) {
        return (a[0] & 0xFF) == 0x20 && (a[1] & 0xFF) == 0x01
                && (a[2] & 0xFF) == 0x00 && (a[3] & 0xFF) == 0x02;
    }
}
