package com.qai.generation.web;

import com.qai.generation.ScriptRunService;
import com.qai.generation.ScriptRunService.Ack;
import com.qai.generation.ScriptRunService.Bodies;
import com.qai.generation.ScriptRunService.BuildResult;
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
 * Worker API of script runs (service token + the X-Qai-Worker-Id of the worker holding the job's lease): the
 * automation engine builds and validates (script.build), the AI engine authors test bodies (script.author). Never
 * routed by the public proxy.
 */
@RestController
@Tag(name = "Internal")
@RequestMapping("/internal/v1/scripts/jobs/{jobId}")
public class InternalScriptController {

    private final ScriptRunService runs;

    public InternalScriptController(ScriptRunService runs) {
        this.runs = runs;
    }

    @GetMapping("/context")
    @Operation(summary = "Build input of the leased script.build job (test cases with their evidence, kept files)")
    public ResponseEntity<Map<String, Object>> context(
        @PathVariable UUID jobId,
        @RequestHeader(InternalGenerationController.WORKER) String workerId
    ) {
        JobView job = runs.requireLease(jobId, workerId, ScriptRunService.BUILD_JOB);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs.buildContext(job));
    }

    @PostMapping("/result")
    @Operation(summary = "Validated files and diagnostics of a script.build job; advances the run")
    public Ack result(
        @PathVariable UUID jobId,
        @RequestHeader(InternalGenerationController.WORKER) String workerId,
        @RequestBody BuildResult result
    ) {
        JobView job = runs.requireLease(jobId, workerId, ScriptRunService.BUILD_JOB);
        return runs.buildResult(job, result);
    }

    @GetMapping("/author-context")
    @Operation(summary = "Cases the leased script.author job must write or repair (with sanitized diagnostics)")
    public ResponseEntity<Map<String, Object>> authorContext(
        @PathVariable UUID jobId,
        @RequestHeader(InternalGenerationController.WORKER) String workerId
    ) {
        JobView job = runs.requireLease(jobId, workerId, ScriptRunService.AUTHOR_JOB);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(runs.authorContext(job));
    }

    @PostMapping("/bodies")
    @Operation(summary = "Test bodies written by the script-authoring agent; starts the next build")
    public Ack bodies(
        @PathVariable UUID jobId,
        @RequestHeader(InternalGenerationController.WORKER) String workerId,
        @RequestBody Bodies bodies
    ) {
        JobView job = runs.requireLease(jobId, workerId, ScriptRunService.AUTHOR_JOB);
        return runs.authored(job, bodies);
    }
}
