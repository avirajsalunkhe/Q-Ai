package com.qai.testcases;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.DataItem;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TestCaseRulesTest {

    static Content content(String title, String expectedBasis) {
        return new Content(
            title,
            "  A description ",
            null,
            "functional",
            "positive",
            "p1",
            "major",
            List.of("smoke", "Smoke", " login "),
            List.of("User is signed out"),
            List.of(new DataItem("email", "a valid account", null)),
            List.of(
                new Step(7, "Open the sign-in page", null, null),
                new Step(
                    9,
                    "Submit valid credentials",
                    "Dashboard opens",
                    expectedBasis
                )
            ),
            List.of(
                new Expected(
                    "The dashboard heading is shown",
                    expectedBasis,
                    null
                )
            ),
            List.of(),
            null,
            List.of(),
            "none",
            "automatable",
            "high",
            List.of(),
            List.of()
        );
    }

    @Test
    void normalizeTrimsRenumbersDedupesAndDerivesExecutable() {
        Content c = TestCaseRules.normalize(
            content(" Sign in ", "OBSERVED"),
            "UNKNOWN"
        );
        assertThat(c.title()).isEqualTo("Sign in");
        assertThat(c.category()).isEqualTo("FUNCTIONAL");
        assertThat(c.steps()).extracting(Step::order).containsExactly(1, 2);
        assertThat(c.tags()).hasSize(2);
        assertThat(c.expectedResults().get(0).executable()).isTrue();
        assertThat(TestCaseRules.validate(c)).isEmpty();
    }

    @Test
    void unverifiedExpectationsAreNeverExecutable() {
        Content c = TestCaseRules.normalize(
            content("Sign in", "INFERRED"),
            "UNKNOWN"
        );
        assertThat(c.expectedResults().get(0).executable()).isFalse();
        assertThat(TestCaseRules.basis(c)).isEqualTo("INFERRED");
        Content missing = TestCaseRules.normalize(
            content("Sign in", null),
            "UNKNOWN"
        );
        assertThat(missing.expectedResults().get(0).basis()).isEqualTo(
            "UNKNOWN"
        );
        assertThat(TestCaseRules.automationReadiness(missing)).isNotEmpty();
    }

    @Test
    void validateRejectsUnknownEnumsAndMissingSteps() {
        Content c = TestCaseRules.normalize(
            content("x", "OBSERVED"),
            "UNKNOWN"
        );
        Content bad = new Content(
            c.title(),
            c.description(),
            c.intent(),
            "NOT_A_CATEGORY",
            c.subcategory(),
            "P9",
            c.severity(),
            c.tags(),
            c.preconditions(),
            c.testData(),
            List.of(),
            c.expectedResults(),
            c.evidenceRefs(),
            c.requiredRole(),
            c.environmentRestrictions(),
            c.mutationRisk(),
            c.automationFeasibility(),
            c.confidence(),
            c.dependencies(),
            c.assumptions()
        );
        assertThat(TestCaseRules.validate(bad))
            .anyMatch(e -> e.startsWith("category"))
            .anyMatch(e -> e.startsWith("priority"))
            .anyMatch(e -> e.startsWith("steps"));
    }

    @Test
    void fingerprintIgnoresFormattingButNotIntent() {
        Content a = TestCaseRules.normalize(
            content("Sign in", "OBSERVED"),
            "UNKNOWN"
        );
        Content b = TestCaseRules.normalize(
            content("  SIGN-IN ", "OBSERVED"),
            "UNKNOWN"
        );
        Content other = TestCaseRules.normalize(
            content("Sign out", "OBSERVED"),
            "UNKNOWN"
        );
        assertThat(TestCaseRules.fingerprint(a))
            .isEqualTo(TestCaseRules.fingerprint(b))
            .hasSize(64);
        assertThat(TestCaseRules.fingerprint(a)).isNotEqualTo(
            TestCaseRules.fingerprint(other)
        );
        // Priority is not part of the scenario identity, but it is part of the content.
        Content p0 = a.withPriority("P0");
        assertThat(TestCaseRules.fingerprint(p0)).isEqualTo(
            TestCaseRules.fingerprint(a)
        );
        UUID module = UUID.randomUUID();
        assertThat(TestCaseRules.contentHash(p0, module)).isNotEqualTo(
            TestCaseRules.contentHash(a, module)
        );
    }

    @Test
    void contentHashIsStableAcrossCalls() {
        Content a = TestCaseRules.normalize(
            content("Sign in", "OBSERVED"),
            "UNKNOWN"
        );
        UUID module = UUID.fromString("01936b1e-7a3c-7cc2-9b1e-0123456789ab");
        assertThat(TestCaseRules.contentHash(a, module)).isEqualTo(
            TestCaseRules.contentHash(
                TestCaseRules.normalize(a, "UNKNOWN"),
                module
            )
        );
        assertThat(TestCaseRules.contentHash(a, null)).isNotEqualTo(
            TestCaseRules.contentHash(a, module)
        );
    }

    @Test
    void similarityIsJaccardOverContentTokens() {
        Content a = TestCaseRules.normalize(
            content("Sign in with valid credentials", "OBSERVED"),
            "UNKNOWN"
        );
        Content b = TestCaseRules.normalize(
            content("Sign in with valid credential", "OBSERVED"),
            "UNKNOWN"
        );
        double s = TestCaseRules.similarity(
            TestCaseRules.tokens(a),
            TestCaseRules.tokens(b)
        );
        assertThat(s).isBetween(0.8, 1.0);
        assertThat(
            TestCaseRules.similarity(TestCaseRules.tokens(a), List.of())
        ).isZero();
        assertThat(
            TestCaseRules.similarity(List.of("a", "b"), List.of("b", "c"))
        ).isEqualTo(0.333);
    }

    @Test
    void lifecycleGuardsNeverMarkIncompleteCasesAutomated() {
        Content verified = TestCaseRules.normalize(
            content("Sign in", "OBSERVED"),
            "UNKNOWN"
        );
        Content inferred = TestCaseRules.normalize(
            content("Sign in", "INFERRED"),
            "UNKNOWN"
        );
        assertThat(
            TestCaseRules.transition("DRAFT", "VALIDATED", verified, 0, null)
        ).isEmpty();
        assertThat(
            TestCaseRules.transition("DRAFT", "AUTOMATED", verified, 1, null)
        ).isNotEmpty();
        assertThat(
            TestCaseRules.transition(
                "VALIDATED",
                "READY_FOR_AUTOMATION",
                verified,
                0,
                null
            )
        ).isEmpty();
        assertThat(
            TestCaseRules.transition(
                "VALIDATED",
                "READY_FOR_AUTOMATION",
                inferred,
                0,
                null
            )
        ).isNotEmpty();
        assertThat(
            TestCaseRules.transition(
                "READY_FOR_AUTOMATION",
                "AUTOMATED",
                verified,
                0,
                null
            )
        ).contains("No test script is linked to the case");
        assertThat(
            TestCaseRules.transition(
                "READY_FOR_AUTOMATION",
                "AUTOMATED",
                verified,
                1,
                null
            )
        ).isEmpty();
        assertThat(
            TestCaseRules.transition("BLOCKED", "AUTOMATED", verified, 1, null)
        ).isNotEmpty();
        assertThat(
            TestCaseRules.transition("DRAFT", "BLOCKED", verified, 0, " ")
        ).isNotEmpty();
        assertThat(
            TestCaseRules.transition(
                "DRAFT",
                "BLOCKED",
                verified,
                0,
                "Environment down"
            )
        ).isEmpty();
        assertThat(
            TestCaseRules.transition("ARCHIVED", "DRAFT", verified, 0, null)
        ).isNotEmpty();
        assertThat(TestCaseRules.reviewed("AUTOMATED")).isTrue();
        assertThat(TestCaseRules.reviewed("DRAFT")).isFalse();
    }

    @Test
    void refsKeepTheirKindAndId() {
        UUID id = UUID.randomUUID();
        Content c = TestCaseRules.normalize(
            content("Sign in", "OBSERVED"),
            "UNKNOWN"
        );
        Content withRef = c.withEvidence(
            List.of(new Ref("page", id, "Login"), new Ref("PAGE", id, null)),
            c.steps(),
            c.expectedResults(),
            c.confidence(),
            c.assumptions()
        );
        Content n = TestCaseRules.normalize(withRef, "UNKNOWN");
        assertThat(n.evidenceRefs()).containsExactly(new Ref("PAGE", id, null));
    }
}
