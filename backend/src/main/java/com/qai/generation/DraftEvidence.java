package com.qai.generation;

import com.qai.testcases.TestCaseModel;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Evidence validation of generated drafts (pure, deterministic). A generator may not invent behaviour: references
 * that do not exist in the project are removed; an expectation claimed as OBSERVED needs at least one existing
 * observation (page, element, endpoint or evidence) and one claimed as DOCUMENTED needs an approved requirement,
 * otherwise it is downgraded to INFERRED (an unverified assumption, never an executable assertion) and the reason is
 * added to the assumptions. A draft whose expectations are all unverified gets LOW confidence.
 */
public final class DraftEvidence {

    private DraftEvidence() {}

    /** What exists: "KIND:uuid" keys of known records, and the ids of APPROVED requirements. */
    public record Known(Set<String> refs, Set<UUID> approvedRequirements) {
        boolean exists(Ref r) {
            return refs.contains(r.kind() + ":" + r.id());
        }
    }

    public record Checked(Content content, int removedRefs, int downgraded) {}

    public static Checked check(Content c, Known known) {
        List<Ref> refs = new ArrayList<>();
        int removed = 0;
        boolean observation = false;
        boolean documented = false;
        for (Ref r : c.evidenceRefs()) {
            if (!known.exists(r)) {
                removed++;
                continue;
            }
            if (
                "REQUIREMENT".equals(r.kind()) &&
                !known.approvedRequirements().contains(r.id())
            ) {
                removed++;
                continue;
            }
            refs.add(r);
            if (TestCaseModel.OBSERVATION_REFS.contains(r.kind())) observation =
                true;
            if ("REQUIREMENT".equals(r.kind())) documented = true;
        }
        int downgraded = 0;
        List<Step> steps = new ArrayList<>();
        for (Step s : c.steps()) {
            String b = supported(s.basis(), observation, documented);
            if (s.expected() != null && !b.equals(s.basis())) downgraded++;
            steps.add(
                new Step(
                    s.order(),
                    s.action(),
                    s.expected(),
                    s.expected() == null ? null : b
                )
            );
        }
        List<Expected> expected = new ArrayList<>();
        for (Expected e : c.expectedResults()) {
            String b = supported(e.basis(), observation, documented);
            if (!b.equals(e.basis())) downgraded++;
            expected.add(
                new Expected(e.text(), b, TestCaseModel.executable(b))
            );
        }
        List<String> assumptions = new ArrayList<>(c.assumptions());
        if (removed > 0) {
            assumptions.add(
                removed +
                    " evidence reference(s) proposed by the generator do not exist or are not approved and were removed"
            );
        }
        if (downgraded > 0) {
            assumptions.add(
                downgraded +
                    " expectation(s) lacked supporting evidence or an approved requirement and are marked INFERRED (not executable)"
            );
        }
        boolean anyVerified =
            expected
                .stream()
                .anyMatch(x -> TestCaseModel.executable(x.basis())) ||
            steps
                .stream()
                .anyMatch(
                    s ->
                        s.expected() != null &&
                        TestCaseModel.executable(s.basis())
                );
        String confidence = anyVerified ? c.confidence() : "LOW";
        if (assumptions.size() > 20) assumptions = assumptions.subList(
            assumptions.size() - 20,
            assumptions.size()
        );
        return new Checked(
            c.withEvidence(refs, steps, expected, confidence, assumptions),
            removed,
            downgraded
        );
    }

    private static String supported(
        String basis,
        boolean observation,
        boolean documented
    ) {
        if (basis == null) return "UNKNOWN";
        if ("OBSERVED".equals(basis) && !observation) return "INFERRED";
        if ("DOCUMENTED".equals(basis) && !documented) return "INFERRED";
        return basis;
    }
}
