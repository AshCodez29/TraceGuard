package com.traceguard.datasource;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Numeric IPv4/IPv6 CIDR. Hostnames are deliberately not accepted in network configuration. */
public final class TargetNetwork {
    private final byte[] network;
    private final int prefix;

    private TargetNetwork(byte[] network, int prefix) {
        this.network = network;
        this.prefix = prefix;
    }

    public static TargetNetwork parse(String value) {
        String[] pieces = value.trim().split("/", -1);
        if (pieces.length != 2 || pieces[0].isBlank() || !pieces[1].matches("[0-9]{1,3}"))
            throw new IllegalArgumentException("Invalid target CIDR configuration");
        String literal = pieces[0];
        try {
            InetAddress address;
            if (literal.matches("[0-9.]+")) {
                String[] octets = literal.split("\\.", -1);
                if (octets.length != 4) throw new IllegalArgumentException("Invalid IPv4 CIDR");
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    if (octets[i].isEmpty() || !octets[i].matches("0|[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Invalid IPv4 CIDR");
                    int octet = Integer.parseInt(octets[i]);
                    if (octet > 255) throw new IllegalArgumentException("Invalid IPv4 CIDR");
                    bytes[i] = (byte) octet;
                }
                address = InetAddress.getByAddress(bytes);
            } else if (literal.matches("[A-Fa-f0-9:]+") && literal.contains(":")) {
                address = InetAddress.getByName(literal); // colon guarantees a numeric IPv6 literal, not DNS.
                if (!(address instanceof Inet6Address)) throw new IllegalArgumentException("Invalid IPv6 CIDR");
            } else {
                throw new IllegalArgumentException("Invalid target CIDR configuration");
            }
            int bits = Integer.parseInt(pieces[1]);
            if (bits == 0 || bits > address.getAddress().length * 8) throw new IllegalArgumentException("Invalid target CIDR prefix");
            byte[] masked = address.getAddress().clone();
            mask(masked, bits);
            return new TargetNetwork(masked, bits);
        } catch (UnknownHostException | NumberFormatException error) {
            throw new IllegalArgumentException("Invalid target CIDR configuration", error);
        }
    }

    public boolean contains(InetAddress candidate) {
        byte[] bytes = candidate.getAddress();
        if (bytes.length != network.length) return false;
        byte[] masked = bytes.clone();
        mask(masked, prefix);
        return Arrays.equals(network, masked);
    }

    private static void mask(byte[] bytes, int bits) {
        int whole = bits / 8;
        int partial = bits % 8;
        if (partial > 0) bytes[whole] &= (byte) (0xff << (8 - partial));
        int start = whole + (partial == 0 ? 0 : 1);
        Arrays.fill(bytes, start, bytes.length, (byte) 0);
    }
}
