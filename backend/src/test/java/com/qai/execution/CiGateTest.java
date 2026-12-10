package com.qai.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.execution.ExecutionStore.Counts;
import org.junit.jupiter.api.Test;

/** Regression gate: measured pass rate, failure budget, flaky policy, unfinished and not-run handling. */
class CiGateTest {

    private static final CiGate.Criteria DEFAULTS = new CiGate.Criteria(null, null, null, null, null);

    // selected, executed, passed, failed, skipped, timedOut, interrupted, flaky, notRun, retries
    private static Counts counts(int executed, int passed, int failed, int flaky, int notRun) {
        return new Counts(executed + notRun, executed, passed, failed, 0, 0, 0, flaky, notRun, 0);
    }

    @Test
    void allGreenPassesWithDefaults() {
        CiGate.Result r = CiGate.evaluate("r", "COMPLETED", counts(10, 10, 0, 0, 0), DEFAULTS);
        assertThat(r.passed()).isTrue();
        assertThat(r.passRate()).isEqualTo(100.0);
        assertThat(r.reasons()).isEmpty();
    }

    @Test
    void failuresAreCheckedAgainstRateAndBudget() {
        Counts c = counts(10, 9, 1, 0, 0);
        assertThat(CiGate.evaluate("r", "COMPLETED", c, DEFAULTS).passed()).isFalse();
        CiGate.Result lenient = CiGate.evaluate(
            "r",
            "COMPLETED",
            c,
            new CiGate.Criteria(90.0, 1, null, null, null)
        );
        assertThat(lenient.passed()).isTrue();
        assertThat(lenient.passRate()).isEqualTo(90.0);
        CiGate.Result strictBudget = CiGate.evaluate(
            "r",
            "COMPLETED",
            c,
            new CiGate.Criteria(90.0, 0, null, null, null)
        );
        assertThat(strictBudget.passed()).isFalse();
        assertThat(strictBudget.reasons()).anyMatch(s -> s.contains("1 failed"));
    }

    @Test
    void flakyCountsAsPassUnlessAskedOtherwise() {
        Counts c = counts(4, 3, 0, 1, 0);
        assertThat(CiGate.evaluate("r", "COMPLETED", c, DEFAULTS).passed()).isTrue();
        CiGate.Result strict = CiGate.evaluate("r", "COMPLETED", c, new CiGate.Criteria(null, null, true, null, null));
        assertThat(strict.passed()).isFalse();
        assertThat(strict.passRate()).isEqualTo(75.0);
        assertThat(strict.failed()).isEqualTo(1);
    }

    @Test
    void unfinishedNotRunAndEmptyRunsNeverPass() {
        assertThat(CiGate.evaluate("r", "RUNNING", counts(5, 5, 0, 0, 0), DEFAULTS).passed()).isFalse();
        assertThat(CiGate.evaluate("r", "RUNNING", counts(5, 5, 0, 0, 0), DEFAULTS).finished()).isFalse();
        CiGate.Result notRun = CiGate.evaluate("r", "COMPLETED", counts(5, 5, 0, 0, 2), DEFAULTS);
        assertThat(notRun.passed()).isFalse();
        assertThat(
            CiGate.evaluate("r", "COMPLETED", counts(5, 5, 0, 0, 2), new CiGate.Criteria(null, null, null, true, null)).passed()
        ).isTrue();
        CiGate.Result empty = CiGate.evaluate("r", "COMPLETED", counts(0, 0, 0, 0, 0), DEFAULTS);
        assertThat(empty.passed()).isFalse();
        assertThat(empty.passRate()).isZero();
        assertThat(CiGate.evaluate("r", "CANCELLED", counts(5, 5, 0, 0, 0), DEFAULTS).passed()).isFalse();
    }
}
