package com.qai.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.InvalidStateTransitionException;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import com.qai.events.DomainEvent;
import com.qai.events.DomainEventPublisher;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.CompleteRequest;
import com.qai.orchestration.api.WorkerProtocol.HeartbeatRequest;
import com.qai.orchestration.api.WorkerProtocol.WorkerEvent;
import com.qai.orchestration.api.WorkerProtocol.WorkerEventsRequest;
import com.qai.orchestration.api.WorkerProtocol.HeartbeatResponse;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitResult;
import com.qai.orchestration.domain.JobAttemptEntity;
import com.qai.orchestration.domain.JobAttemptRepository;
import com.qai.orchestration.domain.JobEntity;
import com.qai.orchestration.domain.JobRepository;
import com.qai.orchestration.internal.JobDispatcher;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Job lifecycle operations. Every mutation runs in a transaction holding the job's row lock, validates the
 * transition against {@link JobState}, records attempt history, and emits a {@code job.state_changed} event and any
 * dispatch message through the outbox in that same transaction.
 */
@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final String SOURCE = "orchestration";

    /**
     * Idempotency-key prefix of jobs submitted by a schedule ({@code schedule:<scheduleId>:<epochSecond>}). Their
     * lifecycle events carry {@code trigger: SCHEDULE}, which notifications use for SCHEDULED_RESULT.
     */
    public static final String SCHEDULED_KEY_PREFIX = "schedule:";
    private static final int DEFAULT_PRIORITY = 5;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;

    private final JobRepository jobs;
    private final JobAttemptRepository attempts;
    private final JobDispatcher dispatcher;
    private final DomainEventPublisher events;
    private final ProjectEventLog projectEvents;
    private final AuditService audit;
    private final OrchestrationProperties properties;
    private final RetryPolicy retryPolicy;
    private final Clock clock;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;

    public JobService(
        JobRepository jobs,
        JobAttemptRepository attempts,
        JobDispatcher dispatcher,
        DomainEventPublisher events,
        ProjectEventLog projectEvents,
        AuditService audit,
        OrchestrationProperties properties,
        Clock clock,
        ObjectMapper objectMapper,
        TransactionTemplate transactions
    ) {
        this.jobs = jobs;
        this.attempts = attempts;
        this.dispatcher = dispatcher;
        this.events = events;
        this.projectEvents = projectEvents;
        this.audit = audit;
        this.properties = properties;
        this.retryPolicy = new RetryPolicy(
            properties.retryBaseDelay(),
            properties.retryMaxDelay(),
            () -> ThreadLocalRandom.current().nextDouble()
        );
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.transactions = transactions;
    }

    // --- submission ------------------------------------------------------------------------------------------

    /**
     * Submits a job. With an idempotency key, a repeated submission returns the original job ({@code created=false})
     * instead of creating a duplicate, including under concurrent submissions (unique index + re-read).
     */
    public SubmitResult submit(
        SubmitJobRequest request,
        String headerIdempotencyKey,
        Actor actor
    ) {
        String key = resolveIdempotencyKey(
            request.idempotencyKey(),
            headerIdempotencyKey
        );
        if (!properties.queues().contains(request.queue())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Unknown queue '" + request.queue() + "'"
            );
        }
        Map<String, Object> payload =
            request.payload() == null ? Map.of() : request.payload();
        enforcePayloadLimit(payload);

        if (key != null) {
            Optional<SubmitResult> existing = findByIdempotencyKey(
                request,
                key
            );
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        try {
            return transactions.execute(status ->
                create(request, key, payload, actor)
            );
        } catch (DataIntegrityViolationException e) {
            if (key != null) {
                Optional<SubmitResult> existing = findByIdempotencyKey(
                    request,
                    key
                );
                if (existing.isPresent()) {
                    log.info(
                        "Concurrent submission resolved by idempotency key: type={}",
                        request.type()
                    );
                    return existing.get();
                }
            }
            throw e;
        }
    }

    private SubmitResult create(
        SubmitJobRequest request,
        String key,
        Map<String, Object> payload,
        Actor actor
    ) {
        Instant now = now();
        JobEntity job = JobEntity.queued(
            Ids.newId(),
            request.projectId(),
            request.type(),
            request.queue(),
            request.priority() == null ? DEFAULT_PRIORITY : request.priority(),
            request.maxAttempts() == null
                ? DEFAULT_MAX_ATTEMPTS
                : request.maxAttempts(),
            key,
            CorrelationId.current(),
            payload,
            now
        );
        jobs.saveAndFlush(job);
        boolean dispatched = dispatcher.dispatch(job, now);
        publishStateChange(job, null);
        if (!dispatched) {
            recordAwaitingWorker(job);
        }
        audit.record(
            actor,
            "job.submit",
            "JOB",
            job.getId().toString(),
            job.getProjectId(),
            AuditService.Outcome.SUCCESS,
            Map.of("type", job.getType(), "queue", job.getQueue())
        );
        log.info(
            "Job submitted: jobId={} type={} queue={}",
            job.getId(),
            job.getType(),
            job.getQueue()
        );
        return new SubmitResult(toView(job), true);
    }

    private Optional<SubmitResult> findByIdempotencyKey(
        SubmitJobRequest request,
        String key
    ) {
        String projectId =
            request.projectId() == null ? null : request.projectId().toString();
        return jobs
            .findByIdempotencyKey(projectId, request.type(), key)
            .map(job -> new SubmitResult(toView(job), false));
    }

    private static String resolveIdempotencyKey(
        String bodyKey,
        String headerKey
    ) {
        if (
            bodyKey != null && headerKey != null && !bodyKey.equals(headerKey)
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Idempotency-Key header and body idempotencyKey differ"
            );
        }
        String key = bodyKey != null ? bodyKey : headerKey;
        if (
            key != null &&
            !key.matches(
                com.qai.orchestration.api.WorkerProtocol.IDEMPOTENCY_KEY_PATTERN
            )
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Invalid idempotency key"
            );
        }
        return key;
    }

    private void enforcePayloadLimit(Map<String, Object> payload) {
        try {
            int size = objectMapper.writeValueAsBytes(payload).length;
            if (size > properties.maxPayloadBytes()) {
                throw new QaiException(
                    ErrorCode.PAYLOAD_TOO_LARGE,
                    "Job payload is " +
                        size +
                        " bytes; limit is " +
                        properties.maxPayloadBytes()
                );
            }
        } catch (JsonProcessingException e) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Payload is not serializable"
            );
        }
    }

    // --- queries ---------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public JobView get(UUID jobId) {
        return toView(
            jobs
                .findById(jobId)
                .orElseThrow(() -> QaiException.notFound("Job", jobId))
        );
    }

    // --- worker protocol -------------------------------------------------------------------------------------

    /** Grants a lease on a QUEUED, due job. Throws JOB_NOT_LEASABLE otherwise (duplicate/stale dispatch). */
    @Transactional
    public JobView lease(UUID jobId, LeaseRequest request) {
        JobEntity job = lockJob(jobId);
        Instant now = now();
        if (
            job.getState() != JobState.QUEUED ||
            job.getNextAttemptAt().isAfter(now) ||
            !job.hasAttemptsLeft()
        ) {
            throw new QaiException(
                ErrorCode.JOB_NOT_LEASABLE,
                "Job " +
                    jobId +
                    " is " +
                    job.getState() +
                    " and cannot be leased now"
            );
        }
        JobState from = job.getState();
        job.startAttempt(
            request.workerId(),
            now,
            now.plus(properties.leaseFor(request.leaseSeconds()))
        );
        attempts.save(
            new JobAttemptEntity(
                Ids.newId(),
                job.getId(),
                job.getAttempt(),
                request.workerId(),
                now
            )
        );
        publishStateChange(job, from);
        log.info(
            "Job leased: jobId={} worker={} attempt={}",
            jobId,
            request.workerId(),
            job.getAttempt()
        );
        return toView(job);
    }

    /** Extends the lease and returns the cancellation/pause tokens. */
    @Transactional
    public HeartbeatResponse heartbeat(UUID jobId, HeartbeatRequest request) {
        JobEntity job = lockJob(jobId);
        requireLeaseHolder(job, request.workerId());
        Instant now = now();
        job.extendLease(
            now.plus(properties.leaseFor(request.leaseSeconds())),
            request.progress(),
            now
        );
        return new HeartbeatResponse(
            job.getId(),
            job.getState(),
            job.getLeaseExpiresAt(),
            job.isCancelRequested(),
            job.isPauseRequested()
        );
    }

    /**
     * Appends observable steps reported by the worker holding the lease (Live Logs). The backend sets project, job,
     * correlation id, timestamp and sequence and sanitizes message and metadata.
     *
     * @return the number of events stored
     */
    @Transactional
    public int appendWorkerEvents(UUID jobId, WorkerEventsRequest request) {
        JobEntity job = lockJob(jobId);
        requireLeaseHolder(job, request.workerId());
        if (job.getProjectId() == null) {
            throw new QaiException(ErrorCode.VALIDATION_FAILED, "Job " + jobId + " is not project-scoped; it has no event log");
        }
        for (WorkerEvent e : request.events()) {
            EventDraft draft = new EventDraft(
                e.eventType(),
                job.getProjectId(),
                job.getId(),
                e.runId() != null ? e.runId() : (job.getType().startsWith("execution.") ? job.getId() : null),
                e.agentId() != null ? e.agentId() : request.workerId(),
                e.moduleName(),
                e.stage(),
                e.severity(),
                e.message(),
                e.metadata(),
                e.progressPercent()
            );
            projectEvents.append(draft, job.getCorrelationId());
        }
        return request.events().size();
    }

    /** Releases the lease with the worker's outcome and applies the retry / dead-letter policy. */
    @Transactional
    public JobView complete(UUID jobId, CompleteRequest request) {
        JobEntity job = lockJob(jobId);
        requireLeaseHolder(job, request.workerId());
        Instant now = now();
        JobState from = job.getState();
        JobAttemptEntity attempt = currentAttempt(job);

        switch (request.outcome()) {
            case SUCCEEDED -> job.finish(
                JobState.SUCCEEDED,
                request.result(),
                null,
                now
            );
            case PARTIALLY_SUCCEEDED -> job.finish(
                JobState.PARTIALLY_SUCCEEDED,
                request.result(),
                request.error(),
                now
            );
            case CANCELLED -> {
                if (from != JobState.CANCELLING) {
                    throw new InvalidStateTransitionException(
                        "Job",
                        jobId,
                        from,
                        JobState.CANCELLED
                    );
                }
                job.finish(JobState.CANCELLED, request.result(), null, now);
            }
            case PAUSED -> job.pause(request.checkpoint(), now);
            case FAILED -> {
                ErrorInfo error = Objects.requireNonNullElse(
                    request.error(),
                    ErrorInfo.of(
                        "WORKER_FAILED",
                        "Worker reported failure without details",
                        false
                    )
                );
                failOrRetry(job, error, now);
            }
        }
        attempt.finish(request.outcome().name(), request.error(), now);
        publishStateChange(job, from);
        log.info(
            "Job released: jobId={} outcome={} state={}",
            jobId,
            request.outcome(),
            job.getState()
        );
        return toView(job);
    }

    // --- control operations ----------------------------------------------------------------------------------

    /** QUEUED/PAUSED -> CANCELLED immediately; RUNNING -> CANCELLING (worker stops on next heartbeat). Idempotent. */
    @Transactional
    public JobView cancel(UUID jobId, Actor actor) {
        JobEntity job = lockJob(jobId);
        JobState from = job.getState();
        Instant now = now();
        switch (from) {
            case QUEUED, PAUSED -> job.finish(
                JobState.CANCELLED,
                null,
                null,
                now
            );
            case RUNNING -> job.requestCancel(now);
            case CANCELLING, CANCELLED -> {
                return toView(job);
            }
            default -> throw new InvalidStateTransitionException(
                "Job",
                jobId,
                from,
                JobState.CANCELLED
            );
        }
        publishStateChange(job, from);
        auditControl(actor, "job.cancel", job);
        return toView(job);
    }

    /** QUEUED -> PAUSED immediately; RUNNING -> pause requested (worker checkpoints and releases). Idempotent. */
    @Transactional
    public JobView pause(UUID jobId, Actor actor) {
        JobEntity job = lockJob(jobId);
        JobState from = job.getState();
        Instant now = now();
        switch (from) {
            case QUEUED -> {
                job.pause(null, now);
                publishStateChange(job, from);
            }
            case RUNNING -> {
                if (job.isPauseRequested()) {
                    return toView(job);
                }
                job.requestPause(now);
            }
            case PAUSED -> {
                return toView(job);
            }
            default -> throw new InvalidStateTransitionException(
                "Job",
                jobId,
                from,
                JobState.PAUSED
            );
        }
        auditControl(actor, "job.pause", job);
        return toView(job);
    }

    /** PAUSED -> QUEUED (re-dispatched now); on RUNNING it withdraws a pending pause request. */
    @Transactional
    public JobView resume(UUID jobId, Actor actor) {
        JobEntity job = lockJob(jobId);
        JobState from = job.getState();
        Instant now = now();
        if (from == JobState.PAUSED) {
            job.resume(now);
            boolean dispatched = dispatcher.dispatch(job, now);
            publishStateChange(job, from);
            if (!dispatched) {
                recordAwaitingWorker(job);
            }
        } else if (from == JobState.RUNNING && job.isPauseRequested()) {
            job.withdrawPauseRequest(now);
        } else {
            throw new InvalidStateTransitionException(
                "Job",
                jobId,
                from,
                JobState.QUEUED
            );
        }
        auditControl(actor, "job.resume", job);
        return toView(job);
    }

    // --- recovery (called by JobMaintenance) -----------------------------------------------------------------

    /** Re-queues (or dead-letters) jobs whose worker stopped heart-beating. Returns jobs handled. */
    @Transactional
    public int reapExpiredLeases(int limit) {
        Instant now = now();
        List<UUID> ids = jobs
            .lockExpiredLeases(now, limit)
            .stream()
            .map(UUID::fromString)
            .toList();
        for (JobEntity job : jobs.findAllById(ids)) {
            JobState from = job.getState();
            ErrorInfo error = ErrorInfo.of(
                "LEASE_EXPIRED",
                "Worker " + job.getLeaseOwner() + " stopped renewing its lease",
                true
            );
            currentAttempt(job).finish(
                JobAttemptEntity.LEASE_EXPIRED,
                error,
                now
            );
            if (from == JobState.CANCELLING) {
                job.finish(JobState.CANCELLED, null, null, now);
            } else {
                failOrRetry(job, error, now);
            }
            publishStateChange(job, from);
            log.warn(
                "Lease expired: jobId={} attempt={} -> {}",
                job.getId(),
                job.getAttempt(),
                job.getState()
            );
        }
        return ids.size();
    }

    /** Dispatches due QUEUED jobs that have no live dispatch message (new retries, lost messages). */
    @Transactional
    public int dispatchDueJobs(int limit) {
        Instant now = now();
        Instant redispatchBefore = now.minus(properties.redispatchAfter());
        List<UUID> ids = jobs
            .lockDispatchable(now, redispatchBefore, limit)
            .stream()
            .map(UUID::fromString)
            .toList();
        for (JobEntity job : jobs.findAllById(ids)) {
            dispatcher.dispatch(job, now);
        }
        return ids.size();
    }

    // --- helpers ---------------------------------------------------------------------------------------------

    private void failOrRetry(JobEntity job, ErrorInfo error, Instant now) {
        if (
            job.getState() == JobState.RUNNING &&
            error.retryable() &&
            job.hasAttemptsLeft()
        ) {
            job.requeueForRetry(
                error,
                now.plus(retryPolicy.delayAfter(job.getAttempt())),
                now
            );
        } else {
            job.finish(JobState.FAILED, null, error, now);
            dispatcher.deadLetter(job, error, now);
            log.warn(
                "Job dead-lettered: jobId={} code={} attempts={}",
                job.getId(),
                error.code(),
                job.getAttempt()
            );
        }
    }

    private JobEntity lockJob(UUID jobId) {
        return jobs
            .findForUpdate(jobId)
            .orElseThrow(() -> QaiException.notFound("Job", jobId));
    }

    private static void requireLeaseHolder(JobEntity job, String workerId) {
        if (!job.isLeasedBy(workerId)) {
            throw new QaiException(
                ErrorCode.LEASE_NOT_HELD,
                "Worker does not hold the lease of job " + job.getId()
            );
        }
    }

    private JobAttemptEntity currentAttempt(JobEntity job) {
        return attempts
            .findByJobIdAndAttemptNumber(job.getId(), job.getAttempt())
            .orElseThrow(() ->
                new IllegalStateException(
                    "Missing attempt " +
                        job.getAttempt() +
                        " for job " +
                        job.getId()
                )
            );
    }

    private void publishStateChange(JobEntity job, JobState from) {
        if (from == job.getState()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", job.getId().toString());
        payload.put("type", job.getType());
        payload.put("queue", job.getQueue());
        if (from != null) {
            payload.put("from", from.name());
        }
        payload.put("to", job.getState().name());
        payload.put("attempt", job.getAttempt());
        payload.put("maxAttempts", job.getMaxAttempts());
        events.publish(
            new DomainEvent(
                from == null ? "job.created" : "job.state_changed",
                1,
                job.getProjectId(),
                job.getId(),
                SOURCE,
                payload
            )
        );
        if (job.getProjectId() != null) {
            Map<String, Object> details = new LinkedHashMap<>(payload);
            if (job.getError() != null) {
                details.put("errorCode", job.getError().code());
            }
            if (
                job.getIdempotencyKey() != null &&
                job.getIdempotencyKey().startsWith(SCHEDULED_KEY_PREFIX)
            ) {
                details.put("trigger", "SCHEDULE");
            }
            projectEvents.append(lifecycleEvent(job, from, details));
        }
    }

    /** Live Logs entry for a job state change (stage from the job type; execution jobs also carry the run id). */
    static EventDraft lifecycleEvent(JobEntity job, JobState from, Map<String, Object> details) {
        JobState to = job.getState();
        EventSeverity severity = switch (to) {
            case FAILED -> EventSeverity.ERROR;
            case CANCELLED, PARTIALLY_SUCCEEDED -> EventSeverity.WARN;
            default -> EventSeverity.INFO;
        };
        String message = from == null
            ? "Job " + job.getType() + " created (" + to.name().toLowerCase(java.util.Locale.ROOT) + ")"
            : "Job " + job.getType() + ": " + from.name() + " -> " + to.name();
        if (to == JobState.FAILED && job.getError() != null) {
            message += " (" + job.getError().code() + ")";
        }
        EventDraft draft = EventDraft.of(
            from == null ? "job.created" : "job.state_changed",
            job.getProjectId(),
            EventStage.forJobType(job.getType()),
            severity,
            message
        )
            .withJob(job.getId())
            .withMetadata(details);
        return job.getType().startsWith("execution.") ? draft.withRun(job.getId()) : draft;
    }

    /** The job stays QUEUED because no active worker supports its type; say so in Live Logs. */
    private void recordAwaitingWorker(JobEntity job) {
        if (job.getProjectId() == null) {
            return;
        }
        projectEvents.append(
            EventDraft.of(
                "job.awaiting_worker",
                job.getProjectId(),
                EventStage.forJobType(job.getType()),
                EventSeverity.WARN,
                "No active worker supports " + job.getType() + "; the job stays queued until one is registered"
            )
                .withJob(job.getId())
                .withMetadata(Map.of("type", job.getType(), "queue", job.getQueue()))
        );
    }

    private void auditControl(Actor actor, String action, JobEntity job) {
        audit.record(
            actor,
            action,
            "JOB",
            job.getId().toString(),
            job.getProjectId(),
            AuditService.Outcome.SUCCESS,
            Map.of("state", job.getState().name())
        );
    }

    /** DATETIME(6) stores microseconds; truncating keeps in-memory values identical to persisted ones. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static JobView toView(JobEntity job) {
        return new JobView(
            job.getId(),
            job.getProjectId(),
            job.getType(),
            job.getQueue(),
            job.getState(),
            job.getPriority(),
            job.getAttempt(),
            job.getMaxAttempts(),
            job.getIdempotencyKey(),
            job.getCorrelationId(),
            job.getPayload(),
            job.getResult(),
            job.getCheckpoint(),
            job.getProgress(),
            job.getError(),
            job.getLeaseOwner(),
            job.getLeaseExpiresAt(),
            job.isCancelRequested(),
            job.isPauseRequested(),
            job.getNextAttemptAt(),
            job.getDeadLetteredAt(),
            job.getCreatedAt(),
            job.getUpdatedAt(),
            job.getStartedAt(),
            job.getFinishedAt()
        );
    }
}
