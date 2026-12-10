package com.qai.execution.web;

import com.qai.common.web.PageResponse;
import com.qai.execution.CiTokenService;
import com.qai.execution.CiTokenService.CiTokenView;
import com.qai.execution.CiTokenService.CreateRequest;
import com.qai.execution.CiTokenService.Created;
import com.qai.execution.ExecutionLimitsService;
import com.qai.execution.ExecutionLimitsService.Limits;
import com.qai.execution.ExecutionReadService;
import com.qai.execution.ExecutionReadService.ArtifactView;
import com.qai.execution.ExecutionReadService.OpenArtifact;
import com.qai.execution.ExecutionReadService.RunView;
import com.qai.execution.ExecutionReadService.Summary;
import com.qai.execution.ExecutionReadService.TestDetail;
import com.qai.execution.ExecutionReadService.TestView;
import com.qai.execution.ExecutionReadService.TrendPoint;
import com.qai.execution.ExecutionService;
import com.qai.execution.ExecutionService.Preview;
import com.qai.execution.ExecutionService.Request;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** Test executions (Phase 8): start, follow, cancel and re-run runs; results, summaries, artifacts and reports. */
@RestController
@Validated
@Tag(name = "Execution")
@SecurityRequirement(name = "bearer")
public class ExecutionRunController {

    private static final String BASE =
        "/api/v1/projects/{projectId}/executions";

    private final ExecutionService executions;
    private final ExecutionReadService reads;
    private final CiTokenService ciTokens;
    private final ExecutionLimitsService limits;

    public ExecutionRunController(
        ExecutionService executions,
        ExecutionReadService reads,
        CiTokenService ciTokens,
        ExecutionLimitsService limits
    ) {
        this.executions = executions;
        this.reads = reads;
        this.ciTokens = ciTokens;
        this.limits = limits;
    }

    @PostMapping(BASE)
    @Operation(
        summary = "Start a run of published tests (shard jobs execution.run; Idempotency-Key makes retries safe)"
    )
    public ResponseEntity<RunView> start(
        @PathVariable UUID projectId,
        @RequestHeader(value = "Idempotency-Key", required = false) @Pattern(
            regexp = "[A-Za-z0-9._:-]{1,128}"
        ) String key,
        @RequestBody Request request
    ) {
        return ResponseEntity.status(202).body(
            executions.submit(projectId, request, key)
        );
    }

    @PostMapping(BASE + "/preview")
    @Operation(
        summary = "What a selection would run: spec files, cases, serial and blocked tests, roles"
    )
    public Preview preview(
        @PathVariable UUID projectId,
        @RequestBody Request request
    ) {
        return executions.preview(projectId, request);
    }

