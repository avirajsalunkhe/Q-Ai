package com.qai.common.web;

import com.qai.common.ids.Ids;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * Correlation id of the current flow. Set per request by {@link CorrelationIdFilter}, carried in the MDC (so every
 * log line includes it) and propagated into jobs, outbox messages, events and audit records.
 */
public final class CorrelationId {

    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";
    private static final Pattern VALID = Pattern.compile(
        "^[A-Za-z0-9._:-]{8,128}$"
    );

    private CorrelationId() {}

    /** The current correlation id, or a fresh one when called outside a request (e.g. scheduled tasks). */
    public static String current() {
        String value = MDC.get(MDC_KEY);
        return value != null ? value : generate();
    }

    public static String generate() {
        return "qai-" + Ids.newId();
    }

    /** Accepts a caller-supplied id only when it matches the contract pattern; otherwise generates one. */
    public static String sanitize(String candidate) {
        return candidate != null && VALID.matcher(candidate).matches()
            ? candidate
            : generate();
    }

    public static boolean isValid(String candidate) {
        return candidate != null && VALID.matcher(candidate).matches();
    }
}
