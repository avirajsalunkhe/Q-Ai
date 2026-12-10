package com.qai.testcases.web;

import com.qai.common.web.PageResponse;
import com.qai.testcases.TestCaseExchange;
import com.qai.testcases.TestCaseExchange.Exported;
import com.qai.testcases.TestCaseExchange.ImportPreview;
import com.qai.testcases.TestCaseQueryService;
import com.qai.testcases.TestCaseQueryService.TestCaseSummary;
import com.qai.testcases.TestCaseService;
import com.qai.testcases.TestCaseService.BulkAction;
import com.qai.testcases.TestCaseService.BulkResult;
import com.qai.testcases.TestCaseService.Comparison;
import com.qai.testcases.TestCaseService.EvidenceItem;
import com.qai.testcases.TestCaseService.Input;
import com.qai.testcases.TestCaseService.StatusChange;
import com.qai.testcases.TestCaseService.TestCaseView;
import com.qai.testcases.TestCaseService.VersionView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@Tag(name = "Test cases")
@SecurityRequirement(name = "bearer")
@RequestMapping("/api/v1/projects/{projectId}/test-cases")
public class TestCaseController {

    private static final String STATUS =
        "DRAFT|VALIDATED|READY_FOR_AUTOMATION|AUTOMATED|BLOCKED|DEPRECATED|ARCHIVED|ACTIVE";

    private final TestCaseQueryService testCases;
    private final TestCaseService service;
    private final TestCaseExchange exchange;

    public TestCaseController(
        TestCaseQueryService testCases,
        TestCaseService service,
        TestCaseExchange exchange
    ) {
        this.testCases = testCases;
        this.service = service;
        this.exchange = exchange;
    }

