package com.qai.generation.web;

import com.qai.generation.GenerationRuntimeService;
import com.qai.generation.GenerationRuntimeService.BatchResult;
import com.qai.generation.GenerationRuntimeService.DraftBatch;
import com.qai.orchestration.api.JobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI engine API for generation.test-cases (service token + the X-Qai-Worker-Id of the worker holding the job's
 * lease). Never routed by the public proxy. The worker proposes drafts; the backend validates them against the
 * project's evidence and decides what becomes a test case.
 */
@RestController
@Tag(name = "Internal")
@RequestMapping("/internal/v1/generation/jobs/{jobId}")
public class InternalGenerationController {

    static final String WORKER = "X-Qai-Worker-Id";

    private final GenerationRuntimeService runtime;

    public InternalGenerationController(GenerationRuntimeService runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/context")
    @Operation(
        summary = "Bounded evidence pack of the leased generation job (untrusted application content)"
    )
    public ResponseEntity<Map<String, Object>> context(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.context(job));
    }

    @PostMapping("/drafts")
    @Operation(
        summary = "Submit up to 100 drafts; returns the outcome of each (created, updated, unchanged, duplicate, held, invalid)"
    )
    public BatchResult drafts(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestBody DraftBatch batch
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return runtime.submit(job, batch == null ? null : batch.drafts());
    }
}
