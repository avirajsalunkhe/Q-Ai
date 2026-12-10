package com.qai.execution;

import com.qai.execution.ExecutionStore.Counts;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Regression gate for CI (pure). The pass rate is measured over executed tests: (passed + flaky) / executed, flaky
 * tests counting as failures when the pipeline asks for it. Tests that did not run (blocked mutations, unavailable
 * browsers) fail the gate unless allowed, so a gate never passes on tests that were silently skipped.
 */
public final class CiGate {

    static final Set<String> FINISHED = Set.of(
        "COMPLETED",
        "PARTIALLY_COMPLETED",
        "FAILED",
        "CANCELLED"
    );

    /** Gate criteria; null fields take the defaults (100 % pass rate, no failures, flaky allowed, nothing unrun). */
    public record Criteria(
        Double minPassRate,
        Integer maxFailed,
        Boolean flakyAsFailure,
        Boolean allowNotRun,
        Integer minExecuted
    ) {}

    /** contract: CiGateResult */
    public record Result(
        String runId,
        String state,
        boolean finished,
        boolean passed,
        double passRate,
        int executed,
        int failed,
        int flaky,
        int notRun,
        List<String> reasons
    ) {}

    private CiGate() {}

    public static Result evaluate(String runId, String state, Counts c, Criteria criteria) {
        double minRate = criteria.minPassRate() == null ? 100.0 : criteria.minPassRate();
        int maxFailed = criteria.maxFailed() == null ? 0 : criteria.maxFailed();
        boolean flakyFails = Boolean.TRUE.equals(criteria.flakyAsFailure());
        boolean allowNotRun = Boolean.TRUE.equals(criteria.allowNotRun());
        int minExecuted = criteria.minExecuted() == null ? 1 : criteria.minExecuted();
        boolean finished = FINISHED.contains(state);
        int failed = c.failed() + c.timedOut() + c.interrupted() + (flakyFails ? c.flaky() : 0);
        int good = c.passed() + (flakyFails ? 0 : c.flaky());
        double rate = c.executed() == 0 ? 0.0 : Math.round(good * 10000.0 / c.executed()) / 100.0;
        List<String> reasons = new ArrayList<>();
        if (!finished) reasons.add("Run is " + state + "; poll until it finishes");
        if ("CANCELLED".equals(state)) reasons.add("Run was cancelled");
        if (c.executed() < minExecuted) reasons.add(
            "Executed " + c.executed() + " test(s); at least " + minExecuted + " required"
        );
        if (rate < minRate) reasons.add("Pass rate " + rate + " % is below " + minRate + " %");
        if (failed > maxFailed) reasons.add(failed + " failed test(s); at most " + maxFailed + " allowed");
        if (!allowNotRun && c.notRun() > 0) reasons.add(c.notRun() + " selected test(s) did not run");
        return new Result(
            runId,
            state,
            finished,
            reasons.isEmpty(),
            rate,
            c.executed(),
            failed,
            c.flaky(),
            c.notRun(),
            List.copyOf(reasons)
        );
    }
}
