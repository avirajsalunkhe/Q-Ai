package com.qai.orchestration.domain;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkerRepository extends JpaRepository<WorkerEntity, String> {
    /** Atomic upsert of a worker heartbeat (no read-modify-write race between concurrent heartbeats). */
    @Modifying
    @Query(
        value = "INSERT INTO workers (id, service, queues, job_types, concurrency, active_jobs, app_version, hostname, status, " +
            "first_seen_at, last_heartbeat_at) " +
            "VALUES (:id, :service, CAST(:queues AS JSON), CAST(:jobTypes AS JSON), :concurrency, :activeJobs, :version, :hostname, " +
            "'ACTIVE', :now, :now) " +
            "ON DUPLICATE KEY UPDATE service = VALUES(service), queues = VALUES(queues), job_types = VALUES(job_types), " +
            "concurrency = VALUES(concurrency), active_jobs = VALUES(active_jobs), " +
            "app_version = VALUES(app_version), hostname = VALUES(hostname), status = 'ACTIVE', " +
            "last_heartbeat_at = VALUES(last_heartbeat_at)",
        nativeQuery = true
    )
    int upsertHeartbeat(
        @Param("id") String id,
        @Param("service") String service,
        @Param("queues") String queuesJson,
        @Param("jobTypes") String jobTypesJson,
        @Param("concurrency") int concurrency,
        @Param("activeJobs") int activeJobs,
        @Param("version") String version,
        @Param("hostname") String hostname,
        @Param("now") Instant now
    );

    @Modifying
    @Query(
        "UPDATE WorkerEntity w SET w.status = 'STALE' WHERE w.status = 'ACTIVE' AND w.lastHeartbeatAt < :cutoff"
    )
    int markStale(@Param("cutoff") Instant cutoff);

    /** Retention: removes STALE registrations silent since before the cutoff (every worker restart registers anew). */
    @Modifying
    @Query(
        "DELETE FROM WorkerEntity w WHERE w.status = 'STALE' AND w.lastHeartbeatAt < :cutoff"
    )
    int deleteStale(@Param("cutoff") Instant cutoff);

    List<WorkerEntity> findByStatusOrderByLastHeartbeatAtDesc(String status);

    List<WorkerEntity> findTop100ByLastHeartbeatAtAfterOrderByLastHeartbeatAtDesc(Instant after);
}
