package dev.lupa.server.api;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * Where a request really came from. Behind a reverse proxy every connection has the proxy's address, so wrong
 * passwords of a stranger would count against everybody who comes through the same proxy.
 *
 * <p>The proxies to trust are named in the server's settings. Only when the connection itself comes from one of
 * them is {@code X-Forwarded-For} read, from the right: each proxy adds the address it saw at the end, so the
 * first address from the right that is not a trusted proxy is the last one a trusted proxy vouches for. What
 * stands further left was written by the client and is never believed. Without the setting the header is ignored.
 */
final class ClientAddress {

    static final ClientAddress DIRECT = new ClientAddress(List.of());

    private final List<Range> trusted;

    private ClientAddress(List<Range> trusted) {
        this.trusted = trusted;
    }

    /** Reads "10.0.0.5, 10.1.0.0/16, ::1". Throws {@link IllegalArgumentException} with a message for the administrator. */
    static ClientAddress trusting(String proxies) {
        List<Range> ranges = new ArrayList<>();
        for (String item : (proxies == null ? "" : proxies).split(",")) {
            String text = item.trim();
            if (text.isEmpty()) {
                continue;
            }
            int slash = text.indexOf('/');
            byte[] address = parse(slash < 0 ? text : text.substring(0, slash));
            if (address == null) {
                throw new IllegalArgumentException("'" + text + "' is not an address of a proxy; use an address such as 10.0.0.5 or a range such as 10.1.0.0/16");
            }
            int bits = address.length * 8;
            if (slash >= 0) {
                String length = text.substring(slash + 1);
                if (!length.matches("\\d{1,3}") || Integer.parseInt(length) > bits) {
                    throw new IllegalArgumentException("'" + text + "' is not a range; the number after / must be from 0 to " + bits);
                }
                bits = Integer.parseInt(length);
            }
            ranges.add(new Range(address, bits));
        }
        return new ClientAddress(ranges);
    }

    /**
     * @param connection the address the connection comes from
     * @param forwarded  the values of every X-Forwarded-For header, in the order they arrived; may be null
     */
    String of(InetAddress connection, List<String> forwarded) {
        String direct = connection.getHostAddress();
        if (forwarded == null || !trusts(connection.getAddress())) {
            return direct;
        }
        String[] hops = String.join(",", forwarded).split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            byte[] hop = parse(hops[i].trim());
            if (hop == null) {
                return direct; // not something a proxy writes: believe nothing in it
            }
            if (!trusts(hop)) {
                return text(hop);
            }
        }
        return direct;
    }

    private boolean trusts(byte[] address) {
        for (Range range : trusted) {
            if (range.holds(address)) {
                return true;
            }
        }
        return false;
    }

    private static String text(byte[] address) {
        try {
            return InetAddress.getByAddress(address).getHostAddress();
        } catch (UnknownHostException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The bytes of a written address, also with a port or in brackets, or null. Never asks the name service. */
    private static byte[] parse(String text) {
        String address = text;
        if (address.startsWith("[")) {
            int end = address.indexOf(']');
            address = end < 0 ? "" : address.substring(1, end);
        } else if (address.indexOf(':') > 0 && address.indexOf(':') == address.lastIndexOf(':')) {
            address = address.substring(0, address.indexOf(':')); // 10.0.0.5:41022
        }
        boolean four = address.matches("\\d{1,3}(\\.\\d{1,3}){3}");
        boolean six = address.contains(":") && address.matches("[0-9A-Fa-f:.]{2,45}");
        if (!four && !six) {
            return null;
        }
        try {
            return InetAddress.getByName(address).getAddress();
        } catch (UnknownHostException invalid) {
            return null;
        }
    }

    private static final class Range {
        private final byte[] address;
        private final int bits;

        Range(byte[] address, int bits) {
            this.address = address;
            this.bits = bits;
        }

        boolean holds(byte[] other) {
            if (other.length != address.length) {
                return false;
            }
            for (int bit = 0; bit < bits; bit++) {
                int mask = 0x80 >> (bit % 8);
                if ((address[bit / 8] & mask) != (other[bit / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
