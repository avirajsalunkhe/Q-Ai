package com.qai.authorization;

import static com.qai.common.security.Permission.*;

import com.qai.common.security.Permission;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The built-in roles and their default permissions. Seeded once (when a role is missing); afterwards an
 * administrator may change the permissions of every role except SUPER_ADMIN, which always holds all permissions.
 */
public final class DefaultRoles {

    public record RoleDefinition(
        String code,
        String name,
        String description,
        String scope,
        Set<Permission> permissions
    ) {}

    public static final String SUPER_ADMIN = "SUPER_ADMIN";
    public static final String PROJECT_ADMIN = "PROJECT_ADMIN";
    public static final String QA_ENGINEER = "QA_ENGINEER";
    public static final String TEST_EXECUTOR = "TEST_EXECUTOR";
    public static final String VIEWER = "VIEWER";

    private static final Set<Permission> ALL_PROJECT = Arrays.stream(
        Permission.values()
    )
        .filter(p -> p.scope() == Permission.Scope.PROJECT)
        .collect(
            Collectors.toCollection(() -> EnumSet.noneOf(Permission.class))
        );

    public static final List<RoleDefinition> ALL = List.of(
        new RoleDefinition(
            SUPER_ADMIN,
            "Super administrator",
            "Full platform administration, all permissions in all projects",
            "GLOBAL",
            EnumSet.allOf(Permission.class)
        ),
        new RoleDefinition(
            PROJECT_ADMIN,
            "Project administrator",
            "Full control of one project",
            "PROJECT",
            ALL_PROJECT
        ),
        new RoleDefinition(
            QA_ENGINEER,
            "QA engineer",
            "Explores, generates, edits and runs tests",
            "PROJECT",
            EnumSet.of(
                PROJECT_READ,
                MEMBER_READ,
                ENVIRONMENT_READ,
                CREDENTIAL_READ,
                CREDENTIAL_USE,
                EXPLORATION_READ,
                EXPLORATION_RUN,
                GENERATION_READ,
                GENERATION_RUN,
                SCRIPT_READ,
                SCRIPT_EDIT,
                EXECUTION_READ,
                EXECUTION_RUN,
                REPORT_READ,
                REPORT_EXPORT,
                SCHEDULE_READ,
                SCHEDULE_MANAGE,
                AI_USAGE_READ
            )
        ),
        new RoleDefinition(
            TEST_EXECUTOR,
            "Test executor",
            "Runs existing tests and reads results",
            "PROJECT",
            EnumSet.of(
                PROJECT_READ,
                MEMBER_READ,
                ENVIRONMENT_READ,
                CREDENTIAL_USE,
                SCRIPT_READ,
                EXECUTION_READ,
                EXECUTION_RUN,
                REPORT_READ,
                SCHEDULE_READ
            )
        ),
        new RoleDefinition(
            VIEWER,
            "Viewer",
            "Read-only access",
            "PROJECT",
            EnumSet.of(
                PROJECT_READ,
                MEMBER_READ,
                ENVIRONMENT_READ,
                EXPLORATION_READ,
                GENERATION_READ,
                SCRIPT_READ,
                EXECUTION_READ,
                REPORT_READ,
                SCHEDULE_READ
            )
        )
    );

    private DefaultRoles() {}
}
