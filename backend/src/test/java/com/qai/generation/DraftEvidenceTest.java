package com.qai.generation;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Expected;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DraftEvidenceTest {

    static final UUID PAGE = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-000000000001"
    );
    static final UUID REQ = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-000000000002"
    );
    static final UUID GHOST = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-000000000003"
    );

    static Content draft(List<Ref> refs, String basis) {
        return new Content(
            "Login page renders",
            null,
            null,
            "UI",
            "POSITIVE",
            "P2",
            "MINOR",
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new Step(
                    1,
                    "Open /login",
                    "The heading Sign in is shown",
                    basis
                )
            ),
            List.of(new Expected("The heading Sign in is shown", basis, true)),
            refs,
            null,
            List.of(),
            "NONE",
            "AUTOMATABLE",
            "HIGH",
            List.of(),
            List.of()
        );
    }

    @Test
    void observedClaimWithAnExistingObservationStays() {
        var known = new DraftEvidence.Known(Set.of("PAGE:" + PAGE), Set.of());
        var checked = DraftEvidence.check(
            draft(List.of(new Ref("PAGE", PAGE, null)), "OBSERVED"),
            known
        );
        assertThat(checked.downgraded()).isZero();
        assertThat(
            checked.content().expectedResults().get(0).executable()
        ).isTrue();
        assertThat(checked.content().confidence()).isEqualTo("HIGH");
    }

    @Test
    void inventedRefsAreRemovedAndClaimsDowngraded() {
        var known = new DraftEvidence.Known(Set.of("PAGE:" + PAGE), Set.of());
        var checked = DraftEvidence.check(
            draft(List.of(new Ref("PAGE", GHOST, null)), "OBSERVED"),
            known
        );
        assertThat(checked.removedRefs()).isEqualTo(1);
        assertThat(checked.content().evidenceRefs()).isEmpty();
        assertThat(
            checked.content().expectedResults().get(0).basis()
        ).isEqualTo("INFERRED");
        assertThat(
            checked.content().expectedResults().get(0).executable()
        ).isFalse();
        assertThat(checked.content().steps().get(0).basis()).isEqualTo(
            "INFERRED"
        );
        assertThat(checked.content().confidence()).isEqualTo("LOW");
        assertThat(checked.content().assumptions()).hasSize(2);
    }

    @Test
    void documentedNeedsAnApprovedRequirement() {
        var proposedOnly = new DraftEvidence.Known(
            Set.of("REQUIREMENT:" + REQ),
            Set.of()
        );
        var checked = DraftEvidence.check(
            draft(List.of(new Ref("REQUIREMENT", REQ, null)), "DOCUMENTED"),
            proposedOnly
        );
        assertThat(
            checked.content().expectedResults().get(0).basis()
        ).isEqualTo("INFERRED");
        var approved = new DraftEvidence.Known(
            Set.of("REQUIREMENT:" + REQ),
            Set.of(REQ)
        );
        var ok = DraftEvidence.check(
            draft(List.of(new Ref("REQUIREMENT", REQ, null)), "DOCUMENTED"),
            approved
        );
        assertThat(ok.content().expectedResults().get(0).basis()).isEqualTo(
            "DOCUMENTED"
        );
        assertThat(ok.content().expectedResults().get(0).executable()).isTrue();
    }

    @Test
    void checkIsDeterministic() {
        var known = new DraftEvidence.Known(Set.of("PAGE:" + PAGE), Set.of());
        Content d = draft(List.of(new Ref("PAGE", GHOST, null)), "OBSERVED");
        assertThat(DraftEvidence.check(d, known)).isEqualTo(
            DraftEvidence.check(d, known)
        );
    }
}
