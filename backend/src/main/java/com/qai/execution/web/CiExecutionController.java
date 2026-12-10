package com.qai.execution.web;

import com.qai.execution.CiTokenService;
import com.qai.execution.CiTokenService.CiCaller;
import com.qai.execution.ExecutionReadService;
import com.qai.execution.ExecutionReadService.RunView;
import com.qai.execution.ExecutionService;
import com.qai.execution.ExecutionService.Request;
import com.qai.execution.ExecutionService.Starter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * CI/CD API: a pipeline holding a project CI token ({@code X-Qai-Ci-Token}, not a bearer JWT) starts runs of that
 * project and reads their state and JUnit report. Nothing else is reachable with a CI token.
 */
@RestController
@Validated
@Tag(name = "CI")
public class CiExecutionController {

    static final String TOKEN = "X-Qai-Ci-Token";

    private final CiTokenService tokens;
    private final ExecutionService executions;
    private final ExecutionReadService reads;

    public CiExecutionController(
        CiTokenService tokens,
        ExecutionService executions,
        ExecutionReadService reads
    ) {
        this.tokens = tokens;
        this.executions = executions;
        this.reads = reads;
    }

    @PostMapping("/api/v1/ci/executions")
    @Operation(summary = "Start a run in the token's project (trigger CI)")
    public ResponseEntity<RunView> start(
        @RequestHeader(value = TOKEN, required = false) String token,
        @RequestHeader(value = "Idempotency-Key", required = false) @Pattern(
            regexp = "[A-Za-z0-9._:-]{1,128}"
        ) String key,
        @RequestBody Request request
    ) {
        CiCaller ci = tokens.authenticate(token);
        UUID id = executions.start(
            ci.projectId(),
            request,
            new Starter("CI", ci.actor(), "ci:" + ci.tokenId(), null),
            key
        );
        return ResponseEntity.status(202).body(reads.view(ci.projectId(), id));
    }

    @GetMapping("/api/v1/ci/executions/{runId}")
    public RunView get(
        @RequestHeader(value = TOKEN, required = false) String token,
        @PathVariable UUID runId
    ) {
        CiCaller ci = tokens.authenticate(token);
        return reads.view(ci.projectId(), runId);
    }

    @GetMapping("/api/v1/ci/executions/{runId}/junit.xml")
    @Operation(
        summary = "The run's merged JUnit report (once the report is READY)"
    )
    public ResponseEntity<StreamingResponseBody> junit(
        @RequestHeader(value = TOKEN, required = false) String token,
        @PathVariable UUID runId
    ) {
        CiCaller ci = tokens.authenticate(token);
        return ExecutionRunController.download(
            reads.reportUnchecked(ci.projectId(), runId, "REPORT_JUNIT")
        );
    }
}
