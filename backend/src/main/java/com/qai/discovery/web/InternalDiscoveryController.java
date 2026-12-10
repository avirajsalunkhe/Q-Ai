package com.qai.discovery.web;

import com.qai.discovery.DiscoveryContracts.AuthInteraction;
import com.qai.discovery.DiscoveryContracts.CapturedSession;
import com.qai.discovery.DiscoveryContracts.CompletionStats;
import com.qai.discovery.DiscoveryContracts.DiscoveryContext;
import com.qai.discovery.DiscoveryContracts.EvidenceReceipt;
import com.qai.discovery.DiscoveryContracts.EvidenceUpload;
import com.qai.discovery.DiscoveryContracts.InteractionRequest;
import com.qai.discovery.DiscoveryContracts.PageBatch;
import com.qai.discovery.DiscoveryContracts.ResolvedPages;
import com.qai.discovery.DiscoveryContracts.StoredSession;
import com.qai.discovery.DiscoveryRuntimeService;
import com.qai.orchestration.api.JobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Automation engine API for exploration.discover (service token + the X-Qai-Worker-Id of the worker holding the
 * job's lease). Never routed by the public proxy. Every endpoint is bounded to the leased job and its project.
 */
@RestController
@Tag(name = "Internal")
@RequestMapping("/internal/v1/discovery/jobs/{jobId}")
public class InternalDiscoveryController {

    static final String WORKER = "X-Qai-Worker-Id";

    private final DiscoveryRuntimeService runtime;

    public InternalDiscoveryController(DiscoveryRuntimeService runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/context")
    @Operation(
        summary = "Environment, auth profile (no secrets), mutation decision and deny patterns of the leased job"
    )
    public ResponseEntity<DiscoveryContext> context(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId
    ) {
        JobView job = runtime.requireLease(jobId, workerId);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(runtime.context(job));
    }

    @PostMapping("/evidence")
    @Operation(
        summary = "Store one piece of sanitized evidence (hash-verified, re-redacted, deduplicated by content)"
    )
    public EvidenceReceipt evidence(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody EvidenceUpload upload
    ) {
        return runtime.storeEvidence(
            runtime.requireLease(jobId, workerId),
            upload
        );
    }

    @PostMapping("/pages")
    @Operation(
        summary = "Resolve page observations into canonical modules, pages, elements, endpoints and relationships"
    )
    public ResolvedPages pages(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody PageBatch batch
    ) {
        return new ResolvedPages(
            runtime.recordPages(
                runtime.requireLease(jobId, workerId),
                batch.pages()
            )
        );
    }

    @PostMapping("/auth/interaction")
    @Operation(
        summary = "Ask a person to complete the sign-in in the headed browser the worker opened"
    )
    public AuthInteraction requestInteraction(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody InteractionRequest request
    ) {
        return runtime.requestInteraction(
            runtime.requireLease(jobId, workerId),
            request.reason()
        );
    }

    @GetMapping("/auth/interaction/{interactionId}")
    @Operation(
        summary = "State of a manual sign-in request (PENDING, COMPLETED, CANCELLED, EXPIRED)"
    )
    public AuthInteraction interaction(
        @PathVariable UUID jobId,
        @PathVariable UUID interactionId,
        @RequestHeader(WORKER) String workerId
    ) {
        return runtime.interaction(
            runtime.requireLease(jobId, workerId),
            interactionId
        );
    }

    @PostMapping("/auth/session")
    @Operation(
        summary = "Store the session captured after a person completed the sign-in (encrypted in the vault)"
    )
    public StoredSession session(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody CapturedSession session
    ) {
        return new StoredSession(
            runtime.storeSession(
                runtime.requireLease(jobId, workerId),
                session.storageState()
            )
        );
    }

    @PostMapping("/complete")
    @Operation(summary = "Record the exploration's final statistics")
    public ResponseEntity<Void> complete(
        @PathVariable UUID jobId,
        @RequestHeader(WORKER) String workerId,
        @Valid @RequestBody CompletionStats stats
    ) {
        runtime.complete(runtime.requireLease(jobId, workerId), stats.stats());
        return ResponseEntity.noContent().build();
    }
}
