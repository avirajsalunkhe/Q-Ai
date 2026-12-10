package com.qai.environments;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Public data shapes of the environments module (contract: environment.schema.json). */
public final class EnvironmentViews {

    private EnvironmentViews() {}

    /**
     * Limits applied to runs in an environment, on top of the project execution policy.
     *
     * @param readOnly runs must not perform state-changing actions, whatever else is configured
     * @param maxParallelRuns concurrent runs in this environment (null = project policy)
     * @param blockedPaths URL path prefixes runs must never open (e.g. /admin/delete)
     * @param requireApproval runs need explicit approval by a project administrator before starting
     */
    public record ExecutionRestrictions(
        Boolean readOnly,
        @Min(1) @Max(50) Integer maxParallelRuns,
        @Size(max = 100) List<@Size(max = 500) String> blockedPaths,
        Boolean requireApproval
    ) {
        public static final ExecutionRestrictions NONE =
            new ExecutionRestrictions(false, null, List.of(), false);
    }

    public record EnvironmentView(
        UUID id,
        UUID projectId,
        String key,
        String name,
        String kind,
        String baseUrl,
        String apiBaseUrl,
        List<String> allowedOrigins,
        Map<String, String> variables,
        ExecutionRestrictions executionRestrictions,
        boolean allowMutation,
        boolean isDefault,
        Instant createdAt,
        Instant updatedAt,
        long version
    ) {}
}