    @GetMapping
    @Operation(
        summary = "Test cases, most recently updated first (moduleId includes its submodules)"
    )
    public PageResponse<TestCaseSummary> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID moduleId,
        @RequestParam(required = false) @Pattern(regexp = STATUS) String status,
        @RequestParam(required = false) @Pattern(
            regexp = "P[0-3]"
        ) String priority,
        @RequestParam(required = false) @Pattern(
            regexp = "[A-Z_]{2,24}"
        ) String category,
        @RequestParam(required = false) @Pattern(
            regexp = "[A-Z_]{2,24}"
        ) String subcategory,
        @RequestParam(required = false) @Pattern(
            regexp = "CRITICAL|MAJOR|MINOR|TRIVIAL"
        ) String severity,
        @RequestParam(required = false) @Pattern(
            regexp = "OBSERVED|DOCUMENTED|INFERRED|UNKNOWN"
        ) String basis,
        @RequestParam(required = false) @Pattern(
            regexp = "MANUAL|GENERATED|IMPORTED"
        ) String source,
        @RequestParam(required = false) @Pattern(
            regexp = "AUTOMATABLE|PARTIAL|MANUAL_ONLY"
        ) String automation,
        @RequestParam(required = false) @Size(max = 64) String tag,
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return testCases.list(
            projectId,
            filter(
                moduleId,
                status,
                priority,
                category,
                subcategory,
                severity,
                basis,
                source,
                automation,
                tag,
                q,
                null
            ),
            page,
            size
        );
    }

    @GetMapping("/modules")
    @Operation(
        summary = "Number of non-archived test cases per module id (\"\" = no module)"
    )
    public Map<String, Long> moduleCounts(@PathVariable UUID projectId) {
        return testCases.countsByModule(projectId);
    }

    @GetMapping("/export")
    @Operation(
        summary = "Export the matching test cases as Excel (.xlsx), CSV or JSON (at most 5000)"
    )
    public ResponseEntity<byte[]> export(
        @PathVariable UUID projectId,
        @RequestParam @Pattern(regexp = "csv|xlsx|json") String format,
        @RequestParam(required = false) UUID moduleId,
        @RequestParam(required = false) @Pattern(regexp = STATUS) String status,
        @RequestParam(required = false) @Pattern(
            regexp = "P[0-3]"
        ) String priority,
        @RequestParam(required = false) @Pattern(
            regexp = "[A-Z_]{2,24}"
        ) String category,
        @RequestParam(required = false) @Pattern(
            regexp = "[A-Z_]{2,24}"
        ) String subcategory,
        @RequestParam(required = false) @Pattern(
            regexp = "CRITICAL|MAJOR|MINOR|TRIVIAL"
        ) String severity,
        @RequestParam(required = false) @Pattern(
            regexp = "OBSERVED|DOCUMENTED|INFERRED|UNKNOWN"
        ) String basis,
        @RequestParam(required = false) @Pattern(
            regexp = "MANUAL|GENERATED|IMPORTED"
        ) String source,
        @RequestParam(required = false) @Pattern(
            regexp = "AUTOMATABLE|PARTIAL|MANUAL_ONLY"
        ) String automation,
        @RequestParam(required = false) @Size(max = 64) String tag,
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) @Size(max = 500) List<UUID> ids
    ) {
        Exported file = exchange.export(
            projectId,
            filter(
                moduleId,
                status,
                priority,
                category,
                subcategory,
                severity,
                basis,
                source,
                automation,
                tag,
                q,
                ids
            ),
            format
        );
        return ResponseEntity.ok()
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment()
                    .filename(file.fileName())
                    .build()
                    .toString()
            )
            .contentType(MediaType.parseMediaType(file.mediaType()))
            .body(file.bytes());
    }

    @PostMapping(value = "/import", consumes = MediaType.ALL_VALUE)
    @Operation(
        summary = "Validated import of an exported .xlsx, .csv or .json file (raw request body, at most 5 MB, 2000 rows). " +
            "dryRun=true (default) only previews; otherwise all rows are applied, or none when a row has an error."
    )
    public ImportPreview importCases(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Size(max = 255) String fileName,
        @RequestParam(defaultValue = "true") boolean dryRun,
        @RequestBody byte[] body
    ) {
        return exchange.importCases(projectId, fileName, body, dryRun);
    }

    @PostMapping
    @Operation(
        summary = "Create a test case manually (409 when the scenario already exists in the module)"
    )
    public ResponseEntity<TestCaseView> create(
        @PathVariable UUID projectId,
        @RequestBody Input input
    ) {
        return ResponseEntity.status(201).body(
            service.create(projectId, input)
        );
    }

    @PostMapping("/bulk")
    @Operation(
        summary = "Apply one action to up to 500 test cases; each case succeeds or fails on its own"
    )
    public BulkResult bulk(
        @PathVariable UUID projectId,
        @RequestBody BulkAction action
    ) {
        return service.bulk(projectId, action);
    }

    @GetMapping("/{id}")
    @Operation(
        summary = "A test case with its current content, resolved evidence labels and possible duplicates"
    )
    public TestCaseView get(
        @PathVariable UUID projectId,
        @PathVariable UUID id
    ) {
        return service.get(projectId, id);
    }

    @PutMapping("/{id}")
    @Operation(
        summary = "Edit a test case (new version, same id; baseVersion must be the current version)"
    )
    public TestCaseView update(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @RequestBody Input input
    ) {
        return service.update(projectId, id, input);
    }

    @PostMapping("/{id}/status")
    @Operation(
        summary = "Lifecycle transition (guarded: e.g. AUTOMATED needs a linked script and verified expectations)"
    )
    public TestCaseView status(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @RequestBody StatusChange change
    ) {
        return service.changeStatus(projectId, id, change);
    }

    @GetMapping("/{id}/versions")
    @Operation(summary = "Version history, newest first")
    public List<VersionView> versions(
        @PathVariable UUID projectId,
        @PathVariable UUID id
    ) {
        return service.versions(projectId, id);
    }

    @GetMapping("/{id}/versions/{version}")
    public VersionView version(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @PathVariable @Min(1) @Max(1_000_000) int version
    ) {
        return service.getVersion(projectId, id, version);
    }

    @GetMapping("/{id}/compare")
    @Operation(summary = "Field-level comparison of two versions")
    public Comparison compare(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @RequestParam @Min(1) int from,
        @RequestParam @Min(1) int to
    ) {
        return service.compare(projectId, id, from, to);
    }

    @GetMapping("/{id}/evidence")
    @Operation(
        summary = "The evidence a test case references, resolved (pages, elements, endpoints, requirements, artifacts)"
    )
    public List<EvidenceItem> evidence(
        @PathVariable UUID projectId,
        @PathVariable UUID id
    ) {
        return service.evidence(projectId, id);
    }

    @PostMapping("/{id}/similar/{otherId}/dismiss")
    @Operation(
        summary = "Mark a possible duplicate as reviewed (the cases stay separate)"
    )
    public ResponseEntity<Void> dismissSimilar(
        @PathVariable UUID projectId,
        @PathVariable UUID id,
        @PathVariable UUID otherId
    ) {
        service.dismissSimilar(projectId, id, otherId);
        return ResponseEntity.noContent().build();
    }

    private static TestCaseQueryService.Filter filter(
        UUID moduleId,
        String status,
        String priority,
        String category,
        String subcategory,
        String severity,
        String basis,
        String source,
        String automation,
        String tag,
        String q,
        List<UUID> ids
    ) {
        return new TestCaseQueryService.Filter(
            moduleId,
            "ACTIVE".equals(status) ? "VALIDATED" : status, // Phase 3 clients: ACTIVE became VALIDATED
            priority,
            category,
            subcategory,
            severity,
            basis,
            source,
            automation,
            tag == null || tag.isBlank() ? null : tag.trim(),
            q == null || q.isBlank() ? null : q.trim(),
            ids
        );
    }
}
