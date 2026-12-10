package com.qai.users.domain;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserTokenRepository
    extends JpaRepository<UserTokenEntity, UUID>
{
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from UserTokenEntity t where t.tokenHash = :hash")
    Optional<UserTokenEntity> findForUpdate(@Param("hash") String tokenHash);

    /** Invalidates earlier unused tokens of the same purpose when a new one is issued. */
    @Modifying
    @Query(
        "update UserTokenEntity t set t.usedAt = :now " +
            "where t.userId = :userId and t.purpose = :purpose and t.usedAt is null"
    )
    int invalidateOpen(
        @Param("userId") UUID userId,
        @Param("purpose") UserTokenEntity.Purpose purpose,
        @Param("now") Instant now
    );
}
