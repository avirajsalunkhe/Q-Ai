package com.qai.common.net;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.net.IDN;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates outbound destinations (SSRF protection). A URL is accepted only if:
 * <ul>
 *   <li>the scheme is http or https, there is a host and no user-info,
 *   <li>the host matches the project's allowed domains (when any are configured),
 *   <li>the host is not a cloud metadata name, and
 *   <li>every address the host resolves to is public, or is private and explicitly approved by an administrator.
 * </ul>
 * Loopback, link-local (incl. 169.254.169.254 metadata), unspecified, multicast and other special addresses can
 * never be approved. Validation happens when configuration is saved; workers must re-check at connection time
 * (DNS can change) — see docs/SECURITY_MODEL.md.
 */
public final class UrlPolicy {

    /** Administrator-approved private destinations. */
    public interface NetworkAllowlist {
        boolean allowsHost(String host);

        boolean allowsAddress(InetAddress address);

        NetworkAllowlist NONE = new NetworkAllowlist() {
            @Override
            public boolean allowsHost(String host) {
                return false;
            }

            @Override
            public boolean allowsAddress(InetAddress address) {
                return false;
            }
        };
    }

    /** DNS resolution, replaceable in unit tests with a deterministic table. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;

        Resolver SYSTEM = InetAddress::getAllByName;
    }

    private static final Set<String> METADATA_HOSTS = Set.of(
        "metadata",
        "metadata.google.internal",
        "metadata.goog",
        "instance-data",
        "instance-data.ec2.internal",
        "metadata.azure.internal"
    );
    private static final Pattern DOMAIN_PATTERN = Pattern.compile(
        "^(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$"
    );
    private static final int MAX_URL_LENGTH = 2048;

    private final Resolver resolver;

    public UrlPolicy(Resolver resolver) {
        this.resolver = resolver;
    }

    /** Validates and returns the normalized URI. Throws 400 URL_REJECTED with a safe explanation. */
    public URI validate(
        String url,
        Collection<String> allowedDomains,
        NetworkAllowlist allowlist
    ) {
        URI uri = parse(url);
        String host = normalizeHost(uri.getHost());
        if (
            !allowedDomains.isEmpty() && !matchesAnyDomain(host, allowedDomains)
        ) {
            throw rejected(
                "host '" + host + "' is not in the project's allowed domains"
            );
        }
        if (
            METADATA_HOSTS.contains(host) ||
            (host.endsWith(".internal") && host.startsWith("metadata"))
        ) {
            throw rejected("cloud metadata endpoints are never allowed");
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            if (allowlist.allowsHost(host)) {
                return uri; // approved internal name that only resolves inside the QA network
            }
            throw rejected("host '" + host + "' cannot be resolved");
        }
        for (InetAddress address : addresses) {
            checkAddress(host, address, allowlist);
        }
        return uri;
    }

    /** Validates a redirect target (absolute or relative to {@code from}) with the same rules. */
    public URI validateRedirect(
        URI from,
        String location,
        Collection<String> allowedDomains,
        NetworkAllowlist allowlist
    ) {
        URI target;
        try {
            target = from.resolve(new URI(location));
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw rejected("redirect location is not a valid URL");
        }
        return validate(target.toString(), allowedDomains, allowlist);
    }

    /** Checks the syntax of an allowed-domain pattern: {@code example.com} or {@code *.example.com}. */
    public static String normalizeDomainPattern(String pattern) {
        String p =
            pattern == null ? "" : pattern.trim().toLowerCase(Locale.ROOT);
        if (p.length() > 253 || !DOMAIN_PATTERN.matcher(p).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Invalid domain pattern '" +
                    pattern +
                    "' (use example.com or *.example.com)"
            );
        }
        return p;
    }

    public static boolean matchesAnyDomain(
        String host,
        Collection<String> patterns
    ) {
        String h = host.toLowerCase(Locale.ROOT);
        for (String raw : patterns) {
            String p = raw.toLowerCase(Locale.ROOT);
            if (p.startsWith("*.")) {
                if (h.endsWith(p.substring(1)) && h.length() > p.length() - 1) {
                    return true;
                }
            } else if (h.equals(p)) {
                return true;
            }
        }
        return false;
    }

    /** True for addresses that may be approved by an administrator (private ranges); false for public ones. */
    public static boolean isPrivate(InetAddress a) {
        if (a.isSiteLocalAddress()) {
            return true; // 10/8, 172.16/12, 192.168/16, fec0::/10
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int b0 = b[0] & 0xff;
            int b1 = b[1] & 0xff;
            return b0 == 100 && b1 >= 64 && b1 <= 127; // carrier-grade NAT 100.64/10
        }
        return (b[0] & 0xfe) == 0xfc; // IPv6 unique local fc00::/7
    }

    /** True for addresses that must never be reached, whatever the allowlist says. */
    public static boolean isForbidden(InetAddress a) {
        if (
            a.isLoopbackAddress() ||
            a.isLinkLocalAddress() ||
            a.isAnyLocalAddress() ||
            a.isMulticastAddress()
        ) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int b0 = b[0] & 0xff;
            int b1 = b[1] & 0xff;
            return (
                b0 == 0 || // "this network"
                b0 == 127 ||
                (b0 == 169 && b1 == 254) || // link-local incl. cloud metadata
                (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0) || // IETF protocol assignments
                (b0 == 100 &&
                    b1 == 100 &&
                    (b[2] & 0xff) == 100 &&
                    (b[3] & 0xff) == 200) || // Alibaba metadata
                b0 >= 240 // reserved and broadcast
            );
        }
        if (a instanceof Inet6Address) {
            // IPv4-mapped/compatible forms are checked as IPv4 by the JDK only sometimes; normalise explicitly.
            if (isIpv4Mapped(b)) {
                try {
                    return isForbidden(
                        InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16))
                    );
                } catch (UnknownHostException e) {
                    return true;
                }
            }
            return (
                b[0] == (byte) 0xfd &&
                b[1] == 0 &&
                b[2] == (byte) 0x0e &&
                b[3] == (byte) 0xc2
            ); // fd00:ec2::/32 AWS
        }
        return true;
    }

    private static boolean isIpv4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return b[10] == (byte) 0xff && b[11] == (byte) 0xff;
    }

    private static void checkAddress(
        String host,
        InetAddress address,
        NetworkAllowlist allowlist
    ) {
        if (isForbidden(address)) {
            throw rejected(
                "host '" +
                    host +
                    "' resolves to a forbidden address (loopback, link-local or metadata)"
            );
        }
        if (
            isPrivate(address) &&
            !allowlist.allowsAddress(address) &&
            !allowlist.allowsHost(host)
        ) {
            throw rejected(
                "host '" +
                    host +
                    "' resolves to a private address; an administrator must approve it in the network allowlist"
            );
        }
    }

    private static URI parse(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL_LENGTH) {
            throw rejected(
                "URL is missing or longer than " +
                    MAX_URL_LENGTH +
                    " characters"
            );
        }
        URI uri;
        try {
            uri = new URI(url.trim()).normalize();
        } catch (URISyntaxException e) {
            throw rejected("URL is not valid");
        }
        String scheme =
            uri.getScheme() == null
                ? ""
                : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw rejected("only http and https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) {
            throw rejected("URLs must not contain credentials (user-info)");
        }
        if (uri.getHost() == null) {
            throw rejected("URL has no valid host");
        }
        return uri;
    }

    private static String normalizeHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return IDN.toASCII(h, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
    }

    private static QaiException rejected(String reason) {
        return new QaiException(
            ErrorCode.URL_REJECTED,
            "URL rejected: " + reason
        );
    }
}
