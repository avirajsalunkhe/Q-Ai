package com.qai.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Event-to-topic mapping, topic validation, webhook signatures and retry backoff. */
class NotificationTopicsTest {

    private static NotificationTopics.Match match(String type, Map<String, Object> metadata) {
        return NotificationTopics.match(new NotificationTopics.Event(type, "INFO", "m", metadata));
    }

    @Test
    void executionResultsMapToCompletionFailureAndScheduleTopics() {
        Map<String, Object> green = Map.of("state", "COMPLETED", "counts", Map.of("failed", 0, "timedOut", 0), "trigger", "MANUAL");
        assertThat(match("execution.finished", green).topics()).containsExactly("EXECUTION_COMPLETED");
        Map<String, Object> red = Map.of("state", "COMPLETED", "counts", Map.of("failed", 2), "trigger", "SCHEDULE");
        assertThat(match("execution.finished", red).topics()).containsExactly(
            "TESTS_FAILED",
            "EXECUTION_COMPLETED",
            "SCHEDULED_RESULT"
        );
    }

    @Test
    void jobFailuresAndBudgetExhaustion() {
        assertThat(match("job.state_changed", Map.of("to", "RUNNING"))).isNull();
        assertThat(match("job.state_changed", Map.of("to", "FAILED")).topics()).containsExactly("JOB_FAILED");
        assertThat(
            match("job.state_changed", Map.of("to", "FAILED", "errorCode", "AI_BUDGET_EXHAUSTED")).topics()
        ).containsExactly("JOB_FAILED");
        assertThat(match("budget.exhausted", Map.of("limit", "JOB_TOKENS")).topics()).containsExactly(
            "BUDGET_EXHAUSTED"
        );
    }

    @Test
    void scheduledExplorationResultsAreScheduledResults() {
        Map<String, Object> ok = Map.of("to", "SUCCEEDED", "type", "exploration.discover", "trigger", "SCHEDULE");
        NotificationTopics.Match done = match("job.state_changed", ok);
        assertThat(done.topics()).containsExactly("SCHEDULED_RESULT");
        assertThat(done.title()).isEqualTo("Scheduled exploration finished (succeeded)");
        Map<String, Object> failed = Map.of("to", "FAILED", "type", "exploration.discover", "trigger", "SCHEDULE");
        assertThat(match("job.state_changed", failed).topics()).containsExactly("JOB_FAILED", "SCHEDULED_RESULT");
        // Not terminal, not scheduled, or a scheduled test run (reported by execution.finished): nothing extra.
        Map<String, Object> running = Map.of("to", "RUNNING", "type", "exploration.discover", "trigger", "SCHEDULE");
        assertThat(match("job.state_changed", running)).isNull();
        assertThat(match("job.state_changed", Map.of("to", "SUCCEEDED", "type", "exploration.discover"))).isNull();
        Map<String, Object> run = Map.of("to", "SUCCEEDED", "type", "execution.run", "trigger", "SCHEDULE");
        assertThat(match("job.state_changed", run)).isNull();
    }

    @Test
    void maintenanceAndRepositoryEventsOnlyWhenNotable() {
        assertThat(match("maintenance.changes_detected", Map.of("state", "NO_CHANGES"))).isNull();
        assertThat(match("maintenance.changes_detected", Map.of("state", "CHANGES")).topics()).containsExactly("APP_CHANGED");
        assertThat(match("repository.reconciled", Map.of("state", "CONSISTENT"))).isNull();
        assertThat(match("repository.reconciled", Map.of("state", "INCONSISTENT")).topics()).containsExactly(
            "REPOSITORY_INCONSISTENT"
        );
        assertThat(match("generation.finished", null).topics()).containsExactly("GENERATION_COMPLETED");
        assertThat(match("agent.task_started", Map.of())).isNull();
    }

    @Test
    void topicsAreValidatedAndDeduplicated() {
        assertThat(NotificationService.topics(List.of("JOB_FAILED", "JOB_FAILED", "APP_CHANGED"))).containsExactly(
            "JOB_FAILED",
            "APP_CHANGED"
        );
        assertThatThrownBy(() -> NotificationService.topics(List.of())).hasMessageContaining("at least one");
        assertThatThrownBy(() -> NotificationService.topics(List.of("EVERYTHING"))).hasMessageContaining("Unknown topic");
    }

    @Test
    void signatureIsHmacSha256OverTimestampAndBody() {
        // Recomputing with the same inputs matches; any change to secret or timestamp does not.
        byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        String sig = NotificationDispatcher.sign("secret", 1700000000L, body);
        assertThat(sig).hasSize(64).matches("[0-9a-f]+");
        assertThat(NotificationDispatcher.sign("secret", 1700000000L, body)).isEqualTo(sig);
        assertThat(NotificationDispatcher.sign("secret", 1700000001L, body)).isNotEqualTo(sig);
        assertThat(NotificationDispatcher.sign("other", 1700000000L, body)).isNotEqualTo(sig);
        // The signed message is "{timestamp}.{body}".
        assertThat(NotificationDispatcher.sign("key", 0, "x".getBytes(StandardCharsets.UTF_8))).isEqualTo(
            hmac("key", "0.x")
        );
    }

    @Test
    void backoffDoublesAndIsCapped() {
        assertThat(NotificationDispatcher.backoff(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(NotificationDispatcher.backoff(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(NotificationDispatcher.backoff(3)).isEqualTo(Duration.ofMinutes(2));
        assertThat(NotificationDispatcher.backoff(30)).isEqualTo(Duration.ofHours(1));
    }

    private static String hmac(String key, String message) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
