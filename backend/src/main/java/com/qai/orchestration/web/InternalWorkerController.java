package com.qai.orchestration.web;

import com.qai.orchestration.WorkerRegistry;
import com.qai.orchestration.api.WorkerProtocol.WorkerHeartbeat;
import com.qai.orchestration.domain.WorkerEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/workers")
@Tag(name = "Workers (internal)")
@SecurityRequirement(name = "internalToken")
public class InternalWorkerController {

    /** Registry entry as returned to callers. */
    public record WorkerView(
        String workerId,
        String service,
        List<String> queues,
        int concurrency,
        int activeJobs,
        String version,
        String status,
        Instant lastHeartbeatAt
    ) {
        static WorkerView from(WorkerEntity w) {
            return new WorkerView(
                w.getId(),
                w.getService(),
                w.getQueues(),
                w.getConcurrency(),
                w.getActiveJobs(),
                w.getAppVersion(),
                w.getStatus(),
                w.getLastHeartbeatAt()
            );
        }
    }

    private final WorkerRegistry registry;

    public InternalWorkerController(WorkerRegistry registry) {
        this.registry = registry;
    }

    @PostMapping("/heartbeat")
    @Operation(
        summary = "Worker liveness heartbeat (upsert into the worker registry)"
    )
    public ResponseEntity<Void> heartbeat(
        @Valid @RequestBody WorkerHeartbeat heartbeat
    ) {
        registry.heartbeat(heartbeat);
        return ResponseEntity.noContent().build();
    }

    @GetMapping
    @Operation(summary = "List active workers")
    public List<WorkerView> active() {
        return registry.activeWorkers().stream().map(WorkerView::from).toList();
    }
}
