package com.qai.generation.web;

import com.qai.common.web.PageResponse;
import com.qai.generation.ScriptRunService;
import com.qai.generation.ScriptRunService.EditRequest;
import com.qai.generation.ScriptRunService.Request;
import com.qai.generation.ScriptRunService.RunView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Playwright script generation runs and validated manual edits of repository files. */
@RestController
@Validated
@Tag(name = "Script generation")
@SecurityRequirement(name = "bearer")
@RequestMapping("/api/v1/projects/{projectId}")
public class ScriptRunController {

    private final ScriptRunService runs;

    public ScriptRunController(ScriptRunService runs) {
        this.runs = runs;
    }

    @PostMapping("/script-runs")
    @Operation(
        summary = "Generate Playwright scripts for the automation-ready test cases, validate them and publish a new " +
            "repository version (script.edit; Idempotency-Key makes retries safe)"
    )
    public ResponseEntity<RunView> submit(
        @PathVariable UUID projectId,
        @RequestHeader(value = "Idempotency-Key", required = false) @Pattern(
            regexp = "[A-Za-z0-9._:-]{1,128}"
        ) String key,
        @RequestBody(required = false) Request request
    ) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(runs.submit(projectId, request, key));
    }

    @GetMapping("/script-runs")
    @Operation(summary = "Script generation and edit validation runs, newest first (script.read)")
    public PageResponse<RunView> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return runs.list(projectId, page, size);
    }

    @GetMapping("/script-runs/{runId}")
    @Operation(summary = "A run with its validation checks and diagnostics (script.read)")
    public RunView get(@PathVariable UUID projectId, @PathVariable UUID runId) {
        return runs.get(projectId, runId);
    }

    @PostMapping("/script-runs/{runId}/cancel")
    @Operation(summary = "Cancel a run that has not started publishing (script.edit)")
    public RunView cancel(@PathVariable UUID projectId, @PathVariable UUID runId) {
        return runs.cancel(projectId, runId);
    }

    @PutMapping("/repository/files/{scriptId}")
    @Operation(
        summary = "Edit a repository file: the edit is validated by the same pipeline as generated code and only " +
            "published when it passes (script.edit)"
    )
    public ResponseEntity<RunView> edit(
        @PathVariable UUID projectId,
        @PathVariable UUID scriptId,
        @RequestBody EditRequest request
    ) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(runs.edit(projectId, scriptId, request));
    }
}
