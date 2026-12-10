package com.qai.common.net;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/** An IPv4 or IPv6 CIDR block, parsed from literals only (never resolves host names). */
public record Cidr(byte[] network, int prefix) {
    private static final Pattern IPV4 = Pattern.compile(
        "^\\d{1,3}(\\.\\d{1,3}){3}$"
    );
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]+$");

    public static Cidr parse(String text) {
        String t = text == null ? "" : text.trim();
        int slash = t.indexOf('/');
        if (slash < 1) {
            throw invalid(text);
        }
        String address = t.substring(0, slash);
        int prefix;
        try {
            prefix = Integer.parseInt(t.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw invalid(text);
        }
        if (
            !IPV4.matcher(address).matches() &&
            !(address.contains(":") && IPV6.matcher(address).matches())
        ) {
            throw invalid(text);
        }
        byte[] bytes;
        try {
            bytes = InetAddress.getByName(address).getAddress(); // literal only, guaranteed by the patterns above
        } catch (UnknownHostException e) {
            throw invalid(text);
        }
        if (prefix < 0 || prefix > bytes.length * 8) {
            throw invalid(text);
        }
        return new Cidr(mask(bytes, prefix), prefix);
    }

    public boolean contains(InetAddress address) {
        byte[] candidate = address.getAddress();
        if (candidate.length != network.length) {
            return false;
        }
        byte[] masked = mask(candidate, prefix);
        return java.util.Arrays.equals(masked, network);
    }

    public InetAddress networkAddress() {
        try {
            return InetAddress.getByAddress(network);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return networkAddress().getHostAddress() + "/" + prefix;
    }

    @Override
    public boolean equals(Object o) {
        return (
            o instanceof Cidr c &&
            c.prefix == prefix &&
            java.util.Arrays.equals(c.network, network)
        );
    }

    @Override
    public int hashCode() {
        return 31 * java.util.Arrays.hashCode(network) + prefix;
    }

    private static byte[] mask(byte[] bytes, int prefix) {
        byte[] out = bytes.clone();
        for (int i = 0; i < out.length; i++) {
            int bits = Math.max(0, Math.min(8, prefix - i * 8));
            out[i] = (byte) (out[i] & (0xff << (8 - bits)));
        }
        return out;
    }

    private static QaiException invalid(String text) {
        return new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Invalid CIDR '" + text + "' (e.g. 10.20.0.0/16)"
        );
    }
}
