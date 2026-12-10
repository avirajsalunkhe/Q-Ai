package com.qai.audit.domain;

import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditLogRepository
    extends JpaRepository<AuditLogEntity, UUID>
{
    List<AuditLogEntity> findByResourceTypeAndResourceIdOrderByOccurredAtAsc(
        String resourceType,
        String resourceId
    );

    Page<AuditLogEntity> findByProjectId(UUID projectId, Pageable pageable);

    Page<AuditLogEntity> findByProjectIdAndActionStartingWith(
        UUID projectId,
        String actionPrefix,
        Pageable pageable
    );
}