    @GetMapping(BASE)
    public PageResponse<RunView> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Pattern(
            regexp = "QUEUED|PREPARING|RUNNING|CANCELLING|CANCELLED|COMPLETED|PARTIALLY_COMPLETED|FAILED"
        ) String state,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return reads.list(projectId, state, page, size);
    }

    @GetMapping(BASE + "/trends")
    @Operation(
        summary = "Final outcomes of the latest finished runs, oldest first"
    )
    public List<TrendPoint> trends(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer limit
    ) {
        return reads.trends(projectId, limit);
    }

    @GetMapping(BASE + "/{runId}")
    public RunView get(@PathVariable UUID projectId, @PathVariable UUID runId) {
        return reads.get(projectId, runId);
    }

    @PostMapping(BASE + "/{runId}/cancel")
    @Operation(
        summary = "Stop scheduling new tests; running tests finish (graceful)"
    )
    public ResponseEntity<RunView> cancel(
        @PathVariable UUID projectId,
        @PathVariable UUID runId
    ) {
        return ResponseEntity.accepted().body(
            executions.cancel(projectId, runId)
        );
    }

    @PostMapping(BASE + "/{runId}/rerun-failed")
    @Operation(
        summary = "New run of the tests that failed, timed out or were interrupted (same configuration)"
    )
    public ResponseEntity<RunView> rerunFailed(
        @PathVariable UUID projectId,
        @PathVariable UUID runId
    ) {
        return ResponseEntity.status(202).body(
            executions.rerunFailed(projectId, runId)
        );
    }

    @GetMapping(BASE + "/{runId}/summary")
    @Operation(
        summary = "Final outcomes overall and per browser, module and category"
    )
    public Summary summary(
        @PathVariable UUID projectId,
        @PathVariable UUID runId
    ) {
        return reads.summary(projectId, runId);
    }

    @GetMapping(BASE + "/{runId}/tests")
    public PageResponse<TestView> tests(
        @PathVariable UUID projectId,
        @PathVariable UUID runId,
        @RequestParam(required = false) @Pattern(
            regexp = "PASSED|FAILED|SKIPPED|TIMED_OUT|INTERRUPTED|FLAKY|NOT_RUN"
        ) String outcome,
        @RequestParam(required = false) @Pattern(
            regexp = "[a-z]+-(desktop|mobile|tablet)"
        ) String project,
        @RequestParam(required = false) @Pattern(regexp = ".{0,200}") String q,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return reads.tests(projectId, runId, outcome, project, q, page, size);
    }

    @GetMapping(BASE + "/{runId}/tests/{testId}")
    @Operation(
        summary = "A test with every attempt (retries) and its screenshots, videos and traces"
    )
    public TestDetail test(
        @PathVariable UUID projectId,
        @PathVariable UUID runId,
        @PathVariable UUID testId
    ) {
        return reads.test(projectId, runId, testId);
    }

    @GetMapping(BASE + "/{runId}/artifacts")
    public List<ArtifactView> artifacts(
        @PathVariable UUID projectId,
        @PathVariable UUID runId,
        @RequestParam(required = false) @Pattern(
            regexp = "SCREENSHOT|VIDEO|TRACE|LOG|REPORT_HTML|REPORT_JSON|REPORT_JUNIT|OTHER"
        ) String kind
    ) {
        return reads.artifacts(projectId, runId, kind);
    }

    @GetMapping(BASE + "/{runId}/artifacts/{artifactId}")
    @Operation(summary = "Download an artifact (always as an attachment)")
    public ResponseEntity<StreamingResponseBody> artifact(
        @PathVariable UUID projectId,
        @PathVariable UUID runId,
        @PathVariable UUID artifactId
    ) {
        return download(reads.open(projectId, runId, artifactId));
    }

    @GetMapping(BASE + "/{runId}/report.zip")
    @Operation(summary = "The merged Playwright HTML report as a zip")
    public ResponseEntity<StreamingResponseBody> report(
        @PathVariable UUID projectId,
        @PathVariable UUID runId
    ) {
        var files = reads.reportFiles(projectId, runId);
        StreamingResponseBody body = out -> reads.writeReportZip(projectId, files, out);
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/zip"))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                attachment("report-" + runId + ".zip")
            )
            .header("X-Content-Type-Options", "nosniff")
            .body(body);
    }

    // --- CI tokens -----------------------------------------------------------------------------------------------

    @GetMapping("/api/v1/projects/{projectId}/ci-tokens")
    public List<CiTokenView> ciTokens(@PathVariable UUID projectId) {
        return ciTokens.list(projectId);
    }

    @PostMapping("/api/v1/projects/{projectId}/ci-tokens")
    @Operation(
        summary = "Create a CI token (start and read executions only); the value is shown once"
    )
    public ResponseEntity<Created> createCiToken(
        @PathVariable UUID projectId,
        @RequestBody CreateRequest request
    ) {
        return ResponseEntity.status(201)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .body(ciTokens.create(projectId, request));
    }

    @DeleteMapping("/api/v1/projects/{projectId}/ci-tokens/{tokenId}")
    public ResponseEntity<Void> revokeCiToken(
        @PathVariable UUID projectId,
        @PathVariable UUID tokenId
    ) {
        ciTokens.revoke(projectId, tokenId);
        return ResponseEntity.noContent().build();
    }

    // --- administrator limits ------------------------------------------------------------------------------------

    @GetMapping("/api/v1/admin/execution-limits")
    public Limits limits() {
        return limits.get();
    }

    @PutMapping("/api/v1/admin/execution-limits")
    @Operation(
        summary = "Set the platform's execution resource limits (execution.limits.manage)"
    )
    public Limits updateLimits(@RequestBody Limits request) {
        return limits.update(request);
    }

    static ResponseEntity<StreamingResponseBody> download(OpenArtifact a) {
        StreamingResponseBody body = out -> {
            try (var in = a.content()) {
                in.transferTo(out);
            }
        };
        String name = a.meta().name();
        int slash = name.lastIndexOf('/');
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(a.meta().sizeBytes())
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                attachment(slash >= 0 ? name.substring(slash + 1) : name)
            )
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .header("X-Qai-Content-Type", a.meta().contentType())
            .body(body);
    }

    static String attachment(String filename) {
        return ContentDisposition.attachment()
            .filename(filename, java.nio.charset.StandardCharsets.UTF_8)
            .build()
            .toString();
    }
}
