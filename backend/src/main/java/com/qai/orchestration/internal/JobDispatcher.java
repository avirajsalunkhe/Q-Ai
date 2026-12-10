package com.qai.orchestration.internal;

import com.qai.common.ids.Ids;
import com.qai.events.OutboxService;
import com.qai.events.StreamNames;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.domain.JobEntity;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Writes dispatch and dead-letter messages to the outbox in the caller's transaction. */
@Component
public class JobDispatcher {

    private final OutboxService outbox;

    public JobDispatcher(OutboxService outbox) {
        this.outbox = outbox;
    }

    /** Enqueues a JobEnvelope (contract: job-envelope.schema.json) for the job's queue stream. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void dispatch(JobEntity job, Instant now) {
        UUID messageId = Ids.newId();
        outbox.enqueue(
            messageId,
            StreamNames.streamForQueue(job.getQueue()),
            "job.dispatch",
            "job",
            job.getId().toString(),
            envelope(job, messageId, now)
        );
        job.markDispatched(now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deadLetter(JobEntity job, ErrorInfo error, Instant now) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("schemaVersion", 1);
        message.put("jobId", job.getId().toString());
        if (job.getProjectId() != null) {
            message.put("projectId", job.getProjectId().toString());
        }
        message.put("type", job.getType());
        message.put("queue", job.getQueue());
        message.put("attempt", job.getAttempt());
        message.put("errorCode", error.code());
        message.put("errorMessage", error.message());
        message.put("correlationId", job.getCorrelationId());
        message.put("deadLetteredAt", now.toString());
        outbox.enqueue(
            StreamNames.DEAD_LETTER_STREAM,
            "job.dead_lettered",
            "job",
            job.getId().toString(),
            message
        );
        job.markDeadLettered(now);
    }

    static Map<String, Object> envelope(
        JobEntity job,
        UUID messageId,
        Instant now
    ) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schemaVersion", 1);
        envelope.put("messageId", messageId.toString());
        envelope.put("jobId", job.getId().toString());
        if (job.getProjectId() != null) {
            envelope.put("projectId", job.getProjectId().toString());
        }
        envelope.put("type", job.getType());
        envelope.put("queue", job.getQueue());
        envelope.put("correlationId", job.getCorrelationId());
        envelope.put("dispatchedAt", now.toString());
        return envelope;
    }
}
