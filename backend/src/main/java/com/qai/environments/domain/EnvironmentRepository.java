package com.qai.environments.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EnvironmentRepository
    extends JpaRepository<EnvironmentEntity, UUID>
{
    /** Always scoped by project: an id from another project is "not found". */
    Optional<EnvironmentEntity> findByIdAndProjectId(UUID id, UUID projectId);

    List<EnvironmentEntity> findTop200ByProjectIdOrderByName(UUID projectId);

    boolean existsByProjectIdAndKey(UUID projectId, String key);

    @Modifying(flushAutomatically = true)
    @Query(
        "update EnvironmentEntity e set e.isDefault = false where e.projectId = :projectId and e.isDefault = true"
    )
    int clearDefault(@Param("projectId") UUID projectId);
}
