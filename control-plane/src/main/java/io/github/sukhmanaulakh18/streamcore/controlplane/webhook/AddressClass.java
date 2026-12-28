package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * Which addresses a webhook may reach. {@code FORBIDDEN} (link-local, which holds the cloud metadata services, multicast
 * and unspecified) is never allowed; {@code PRIVATE} (loopback and private networks) only when the operator says so.
 */
enum AddressClass {
    PUBLIC, PRIVATE, FORBIDDEN;

    static AddressClass of(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isMulticastAddress()) {
            return FORBIDDEN;
        }
        byte[] b = address.getAddress();
        int b0 = b[0] & 0xff;
        int b1 = b[1] & 0xff;
        if (address instanceof Inet4Address) {
            // 0.0.0.0/8, reserved and broadcast (240.0.0.0/4), and Alibaba's metadata address.
            if (b0 == 0 || b0 >= 240 || b0 == 100 && b1 == 100 && (b[2] & 0xff) == 100 && (b[3] & 0xff) == 200) {
                return FORBIDDEN;
            }
            // Loopback, RFC 1918, carrier-grade NAT, IETF assignments and benchmarking.
            boolean internal = address.isLoopbackAddress() || address.isSiteLocalAddress()
                    || b0 == 100 && b1 >= 64 && b1 <= 127
                    || b0 == 192 && b1 == 0 && b[2] == 0
                    || b0 == 198 && (b1 == 18 || b1 == 19);
            return internal ? PRIVATE : PUBLIC;
        }
        if (address.isLoopbackAddress()) {
            return PRIVATE;
        }
        // AWS's IPv6 metadata address, fd00:ec2::254.
        if (b0 == 0xfd && b1 == 0 && b[2] == 0x0e && (b[3] & 0xff) == 0xc2) {
            return FORBIDDEN;
        }
        if ((b0 & 0xfe) == 0xfc || address.isSiteLocalAddress()) {
            return PRIVATE;
        }
        // Teredo hides an IPv4 address behind obfuscation.
        if (b0 == 0x20 && b1 == 0x01 && b[2] == 0 && b[3] == 0) {
            return FORBIDDEN;
        }
        // 6to4, NAT64 and IPv4-compatible addresses lead to the IPv4 address inside them.
        if (b0 == 0x20 && b1 == 0x02) {
            return embedded(b, 2);
        }
        if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                || Arrays.equals(b, 0, 12, new byte[12], 0, 12)) {
            return embedded(b, 12);
        }
        return PUBLIC;
    }

    private static AddressClass embedded(byte[] ipv6, int at) {
        try {
            return of(InetAddress.getByAddress(Arrays.copyOfRange(ipv6, at, at + 4)));
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
