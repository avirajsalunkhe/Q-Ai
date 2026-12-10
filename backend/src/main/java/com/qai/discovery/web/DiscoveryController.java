package com.qai.discovery.web;

import com.qai.discovery.DiscoveryContracts.AuthInteraction;
import com.qai.discovery.DiscoveryContracts.InteractionDecision;
import com.qai.discovery.DiscoveryService;
import com.qai.discovery.DiscoveryService.DiscoveryInput;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/discovery")
@Tag(name = "Discovery")
@SecurityRequirement(name = "bearer")
public class DiscoveryController {

    private final DiscoveryService discovery;

    public DiscoveryController(DiscoveryService discovery) {
        this.discovery = discovery;
    }

    @PostMapping("/requests")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Start read-only application discovery (exploration.discover, no AI agents). Send an Idempotency-Key " +
            "header to make retries safe."
    )
    public ProjectJobView submit(
        @PathVariable UUID projectId,
        @RequestHeader(
            value = "Idempotency-Key",
            required = false
        ) String idempotencyKey,
        @Valid @RequestBody DiscoveryInput request
    ) {
        return discovery.submit(projectId, request, idempotencyKey);
    }

    @GetMapping("/jobs/{jobId}/auth-interaction")
    @Operation(
        summary = "Latest manual sign-in request of a discovery job (204 when none)"
    )
    public ResponseEntity<AuthInteraction> interaction(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId
    ) {
        AuthInteraction current = discovery.currentInteraction(
            projectId,
            jobId
        );
        return current == null
            ? ResponseEntity.noContent().build()
            : ResponseEntity.ok(current);
    }

    @PostMapping("/jobs/{jobId}/auth-interaction/{interactionId}")
    @Operation(
        summary = "Confirm (COMPLETE) or cancel (CANCEL) a pending manual sign-in. Q-AI never bypasses MFA or CAPTCHA: " +
            "the person completes them in the browser the automation worker opened."
    )
    public AuthInteraction decide(
        @PathVariable UUID projectId,
        @PathVariable UUID jobId,
        @PathVariable UUID interactionId,
        @Valid @RequestBody InteractionDecision decision
    ) {
        return discovery.decide(
            projectId,
            jobId,
            interactionId,
            decision.action()
        );
    }
}
