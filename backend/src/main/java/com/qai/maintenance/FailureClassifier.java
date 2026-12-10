package com.qai.maintenance;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Deterministic failure classification (pure). Only a platform observation is a SIGNAL (a test that failed and then
 * passed in the same run is flaky by definition); every pattern-based category is an INFERENCE and says so. The
 * error text it reads was sanitized by the worker.
 */
public final class FailureClassifier {

    private FailureClassifier() {}

    public record Input(
        String outcome,
        String message,
        String location,
        int attempts,
        int priorPasses,
        int priorFlaky
    ) {}

    public record Result(
        String category,
        String confidence,
        String basis,
        String summary,
        String suggestedAction,
        List<Map<String, String>> evidence
    ) {}

    private record Rule(
        String category,
        String confidence,
        Pattern pattern,
        String summary,
        String action
    ) {}

    private static Pattern p(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    private static final List<Rule> RULES = List.of(
        new Rule(
            "INFRASTRUCTURE",
            "MEDIUM",
            p(
                "browserType\\.launch|Executable doesn't exist|Target (page, context or browser|closed)|browser has been closed|" +
                    "out of memory|ENOSPC|ENOMEM|worker process (exited|crashed)|Test worker crashed|docker"
            ),
            "Likely an infrastructure problem: the browser or the test worker failed",
            "Check the worker host (browsers installed, memory, disk) and re-run"
        ),
        new Rule(
            "ENVIRONMENT",
            "MEDIUM",
            p(
                "net::ERR_|ECONNREFUSED|ECONNRESET|ENOTFOUND|EAI_AGAIN|ETIMEDOUT|socket hang up|getaddrinfo|" +
                    "\\b50[234]\\b|Bad Gateway|Service Unavailable|egress|blocked by the network policy"
            ),
            "Likely an environment problem: the application or a dependency was unreachable or refused the connection",
            "Check that the environment is up and its origins are allowed, then re-run"
        ),
        new Rule(
            "AUTH",
            "MEDIUM",
            p(
                "storageState|\\b401\\b|Unauthori[sz]ed|session (has )?expired|sign[- ]?in (failed|page)|login (failed|page)|/login"
            ),
            "Likely an authentication problem: the session was missing, expired or rejected",
            "Check the role's auth profile and credentials"
        ),
        new Rule(
            "LOCATOR",
            "MEDIUM",
            p(
                "waiting for (locator|getBy)|locator\\.[a-zA-Z]+: (Timeout|Error)|strict mode violation|resolved to 0 elements|" +
                    "element is not attached|element\\(s\\) not found|toBeVisible|not visible"
            ),
            "Likely a locator problem: an element the test uses was not found as recorded",
            "Review the locator repair proposals or re-explore the page"
        ),
        new Rule(
            "AUTOMATION_DEFECT",
            "MEDIUM",
            p(
                "SyntaxError|TypeError|ReferenceError|is not a function|Cannot read propert|is not defined|Unexpected token"
            ),
            "Likely a defect in the test code",
            "Review the generated or edited script"
        ),
        new Rule(
            "TEST_DATA",
            "LOW",
            p(
                "duplicate|already exists|unique constraint|\\b409\\b|Conflict|no (such )?(record|item|user)|test data"
            ),
            "Possibly a test data problem: the data the test relies on was missing or already used",
            "Check the test data profile and reset the data"
        )
    );

    private static final Pattern ASSERTION = p(
        "expect\\(|Expected[: ]|Received[: ]|toHave(Title|Text|URL|Count|Value)|toContainText|toEqual|toBe\\("
    );

    public static Result classify(Input in) {
        List<Map<String, String>> evidence = new ArrayList<>();
        String message = in.message() == null ? "" : in.message();
        if (!message.isBlank()) evidence.add(
            Map.of("kind", "error", "text", clip(message, 300))
        );
        if (in.location() != null && !in.location().isBlank()) evidence.add(
            Map.of("kind", "location", "text", clip(in.location(), 200))
        );
        evidence.add(
            Map.of(
                "kind",
                "history",
                "text",
                "attempts in this run: " +
                    in.attempts() +
                    "; earlier passes: " +
                    in.priorPasses() +
                    "; earlier flaky runs: " +
                    in.priorFlaky()
            )
        );
        if ("FLAKY".equals(in.outcome())) return new Result(
            "FLAKY",
            "HIGH",
            "SIGNAL",
            "Failed and then passed on a retry in the same run (observed)",
            "Watch its history; quarantine it if it keeps happening",
            evidence
        );
        for (Rule r : RULES)
            if (r.pattern().matcher(message).find()) return new Result(
                r.category(),
                r.confidence(),
                "INFERENCE",
                r.summary(),
                r.action(),
                evidence
            );
        if (ASSERTION.matcher(message).find()) {
            boolean usedToPass = in.priorPasses() > 0;
            return new Result(
                usedToPass ? "APPLICATION_DEFECT" : "AUTOMATION_DEFECT",
                usedToPass ? "MEDIUM" : "LOW",
                "INFERENCE",
                usedToPass
                    ? "Possibly an application defect: an assertion that passed before now fails"
                    : "Possibly a test defect: this assertion has never passed",
                usedToPass
                    ? "Compare the expected and received values with the requirement; report a defect if the application is wrong"
                    : "Check that the expectation matches the documented behaviour",
                evidence
            );
        }
        if (in.priorFlaky() >= 2) return new Result(
            "FLAKY",
            "LOW",
            "INFERENCE",
            "Possibly flaky: this test has been intermittent before",
            "Re-run with retries to confirm",
            evidence
        );
        if ("TIMED_OUT".equals(in.outcome())) return new Result(
            "ENVIRONMENT",
            "LOW",
            "INFERENCE",
            "Possibly a slow environment: the test exceeded its timeout",
            "Check application response times or raise the test timeout",
            evidence
        );
        return new Result(
            "UNKNOWN",
            "LOW",
            "INFERENCE",
            "The cause could not be determined from the evidence",
            null,
            evidence
        );
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
