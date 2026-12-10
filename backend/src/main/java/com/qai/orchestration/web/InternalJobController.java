package com.qai.orchestration.web;

import com.qai.audit.AuditService.Actor;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.CompleteRequest;
import com.qai.orchestration.api.WorkerProtocol.HeartbeatRequest;
import com.qai.orchestration.api.WorkerProtocol.HeartbeatResponse;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal job API for workers and trusted services (token-protected, never exposed through the public proxy).
 * Phase 2 adds user-facing, project-authorized job endpoints under /api/v1.
 */
@RestController
@RequestMapping("/internal/v1/jobs")
@Tag(name = "Jobs (internal)")
@SecurityRequirement(name = "internalToken")
public class InternalJobController {

    private static final Actor INTERNAL_API = Actor.system("internal-api");

    private final JobService jobs;

    public InternalJobController(JobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    @Operation(
        summary = "Submit a job (201 created, 200 when an idempotency key matched an existing job)"
    )
    public ResponseEntity<JobView> submit(
        @Valid @RequestBody SubmitJobRequest request,
        @RequestHeader(
            name = "Idempotency-Key",
            required = false
        ) String idempotencyKey
    ) {
        SubmitResult result = jobs.submit(
            request,
            idempotencyKey,
            INTERNAL_API
        );
        if (!result.created()) {
            return ResponseEntity.ok(result.job());
        }
        return ResponseEntity.created(
            URI.create("/internal/v1/jobs/" + result.job().id())
        ).body(result.job());
    }

    @GetMapping("/{jobId}")
    @Operation(summary = "Get a job")
    public JobView get(@PathVariable UUID jobId) {
        return jobs.get(jobId);
    }

    @PostMapping("/{jobId}/lease")
    @Operation(
        summary = "Lease a queued job (409 JOB_NOT_LEASABLE when already taken, cancelled or not due)"
    )
    public JobView lease(
        @PathVariable UUID jobId,
        @Valid @RequestBody LeaseRequest request
    ) {
        return jobs.lease(jobId, request);
    }

    @PostMapping("/{jobId}/heartbeat")
    @Operation(
        summary = "Extend the lease; returns cancellation/pause tokens (409 LEASE_NOT_HELD when lost)"
    )
    public HeartbeatResponse heartbeat(
        @PathVariable UUID jobId,
        @Valid @RequestBody HeartbeatRequest request
    ) {
        return jobs.heartbeat(jobId, request);
    }

    @PostMapping("/{jobId}/events")
    @Operation(
        summary = "Append observable progress events (Live Logs); lease holder only, max 50 per call"
    )
    public java.util.Map<String, Integer> events(
        @PathVariable UUID jobId,
        @Valid @RequestBody com.qai.orchestration.api.WorkerProtocol.WorkerEventsRequest request
    ) {
        return java.util.Map.of("accepted", jobs.appendWorkerEvents(jobId, request));
    }

    @PostMapping("/{jobId}/complete")
    @Operation(summary = "Release the lease with an outcome")
    public JobView complete(
        @PathVariable UUID jobId,
        @Valid @RequestBody CompleteRequest request
    ) {
        return jobs.complete(jobId, request);
    }

    @PostMapping("/{jobId}/cancel")
    @Operation(summary = "Cancel a job (idempotent)")
    public JobView cancel(@PathVariable UUID jobId) {
        return jobs.cancel(jobId, INTERNAL_API);
    }

    @PostMapping("/{jobId}/pause")
    @Operation(summary = "Pause a job (idempotent)")
    public JobView pause(@PathVariable UUID jobId) {
        return jobs.pause(jobId, INTERNAL_API);
    }

    @PostMapping("/{jobId}/resume")
    @Operation(summary = "Resume a paused job")
    public JobView resume(@PathVariable UUID jobId) {
        return jobs.resume(jobId, INTERNAL_API);
    }
}
