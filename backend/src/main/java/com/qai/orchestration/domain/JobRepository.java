package com.qai.orchestration.domain;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRepository extends JpaRepository<JobEntity, UUID> {
    /**
     * Jobs of a project whose type family (the segment before the first dot) is in {@code families}, or, when
     * {@code includeOther} is true, is not one of {@code known}. Filtered by state; newest first via the pageable.
     */
    @Query(
        "SELECT j FROM JobEntity j WHERE j.projectId = :projectId AND j.state IN :states AND (" +
            "substring(j.type, 1, locate('.', j.type) - 1) IN :families OR " +
            "(:includeOther = true AND substring(j.type, 1, locate('.', j.type) - 1) NOT IN :known))"
    )
    org.springframework.data.domain.Page<JobEntity> findForProject(
        @Param("projectId") UUID projectId,
        @Param("states") java.util.Collection<com.qai.orchestration.api.JobState> states,
        @Param("families") java.util.Collection<String> families,
        @Param("includeOther") boolean includeOther,
        @Param("known") java.util.Collection<String> known,
        org.springframework.data.domain.Pageable pageable
    );

    /** Row-locks one job for a state change (SELECT ... FOR UPDATE). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM JobEntity j WHERE j.id = :id")
    Optional<JobEntity> findForUpdate(@Param("id") UUID id);

    @Query(
        value = "SELECT * FROM jobs WHERE idempotency_scope = COALESCE(:projectId, '00000000-0000-0000-0000-000000000000') " +
            "AND job_type = :type AND idempotency_key = :key",
        nativeQuery = true
    )
    Optional<JobEntity> findByIdempotencyKey(
        @Param("projectId") String projectId,
        @Param("type") String type,
        @Param("key") String key
    );

    /** Leased jobs whose lease has expired (worker crashed or stalled). SKIP LOCKED: safe across instances. */
    @Query(
        value = "SELECT id FROM jobs WHERE state IN ('RUNNING', 'CANCELLING') AND lease_expires_at < :now " +
            "ORDER BY lease_expires_at LIMIT :limit FOR UPDATE SKIP LOCKED",
        nativeQuery = true
    )
    List<String> lockExpiredLeases(
        @Param("now") Instant now,
        @Param("limit") int limit
    );

    /**
     * QUEUED jobs that are due and either never dispatched, re-queued since the last dispatch (retry), or
     * dispatched so long ago that the message is presumed lost.
     */
    @Query(
        value = "SELECT id FROM jobs WHERE state = 'QUEUED' AND next_attempt_at <= :now " +
            "AND (last_dispatched_at IS NULL OR last_dispatched_at < next_attempt_at " +
            "OR last_dispatched_at < :redispatchBefore) " +
            "ORDER BY priority DESC, next_attempt_at LIMIT :limit FOR UPDATE SKIP LOCKED",
        nativeQuery = true
    )
    List<String> lockDispatchable(
        @Param("now") Instant now,
        @Param("redispatchBefore") Instant redispatchBefore,
        @Param("limit") int limit
    );
}
