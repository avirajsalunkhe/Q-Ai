package com.qai.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.orchestration.api.WorkerProtocol.WorkerHeartbeat;
import com.qai.orchestration.domain.WorkerEntity;
import com.qai.orchestration.domain.WorkerRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tracks worker liveness (workers table). Workers send a heartbeat every ~15 s; silent workers become STALE. */
@Service
public class WorkerRegistry {

    private final WorkerRepository workers;
    private final OrchestrationProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Duration workerRetention;

    public WorkerRegistry(
        WorkerRepository workers,
        OrchestrationProperties properties,
        ObjectMapper objectMapper,
        Clock clock,
        @Value("${qai.jobs.worker-retention:P7D}") Duration workerRetention
    ) {
        this.workers = workers;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.workerRetention = workerRetention;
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
                heartbeat.jobTypes() == null
                    ? null
                    : objectMapper.writeValueAsString(heartbeat.jobTypes()),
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

    /** Deletes STALE workers silent for longer than {@code qai.jobs.worker-retention} (default 7 days). */
    @Transactional
    public int purgeStaleWorkers() {
        return workers.deleteStale(clock.instant().minus(workerRetention));
    }

    @Transactional(readOnly = true)
    public List<WorkerEntity> activeWorkers() {
        return workers.findByStatusOrderByLastHeartbeatAtDesc("ACTIVE");
    }

    /**
     * True when an active worker on the queue can run the job type: it advertises the type, or it advertises no
     * types at all (older worker build, handled as before).
     */
    @Transactional(readOnly = true)
    public boolean hasCapableWorker(String queue, String jobType) {
        return activeOn(queue).anyMatch(w -> w.getJobTypes() == null || w.getJobTypes().contains(jobType));
    }

    /**
     * True when dispatching would be pointless: active workers serve the queue, all of them advertise their job
     * types and none supports this one. With no active worker at all the message is still dispatched: the queue
     * stream buffers it until a worker starts (and a worker that cannot run it declines it without leasing).
     */
    @Transactional(readOnly = true)
    public boolean shouldHold(String queue, String jobType) {
        List<WorkerEntity> onQueue = activeOn(queue).toList();
        return (
            !onQueue.isEmpty() &&
            onQueue.stream().allMatch(w -> w.getJobTypes() != null && !w.getJobTypes().contains(jobType))
        );
    }

    /** Public view of a registered worker (no internal ids beyond the worker id). */
    public record WorkerInfo(
        String workerId,
        String service,
        List<String> queues,
        List<String> jobTypes,
        String status,
        int concurrency,
        int activeJobs,
        String version,
        Instant lastHeartbeatAt
    ) {}

    /** Workers seen in the last 24 hours (active first by recency), at most 100. */
    @Transactional(readOnly = true)
    public List<WorkerInfo> recentWorkers() {
        return workers
            .findTop100ByLastHeartbeatAtAfterOrderByLastHeartbeatAtDesc(clock.instant().minus(java.time.Duration.ofHours(24)))
            .stream()
            .map(w -> new WorkerInfo(w.getId(), w.getService(), w.getQueues(), w.getJobTypes(), w.getStatus(), w.getConcurrency(), w.getActiveJobs(), w.getAppVersion(), w.getLastHeartbeatAt()))
            .toList();
    }

    /** One read of the active workers, answering {@link #hasCapableWorker} for many jobs without a query each. */
    @Transactional(readOnly = true)
    public java.util.function.BiPredicate<String, String> capabilitySnapshot() {
        List<WorkerEntity> active = workers.findByStatusOrderByLastHeartbeatAtDesc("ACTIVE");
        return (queue, jobType) ->
            active
                .stream()
                .anyMatch(
                    w ->
                        w.getQueues() != null &&
                        w.getQueues().contains(queue) &&
                        (w.getJobTypes() == null || w.getJobTypes().contains(jobType))
                );
    }

    private java.util.stream.Stream<WorkerEntity> activeOn(String queue) {
        return workers
            .findByStatusOrderByLastHeartbeatAtDesc("ACTIVE")
            .stream()
            .filter(w -> w.getQueues() != null && w.getQueues().contains(queue));
    }
}
