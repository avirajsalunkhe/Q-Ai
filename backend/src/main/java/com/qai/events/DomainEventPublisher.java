package com.qai.events;

import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import com.qai.events.domain.ApplicationEventEntity;
import com.qai.events.domain.ApplicationEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes domain events: persists them to {@code application_events} (queryable history) and enqueues the
 * ApplicationEvent envelope on the outbox for the {@code qai:events} stream, atomically with the caller's change.
 */
@Service
public class DomainEventPublisher {

    private final ApplicationEventRepository repository;
    private final OutboxService outbox;
    private final Clock clock;

    public DomainEventPublisher(
        ApplicationEventRepository repository,
        OutboxService outbox,
        Clock clock
    ) {
        this.repository = repository;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publish(DomainEvent event) {
        UUID eventId = Ids.newId();
        Instant occurredAt = clock.instant();
        String correlationId = CorrelationId.current();
        repository.save(
            new ApplicationEventEntity(
                eventId,
                event.eventType(),
                event.schemaVersion(),
                event.projectId(),
                event.jobId(),
                event.source(),
                correlationId,
                event.payload(),
                occurredAt
            )
        );

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", eventId.toString());
        envelope.put("eventType", event.eventType());
        envelope.put("schemaVersion", event.schemaVersion());
        envelope.put("occurredAt", occurredAt.toString());
        envelope.put("correlationId", correlationId);
        if (event.projectId() != null) {
            envelope.put("projectId", event.projectId().toString());
        }
        if (event.jobId() != null) {
            envelope.put("jobId", event.jobId().toString());
        }
        envelope.put("source", event.source());
        envelope.put("payload", event.payload());
        outbox.enqueue(
            eventId,
            StreamNames.EVENT_STREAM,
            event.eventType(),
            "event",
            eventId.toString(),
            envelope
        );
        return eventId;
    }
}
