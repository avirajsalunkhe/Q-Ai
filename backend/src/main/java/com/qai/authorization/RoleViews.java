package com.qai.authorization;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Public data shapes of the authorization module (contracts: role.schema.json, permission.schema.json). */
public final class RoleViews {

    private RoleViews() {}

    public record PermissionView(
        String code,
        String scope,
        String description
    ) {}

    public record RoleView(
        UUID id,
        String code,
        String name,
        String description,
        String scope,
        boolean system,
        List<String> permissions
    ) {}

    public record MemberView(UUID userId, String role, Instant addedAt) {}
}
