package com.qai.common.security;

import java.util.Arrays;
import java.util.Optional;

/**
 * The permission catalog. Codes are stable (stored in {@code permissions.code}); never rename a published code.
 * PROJECT permissions are granted through a project membership role; GLOBAL permissions only through global roles
 * (SUPER_ADMIN holds every permission implicitly).
 */
public enum Permission {
    // Platform administration (global)
    PROJECT_CREATE("project.create", Scope.GLOBAL, "Create projects"),
    USER_MANAGE(
        "user.manage",
        Scope.GLOBAL,
        "Create, activate, deactivate users and issue reset links"
    ),
    ROLE_MANAGE(
        "role.manage",
        Scope.GLOBAL,
        "Create roles and change role permissions"
    ),
    NETWORK_MANAGE(
        "network.manage",
        Scope.GLOBAL,
        "Approve private network destinations"
    ),
    PRODUCTION_MUTATION_APPROVE(
        "environment.production_mutation",
        Scope.GLOBAL,
        "Allow automated mutation testing against a production environment"
    ),
    AI_PROVIDER_MANAGE(
        "ai.provider.manage",
        Scope.GLOBAL,
        "Manage AI providers, models, prices and data-sharing approvals"
    ),
    EXECUTION_LIMITS_MANAGE(
        "execution.limits.manage",
        Scope.GLOBAL,
        "Set the platform's test execution resource limits"
    ),

    // Project
    PROJECT_READ("project.read", Scope.PROJECT, "View the project"),
    PROJECT_UPDATE(
        "project.update",
        Scope.PROJECT,
        "Change project settings and policies"
    ),
    PROJECT_ARCHIVE(
        "project.archive",
        Scope.PROJECT,
        "Archive and restore the project"
    ),
    MEMBER_READ("member.read", Scope.PROJECT, "View project members"),
    MEMBER_MANAGE(
        "member.manage",
        Scope.PROJECT,
        "Add, change and remove project members"
    ),

    // Environments and credentials
    ENVIRONMENT_READ("environment.read", Scope.PROJECT, "View environments"),
    ENVIRONMENT_MANAGE(
        "environment.manage",
        Scope.PROJECT,
        "Create and change environments"
    ),
    CREDENTIAL_READ(
        "credential.read",
        Scope.PROJECT,
        "View credential metadata (never secret values)"
    ),
    CREDENTIAL_MANAGE(
        "credential.manage",
        Scope.PROJECT,
        "Create, rotate and revoke credentials"
    ),
    CREDENTIAL_USE(
        "credential.use",
        Scope.PROJECT,
        "Start runs that use credentials"
    ),
    AUTH_PROFILE_MANAGE(
        "auth_profile.manage",
        Scope.PROJECT,
        "Manage application authentication profiles"
    ),

    // QA workflow (enforced by later phases' endpoints)
    EXPLORATION_READ(
        "exploration.read",
        Scope.PROJECT,
        "View exploration results"
    ),
    EXPLORATION_RUN("exploration.run", Scope.PROJECT, "Start exploration"),
    GENERATION_READ("generation.read", Scope.PROJECT, "View generated tests"),
    GENERATION_RUN("generation.run", Scope.PROJECT, "Start test generation"),
    SCRIPT_READ("script.read", Scope.PROJECT, "View test scripts"),
    SCRIPT_EDIT(
        "script.edit",
        Scope.PROJECT,
        "Edit test scripts and approve change sets"
    ),
    EXECUTION_READ("execution.read", Scope.PROJECT, "View execution runs"),
    EXECUTION_RUN(
        "execution.run",
        Scope.PROJECT,
        "Start and cancel execution runs"
    ),
    REPORT_READ("report.read", Scope.PROJECT, "View reports"),
    REPORT_EXPORT("report.export", Scope.PROJECT, "Export reports"),
    SCHEDULE_READ("schedule.read", Scope.PROJECT, "View schedules"),
    SCHEDULE_MANAGE(
        "schedule.manage",
        Scope.PROJECT,
        "Create and change schedules"
    ),
    AI_CONFIGURE(
        "ai.configure",
        Scope.PROJECT,
        "Configure AI providers and usage limits"
    ),
    AI_USAGE_READ("ai.usage.read", Scope.PROJECT, "View AI usage"),
    AUDIT_READ("audit.read", Scope.PROJECT, "View the project audit log");

    public enum Scope {
        GLOBAL,
        PROJECT,
    }

    private final String code;
    private final Scope scope;
    private final String description;

    Permission(String code, Scope scope, String description) {
        this.code = code;
        this.scope = scope;
        this.description = description;
    }

    public String code() {
        return code;
    }

    public Scope scope() {
        return scope;
    }

    public String description() {
        return description;
    }

    public static Optional<Permission> fromCode(String code) {
        return Arrays.stream(values())
            .filter(p -> p.code.equals(code))
            .findFirst();
    }
}
