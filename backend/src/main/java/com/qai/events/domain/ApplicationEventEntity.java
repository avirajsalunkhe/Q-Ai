package com.qai.events.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/** Immutable record of a published domain event (append-only). */
@Entity
@Table(name = "application_events")
public class ApplicationEventEntity implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "schema_version", nullable = false)
    private int schemaVersion;

    @Column(name = "project_id")
    private UUID projectId;

    @Column(name = "job_id")
    private UUID jobId;

    @Column(nullable = false, length = 64)
    private String source;

    @Column(name = "correlation_id", nullable = false, length = 128)
    private String correlationId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private Map<String, Object> payload;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Transient
    private boolean isNew = true;

    protected ApplicationEventEntity() {}

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public ApplicationEventEntity(
        UUID id,
        String eventType,
        int schemaVersion,
        UUID projectId,
        UUID jobId,
        String source,
        String correlationId,
        Map<String, Object> payload,
        Instant occurredAt
    ) {
        this.id = id;
        this.eventType = eventType;
        this.schemaVersion = schemaVersion;
        this.projectId = projectId;
        this.jobId = jobId;
        this.source = source;
        this.correlationId = correlationId;
        this.payload = payload;
        this.occurredAt = occurredAt;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getEventType() {
        return eventType;
    }

    public UUID getJobId() {
        return jobId;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }
}
