package com.qai.discovery;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Second redaction pass over text evidence (DOM snapshots, accessibility trees, network summaries) before it is
 * stored or shown to AI agents. Workers redact first; this pass makes sure a worker bug cannot persist secrets or
 * obvious personal data. Free-text personal data (names, addresses) cannot be detected reliably and is limited by
 * what the worker captures (text is truncated, form values are never captured).
 */
public final class EvidenceRedactor {

    private record Rule(Pattern pattern, String replacement) {}

    private static final List<Rule> RULES = List.of(
        // Secrets
        new Rule(
            Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"),
            "$1 [REDACTED]"
        ),
        new Rule(
            Pattern.compile(
                "\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}"
            ),
            "[REDACTED_JWT]"
        ),
        new Rule(Pattern.compile("\\bsk-[A-Za-z0-9_-]{12,}"), "[REDACTED_KEY]"),
        new Rule(
            Pattern.compile("\\b(AKIA|ASIA)[A-Z0-9]{16}\\b"),
            "[REDACTED_KEY]"
        ),
        new Rule(
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}"),
            "[REDACTED_KEY]"
        ),
        new Rule(
            Pattern.compile("\\bxox[abprs]-[A-Za-z0-9-]{10,}"),
            "[REDACTED_KEY]"
        ),
        new Rule(
            Pattern.compile("(?i)(://[^/\\s:@\"']+:)[^@\\s/\"']+@"),
            "$1[REDACTED]@"
        ),
        new Rule(
            Pattern.compile(
                "(?i)\\b(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|session[_-]?id|csrf[_-]?token)" +
                    "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s&;,<>\"']+)"
            ),
            "$1$2[REDACTED]"
        ),
        // Personal data
        new Rule(
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
            "[EMAIL]"
        ),
        new Rule(
            Pattern.compile(
                "\\b[A-Z]{2}\\d{2}(?:[ ]?[A-Z0-9]{4}){3,7}(?:[ ]?[A-Z0-9]{1,4})?\\b"
            ),
            "[IBAN]"
        ),
        new Rule(Pattern.compile("\\b(?:\\d[ -]?){12,18}\\d\\b"), "[NUMBER]"),
        new Rule(Pattern.compile("\\b\\d{9,}\\b"), "[NUMBER]"),
        new Rule(
            Pattern.compile(
                "(?<![\\w-])(?:\\+\\d{1,3}[ .-]?)?(?:\\(\\d{2,4}\\)[ .-]?)?\\d{3,4}[ .-]\\d{3,4}(?:[ .-]\\d{2,4})?(?![\\w-])"
            ),
            "[PHONE]"
        )
    );

    private EvidenceRedactor() {}

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        for (Rule rule : RULES) {
            Matcher m = rule.pattern().matcher(out);
            out = m.replaceAll(rule.replacement());
        }
        return out;
    }
}
