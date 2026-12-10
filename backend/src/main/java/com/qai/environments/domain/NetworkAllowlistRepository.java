package com.qai.environments.domain;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NetworkAllowlistRepository
    extends JpaRepository<NetworkAllowlistEntity, UUID>
{
    boolean existsByKindAndValue(String kind, String value);

    List<NetworkAllowlistEntity> findTop500ByOrderByCreatedAtAsc();
}
