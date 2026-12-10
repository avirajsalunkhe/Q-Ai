package com.qai.discovery;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Canonical forms used for application-model identity. URLs are supporting evidence only: a route template groups
 * the URLs of one logical page (ids, query strings and trailing slashes do not create new pages), and module slugs
 * (lowercase, underscore-separated) build generated paths, never identity.
 */
public final class RouteKeys {

    private static final Pattern NUMERIC = Pattern.compile("\\d+");
    private static final Pattern UUID_LIKE = Pattern.compile(
        "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );
    private static final Pattern HEX_ID = Pattern.compile("(?i)[0-9a-f]{16,}");
    /** Opaque ids (ULIDs, base62 keys): long, mixed letters and digits, no separators. */
    private static final Pattern OPAQUE_ID = Pattern.compile(
        "(?=.*\\d)(?=.*[A-Za-z])[A-Za-z0-9]{16,}"
    );
    private static final Pattern NON_SLUG = Pattern.compile("[^a-z0-9]+");
    private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");
    public static final int MAX_SLUG = 63;
    public static final int MAX_ROUTE = 1000;

    private RouteKeys() {}

    /**
     * Canonical URL: lower-case scheme and host, default ports and user-info dropped, fragment dropped unless it is
     * a client-side route ("#/..." or "#!/..."), query kept. Null when the URL is not absolute http(s).
     */
    public static String canonicalUrl(String raw) {
        URI u = parse(raw);
        if (u == null) {
            return null;
        }
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost().toLowerCase(Locale.ROOT);
        int port = u.getPort();
        boolean defaultPort =
            port == -1 ||
            ("http".equals(scheme) && port == 80) ||
            ("https".equals(scheme) && port == 443);
        StringBuilder out = new StringBuilder(scheme)
            .append("://")
            .append(host);
        if (!defaultPort) {
            out.append(':').append(port);
        }
        String path =
            u.getRawPath() == null || u.getRawPath().isEmpty()
                ? "/"
                : u.getRawPath();
        out.append(path);
        if (u.getRawQuery() != null && !u.getRawQuery().isEmpty()) {
            out.append('?').append(u.getRawQuery());
        }
        String fragment = u.getRawFragment();
        if (
            fragment != null &&
            (fragment.startsWith("/") || fragment.startsWith("!/"))
        ) {
            out.append('#').append(fragment);
        }
        return truncate(out.toString(), 2048);
    }

    /**
     * Route template of a URL, without host and query: lower-case path, trailing slash and index documents removed,
     * id-like segments replaced by {id}; a client-side route fragment is appended. "/" for the root.
     */
    public static String routeKey(String raw) {
        URI u = parse(raw);
        if (u == null) {
            return null;
        }
        String route = template(u.getRawPath());
        String fragment = u.getRawFragment();
        if (
            fragment != null &&
            (fragment.startsWith("/") || fragment.startsWith("!/"))
        ) {
            String client = template(
                fragment.startsWith("!") ? fragment.substring(1) : fragment
            );
            route = ("/".equals(route) ? "" : route) + "#" + client;
        }
        return truncate(route, MAX_ROUTE);
    }

    /** Host (lower case) of an absolute URL, or null. */
    public static String host(String raw) {
        URI u = parse(raw);
        return u == null ? null : u.getHost().toLowerCase(Locale.ROOT);
    }

    private static String template(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return "/";
        }
        String[] parts = rawPath.split("/");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            String p = part.toLowerCase(Locale.ROOT);
            if (p.matches("index\\.(html?|php|aspx?|jsp)")) {
                continue;
            }
            out.append('/').append(isId(part) ? "{id}" : p);
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    static boolean isId(String segment) {
        return (
            NUMERIC.matcher(segment).matches() ||
            UUID_LIKE.matcher(segment).matches() ||
            HEX_ID.matcher(segment).matches() ||
            OPAQUE_ID.matcher(segment).matches()
        );
    }

    /** True when the route has id placeholders (a detail page of a module, not a module of its own). */
    public static boolean isDetailRoute(String route) {
        return route != null && route.contains("{id}");
    }

    /** Lowercase underscore name for generated paths, e.g. "User Roles & Permissions" -> "user_roles_permissions". */
    public static String slug(String displayName) {
        String s = displayName == null ? "" : displayName;
        s = DIACRITICS.matcher(
            Normalizer.normalize(s, Normalizer.Form.NFD)
        ).replaceAll("");
        s = NON_SLUG.matcher(s.toLowerCase(Locale.ROOT)).replaceAll("_");
        s = s.replaceAll("^_+|_+$", "");
        if (s.isEmpty()) {
            s = "module";
        } else if (Character.isDigit(s.charAt(0))) {
            s = "m_" + s;
        }
        return truncate(s, MAX_SLUG).replaceAll("_+$", "");
    }

    /** Normalized display name: trimmed, inner whitespace collapsed, at most 200 characters. */
    public static String displayName(String raw) {
        String s = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        return truncate(s, 200);
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.UTF_8)
                )
            );
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sha256Bytes(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
    private static URI parse(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 4096) {
            return null;
        }
        try {
            URI u = new URI(raw.trim());
            String scheme = u.getScheme();
            if (
                scheme == null ||
                !(
                    scheme.equalsIgnoreCase("http") ||
                    scheme.equalsIgnoreCase("https")
                ) ||
                u.getHost() == null
            ) {
                return null;
            }
            return u;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
