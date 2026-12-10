package com.qai.orchestration.domain;

import com.qai.common.error.InvalidStateTransitionException;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.api.JobState;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Authoritative job record. All state changes go through methods that enforce {@link JobState} transitions;
 * callers hold a row lock (SELECT ... FOR UPDATE) while mutating, and {@code version} guards anything else.
 */
@Entity
@Table(name = "jobs")
public class JobEntity {

    @Id
    private UUID id;

    @Column(name = "project_id")
    private UUID projectId;

    @Column(name = "job_type", nullable = false, length = 100)
    private String type;

    @Column(nullable = false, length = 32)
    private String queue;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private JobState state;

    @Column(nullable = false)
    @JdbcTypeCode(SqlTypes.TINYINT) // 0..9, stored as TINYINT
    private int priority;

    @Column(nullable = false)
    private int attempt;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "correlation_id", nullable = false, length = 128)
    private String correlationId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private Map<String, Object> payload;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> result;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> checkpoint;

    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> progress;

    @JdbcTypeCode(SqlTypes.JSON)
    private ErrorInfo error;

    @Column(name = "lease_owner", length = 128)
    private String leaseOwner;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "cancel_requested", nullable = false)
    private boolean cancelRequested;

    @Column(name = "pause_requested", nullable = false)
    private boolean pauseRequested;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_dispatched_at")
    private Instant lastDispatchedAt;

    @Column(name = "dead_lettered_at")
    private Instant deadLetteredAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Version
    private Long version;

    protected JobEntity() {}

    public static JobEntity queued(
        UUID id,
        UUID projectId,
        String type,
        String queue,
        int priority,
        int maxAttempts,
        String idempotencyKey,
        String correlationId,
        Map<String, Object> payload,
        Instant now
    ) {
        JobEntity job = new JobEntity();
        job.id = id;
        job.projectId = projectId;
        job.type = type;
        job.queue = queue;
        job.state = JobState.QUEUED;
        job.priority = priority;
        job.maxAttempts = maxAttempts;
        job.idempotencyKey = idempotencyKey;
        job.correlationId = correlationId;
        job.payload = payload;
        job.nextAttemptAt = now;
        job.createdAt = now;
        job.updatedAt = now;
        return job;
    }

    private void transitionTo(JobState next, Instant now) {
        if (!state.canTransitionTo(next)) {
            throw new InvalidStateTransitionException("Job", id, state, next);
        }
        state = next;
        updatedAt = now;
    }

    /** QUEUED -> RUNNING: grants a lease and starts a new attempt. */
    public void startAttempt(String workerId, Instant now, Instant leaseUntil) {
        transitionTo(JobState.RUNNING, now);
        attempt++;
        leaseOwner = workerId;
        leaseExpiresAt = leaseUntil;
        progress = null;
        if (startedAt == null) {
            startedAt = now;
        }
    }

    public void extendLease(
        Instant leaseUntil,
        Map<String, Object> newProgress,
        Instant now
    ) {
        leaseExpiresAt = leaseUntil;
        if (newProgress != null) {
            progress = newProgress;
        }
        updatedAt = now;
    }

    /** RUNNING -> QUEUED after a retryable failure or an expired lease. */
    public void requeueForRetry(
        ErrorInfo failure,
        Instant retryAt,
        Instant now
    ) {
        transitionTo(JobState.QUEUED, now);
        releaseLease();
        error = failure;
        nextAttemptAt = retryAt;
    }

    /** Moves to a terminal state. */
    public void finish(
        JobState terminal,
        Map<String, Object> outcomeResult,
        ErrorInfo failure,
        Instant now
    ) {
        if (!terminal.isTerminal()) {
            throw new IllegalArgumentException(terminal + " is not terminal");
        }
        transitionTo(terminal, now);
        releaseLease();
        result = outcomeResult;
        error = failure;
        cancelRequested = terminal == JobState.CANCELLED || cancelRequested;
        pauseRequested = false;
        finishedAt = now;
    }

    public void markDeadLettered(Instant now) {
        deadLetteredAt = now;
    }

    /** RUNNING -> CANCELLING: the worker sees cancelRequested on its next heartbeat. */
    public void requestCancel(Instant now) {
        transitionTo(JobState.CANCELLING, now);
        cancelRequested = true;
        pauseRequested = false;
    }

    /** QUEUED -> PAUSED (not yet started) or RUNNING -> PAUSED (worker released with a checkpoint). */
    public void pause(Map<String, Object> resumeCheckpoint, Instant now) {
        transitionTo(JobState.PAUSED, now);
        releaseLease();
        pauseRequested = false;
        if (resumeCheckpoint != null) {
            checkpoint = resumeCheckpoint;
        }
    }

    /** Asks the running worker to checkpoint and release; state stays RUNNING until it does. */
    public void requestPause(Instant now) {
        pauseRequested = true;
        updatedAt = now;
    }

    public void withdrawPauseRequest(Instant now) {
        pauseRequested = false;
        updatedAt = now;
    }

    /** PAUSED -> QUEUED, eligible immediately. */
    public void resume(Instant now) {
        transitionTo(JobState.QUEUED, now);
        nextAttemptAt = now;
    }

    public void markDispatched(Instant now) {
        lastDispatchedAt = now;
    }

    private void releaseLease() {
        leaseOwner = null;
        leaseExpiresAt = null;
    }

    public boolean isLeasedBy(String workerId) {
        return (
            state.isLeased() && workerId != null && workerId.equals(leaseOwner)
        );
    }

    public boolean hasAttemptsLeft() {
        return attempt < maxAttempts;
    }

    public UUID getId() {
        return id;
    }

    public UUID getProjectId() {
        return projectId;
    }

    public String getType() {
        return type;
    }

    public String getQueue() {
        return queue;
    }

    public JobState getState() {
        return state;
    }

    public int getPriority() {
        return priority;
    }

    public int getAttempt() {
        return attempt;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public Map<String, Object> getResult() {
        return result;
    }

    public Map<String, Object> getCheckpoint() {
        return checkpoint;
    }

    public Map<String, Object> getProgress() {
        return progress;
    }

    public ErrorInfo getError() {
        return error;
    }

    public String getLeaseOwner() {
        return leaseOwner;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    public boolean isPauseRequested() {
        return pauseRequested;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant getLastDispatchedAt() {
        return lastDispatchedAt;
    }

    public Instant getDeadLetteredAt() {
        return deadLetteredAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }
}
