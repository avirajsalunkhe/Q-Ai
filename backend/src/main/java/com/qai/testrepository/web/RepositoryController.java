package com.qai.testrepository.web;

import com.qai.common.web.PageResponse;
import com.qai.testrepository.RepositoryQueryService;
import com.qai.testrepository.RepositoryQueryService.ManifestSummary;
import com.qai.testrepository.RepositoryQueryService.TestScriptSummary;
import com.qai.testrepository.RepositoryService;
import com.qai.testrepository.RepositoryService.Comparison;
import com.qai.testrepository.RepositoryService.FileView;
import com.qai.testrepository.RepositoryService.PublicationView;
import com.qai.testrepository.RepositoryService.QuarantineView;
import com.qai.testrepository.RepositoryService.Tree;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@Tag(name = "Test repository")
@SecurityRequirement(name = "bearer")
public class RepositoryController {

    /** contract: test-script.schema.json#/$defs/RollbackRequest */
    public record RollbackRequest(@NotNull @Min(1) Integer publicationNumber) {}

    private final RepositoryQueryService repository;
    private final RepositoryService files;

    public RepositoryController(RepositoryQueryService repository, RepositoryService files) {
        this.repository = repository;
        this.files = files;
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/tree")
    @Operation(summary = "Active files of the published repository (script.read)")
    public Tree tree(@PathVariable UUID projectId) {
        return files.tree(projectId);
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/files/{scriptId}")
    @Operation(summary = "A repository file: content, mapped test cases and version history (script.read)")
    public FileView file(@PathVariable UUID projectId, @PathVariable UUID scriptId) {
        return files.file(projectId, scriptId);
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/files/{scriptId}/compare")
    @Operation(summary = "Two versions of a repository file (script.read)")
    public Comparison compare(
        @PathVariable UUID projectId,
        @PathVariable UUID scriptId,
        @RequestParam @Min(1) int from,
        @RequestParam @Min(1) int to
    ) {
        return files.compare(projectId, scriptId, from, to);
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/publications")
    @Operation(summary = "Publication history of the repository, newest first (script.read)")
    public PageResponse<PublicationView> publications(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return files.publicationList(projectId, page, size);
    }

    @PostMapping("/api/v1/projects/{projectId}/repository/rollback")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Publish the tree of an earlier version as a new version (script.edit)")
    public PublicationView rollback(@PathVariable UUID projectId, @Valid @RequestBody RollbackRequest body) {
        return files.rollback(projectId, body.publicationNumber());
    }

    @GetMapping("/api/v1/projects/{projectId}/repository/quarantine")
    @Operation(summary = "Generated or edited code that failed validation and was never published (script.read)")
    public PageResponse<QuarantineView> quarantine(
        @PathVariable UUID projectId,
        @RequestParam(defaultValue = "true") boolean open,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return files.quarantine(projectId, open, page, size);
    }

    @PostMapping("/api/v1/projects/{projectId}/repository/quarantine/{id}/dismiss")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Mark a quarantine entry as reviewed (script.edit)")
    public void dismiss(@PathVariable UUID projectId, @PathVariable UUID id) {
        files.dismissQuarantine(projectId, id);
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
