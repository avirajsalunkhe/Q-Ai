package com.qai.credentials.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CredentialRepository
    extends JpaRepository<CredentialEntity, UUID>
{
    /** Always scoped by project: a credential id from another project is "not found". */
    Optional<CredentialEntity> findByIdAndProjectId(UUID id, UUID projectId);

    List<CredentialEntity> findTop500ByProjectIdOrderByName(UUID projectId);

    boolean existsByProjectIdAndName(UUID projectId, String name);
}
