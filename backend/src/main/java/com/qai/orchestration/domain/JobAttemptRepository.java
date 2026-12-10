package com.qai.orchestration.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobAttemptRepository
    extends JpaRepository<JobAttemptEntity, UUID>
{
    Optional<JobAttemptEntity> findByJobIdAndAttemptNumber(
        UUID jobId,
        int attemptNumber
    );

    List<JobAttemptEntity> findByJobIdOrderByAttemptNumberAsc(UUID jobId);
}
