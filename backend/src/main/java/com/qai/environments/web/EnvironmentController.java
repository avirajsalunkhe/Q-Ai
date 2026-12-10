package com.qai.environments.web;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.environments.EnvironmentService;
import com.qai.environments.EnvironmentService.EnvironmentInput;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.environments.EnvironmentViews.ExecutionRestrictions;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/environments")
@Tag(name = "Environments")
@SecurityRequirement(name = "bearer")
public class EnvironmentController {

    public record EnvironmentRequest(
        @Size(max = 63) String key,
        @Size(max = 200) String name,
        @Size(max = 16) String kind,
        @Size(max = 2048) String baseUrl,
        @Size(max = 2048) String apiBaseUrl,
        @Size(max = 20) List<@NotBlank @Size(max = 2048) String> allowedOrigins,
        @Size(max = 100) Map<String, String> variables,
        @Valid ExecutionRestrictions executionRestrictions,
        Boolean allowMutation,
        Boolean isDefault
    ) {
        EnvironmentInput toInput() {
            return new EnvironmentInput(
                key,
                name,
                kind,
                baseUrl,
                apiBaseUrl,
                allowedOrigins,
                variables,
                executionRestrictions,
                allowMutation,
                isDefault
            );
        }
    }

    private final EnvironmentService environments;
    private final ProjectAccess access;

    public EnvironmentController(
        EnvironmentService environments,
        ProjectAccess access
    ) {
        this.environments = environments;
        this.access = access;
    }

    @GetMapping
    public List<EnvironmentView> list(@PathVariable UUID projectId) {
        access.require(projectId, Permission.ENVIRONMENT_READ);
        return environments.list(projectId);
    }

    @GetMapping("/{environmentId}")
    public EnvironmentView get(
        @PathVariable UUID projectId,
        @PathVariable UUID environmentId
    ) {
        access.require(projectId, Permission.ENVIRONMENT_READ);
        return environments.get(projectId, environmentId);
    }

    @PostMapping
    @Operation(
        summary = "Create an environment; URLs must match the project's allowed domains and network policy"
    )
    public ResponseEntity<EnvironmentView> create(
        @PathVariable UUID projectId,
        @Valid @RequestBody EnvironmentRequest request
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.ENVIRONMENT_MANAGE
        );
        EnvironmentView created = environments.create(
            projectId,
            request.toInput(),
            me.userId(),
            mayApproveProd()
        );
        return ResponseEntity.created(
            URI.create(
                "/api/v1/projects/" +
                    projectId +
                    "/environments/" +
                    created.id()
            )
        ).body(created);
    }

    @PatchMapping("/{environmentId}")
    public EnvironmentView update(
        @PathVariable UUID projectId,
        @PathVariable UUID environmentId,
        @Valid @RequestBody EnvironmentRequest request
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.ENVIRONMENT_MANAGE
        );
        return environments.update(
            projectId,
            environmentId,
            request.toInput(),
            me.userId(),
            mayApproveProd()
        );
    }

    private boolean mayApproveProd() {
        return access.hasGlobal(Permission.PRODUCTION_MUTATION_APPROVE);
    }
}
