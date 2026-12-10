package com.qai.credentials.web;

import com.qai.credentials.CredentialService;
import com.qai.credentials.CredentialViews.RevealedSecret;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Worker access to secrets (service token + leased running job). Never routed by the public proxy. */
@RestController
@Tag(name = "Internal")
public class InternalCredentialController {

    public record RevealRequest(
        @NotNull UUID projectId,
        @NotNull UUID jobId,
        @NotBlank @Size(max = 128) String workerId,
        @NotBlank @Size(max = 200) String purpose
    ) {}

    private final CredentialService credentials;

    public InternalCredentialController(CredentialService credentials) {
        this.credentials = credentials;
    }

    @PostMapping("/internal/v1/credentials/{credentialId}/reveal")
    @Operation(
        summary = "Decrypt a credential for the worker holding the job's lease (audited)"
    )
    public ResponseEntity<RevealedSecret> reveal(
        @PathVariable UUID credentialId,
        @Valid @RequestBody RevealRequest request
    ) {
        RevealedSecret secret = credentials.revealForJob(
            request.projectId(),
            credentialId,
            request.jobId(),
            request.workerId(),
            request.purpose()
        );
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(secret);
    }
}
