package com.qai.ai.web;

import com.qai.ai.AiCatalogService;
import com.qai.ai.AiCatalogService.ModelInput;
import com.qai.ai.AiCatalogService.ModelView;
import com.qai.ai.AiCatalogService.ProviderInput;
import com.qai.ai.AiCatalogService.ProviderView;
import com.qai.ai.AiPolicyService;
import com.qai.ai.AiPolicyService.PolicyInput;
import com.qai.ai.AiPolicyService.PolicyView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "AI")
@SecurityRequirement(name = "bearer")
public class AiController {

    private final AiCatalogService catalog;
    private final AiPolicyService policies;

    public AiController(AiCatalogService catalog, AiPolicyService policies) {
        this.catalog = catalog;
        this.policies = policies;
    }

    @GetMapping("/api/v1/admin/ai/providers")
    @Operation(
        summary = "AI providers and models with prices and data-sharing approvals"
    )
    public List<ProviderView> providers() {
        return catalog.list();
    }

    @PutMapping("/api/v1/admin/ai/providers/{providerKey}")
    @Operation(
        summary = "Create or update an AI provider (approving data sharing is audited)"
    )
    public ProviderView upsertProvider(
        @PathVariable String providerKey,
        @Valid @RequestBody ProviderInput input
    ) {
        return catalog.upsertProvider(providerKey, input);
    }

    @PostMapping("/api/v1/admin/ai/providers/{providerKey}/models")
    @Operation(summary = "Add a model with its prices (USD per million tokens)")
    public ResponseEntity<ModelView> addModel(
        @PathVariable String providerKey,
        @Valid @RequestBody ModelInput input
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(
            catalog.addModel(providerKey, input)
        );
    }

    @PutMapping("/api/v1/admin/ai/models/{modelId}")
    @Operation(summary = "Update a model's identifier, tier, prices or limits")
    public ModelView updateModel(
        @PathVariable UUID modelId,
        @Valid @RequestBody ModelInput input
    ) {
        return catalog.updateModel(modelId, input);
    }

    @DeleteMapping("/api/v1/admin/ai/models/{modelId}")
    @Operation(summary = "Remove a model from the catalogue")
    public ResponseEntity<Void> deleteModel(@PathVariable UUID modelId) {
        catalog.deleteModel(modelId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/projects/{projectId}/ai/policy")
    @Operation(
        summary = "The project's AI policy (allowed providers, fallback, budgets, agent overrides)"
    )
    public PolicyView policy(@PathVariable UUID projectId) {
        return policies.get(projectId);
    }

    @PutMapping("/api/v1/projects/{projectId}/ai/policy")
    @Operation(summary = "Replace the project's AI policy")
    public PolicyView updatePolicy(
        @PathVariable UUID projectId,
        @Valid @RequestBody PolicyInput input
    ) {
        return policies.update(projectId, input);
    }
}
