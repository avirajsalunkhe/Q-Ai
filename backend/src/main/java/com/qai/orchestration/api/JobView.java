package com.qai.orchestration.api;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Read model of a job (contract: job.schema.json). Null fields are omitted from JSON. */
public record JobView(
    UUID id,
    UUID projectId,
    String type,
    String queue,
    JobState state,
    int priority,
    int attempt,
    int maxAttempts,
    String idempotencyKey,
    String correlationId,
    Map<String, Object> payload,
    Map<String, Object> result,
    Map<String, Object> checkpoint,
    Map<String, Object> progress,
    ErrorInfo error,
    String leaseOwner,
    Instant leaseExpiresAt,
    boolean cancelRequested,
    boolean pauseRequested,
    Instant nextAttemptAt,
    Instant deadLetteredAt,
    Instant createdAt,
    Instant updatedAt,
    Instant startedAt,
    Instant finishedAt
) {}
