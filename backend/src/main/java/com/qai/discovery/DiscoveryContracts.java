package com.qai.discovery;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Java mirror of packages/contracts/schemas/v1/discovery.schema.json (the JSON Schema is the source of truth). */
public final class DiscoveryContracts {

    static final String SHA256 = "^[a-f0-9]{64}$";
    static final String ELEMENT_KINDS =
        "^(LINK|BUTTON|INPUT|SELECT|TEXTAREA|FORM|TABLE|TAB|ACCORDION|DIALOG|MENU|NAVIGATION|BREADCRUMB|FILTER|PAGINATION|HEADING)$";
    static final String PAGE_ACCESS = "^(VISIBLE|DENIED|LOGIN_REDIRECT|ERROR)$";
    static final String EVIDENCE_KINDS =
        "^(SCREENSHOT|DOM_SNAPSHOT|ACCESSIBILITY_TREE|NETWORK_LOG|CONSOLE_LOG|NOTE)$";
    static final String CONTENT_TYPES =
        "^(image/png|text/html|text/yaml|application/json|text/plain)$";

    private DiscoveryContracts() {}

    public record LabelledLink(
        @NotBlank @Size(max = 200) String label,
        @Size(max = 2048) String url
    ) {}

    public record ElementObservation(
        @NotBlank @Pattern(regexp = ELEMENT_KINDS) String kind,
        @Size(max = 40) String role,
        @NotNull @Size(max = 200) String name,
        @NotBlank @Size(max = 500) String locator,
        @Size(max = 30) Map<String, Object> attributes,
        @Size(max = 500) String revealedBy,
        @Pattern(regexp = "^(NAVIGATION|REVEAL|BLOCKED|UNCLASSIFIED)$")
        String safety
    ) {}

    public record ApiObservation(
        @NotBlank @Size(max = 16) String method,
        @NotBlank @Size(max = 2048) String url,
        Integer status,
        @Size(max = 127) String contentType,
        Object responseShape,
        Boolean blocked
    ) {}

    public record PageObservation(
        @NotBlank @Size(max = 100) String key,
        @NotBlank @Size(max = 2048) String url,
        @Size(max = 2048) String requestedUrl,
        @NotNull @Size(max = 500) String title,
        @Size(max = 30) List<@Size(max = 200) String> headings,
        @Min(0) @Max(50) int depth,
        Integer status,
        @NotNull @Pattern(regexp = PAGE_ACCESS) String access,
        @NotNull @Pattern(regexp = SHA256) String domSignature,
        @NotNull @Size(max = 25) List<@Valid LabelledLink> breadcrumbs,
        @NotNull @Size(max = 25) List<@Valid LabelledLink> navPath,
        @NotNull @Size(max = 50) List<@Valid LabelledLink> subNav,
        @NotNull @Size(max = 300) List<@Valid ElementObservation> elements,
        @NotNull @Size(max = 200) List<@Valid LabelledLink> links,
        @NotNull @Size(max = 100) List<@Valid ApiObservation> apiCalls,
        @NotNull @Size(max = 25) List<@NotNull UUID> evidenceIds
    ) {}

    public record PageBatch(
        @NotEmpty @Size(max = 25) List<@Valid PageObservation> pages
    ) {}

    /** Always serialized in full: moduleId and modulePath are required by the contract even when null. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ResolvedPage(
        String key,
        UUID pageId,
        UUID moduleId,
        String modulePath,
        String moduleName,
        boolean pageCreated,
        int modulesCreated,
        int modulesMoved
    ) {}

    public record ResolvedPages(List<ResolvedPage> pages) {}

    public record EvidenceUpload(
        @NotBlank @Pattern(regexp = EVIDENCE_KINDS) String kind,
        @NotBlank @Pattern(regexp = CONTENT_TYPES) String contentType,
        @NotNull @Size(max = 4_194_304) String contentBase64,
        @NotNull @Pattern(regexp = SHA256) String sha256,
        @Size(max = 2048) String pageUrl,
        @NotNull @Size(max = 2000) String summary
    ) {}

    public record EvidenceReceipt(
        UUID evidenceId,
        String sha256,
        boolean deduplicated
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthProfileContext(
        UUID id,
        String name,
        String kind,
        String appRole,
        String loginUrl,
        UUID credentialId,
        boolean requiresInteraction,
        Map<String, Object> settings
    ) {}

    public record EnvironmentContext(
        UUID id,
        String name,
        String kind,
        String baseUrl
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DiscoveryContext(
        UUID explorationId,
        UUID projectId,
        EnvironmentContext environment,
        boolean mutationAllowed,
        List<String> denyPatterns,
        AuthProfileContext authProfile
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthInteraction(
        UUID id,
        UUID jobId,
        UUID authProfileId,
        String authProfileName,
        String status,
        String reason,
        Instant requestedAt,
        Instant expiresAt,
        Instant completedAt
    ) {}

    public record InteractionRequest(@Size(max = 500) String reason) {}

    public record InteractionDecision(
        @NotBlank @Pattern(regexp = "^(COMPLETE|CANCEL)$") String action
    ) {}

    public record CapturedSession(
        @NotBlank @Size(min = 2, max = 262_144) String storageState
    ) {}

    public record StoredSession(UUID credentialId) {}

    public record CompletionStats(
        @NotNull @Size(max = 40) Map<String, Object> stats
    ) {}
}
