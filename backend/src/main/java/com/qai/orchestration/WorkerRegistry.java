package com.qai.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.orchestration.api.WorkerProtocol.WorkerHeartbeat;
import com.qai.orchestration.domain.WorkerEntity;
import com.qai.orchestration.domain.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tracks worker liveness (workers table). Workers send a heartbeat every ~15 s; silent workers become STALE. */
@Service
public class WorkerRegistry {

    private final WorkerRepository workers;
    private final OrchestrationProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public WorkerRegistry(
        WorkerRepository workers,
        OrchestrationProperties properties,
        ObjectMapper objectMapper,
        Clock clock
    ) {
        this.workers = workers;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public void heartbeat(WorkerHeartbeat heartbeat) {
        for (String queue : heartbeat.queues()) {
            if (!properties.queues().contains(queue)) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unknown queue '" + queue + "'"
                );
            }
        }
        try {
            workers.upsertHeartbeat(
                heartbeat.workerId(),
                heartbeat.service(),
                objectMapper.writeValueAsString(heartbeat.queues()),
                heartbeat.concurrency(),
                heartbeat.activeJobs(),
                heartbeat.version(),
                heartbeat.hostname(),
                clock.instant().truncatedTo(ChronoUnit.MICROS)
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise queue list", e);
        }
    }

    @Transactional
    public int markStaleWorkers() {
        Instant cutoff = clock.instant().minus(properties.workerStaleAfter());
        return workers.markStale(cutoff);
    }

    @Transactional(readOnly = true)
    public List<WorkerEntity> activeWorkers() {
        return workers.findByStatusOrderByLastHeartbeatAtDesc("ACTIVE");
    }
}
