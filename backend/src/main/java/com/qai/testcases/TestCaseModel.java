package com.qai.testcases;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The versioned test case body (contract test-case.schema.json#/$defs/TestCaseContent) and its vocabularies. */
public final class TestCaseModel {

    private TestCaseModel() {}

    public static final List<String> STATUSES = List.of(
        "DRAFT",
        "VALIDATED",
        "READY_FOR_AUTOMATION",
        "AUTOMATED",
        "BLOCKED",
        "DEPRECATED",
        "ARCHIVED"
    );
    public static final Set<String> CATEGORIES = Set.of(
        "FUNCTIONAL",
        "SMOKE",
        "REGRESSION",
        "UI",
        "API",
        "ACCESSIBILITY",
        "PERFORMANCE",
        "SECURITY",
        "NEGATIVE",
        "BOUNDARY",
        "END_TO_END",
        "INTEGRATION",
        "VISUAL"
    );
    public static final Set<String> SCENARIOS = Set.of(
        "POSITIVE",
        "NEGATIVE",
        "BOUNDARY_VALUE",
        "VALIDATION",
        "EMPTY_STATE",
        "ERROR_HANDLING",
        "PERMISSION",
        "SESSION",
        "DATA_CONSISTENCY",
        "CROSS_BROWSER",
        "BUSINESS_WORKFLOW"
    );
    public static final Set<String> PRIORITIES = Set.of("P0", "P1", "P2", "P3");
    public static final Set<String> SEVERITIES = Set.of(
        "CRITICAL",
        "MAJOR",
        "MINOR",
        "TRIVIAL"
    );
    /** Ordered from strongest to weakest. */
    public static final List<String> BASES = List.of(
        "OBSERVED",
        "DOCUMENTED",
        "INFERRED",
        "UNKNOWN"
    );
    public static final Set<String> RISKS = Set.of(
        "NONE",
        "LOW",
        "HIGH",
        "DESTRUCTIVE"
    );
    public static final Set<String> FEASIBILITIES = Set.of(
        "AUTOMATABLE",
        "PARTIAL",
        "MANUAL_ONLY"
    );
    public static final Set<String> CONFIDENCES = Set.of(
        "HIGH",
        "MEDIUM",
        "LOW"
    );
    public static final Set<String> REF_KINDS = Set.of(
        "MODULE",
        "PAGE",
        "UI_ELEMENT",
        "API_ENDPOINT",
        "EVIDENCE",
        "REQUIREMENT",
        "TEST_CASE"
    );
    /** Reference kinds that are observations of the application (support OBSERVED expectations). */
    public static final Set<String> OBSERVATION_REFS = Set.of(
        "PAGE",
        "UI_ELEMENT",
        "API_ENDPOINT",
        "EVIDENCE"
    );

    public static boolean executable(String basis) {
        return "OBSERVED".equals(basis) || "DOCUMENTED".equals(basis);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(
        Integer order,
        String action,
        String expected,
        String basis
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Expected(String text, String basis, Boolean executable) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DataItem(
        String name,
        String description,
        Boolean sensitive
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Ref(String kind, UUID id, String label) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Content(
        String title,
        String description,
        String intent,
        String category,
        String subcategory,
        String priority,
        String severity,
        List<String> tags,
        List<String> preconditions,
        List<DataItem> testData,
        List<Step> steps,
        List<Expected> expectedResults,
        List<Ref> evidenceRefs,
        String requiredRole,
        List<String> environmentRestrictions,
        String mutationRisk,
        String automationFeasibility,
        String confidence,
        List<String> dependencies,
        List<String> assumptions
    ) {
        public Content withEvidenceRefs(List<Ref> refs) {
            return new Content(
                title,
                description,
                intent,
                category,
                subcategory,
                priority,
                severity,
                tags,
                preconditions,
                testData,
                steps,
                expectedResults,
                refs,
                requiredRole,
                environmentRestrictions,
                mutationRisk,
                automationFeasibility,
                confidence,
                dependencies,
                assumptions
            );
        }

        public Content withPriority(String p) {
            return new Content(
                title,
                description,
                intent,
                category,
                subcategory,
                p,
                severity,
                tags,
                preconditions,
                testData,
                steps,
                expectedResults,
                evidenceRefs,
                requiredRole,
                environmentRestrictions,
                mutationRisk,
                automationFeasibility,
                confidence,
                dependencies,
                assumptions
            );
        }

        public Content withTags(List<String> t) {
            return new Content(
                title,
                description,
                intent,
                category,
                subcategory,
                priority,
                severity,
                t,
                preconditions,
                testData,
                steps,
                expectedResults,
                evidenceRefs,
                requiredRole,
                environmentRestrictions,
                mutationRisk,
                automationFeasibility,
                confidence,
                dependencies,
                assumptions
            );
        }

        public Content withEvidence(
            List<Ref> refs,
            List<Step> s,
            List<Expected> e,
            String conf,
            List<String> a
        ) {
            return new Content(
                title,
                description,
                intent,
                category,
                subcategory,
                priority,
                severity,
                tags,
                preconditions,
                testData,
                s,
                e,
                refs,
                requiredRole,
                environmentRestrictions,
                mutationRisk,
                automationFeasibility,
                conf,
                dependencies,
                a
            );
        }
    }
}
