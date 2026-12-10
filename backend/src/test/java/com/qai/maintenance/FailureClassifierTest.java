package com.qai.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.maintenance.FailureClassifier.Input;
import com.qai.maintenance.FailureClassifier.Result;
import org.junit.jupiter.api.Test;

/** Failure classification: only observations are signals; patterns are labelled inferences. */
class FailureClassifierTest {

    private static Result classify(String outcome, String message, int priorPasses, int priorFlaky) {
        return FailureClassifier.classify(new Input(outcome, message, "specs/a.spec.ts:10", 2, priorPasses, priorFlaky));
    }

    @Test
    void flakyOutcomeIsAnObservedSignal() {
        Result r = classify("FLAKY", "Timeout", 0, 0);
        assertThat(r.category()).isEqualTo("FLAKY");
        assertThat(r.basis()).isEqualTo("SIGNAL");
    }

    @Test
    void patternsAreInferences() {
        assertThat(classify("FAILED", "locator.click: Timeout 5000ms exceeded. waiting for getByRole('button', { name: 'Save' })", 3, 0))
            .extracting(Result::category, Result::basis)
            .containsExactly("LOCATOR", "INFERENCE");
        assertThat(classify("FAILED", "page.goto: net::ERR_CONNECTION_REFUSED at http://app/", 3, 0).category()).isEqualTo("ENVIRONMENT");
        assertThat(classify("FAILED", "browserType.launch: Executable doesn't exist", 0, 0).category()).isEqualTo("INFRASTRUCTURE");
        assertThat(classify("FAILED", "expected 200, got 401 Unauthorized", 0, 0).category()).isEqualTo("AUTH");
        assertThat(classify("FAILED", "TypeError: Cannot read properties of undefined", 0, 0).category()).isEqualTo("AUTOMATION_DEFECT");
        assertThat(classify("FAILED", "POST /orders answered 409: order already exists", 0, 0).category()).isEqualTo("TEST_DATA");
    }

    @Test
    void assertionsDependOnHistory() {
        String assertion = "expect(page).toHaveTitle(expected)\nExpected: \"Inventory\"\nReceived: \"Error\"";
        Result passedBefore = classify("FAILED", assertion, 5, 0);
        assertThat(passedBefore.category()).isEqualTo("APPLICATION_DEFECT");
        assertThat(passedBefore.summary()).startsWith("Possibly");
        assertThat(classify("FAILED", assertion, 0, 0).category()).isEqualTo("AUTOMATION_DEFECT");
    }

    @Test
    void fallbacks() {
        assertThat(classify("FAILED", "something odd", 1, 3).category()).isEqualTo("FLAKY");
        assertThat(classify("TIMED_OUT", "Test timeout of 30000ms exceeded.", 1, 0).category()).isEqualTo("ENVIRONMENT");
        Result unknown = classify("FAILED", "something odd", 1, 0);
        assertThat(unknown.category()).isEqualTo("UNKNOWN");
        assertThat(unknown.confidence()).isEqualTo("LOW");
    }
}
