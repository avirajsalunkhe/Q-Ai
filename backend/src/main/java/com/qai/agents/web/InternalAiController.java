package com.qai.agents.web;

import com.qai.agents.AgentRuntimeService;
import com.qai.agents.AgentRuntimeService.EngineConfig;
import com.qai.agents.AgentRuntimeService.NoteInput;
import com.qai.agents.AgentRuntimeService.PageInput;
import com.qai.agents.AgentRuntimeService.TaskInput;
import com.qai.agents.AgentRuntimeService.TaskView;
import com.qai.ai.AiBudgetService;
import com.qai.ai.AiBudgetService.Reservation;
import com.qai.ai.AiBudgetService.Settlement;
import com.qai.ai.AiBudgetService.Usage;
import com.qai.ai.AiResponseCacheService;
import com.qai.ai.AiResponseCacheService.CachedResponse;
import com.qai.orchestration.api.JobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI engine API (service token + the X-Qai-Worker-Id of the worker holding the job's lease). Never routed by the
 * public proxy. Every endpoint is bounded to the leased job and its project.
 */
@RestController
@Tag(name = "Internal")
@RequestMapping("/internal/v1/ai/jobs/{jobId}")
public class InternalAiController {

    static final String WORKER = "X-Qai-Worker-Id";

    public record ReserveRequest(
        @NotBlank @Size(max = 64) String provider,
        @NotBlank @Size(max = 100) String model,
        @PositiveOrZero long promptTokens,
        @PositiveOrZero long maxOutputTokens
    ) {}

    public record SettleRequest(
        @NotBlank @Size(max = 64) String provider,
        @NotBlank @Size(max = 100) String model,
        @PositiveOrZero long inputTokens,
        @PositiveOrZero long outputTokens,
        @PositiveOrZero long cacheReadTokens,
        @PositiveOrZero long cacheWriteTokens,
        @PositiveOrZero Integer latencyMs,
        UUID agentAttemptId
    ) {}

    public record CachePut(
        @NotBlank @Size(max = 64) String provider,
        @NotBlank @Size(max = 100) String model,
        @NotNull Object response,
        @PositiveOrZero long inputTokens,
        @PositiveOrZero long outputTokens,
        @Min(60) @Max(604800) Integer ttlSeconds
    ) {}

    public record CacheHit(
        String provider,
        String model,
        String response,
        long inputTokens,
        long outputTokens
    ) {}

    public record AttemptStart(
        @Min(1) @Max(20) int attemptNumber,
        @Size(max = 64) String provider,
        @Size(max = 100) String model
    ) {}

    public record AttemptFinish(
        @NotBlank String outcome,
        Map<String, Object> error
    ) {}

    public record EvidenceRequest(
        @Size(max = 100) List<@Valid PageInput> pages,
        @Size(max = 200) List<@Valid NoteInput> notes
    ) {}

    private final AgentRuntimeService runtime;
    private final AiBudgetService budgets;
    private final AiResponseCacheService cache;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    public InternalAiController(
        AgentRuntimeService runtime,
        AiBudgetService budgets,
        AiResponseCacheService cache,
        com.fasterxml.jackson.databind.ObjectMapper json
    ) {
        this.runtime = runtime;
        this.budgets = budgets;
        this.cache = cache;
        this.json = json;
    }

    @GetMapping("/config")
    @Operation(
        summary = "Providers (credential ids only), budgets and agent policy for the leased job"
    )
    public ResponseEntity<EngineConfig> config(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.config(job));
    }

    @PostMapping("/budget/reserve")
    @Operation(
        summary = "Reserve the worst-case cost of one AI request (409 AI_BUDGET_EXHAUSTED when over budget)"
    )
    public Reservation reserve(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody ReserveRequest r
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return budgets.reserve(
            job.projectId(),
            jobId,
            r.provider(),
            r.model(),
            r.promptTokens(),
            r.maxOutputTokens()
        );
    }

    @PostMapping("/budget/{reservationId}/settle")
    @Operation(summary = "Record the actual usage of a reserved request")
    public Settlement settle(
        @PathVariable UUID jobId,
        @PathVariable UUID reservationId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody SettleRequest r
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return budgets.settle(
            job.projectId(),
            jobId,
            reservationId,
            new Usage(
                r.provider(),
                r.model(),
                r.inputTokens(),
                r.outputTokens(),
                r.cacheReadTokens(),
                r.cacheWriteTokens(),
                r.latencyMs(),
                r.agentAttemptId(),
                job.correlationId()
            )
        );
    }

    @PostMapping("/budget/{reservationId}/release")
    @Operation(
        summary = "Release a reservation that produced no billable usage"
    )
    public ResponseEntity<Void> release(
        @PathVariable UUID jobId,
        @PathVariable UUID reservationId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        budgets.release(job.projectId(), jobId, reservationId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/cache/{key}")
    @Operation(
        summary = "Project-scoped cached AI output (404 when absent or expired)"
    )
    public ResponseEntity<CacheHit> cacheGet(
        @PathVariable UUID jobId,
        @PathVariable String key,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return cache
            .get(job.projectId(), key)
            .map(this::hit)
            .map(h ->
                ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(h)
            )
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PutMapping("/cache/{key}")
    @Operation(summary = "Store a validated AI output in the project's cache")
    public ResponseEntity<Void> cachePut(
        @PathVariable UUID jobId,
        @PathVariable String key,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody CachePut r
    ) throws com.fasterxml.jackson.core.JsonProcessingException {
        JobView job = runtime.requireLease(jobId, workerId);
        cache.put(
            job.projectId(),
            key,
            r.provider(),
            r.model(),
            json.writeValueAsString(r.response()),
            r.inputTokens(),
            r.outputTokens(),
            r.ttlSeconds() == null ? null : Duration.ofSeconds(r.ttlSeconds())
        );
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/tasks")
    @Operation(summary = "The persisted task graph of the job (for recovery)")
    public List<TaskView> tasks(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        return runtime.tasks(runtime.requireLease(jobId, workerId));
    }

    @PutMapping("/tasks/{taskKey}")
    @Operation(summary = "Create or update one node of the job's task graph")
    public TaskView upsertTask(
        @PathVariable UUID jobId,
        @PathVariable String taskKey,
        @RequestHeader(WORKER) String workerId,
        @RequestBody TaskInput input
    ) {
        return runtime.upsertTask(
            runtime.requireLease(jobId, workerId),
            taskKey,
            input
        );
    }

    @PostMapping("/tasks/{taskKey}/attempts")
    @Operation(summary = "Open the attempt record of a task")
    public Map<String, UUID> startAttempt(
        @PathVariable UUID jobId,
        @PathVariable String taskKey,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody AttemptStart r
    ) {
        UUID id = runtime.startAttempt(
            runtime.requireLease(jobId, workerId),
            taskKey,
            r.attemptNumber(),
            r.provider(),
            r.model()
        );
        return Map.of("attemptId", id);
    }

    @PostMapping("/attempts/{attemptId}/finish")
    @Operation(
        summary = "Close an attempt with its outcome and sanitized error"
    )
    public ResponseEntity<Void> finishAttempt(
        @PathVariable UUID jobId,
        @PathVariable UUID attemptId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody AttemptFinish r
    ) {
        runtime.finishAttempt(
            runtime.requireLease(jobId, workerId),
            attemptId,
            r.outcome(),
            r.error()
        );
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/reuse")
    @Operation(
        summary = "Newest successful output of an agent for the same input hash in this project"
    )
    public ResponseEntity<Map<String, Object>> reuse(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestParam String agentType,
        @RequestParam String inputHash
    ) {
        return runtime
            .reusableOutput(
                runtime.requireLease(jobId, workerId),
                agentType,
                inputHash
            )
            .map(ResponseEntity::ok)
            .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/context")
    @Operation(summary = "Bounded project context for the job's agents")
    public Map<String, Object> context(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        return runtime.context(runtime.requireLease(jobId, workerId));
    }

    @PostMapping("/evidence")
    @Operation(
        summary = "Record crawl evidence (pages and notes) of the job's exploration"
    )
    public Map<String, Integer> evidence(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody EvidenceRequest r
    ) {
        int n = runtime.recordEvidence(
            runtime.requireLease(jobId, workerId),
            r.pages(),
            r.notes()
        );
        return Map.of("recorded", n);
    }

    private CacheHit hit(CachedResponse c) {
        return new CacheHit(
            c.provider(),
            c.model(),
            c.response(),
            c.inputTokens(),
            c.outputTokens()
        );
    }
}
