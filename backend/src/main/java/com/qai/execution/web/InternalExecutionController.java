package com.qai.execution.web;

import com.qai.execution.ExecutionRuntimeService;
import com.qai.execution.ExecutionRuntimeService.Accepted;
import com.qai.execution.ExecutionRuntimeService.Inventory;
import com.qai.execution.ExecutionRuntimeService.Receipt;
import com.qai.execution.ExecutionRuntimeService.ReportFinish;
import com.qai.execution.ExecutionRuntimeService.ResultBatch;
import com.qai.execution.ExecutionRuntimeService.ShardFinish;
import com.qai.execution.ExecutionService;
import com.qai.orchestration.api.JobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Worker API of executions (service token + the X-Qai-Worker-Id of the worker holding the job's lease): shard jobs
 * (execution.run) fetch their context and snapshot and report inventory, results, artifacts and completion; the report
 * job (execution.report) reads the shards' blob reports and stores the merged reports. Never routed by the public proxy.
 */
@RestController
@Tag(name = "Internal")
@RequestMapping("/internal/v1/executions/jobs/{jobId}")
public class InternalExecutionController {

    static final String WORKER = "X-Qai-Worker-Id";
    private static final Set<String> RUN = Set.of(ExecutionService.RUN_JOB);
    private static final Set<String> REPORT = Set.of(
        ExecutionService.REPORT_JOB
    );
    private static final Set<String> ANY = Set.of(
        ExecutionService.RUN_JOB,
        ExecutionService.REPORT_JOB
    );

    private final ExecutionRuntimeService runtime;

    public InternalExecutionController(ExecutionRuntimeService runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/context")
    @Operation(
        summary = "What the leased shard runs: files, filters, browser targets, config, roles, origins"
    )
    public ResponseEntity<Map<String, Object>> context(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId, RUN);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.context(job));
    }

    @GetMapping("/snapshot")
    @Operation(
        summary = "Every file of the run's published repository version (content-addressed)"
    )
    public ResponseEntity<Map<String, Object>> snapshot(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId, RUN);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.snapshot(job));
    }

    @PostMapping("/heartbeat")
    public Accepted heartbeat(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        runtime.heartbeat(runtime.requireLease(jobId, workerId, RUN));
        return new Accepted(1);
    }

    @PostMapping("/inventory")
    @Operation(
        summary = "Tests the shard discovered (playwright --list), browser checks and exclusions"
    )
    public Accepted inventory(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestBody Inventory inventory
    ) {
        return runtime.inventory(
            runtime.requireLease(jobId, workerId, RUN),
            inventory
        );
    }

    @PostMapping("/results")
    @Operation(summary = "Final outcomes of up to 500 tests with every attempt")
    public Accepted results(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestBody ResultBatch batch
    ) {
        return runtime.results(
            runtime.requireLease(jobId, workerId, RUN),
            batch
        );
    }

    @PostMapping(value = "/artifacts", consumes = MediaType.ALL_VALUE)
    @Operation(
        summary = "Upload one artifact as the raw request body (size-limited)"
    )
    public ResponseEntity<Receipt> artifact(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestParam String kind,
        @RequestParam String name,
        @RequestParam(required = false) String testKey,
        @RequestParam(required = false) Integer retry,
        HttpServletRequest request
    ) throws IOException {
        JobView job = runtime.requireLease(jobId, workerId, ANY);
        try (InputStream body = request.getInputStream()) {
            return ResponseEntity.status(201).body(
                runtime.uploadArtifact(
                    job,
                    kind,
                    name,
                    testKey,
                    retry,
                    request.getContentType(),
                    body
                )
            );
        }
    }

    @PostMapping("/finish")
    @Operation(
        summary = "The shard is done (COMPLETED, FAILED or CANCELLED); finalizes the run after the last shard"
    )
    public Accepted finish(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestBody ShardFinish finish
    ) {
        return runtime.finish(
            runtime.requireLease(jobId, workerId, RUN),
            finish
        );
    }

    @GetMapping("/report-context")
    @Operation(summary = "The blob reports the report job merges")
    public ResponseEntity<Map<String, Object>> reportContext(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId, REPORT);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.reportContext(job));
    }

    @GetMapping("/blobs/{artifactId}")
    public ResponseEntity<StreamingResponseBody> blob(
        @PathVariable UUID jobId,
        @PathVariable UUID artifactId,
        @RequestHeader(WORKER) String workerId
    ) {
        InputStream in = runtime.blob(
            runtime.requireLease(jobId, workerId, REPORT),
            artifactId
        );
        StreamingResponseBody body = out -> {
            try (in) {
                in.transferTo(out);
            }
        };
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .body(body);
    }

    @PostMapping("/report-finish")
    public Accepted reportFinish(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @RequestBody ReportFinish finish
    ) {
        return runtime.reportFinished(
            runtime.requireLease(jobId, workerId, REPORT),
            finish
        );
    }
}
