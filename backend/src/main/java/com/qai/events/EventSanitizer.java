package com.qai.events;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Makes event messages and metadata safe to store and stream. Applied by the event log to every event, whatever
 * its source (backend code or a worker), so a careless caller cannot leak secrets into Live Logs:
 * <ul>
 *   <li>values under sensitive keys (password, secret, token, api key, authorization, cookie, session, private key,
 *       request/response bodies, model reasoning) are replaced by {@value #REDACTED};</li>
 *   <li>secret-looking substrings in any string (bearer tokens, JWTs, provider API keys, AWS access keys,
 *       credentials in URLs, key=value secrets) are replaced;</li>
 *   <li>depth, keys per object, items per list and string length are bounded.</li>
 * </ul>
 */
public final class EventSanitizer {

    public static final String REDACTED = "[REDACTED]";
    static final int MAX_DEPTH = 5;
    static final int MAX_KEYS = 50;
    static final int MAX_ITEMS = 50;
    static final int MAX_STRING = 1000;
    static final int MAX_MESSAGE = 2000;

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
        "pass(word|wd|phrase)|^pass$|secret|token|api[_-]?key|apikey|^auth$|authoriz|auth[_-]?(header|token)|cookie|session|" +
            "private[_-]?key|credential|otp|totp|mfa[_-]?code|signature|" +
            "(request|response)[_-]?body|reasoning|chain[_-]?of[_-]?thought|thinking|scratchpad"
    );

    private static final Pattern COUNT_KEY = Pattern.compile(
        "tokens$|tokens?(count|used|limit|budget)$"
    );

    private static final List<Replacement> VALUE_PATTERNS = List.of(
        new Replacement(
            Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"),
            "$1 " + REDACTED
        ),
        new Replacement(
            Pattern.compile(
                "\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}"
            ),
            REDACTED
        ),
        new Replacement(Pattern.compile("\\bsk-[A-Za-z0-9_-]{12,}"), REDACTED),
        new Replacement(
            Pattern.compile("\\b(AKIA|ASIA)[A-Z0-9]{16}\\b"),
            REDACTED
        ),
        new Replacement(
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}"),
            REDACTED
        ),
        new Replacement(
            Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
            REDACTED
        ),
        new Replacement(
            Pattern.compile("(?i)(://[^/\\s:@]+:)[^@\\s/]+@"),
            "$1" + REDACTED + "@"
        ),
        new Replacement(
            Pattern.compile(
                "(?i)\\b(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|client[_-]?secret|session(id)?)" +
                    "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s&;,]+)"
            ),
            "$1$3" + REDACTED
        )
    );

    private record Replacement(Pattern pattern, String replacement) {}

    private EventSanitizer() {}

    /** Redacts secret-looking substrings and bounds the length of an event message. */
    public static String message(String message) {
        String clean = scrub(message == null ? "" : message.strip());
        return truncate(clean, MAX_MESSAGE);
    }

    /** Returns a sanitized deep copy of the metadata (never null). */
    public static Map<String, Object> metadata(Map<String, ?> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        return object(metadata, 1);
    }

    static boolean isSensitiveKey(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        return SENSITIVE_KEY.matcher(k).find();
    }

    /** Token counts (totalTokens, maxTokens, token_count …) are metrics, not secrets. */
    private static boolean isCount(String key, Object value) {
        String k = key
            .toLowerCase(Locale.ROOT)
            .replace("_", "")
            .replace("-", "");
        return value instanceof Number && COUNT_KEY.matcher(k).find();
    }

    private static Map<String, Object> object(Map<?, ?> in, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        int n = 0;
        for (Map.Entry<?, ?> e : in.entrySet()) {
            if (n++ >= MAX_KEYS) {
                out.put("_truncatedKeys", in.size() - MAX_KEYS);
                break;
            }
            String key = truncate(String.valueOf(e.getKey()), 100);
            out.put(
                key,
                e.getValue() != null &&
                    isSensitiveKey(key) &&
                    !isCount(key, e.getValue())
                    ? REDACTED
                    : value(e.getValue(), depth)
            );
        }
        return out;
    }

    private static Object value(Object v, int depth) {
        if (v == null || v instanceof Boolean || v instanceof Number) {
            return v;
        }
        if (v instanceof Map<?, ?> m) {
            return depth >= MAX_DEPTH ? "[TRUNCATED]" : object(m, depth + 1);
        }
        if (v instanceof Collection<?> c) {
            if (depth >= MAX_DEPTH) {
                return "[TRUNCATED]";
            }
            List<Object> out = new ArrayList<>();
            int n = 0;
            for (Object item : c) {
                if (n++ >= MAX_ITEMS) {
                    out.add("[+" + (c.size() - MAX_ITEMS) + " more]");
                    break;
                }
                out.add(value(item, depth + 1));
            }
            return out;
        }
        if (v instanceof Enum<?> e) {
            return e.name();
        }
        return truncate(scrub(String.valueOf(v)), MAX_STRING);
    }

    private static String scrub(String s) {
        String out = s;
        for (Replacement r : VALUE_PATTERNS) {
            out = r.pattern().matcher(out).replaceAll(r.replacement());
        }
        return out;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
