package com.qai.orchestration.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request/response bodies of the internal worker API (contract: worker-protocol.schema.json). */
public final class WorkerProtocol {

    public static final String WORKER_ID_PATTERN = "^[A-Za-z0-9._:-]{3,128}$";
    public static final String IDEMPOTENCY_KEY_PATTERN =
        "^[A-Za-z0-9._:-]{1,128}$";
    public static final String JOB_TYPE_PATTERN =
        "^[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)+$";

    private WorkerProtocol() {}

    public record SubmitJobRequest(
        UUID projectId,
        @NotBlank
        @Size(max = 100)
        @Pattern(regexp = JOB_TYPE_PATTERN)
        String type,
        @NotBlank @Size(max = 32) String queue,
        Map<String, Object> payload,
        @Min(0) @Max(9) Integer priority,
        @Min(1) @Max(20) Integer maxAttempts,
        @Pattern(regexp = IDEMPOTENCY_KEY_PATTERN) String idempotencyKey
    ) {}

    public record LeaseRequest(
        @NotBlank @Pattern(regexp = WORKER_ID_PATTERN) String workerId,
        @Min(5) @Max(600) Integer leaseSeconds
    ) {}

    public record HeartbeatRequest(
        @NotBlank @Pattern(regexp = WORKER_ID_PATTERN) String workerId,
        @Min(5) @Max(600) Integer leaseSeconds,
        Map<String, Object> progress
    ) {}

    public record HeartbeatResponse(
        UUID jobId,
        JobState state,
        Instant leaseExpiresAt,
        boolean cancelRequested,
        boolean pauseRequested
    ) {}

    public record CompleteRequest(
        @NotBlank @Pattern(regexp = WORKER_ID_PATTERN) String workerId,
        @NotNull JobOutcome outcome,
        Map<String, Object> result,
        Map<String, Object> checkpoint,
        @Valid ErrorInfo error
    ) {}

    public record WorkerHeartbeat(
        @NotBlank @Pattern(regexp = WORKER_ID_PATTERN) String workerId,
        @NotBlank
        @Pattern(regexp = "ai-engine|automation-engine|backend")
        String service,
        @NotEmpty @Size(max = 16) List<@NotBlank String> queues,
        @Min(1) @Max(64) int concurrency,
        @Min(0) int activeJobs,
        @NotBlank @Size(max = 64) String version,
        @Size(max = 255) String hostname
    ) {}

    /** Result of a submission: {@code created} is false when an idempotency key matched an existing job. */
    public record SubmitResult(JobView job, boolean created) {}
}
