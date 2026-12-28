package io.github.sukhmanaulakh18.streamcore.controlplane.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;

class AddressClassTest {

    @Test
    void linkLocalMetadataAndMulticastAreNeverAllowed() throws UnknownHostException {
        assertAll(AddressClass.FORBIDDEN, "0.0.0.0", "0.1.2.3", "169.254.169.254", "100.100.100.200", "224.0.0.1",
                "255.255.255.255", "::", "fe80::1", "fd00:ec2::254", "ff02::1", "2002:a9fe:a9fe::1",
                "64:ff9b::a9fe:a9fe", "2001:0:1234::1");
    }

    @Test
    void loopbackAndPrivateNetworksNeedTheOperatorsPermission() throws UnknownHostException {
        assertAll(AddressClass.PRIVATE, "127.0.0.1", "127.8.8.8", "10.0.0.1", "172.16.0.1", "172.31.255.255",
                "192.168.0.1", "100.64.0.1", "192.0.0.8", "198.18.0.1", "::1", "fc00::1", "fd12:3456::1",
                "::ffff:10.0.0.1", "2002:0a00:0001::1", "64:ff9b::7f00:1");
    }

    @Test
    void publicAddressesPass() throws UnknownHostException {
        assertAll(AddressClass.PUBLIC, "93.184.216.34", "8.8.8.8", "172.32.0.1", "100.128.0.1",
                "2606:4700:4700::1111", "64:ff9b::808:808");
    }

    private static void assertAll(AddressClass expected, String... addresses) throws UnknownHostException {
        for (String address : addresses) {
            assertThat(AddressClass.of(InetAddress.getByName(address))).as(address).isEqualTo(expected);
        }
    }
}
