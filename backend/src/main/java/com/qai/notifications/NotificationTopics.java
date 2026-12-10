package com.qai.notifications;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which notification topics a project event belongs to (pure). Only notable events map to topics; everything else
 * stays in the event log. An event can belong to several topics (a scheduled run with failures is EXECUTION_COMPLETED,
 * TESTS_FAILED and SCHEDULED_RESULT); the first topic is the in-app notification's topic.
 */
public final class NotificationTopics {

    public static final List<String> ALL = List.of(
        "GENERATION_COMPLETED",
        "EXECUTION_COMPLETED",
        "TESTS_FAILED",
        "JOB_FAILED",
        "BUDGET_EXHAUSTED",
        "APP_CHANGED",
        "REPOSITORY_INCONSISTENT",
        "SCHEDULED_RESULT"
    );

    /** The event fields the mapping reads. */
    public record Event(
        String type,
        String severity,
        String message,
        Map<String, Object> metadata
    ) {}

    /** Topics (ordered, primary first) and the in-app title. */
    public record Match(List<String> topics, String title) {}

    private NotificationTopics() {}

    public static Match match(Event e) {
        Map<String, Object> m = e.metadata() == null ? Map.of() : e.metadata();
        Set<String> topics = new LinkedHashSet<>();
        String title;
        switch (e.type()) {
            case "execution.finished" -> {
                boolean failures =
                    number(m, "counts", "failed") +
                        number(m, "counts", "timedOut") +
                        number(m, "counts", "interrupted") >
                        0 ||
                    "FAILED".equals(m.get("state"));
                if (failures) topics.add("TESTS_FAILED");
                topics.add("EXECUTION_COMPLETED");
                if ("SCHEDULE".equals(m.get("trigger"))) topics.add(
                    "SCHEDULED_RESULT"
                );
                title = failures
                    ? "Test run finished with failures"
                    : "Test run finished";
            }
            case "generation.finished" -> {
                topics.add("GENERATION_COMPLETED");
                title = "Test case generation finished";
            }
            case "job.state_changed" -> {
                Object to = m.get("to");
                if (!"FAILED".equals(to)) return null;
                if ("AI_BUDGET_EXHAUSTED".equals(m.get("errorCode"))) {
                    topics.add("BUDGET_EXHAUSTED");
                    title = "AI budget exhausted";
                } else title = "Job failed";
                topics.add("JOB_FAILED");
            }
            case "maintenance.changes_detected" -> {
                if (!"CHANGES".equals(m.get("state"))) return null;
                topics.add("APP_CHANGED");
                title = "Application changes detected";
            }
            case "repository.reconciled" -> {
                Object state = m.get("state");
                if (
                    state == null ||
                    "CONSISTENT".equals(state) ||
                    "REPAIRED".equals(state)
                ) return null;
                topics.add("REPOSITORY_INCONSISTENT");
                title = "Repository inconsistency found";
            }
            default -> {
                return null;
            }
        }
        return new Match(List.copyOf(topics), title);
    }

    private static long number(
        Map<String, Object> m,
        String outer,
        String key
    ) {
        if (!(m.get(outer) instanceof Map<?, ?> inner)) return 0;
        return inner.get(key) instanceof Number n ? n.longValue() : 0;
    }
}
