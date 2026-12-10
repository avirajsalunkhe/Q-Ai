package com.qai.testrepository.web;

import com.qai.common.web.PageResponse;
import com.qai.testrepository.RepositoryQueryService;
import com.qai.testrepository.RepositoryQueryService.ManifestSummary;
import com.qai.testrepository.RepositoryQueryService.TestScriptSummary;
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
@Tag(name = "Test repository")
@SecurityRequirement(name = "bearer")
public class RepositoryController {

    private final RepositoryQueryService repository;

    public RepositoryController(RepositoryQueryService repository) {
        this.repository = repository;
    }

    @GetMapping("/api/v1/projects/{projectId}/test-scripts")
    public PageResponse<TestScriptSummary> scripts(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Pattern(
            regexp = "DRAFT|ACTIVE|QUARANTINED|DEPRECATED"
        ) String status,
        @RequestParam(required = false) UUID testCaseId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return repository.scripts(projectId, status, testCaseId, page, size);
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/manifests")
    public PageResponse<ManifestSummary> manifests(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return repository.manifests(projectId, page, size);
    }
}
