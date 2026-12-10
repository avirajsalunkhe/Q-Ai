package com.qai.projects.domain;

import java.util.Collection;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProjectRepository extends JpaRepository<ProjectEntity, UUID> {
    boolean existsByKey(String key);

    Page<ProjectEntity> findByIdIn(Collection<UUID> ids, Pageable pageable);

    Page<ProjectEntity> findByIdInAndStatus(
        Collection<UUID> ids,
        String status,
        Pageable pageable
    );

    Page<ProjectEntity> findByStatus(String status, Pageable pageable);
}
