package net.nestaida.mineriscraft.net;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class EthernetFrameParserTest {
    @Test
    void extractsIpv4Destination() throws Exception {
        byte[] frame = ipv4Frame(0x0800, 14, new byte[]{8, 8, 8, 8});
        assertArrayEquals(InetAddress.getByName("8.8.8.8").getAddress(),
                EthernetFrameParser.destinationAddress(frame).orElseThrow().getAddress());
    }

    @Test
    void extractsVlanTaggedIpv4Destination() throws Exception {
        byte[] frame = ipv4Frame(0x8100, 18, new byte[]{1, 1, 1, 1});
        frame[16] = 0x08;
        frame[17] = 0x00;
        assertArrayEquals(InetAddress.getByName("1.1.1.1").getAddress(),
                EthernetFrameParser.destinationAddress(frame).orElseThrow().getAddress());
    }

    @Test
    void extractsIpv6Destination() throws Exception {
        byte[] frame = new byte[14 + 40];
        frame[12] = (byte) 0x86;
        frame[13] = (byte) 0xDD;
        frame[14] = 0x60;
        byte[] destination = InetAddress.getByName("2606:4700:4700::1111").getAddress();
        System.arraycopy(destination, 0, frame, 14 + 24, 16);

        assertArrayEquals(destination,
                EthernetFrameParser.destinationAddress(frame).orElseThrow().getAddress());
    }

    @Test
    void rejectsMalformedAndNonIpFrames() {
        assertTrue(EthernetFrameParser.destinationAddress(new byte[13]).isEmpty());
        assertTrue(EthernetFrameParser.destinationAddress(new byte[64]).isEmpty());

        byte[] malformed = new byte[14 + 20];
        malformed[12] = 0x08;
        malformed[13] = 0x00;
        malformed[14] = 0x45;
        malformed[16] = 0;
        malformed[17] = 10;
        assertTrue(EthernetFrameParser.destinationAddress(malformed).isEmpty());
    }

    private static byte[] ipv4Frame(int etherType, int ipOffset, byte[] destination) {
        byte[] frame = new byte[ipOffset + 20];
        frame[12] = (byte) (etherType >>> 8);
        frame[13] = (byte) etherType;
        if (ipOffset == 18) {
            frame[16] = 0x08;
            frame[17] = 0x00;
        }
        frame[ipOffset] = 0x45;
        frame[ipOffset + 2] = 0;
        frame[ipOffset + 3] = 20;
        System.arraycopy(destination, 0, frame, ipOffset + 16, 4);
        return frame;
    }
}
