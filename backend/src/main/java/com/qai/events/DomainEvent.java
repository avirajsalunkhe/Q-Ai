package com.qai.events;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A domain event to publish (contract: application-event.schema.json). The publisher assigns eventId,
 * occurredAt and correlationId. Payload values must be JSON-serializable primitives, lists or maps; render
 * timestamps as ISO-8601 UTC strings.
 */
public record DomainEvent(
    String eventType,
    int schemaVersion,
    UUID projectId,
    UUID jobId,
    String source,
    Map<String, Object> payload
) {
    private static final Pattern EVENT_TYPE = Pattern.compile(
        "^[a-z][a-z0-9-]*(\\.[a-z][a-z0-9_-]*)+$"
    );
    private static final Pattern SOURCE = Pattern.compile(
        "^[a-z][a-z0-9-]{1,63}$"
    );

    public DomainEvent {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(payload, "payload");
        if (!EVENT_TYPE.matcher(eventType).matches()) {
            throw new IllegalArgumentException(
                "Invalid eventType: " + eventType
            );
        }
        if (!SOURCE.matcher(source).matches()) {
            throw new IllegalArgumentException("Invalid source: " + source);
        }
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
    }
}
