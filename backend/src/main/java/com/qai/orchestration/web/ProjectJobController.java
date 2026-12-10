package com.qai.orchestration.web;

import com.qai.common.web.PageResponse;
import com.qai.orchestration.ProjectJobService;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import com.qai.orchestration.api.JobState;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.Set;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/v1/projects/{projectId}/jobs")
@Tag(name = "Project jobs")
@SecurityRequirement(name = "bearer")
public class ProjectJobController {

    private final ProjectJobService jobs;

    public ProjectJobController(ProjectJobService jobs) {
        this.jobs = jobs;
    }

    @GetMapping
    @Operation(
        summary = "Project jobs, newest first (family = exploration, generation, execution, …)"
    )
    public PageResponse<ProjectJobView> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Pattern(
            regexp = "^[a-z][a-z0-9-]{0,40}$"
        ) String family,
        @RequestParam(required = false) Set<JobState> state,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return jobs.list(projectId, family, state, page, size);
    }

    @GetMapping("/{jobId}")
    public ProjectJobView get(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId
    ) {
        return jobs.get(projectId, jobId);
    }

    @PostMapping("/{jobId}/cancel")
    @Operation(
        summary = "Cancel (queued/paused: immediately; running: the worker stops at its next heartbeat)"
    )
    public ProjectJobView cancel(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId
    ) {
        return jobs.cancel(projectId, jobId);
    }

    @PostMapping("/{jobId}/pause")
    @Operation(
        summary = "Pause (queued: immediately; running: the worker checkpoints at its next heartbeat)"
    )
    public ProjectJobView pause(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId
    ) {
        return jobs.pause(projectId, jobId);
    }

    @PostMapping("/{jobId}/resume")
    public ProjectJobView resume(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId
    ) {
        return jobs.resume(projectId, jobId);
    }
}
