package com.qai.environments.web;

import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.environments.NetworkPolicyService;
import com.qai.environments.NetworkPolicyService.AllowlistEntry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Administrator-approved private destinations ({@code network.manage}) and the URL check used by workers before
 * every navigation / redirect ({@code /internal}, service token).
 */
@RestController
public class NetworkPolicyController {

    public record AllowlistRequest(
        @NotBlank @Size(max = 8) String kind,
        @NotBlank @Size(max = 255) String value,
        @Size(max = 500) String description
    ) {}

    public record UrlCheckRequest(
        @NotNull UUID projectId,
        @NotBlank @Size(max = 2048) String url,
        @Size(max = 2048) String redirectFrom
    ) {}

    public record UrlCheckResponse(
        boolean allowed,
        String normalizedUrl,
        String reason
    ) {}

    private final NetworkPolicyService network;
    private final ProjectAccess access;

    public NetworkPolicyController(
        NetworkPolicyService network,
        ProjectAccess access
    ) {
        this.network = network;
        this.access = access;
    }

    @GetMapping("/api/v1/admin/network-allowlist")
    @Tag(name = "Network policy")
    @SecurityRequirement(name = "bearer")
    public List<AllowlistEntry> list() {
        access.requireGlobal(Permission.NETWORK_MANAGE);
        return network.list();
    }

    @PostMapping("/api/v1/admin/network-allowlist")
    @Tag(name = "Network policy")
    @SecurityRequirement(name = "bearer")
    @Operation(
        summary = "Approve a private CIDR range or host name for QA environments"
    )
    public ResponseEntity<AllowlistEntry> add(
        @Valid @RequestBody AllowlistRequest request
    ) {
        QaiPrincipal me = access.requireGlobal(Permission.NETWORK_MANAGE);
        return ResponseEntity.status(HttpStatus.CREATED).body(
            network.add(
                request.kind(),
                request.value(),
                request.description(),
                me.userId()
            )
        );
    }

    @DeleteMapping("/api/v1/admin/network-allowlist/{id}")
    @Tag(name = "Network policy")
    @SecurityRequirement(name = "bearer")
    public ResponseEntity<Void> remove(@PathVariable UUID id) {
        QaiPrincipal me = access.requireGlobal(Permission.NETWORK_MANAGE);
        network.remove(id, me.userId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/internal/v1/network/check")
    @Tag(name = "Internal")
    @Operation(
        summary = "Worker pre-flight: may this URL (or redirect target) be opened for the project?"
    )
    public UrlCheckResponse check(@Valid @RequestBody UrlCheckRequest request) {
        try {
            URI uri =
                request.redirectFrom() == null
                    ? network.validate(request.projectId(), request.url())
                    : network.validateRedirect(
                          request.projectId(),
                          URI.create(request.redirectFrom()),
                          request.url()
                      );
            return new UrlCheckResponse(true, uri.toString(), null);
        } catch (QaiException e) {
            return new UrlCheckResponse(false, null, e.getMessage());
        } catch (IllegalArgumentException e) {
            return new UrlCheckResponse(
                false,
                null,
                "URL rejected: redirect source is not a valid URL"
            );
        }
    }
}
