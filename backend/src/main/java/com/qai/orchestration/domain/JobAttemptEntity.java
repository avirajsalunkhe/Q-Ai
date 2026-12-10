package com.qai.orchestration.domain;

import com.qai.orchestration.api.ErrorInfo;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/** One lease of a job by a worker: the attempt history MySQL keeps independently of Redis. */
@Entity
@Table(name = "job_attempts")
public class JobAttemptEntity implements Persistable<UUID> {

    public static final String RUNNING = "RUNNING";
    public static final String LEASE_EXPIRED = "LEASE_EXPIRED";

    @Id
    private UUID id;

    @Column(name = "job_id", nullable = false)
    private UUID jobId;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Column(name = "worker_id", nullable = false, length = 128)
    private String workerId;

    @Column(nullable = false, length = 24)
    private String outcome;

    @JdbcTypeCode(SqlTypes.JSON)
    private ErrorInfo error;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Transient
    private boolean isNew = true;

    protected JobAttemptEntity() {}

    public JobAttemptEntity(
        UUID id,
        UUID jobId,
        int attemptNumber,
        String workerId,
        Instant startedAt
    ) {
        this.id = id;
        this.jobId = jobId;
        this.attemptNumber = attemptNumber;
        this.workerId = workerId;
        this.outcome = RUNNING;
        this.startedAt = startedAt;
    }

    public void finish(String finalOutcome, ErrorInfo failure, Instant now) {
        this.outcome = finalOutcome;
        this.error = failure;
        this.finishedAt = now;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    public int getAttemptNumber() {
        return attemptNumber;
    }

    public String getWorkerId() {
        return workerId;
    }

    public String getOutcome() {
        return outcome;
    }
}
