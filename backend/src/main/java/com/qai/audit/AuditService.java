package com.qai.audit;

import com.qai.audit.domain.AuditLogEntity;
import com.qai.audit.domain.AuditLogRepository;
import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import com.qai.common.web.PageResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditService {

    public enum ActorType {
        USER,
        SYSTEM,
        WORKER,
        AGENT,
    }

    public enum Outcome {
        SUCCESS,
        DENIED,
        FAILURE,
    }

    /** Who performed an action: a platform user, a system component, a worker or an agent. */
    public record Actor(ActorType type, String id) {
        public static Actor user(UUID userId) {
            return new Actor(ActorType.USER, userId.toString());
        }

        public static Actor system(String component) {
            return new Actor(ActorType.SYSTEM, component);
        }

        public static Actor worker(String workerId) {
            return new Actor(ActorType.WORKER, workerId);
        }
    }

    private final AuditLogRepository repository;
    private final Clock clock;

    public AuditService(AuditLogRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** contract: audit-event.schema.json */
    public record AuditEventView(
        UUID id,
        Instant occurredAt,
        Actor actor,
        String action,
        String resourceType,
        String resourceId,
        UUID projectId,
        String outcome,
        String correlationId,
        String clientIp,
        Map<String, Object> details
    ) {}

    /**
     * Records in its own transaction, so the entry survives when the caller's transaction rolls back. Use for
     * DENIED / FAILURE outcomes of operations that are about to throw.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependently(
        Actor actor,
        String action,
        String resourceType,
        String resourceId,
        UUID projectId,
        Outcome outcome,
        Map<String, Object> details
    ) {
        write(
            actor,
            action,
            resourceType,
            resourceId,
            projectId,
            outcome,
            details
        );
    }

    /** Project audit trail, newest first. Callers check audit.read first. */
    @Transactional(readOnly = true)
    public PageResponse<AuditEventView> listForProject(
        UUID projectId,
        String actionPrefix,
        Integer page,
        Integer size
    ) {
        var request = PageResponse.request(
            page,
            size,
            Sort.by(Sort.Direction.DESC, "occurredAt")
        );
        var result =
            actionPrefix == null || actionPrefix.isBlank()
                ? repository.findByProjectId(projectId, request)
                : repository.findByProjectIdAndActionStartingWith(
                      projectId,
                      actionPrefix.trim(),
                      request
                  );
        return PageResponse.of(result, e ->
            new AuditEventView(
                e.getId(),
                e.getOccurredAt(),
                new Actor(ActorType.valueOf(e.getActorType()), e.getActorId()),
                e.getAction(),
                e.getResourceType(),
                e.getResourceId(),
                e.getProjectId(),
                e.getOutcome(),
                e.getCorrelationId(),
                e.getClientIp(),
                e.getDetails()
            )
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(
        Actor actor,
        String action,
        String resourceType,
        String resourceId,
        UUID projectId,
        Outcome outcome,
        Map<String, Object> details
    ) {
        write(
            actor,
            action,
            resourceType,
            resourceId,
            projectId,
            outcome,
            details
        );
    }

    private void write(
        Actor actor,
        String action,
        String resourceType,
        String resourceId,
        UUID projectId,
        Outcome outcome,
        Map<String, Object> details
    ) {
        repository.save(
            new AuditLogEntity(
                Ids.newId(),
                clock.instant(),
                actor.type().name(),
                actor.id(),
                action,
                resourceType,
                resourceId,
                projectId,
                outcome.name(),
                CorrelationId.current(),
                details
            )
        );
    }
}
