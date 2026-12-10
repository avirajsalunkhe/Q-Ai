package com.qai.audit.domain;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AuditLogRepository
    extends JpaRepository<AuditLogEntity, UUID>
{
    List<AuditLogEntity> findByResourceTypeAndResourceIdOrderByOccurredAtAsc(
        String resourceType,
        String resourceId
    );
}
