package com.qai.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.authorization.DefaultRoles.RoleDefinition;
import com.qai.common.security.Permission;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Invariants of the built-in role matrix (docs/SECURITY_MODEL.md). */
class DefaultRolesTest {

    private final Map<String, Set<Permission>> roles =
        DefaultRoles.ALL.stream().collect(
            Collectors.toMap(RoleDefinition::code, RoleDefinition::permissions)
        );

    @Test
    void allFiveDefaultRolesExist() {
        assertThat(roles).containsOnlyKeys(
            "SUPER_ADMIN",
            "PROJECT_ADMIN",
            "QA_ENGINEER",
            "TEST_EXECUTOR",
            "VIEWER"
        );
    }

    @Test
    void superAdminHoldsEverything() {
        assertThat(roles.get("SUPER_ADMIN")).containsExactlyInAnyOrder(
            Permission.values()
        );
    }

    @Test
    void projectRolesNeverHoldGlobalPermissions() {
        DefaultRoles.ALL.stream()
            .filter(r -> r.scope().equals("PROJECT"))
            .forEach(r ->
                assertThat(r.permissions()).allMatch(
                    p -> p.scope() == Permission.Scope.PROJECT,
                    r.code()
                )
            );
    }

    @Test
    void projectAdminHoldsEveryProjectPermission() {
        Set<Permission> projectPermissions = Arrays.stream(Permission.values())
            .filter(p -> p.scope() == Permission.Scope.PROJECT)
            .collect(Collectors.toSet());
        assertThat(roles.get("PROJECT_ADMIN")).isEqualTo(projectPermissions);
    }

    @Test
    void viewerIsReadOnly() {
        assertThat(roles.get("VIEWER")).allMatch(p ->
            p.code().endsWith(".read")
        );
        assertThat(roles.get("VIEWER")).doesNotContain(
            Permission.CREDENTIAL_READ,
            Permission.AUDIT_READ
        );
    }

    @Test
    void executorRunsButCannotEditOrSeeCredentials() {
        Set<Permission> executor = roles.get("TEST_EXECUTOR");
        assertThat(executor).contains(
            Permission.EXECUTION_RUN,
            Permission.CREDENTIAL_USE
        );
        assertThat(executor).doesNotContain(
            Permission.SCRIPT_EDIT,
            Permission.CREDENTIAL_READ,
            Permission.CREDENTIAL_MANAGE,
            Permission.GENERATION_RUN,
            Permission.MEMBER_MANAGE
        );
    }

    @Test
    void qaEngineerCannotAdministerTheProject() {
        assertThat(roles.get("QA_ENGINEER")).doesNotContain(
            Permission.PROJECT_UPDATE,
            Permission.PROJECT_ARCHIVE,
            Permission.MEMBER_MANAGE,
            Permission.CREDENTIAL_MANAGE,
            Permission.AI_CONFIGURE,
            Permission.AUDIT_READ
        );
    }

    @Test
    void permissionCodesAreUniqueAndWellFormed() {
        Set<String> codes = Arrays.stream(Permission.values())
            .map(Permission::code)
            .collect(Collectors.toSet());
        assertThat(codes).hasSize(Permission.values().length);
        assertThat(codes).allMatch(c -> c.matches("^[a-z_]+(\\.[a-z_]+)+$"));
        assertThat(Permission.fromCode("credential.manage")).contains(
            Permission.CREDENTIAL_MANAGE
        );
        assertThat(Permission.fromCode("nope")).isEmpty();
    }
}
