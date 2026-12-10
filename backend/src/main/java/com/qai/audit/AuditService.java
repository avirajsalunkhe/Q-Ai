package com.qai.audit;

import com.qai.audit.domain.AuditLogEntity;
import com.qai.audit.domain.AuditLogRepository;
import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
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

    /** Who performed an action. Phase 1 actors are SYSTEM or WORKER; USER actors arrive with Phase 2 auth. */
    public record Actor(ActorType type, String id) {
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
