package com.qai.generation.web;

import com.qai.common.web.PageResponse;
import com.qai.generation.GenerationService;
import com.qai.generation.GenerationService.Policy;
import com.qai.generation.GenerationService.Rejection;
import com.qai.generation.GenerationService.Request;
import com.qai.generation.GenerationService.ResultView;
import com.qai.generation.GenerationService.Run;
import com.qai.generation.RequirementService;
import com.qai.generation.RequirementService.Decision;
import com.qai.generation.RequirementService.RequirementView;
import com.qai.generation.RequirementService.SourceInput;
import com.qai.generation.RequirementService.SourceView;
import com.qai.generation.RequirementService.UploadResult;
import com.qai.generation.TraceabilityService;
import com.qai.generation.TraceabilityService.Coverage;
import com.qai.generation.TraceabilityService.Row;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@Tag(name = "Test generation")
@SecurityRequirement(name = "bearer")
@RequestMapping("/api/v1/projects/{projectId}")
public class GenerationController {

    private final GenerationService generation;
    private final RequirementService requirements;
    private final TraceabilityService traceability;

    public GenerationController(
        GenerationService generation,
        RequirementService requirements,
        TraceabilityService traceability
    ) {
        this.generation = generation;
        this.requirements = requirements;
        this.traceability = traceability;
    }

    // --- runs ---

    @PostMapping("/generation/runs")
    @Operation(
        summary = "Start test case generation from exploration evidence, requirements and/or a prompt " +
            "(job generation.test-cases; Idempotency-Key makes retries safe)"
    )
    public ResponseEntity<ProjectJobView> submit(
        @PathVariable UUID projectId,
        @RequestHeader(value = "Idempotency-Key", required = false) @Pattern(
            regexp = "[A-Za-z0-9._:-]{1,128}"
        ) String key,
        @RequestBody(required = false) Request request
    ) {
        return ResponseEntity.status(202).body(
            generation.submit(projectId, request, key)
        );
    }

    @GetMapping("/generation/runs")
    public PageResponse<Run> runs(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return generation.runs(projectId, page, size);
    }

    @GetMapping("/generation/results")
    @Operation(
        summary = "Per-draft generation outcomes (filter by run and status, e.g. PROPOSED for the review queue)"
    )
    public PageResponse<ResultView> results(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID jobId,
        @RequestParam(required = false) @Pattern(
            regexp = "PROPOSED|ACCEPTED|REJECTED|DUPLICATE|UNCHANGED|INVALID"
        ) String status,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return generation.results(projectId, jobId, status, page, size);
    }

    @PostMapping("/generation/results/{resultId}/approve")
    @Operation(
        summary = "Accept a held draft (creates the case, or applies the update to the reviewed case)"
    )
    public ResultView approve(
        @PathVariable UUID projectId,
        @PathVariable UUID resultId
    ) {
        return generation.approve(projectId, resultId);
    }

    @PostMapping("/generation/results/{resultId}/reject")
    public ResultView reject(
        @PathVariable UUID projectId,
        @PathVariable UUID resultId,
        @RequestBody(required = false) Rejection rejection
    ) {
        return generation.reject(projectId, resultId, rejection);
    }

    @GetMapping("/generation/policy")
    public Policy policy(@PathVariable UUID projectId) {
        return generation.policy(projectId);
    }

    @PutMapping("/generation/policy")
    @Operation(
        summary = "Which generated drafts need approval before they become test cases (project.update)"
    )
    public Policy updatePolicy(
        @PathVariable UUID projectId,
        @RequestBody Policy policy
    ) {
        return generation.updatePolicy(projectId, policy);
    }

    // --- requirements ---

    @PostMapping("/requirements/sources")
    @Operation(
        summary = "Upload user stories, acceptance criteria, requirements, business rules, a CSV list or an OpenAPI " +
            "document (text, at most 1,000,000 characters; re-uploading the same content changes nothing)"
    )
    public ResponseEntity<UploadResult> upload(
        @PathVariable UUID projectId,
        @RequestBody SourceInput input
    ) {
        UploadResult result = requirements.upload(projectId, input);
        return ResponseEntity.status(result.created() > 0 ? 201 : 200).body(
            result
        );
    }

    @GetMapping("/requirements/sources")
    public List<SourceView> sources(@PathVariable UUID projectId) {
        return requirements.sources(projectId);
    }

    @GetMapping("/requirements")
    public PageResponse<RequirementView> requirements(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Pattern(
            regexp = "REQUIREMENT|USER_STORY|ACCEPTANCE_CRITERION|BUSINESS_RULE|API_OPERATION"
        ) String kind,
        @RequestParam(required = false) @Pattern(
            regexp = "PROPOSED|APPROVED|REJECTED|RETIRED"
        ) String status,
        @RequestParam(required = false) UUID sourceId,
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return requirements.list(
            projectId,
            kind,
            status,
            sourceId,
            q,
            page,
            size
        );
    }

    @PatchMapping("/requirements/{id}")
    @Operation(
        summary = "Approve, reject or retire a requirement and/or set its module (business rules: project.update)"
    )
    public RequirementView decide(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @RequestBody Decision decision
    ) {
        return requirements.decide(projectId, id, decision);
    }

    // --- traceability ---

    @GetMapping("/traceability")
    @Operation(
        summary = "Traceability matrix: targets of one kind with their test cases and script counts"
    )
    public PageResponse<Row> matrix(
        @PathVariable UUID projectId,
        @RequestParam(defaultValue = "requirements") @Pattern(
            regexp = "requirements|pages|elements|endpoints|modules"
        ) String view,
        @RequestParam(defaultValue = "false") boolean uncovered,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return traceability.matrix(projectId, view, uncovered, page, size);
    }

    @GetMapping("/coverage")
    @Operation(
        summary = "Discovered, requirements and automation coverage with known gaps (never complete coverage)"
    )
    public Coverage coverage(@PathVariable UUID projectId) {
        return traceability.coverage(projectId);
    }
}
