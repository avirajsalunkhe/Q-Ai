package com.qai.orchestration.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Worker registry entry, written only through {@link WorkerRepository#upsertHeartbeat}. */
@Entity
@Table(name = "workers")
public class WorkerEntity {

    @Id
    @Column(length = 128)
    private String id;

    @Column(nullable = false, length = 32)
    private String service;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> queues;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "job_types")
    private List<String> jobTypes;

    @Column(nullable = false)
    private int concurrency;

    @Column(name = "active_jobs", nullable = false)
    private int activeJobs;

    @Column(name = "app_version", nullable = false, length = 64)
    private String appVersion;

    @Column(length = 255)
    private String hostname;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "first_seen_at", nullable = false)
    private Instant firstSeenAt;

    @Column(name = "last_heartbeat_at", nullable = false)
    private Instant lastHeartbeatAt;

    protected WorkerEntity() {}

    public String getId() {
        return id;
    }

    public String getService() {
        return service;
    }

    public List<String> getQueues() {
        return queues;
    }

    /** Job types the worker advertised; null when the worker does not advertise them (older build). */
    public List<String> getJobTypes() {
        return jobTypes;
    }

    public String getHostname() {
        return hostname;
    }

    public int getConcurrency() {
        return concurrency;
    }

    public int getActiveJobs() {
        return activeJobs;
    }

    public String getAppVersion() {
        return appVersion;
    }

    public String getStatus() {
        return status;
    }

    public Instant getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }
}
