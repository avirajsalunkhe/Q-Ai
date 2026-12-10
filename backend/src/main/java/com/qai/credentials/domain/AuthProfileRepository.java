package com.qai.credentials.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuthProfileRepository
    extends JpaRepository<AuthProfileEntity, UUID>
{
    Optional<AuthProfileEntity> findByIdAndProjectId(UUID id, UUID projectId);

    List<AuthProfileEntity> findTop500ByProjectIdOrderByName(UUID projectId);

    List<AuthProfileEntity> findTop500ByProjectIdAndEnvironmentIdOrderByName(
        UUID projectId,
        UUID environmentId
    );

    boolean existsByProjectIdAndEnvironmentIdAndName(
        UUID projectId,
        UUID environmentId,
        String name
    );
}
