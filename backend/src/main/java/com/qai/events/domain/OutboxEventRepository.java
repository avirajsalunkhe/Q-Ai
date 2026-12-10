package com.qai.events.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxEventRepository
    extends JpaRepository<OutboxEventEntity, UUID>
{
    /**
     * Locks a batch of due, unpublished rows. SKIP LOCKED lets several backend instances relay concurrently
     * without blocking on (or double-publishing) each other's rows.
     */
    @Query(
        value = "SELECT id FROM outbox_events WHERE published_at IS NULL AND available_at <= :now " +
            "ORDER BY created_at LIMIT :limit FOR UPDATE SKIP LOCKED",
        nativeQuery = true
    )
    List<String> lockDueIds(
        @Param("now") Instant now,
        @Param("limit") int limit
    );

    @Query(
        "SELECT COUNT(o) FROM OutboxEventEntity o WHERE o.publishedAt IS NULL"
    )
    long countPending();
}
