package com.qai.execution.web;

import com.qai.common.web.PageResponse;
import com.qai.execution.ExecutionQueryService;
import com.qai.execution.ExecutionQueryService.ExecutionResultSummary;
import com.qai.execution.ExecutionQueryService.ExecutionRunSummary;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@Tag(name = "Execution")
@SecurityRequirement(name = "bearer")
public class ExecutionController {

    private final ExecutionQueryService executions;

    public ExecutionController(ExecutionQueryService executions) {
        this.executions = executions;
    }

    @GetMapping("/api/v1/projects/{projectId}/execution-runs")
    public PageResponse<ExecutionRunSummary> runs(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Pattern(
            regexp = "QUEUED|PREPARING|RUNNING|CANCELLING|CANCELLED|COMPLETED|PARTIALLY_COMPLETED|FAILED"
        ) String state,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return executions.runs(projectId, state, page, size);
    }

    @GetMapping("/api/v1/projects/{projectId}/execution-runs/{runId}/results")
    public PageResponse<ExecutionResultSummary> results(
        @PathVariable UUID projectId,
        @PathVariable UUID runId,
        @RequestParam(required = false) @Pattern(
            regexp = "PASSED|FAILED|SKIPPED|FLAKY|ERROR|TIMED_OUT|INTERRUPTED"
        ) String status,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return executions.results(projectId, runId, status, page, size);
    }
}
