package com.qai.events;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A stored platform event (contract: platform-event.schema.json). Message and metadata are already sanitized. */
public record ProjectEvent(
    UUID eventId,
    String eventType,
    Instant timestamp,
    UUID projectId,
    UUID jobId,
    UUID runId,
    String correlationId,
    String agentId,
    String moduleName,
    EventStage stage,
    EventSeverity severity,
    String message,
    Map<String, Object> metadata,
    Integer progressPercent,
    long sequenceNumber
) {
    /** One page of history (contract: platform-event.schema.json#/$defs/EventPage). */
    public record Page(
        List<ProjectEvent> items,
        long latestSequence,
        boolean hasMore
    ) {}
}
