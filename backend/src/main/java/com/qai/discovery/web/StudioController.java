package com.qai.discovery.web;

import com.qai.discovery.StudioService;
import com.qai.discovery.StudioService.PreflightResult;
import com.qai.discovery.StudioService.StudioOptions;
import com.qai.discovery.StudioService.StudioRequest;
import com.qai.discovery.StudioService.StudioSubmission;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/studio")
@Tag(name = "AI Studio")
@SecurityRequirement(name = "bearer")
public class StudioController {

    private final StudioService studio;

    public StudioController(StudioService studio) {
        this.studio = studio;
    }

    @GetMapping("/options")
    @Operation(
        summary = "Choices for a Studio request: environments, auth profiles, AI providers, policy, budget"
    )
    public StudioOptions options(@PathVariable UUID projectId) {
        return studio.options(projectId);
    }

    @PostMapping("/preflight")
    @Operation(summary = "Run the preflight checks without recording anything")
    public PreflightResult preflight(
        @PathVariable UUID projectId,
        @Valid @RequestBody StudioRequest request
    ) {
        return studio.preflight(projectId, request);
    }

    @PostMapping("/requests")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Record an exploration request as a QUEUED exploration.run job (preflight must not FAIL). " +
            "Send an Idempotency-Key header to make retries safe."
    )
    public StudioSubmission submit(
        @PathVariable UUID projectId,
        @RequestHeader(
            value = "Idempotency-Key",
            required = false
        ) String idempotencyKey,
        @Valid @RequestBody StudioRequest request
    ) {
        return studio.submit(projectId, request, idempotencyKey);
    }
}
