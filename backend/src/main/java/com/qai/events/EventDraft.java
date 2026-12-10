package com.qai.events;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * An event to append to the project event log. The log assigns eventId, timestamp, sequenceNumber and the current
 * correlation id, and sanitizes message and metadata before storing them.
 */
public record EventDraft(
    String eventType,
    UUID projectId,
    UUID jobId,
    UUID runId,
    String agentId,
    String moduleName,
    EventStage stage,
    EventSeverity severity,
    String message,
    Map<String, Object> metadata,
    Integer progressPercent
) {
    private static final Pattern EVENT_TYPE = Pattern.compile(
        "^[a-z][a-z0-9-]*(\\.[a-z][a-z0-9_-]*)+$"
    );

    public EventDraft {
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(severity, "severity");
        if (
            eventType == null ||
            eventType.length() > 100 ||
            !EVENT_TYPE.matcher(eventType).matches()
        ) {
            throw new IllegalArgumentException(
                "Invalid eventType: " + eventType
            );
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message is required");
        }
        if (
            progressPercent != null &&
            (progressPercent < 0 || progressPercent > 100)
        ) {
            throw new IllegalArgumentException(
                "progressPercent must be between 0 and 100"
            );
        }
        metadata = metadata == null ? Map.of() : metadata;
    }

    /** Minimal event; use the with* methods for optional fields. */
    public static EventDraft of(
        String eventType,
        UUID projectId,
        EventStage stage,
        EventSeverity severity,
        String message
    ) {
        return new EventDraft(
            eventType,
            projectId,
            null,
            null,
            null,
            null,
            stage,
            severity,
            message,
            Map.of(),
            null
        );
    }

    public EventDraft withJob(UUID job) {
        return new EventDraft(
            eventType,
            projectId,
            job,
            runId,
            agentId,
            moduleName,
            stage,
            severity,
            message,
            metadata,
            progressPercent
        );
    }

    public EventDraft withRun(UUID run) {
        return new EventDraft(
            eventType,
            projectId,
            jobId,
            run,
            agentId,
            moduleName,
            stage,
            severity,
            message,
            metadata,
            progressPercent
        );
    }

    public EventDraft withMetadata(Map<String, Object> details) {
        return new EventDraft(
            eventType,
            projectId,
            jobId,
            runId,
            agentId,
            moduleName,
            stage,
            severity,
            message,
            details,
            progressPercent
        );
    }

    public EventDraft withModule(String module) {
        return new EventDraft(
            eventType,
            projectId,
            jobId,
            runId,
            agentId,
            module,
            stage,
            severity,
            message,
            metadata,
            progressPercent
        );
    }
}
