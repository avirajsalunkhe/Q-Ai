package com.qai.credentials.web;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileInput;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.credentials.CredentialService;
import com.qai.credentials.CredentialService.CredentialInput;
import com.qai.credentials.CredentialViews.CredentialView;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Credential vault and application auth profiles of a project. Secret values are write-only: they are accepted in
 * create/rotate requests and never appear in any response of this API.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}")
@Tag(name = "Credentials")
@SecurityRequirement(name = "bearer")
public class CredentialController {

    public record CreateCredentialRequest(
        @NotBlank @Size(max = 200) String name,
        @NotBlank @Size(max = 32) String kind,
        @Size(max = 64) String provider,
        @Size(max = 320) String username,
        UUID environmentId,
        @NotBlank @Size(max = CredentialService.MAX_SECRET_BYTES) String secret
    ) {
        @Override
        public String toString() {
            return (
                "CreateCredentialRequest[name=" + name + ", kind=" + kind + "]"
            );
        }
    }

    public record UpdateCredentialRequest(
        @Size(max = 200) String name,
        @Size(max = 64) String provider,
        @Size(max = 320) String username,
        UUID environmentId
    ) {}

    public record RotateRequest(
        @NotBlank @Size(max = CredentialService.MAX_SECRET_BYTES) String secret
    ) {
        @Override
        public String toString() {
            return "RotateRequest[***]";
        }
    }

    public record AuthProfileRequest(
        UUID environmentId,
        @Size(max = 200) String name,
        @Size(max = 32) String kind,
        @Size(max = 100) String appRole,
        UUID credentialId,
        @Size(max = 2048) String loginUrl,
        @Size(max = 50) Map<String, Object> settings,
        Boolean requiresInteraction
    ) {
        AuthProfileInput toInput() {
            return new AuthProfileInput(
                environmentId,
                name,
                kind,
                appRole,
                credentialId,
                loginUrl,
                settings,
                requiresInteraction
            );
        }
    }

    private final CredentialService credentials;
    private final AuthProfileService profiles;
    private final ProjectAccess access;

    public CredentialController(
        CredentialService credentials,
        AuthProfileService profiles,
        ProjectAccess access
    ) {
        this.credentials = credentials;
        this.profiles = profiles;
        this.access = access;
    }

    // --- credentials -----------------------------------------------------------------------------------------

    @GetMapping("/credentials")
    @Operation(summary = "List credentials (metadata and masked secret only)")
    public List<CredentialView> list(@PathVariable UUID projectId) {
        access.require(projectId, Permission.CREDENTIAL_READ);
        return credentials.list(projectId);
    }

    @GetMapping("/credentials/{credentialId}")
    public CredentialView get(
        @PathVariable UUID projectId,
        @PathVariable UUID credentialId
    ) {
        access.require(projectId, Permission.CREDENTIAL_READ);
        return credentials.get(projectId, credentialId);
    }

    @PostMapping("/credentials")
    @Operation(
        summary = "Store a credential; the secret is encrypted and never returned"
    )
    public ResponseEntity<CredentialView> create(
        @PathVariable UUID projectId,
        @Valid @RequestBody CreateCredentialRequest r
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.CREDENTIAL_MANAGE
        );
        CredentialView created = credentials.create(
            projectId,
            new CredentialInput(
                r.name(),
                r.kind(),
                r.provider(),
                r.username(),
                r.environmentId(),
                r.secret()
            ),
            me.userId()
        );
        return ResponseEntity.created(
            URI.create(
                "/api/v1/projects/" + projectId + "/credentials/" + created.id()
            )
        ).body(created);
    }

    @PatchMapping("/credentials/{credentialId}")
    @Operation(summary = "Change credential metadata (not the secret)")
    public CredentialView update(
        @PathVariable UUID projectId,
        @PathVariable UUID credentialId,
        @Valid @RequestBody UpdateCredentialRequest r
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.CREDENTIAL_MANAGE
        );
        return credentials.update(
            projectId,
            credentialId,
            new CredentialInput(
                r.name(),
                null,
                r.provider(),
                r.username(),
                r.environmentId(),
                null
            ),
            me.userId()
        );
    }

    @PostMapping("/credentials/{credentialId}/rotate")
    @Operation(summary = "Replace the secret (new secret version)")
    public CredentialView rotate(
        @PathVariable UUID projectId,
        @PathVariable UUID credentialId,
        @Valid @RequestBody RotateRequest r
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.CREDENTIAL_MANAGE
        );
        return credentials.rotate(
            projectId,
            credentialId,
            r.secret(),
            me.userId()
        );
    }

    @PostMapping("/credentials/{credentialId}/revoke")
    @Operation(summary = "Revoke permanently; runs can no longer use it")
    public CredentialView revoke(
        @PathVariable UUID projectId,
        @PathVariable UUID credentialId
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.CREDENTIAL_MANAGE
        );
        return credentials.revoke(projectId, credentialId, me.userId());
    }

    // --- auth profiles ---------------------------------------------------------------------------------------

    @GetMapping("/auth-profiles")
    public List<AuthProfileView> listProfiles(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID environmentId
    ) {
        access.require(projectId, Permission.ENVIRONMENT_READ);
        return profiles.list(projectId, environmentId);
    }

    @GetMapping("/auth-profiles/{profileId}")
    public AuthProfileView getProfile(
        @PathVariable UUID projectId,
        @PathVariable UUID profileId
    ) {
        access.require(projectId, Permission.ENVIRONMENT_READ);
        return profiles.get(projectId, profileId);
    }

    @PostMapping("/auth-profiles")
    public ResponseEntity<AuthProfileView> createProfile(
        @PathVariable UUID projectId,
        @Valid @RequestBody AuthProfileRequest r
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.AUTH_PROFILE_MANAGE
        );
        AuthProfileView created = profiles.create(
            projectId,
            r.toInput(),
            me.userId()
        );
        return ResponseEntity.created(
            URI.create(
                "/api/v1/projects/" +
                    projectId +
                    "/auth-profiles/" +
                    created.id()
            )
        ).body(created);
    }

    @PatchMapping("/auth-profiles/{profileId}")
    public AuthProfileView updateProfile(
        @PathVariable UUID projectId,
        @PathVariable UUID profileId,
        @Valid @RequestBody AuthProfileRequest r
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.AUTH_PROFILE_MANAGE
        );
        return profiles.update(projectId, profileId, r.toInput(), me.userId());
    }

    @DeleteMapping("/auth-profiles/{profileId}")
    public ResponseEntity<Void> deleteProfile(
        @PathVariable UUID projectId,
        @PathVariable UUID profileId
    ) {
        QaiPrincipal me = access.require(
            projectId,
            Permission.AUTH_PROFILE_MANAGE
        );
        profiles.delete(projectId, profileId, me.userId());
        return ResponseEntity.noContent().build();
    }
}
