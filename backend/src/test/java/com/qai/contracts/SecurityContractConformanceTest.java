package com.qai.contracts;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.qai.authentication.AuthService.SessionInfo;
import com.qai.authentication.web.AuthController.TokenResponse;
import com.qai.authorization.RoleViews.PermissionView;
import com.qai.authorization.RoleViews.RoleView;
import com.qai.common.security.Permission;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.credentials.CredentialViews.CredentialView;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.environments.EnvironmentViews.ExecutionRestrictions;
import com.qai.environments.NetworkPolicyService.AllowlistEntry;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectPolicies.GenerationPolicy;
import com.qai.projects.ProjectView;
import com.qai.projects.web.ProjectController.MemberResponse;
import com.qai.users.UserViews.UserView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Phase 2 responses produced by Java must satisfy the shared v1 JSON Schemas. */
class SecurityContractConformanceTest {

    private static final UUID ID = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-0123456789ab"
    );
    private static final UUID ID2 = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-0123456789ac"
    );
    private static final Instant NOW = Instant.parse(
        "2026-12-10T10:15:30.123456Z"
    );

    private static void assertValid(String schema, Object value) {
        assertThat(
            ContractSchemas.validate(ContractSchemas.schema(schema), value)
        )
            .as(schema)
            .isEmpty();
    }

    private static UserView user() {
        return new UserView(
            ID,
            "qa.lead@example.com",
            "QA Lead",
            "ACTIVE",
            false,
            NOW,
            NOW,
            NOW,
            NOW
        );
    }

    @Test
    void projectWithSettingsMatchesSchema() {
        assertValid(
            "project.schema.json",
            new ProjectView(
                ID,
                "shop-web",
                "Shop",
                "Web shop",
                "ACTIVE",
                "Shop frontend",
                "Customer-facing shop",
                List.of("shop.example.com", "*.qa.example.com"),
                ExecutionPolicy.DEFAULT,
                GenerationPolicy.DEFAULT,
                30,
                1_000_000L,
                new BigDecimal("250.00"),
                null,
                NOW,
                NOW,
                3
            )
        );
        // A Phase 1 shaped project (no settings) is still valid: the change is additive.
        assertValid(
            "project.schema.json",
            Map.of(
                "id",
                ID.toString(),
                "key",
                "old-one",
                "name",
                "Old",
                "status",
                "ARCHIVED",
                "createdAt",
                NOW.toString(),
                "updatedAt",
                NOW.toString(),
                "version",
                0
            )
        );
    }

    @Test
    void environmentMatchesSchema() {
        assertValid(
            "environment.schema.json",
            new EnvironmentView(
                ID,
                ID2,
                "qa",
                "QA",
                "QA",
                "https://qa.example.com/",
                "https://api.qa.example.com",
                List.of("https://sso.example.com"),
                Map.of("TENANT", "acme"),
                new ExecutionRestrictions(
                    true,
                    2,
                    List.of("/admin/delete"),
                    false
                ),
                false,
                true,
                NOW,
                NOW,
                1
            )
        );
    }

    @Test
    void authResponsesMatchSchemas() {
        assertValid("user.schema.json", user());
        assertValid(
            "auth-token.schema.json",
            new TokenResponse(
                "eyJhbGciOiJIUzI1NiJ9.e30.signature-part",
                "Bearer",
                900,
                NOW,
                NOW,
                ID2,
                user(),
                Set.of("SUPER_ADMIN")
            )
        );
        assertValid(
            "session.schema.json",
            new SessionInfo(
                ID,
                NOW,
                NOW,
                NOW,
                "203.0.113.7",
                "Mozilla/5.0",
                true
            )
        );
    }

    @Test
    void rbacResponsesMatchSchemas() {
        assertValid(
            "permission.schema.json",
            new PermissionView(
                "credential.manage",
                "PROJECT",
                "Create, rotate and revoke credentials"
            )
        );
        assertValid(
            "role.schema.json",
            new RoleView(
                ID,
                "QA_ENGINEER",
                "QA engineer",
                "Runs tests",
                "PROJECT",
                true,
                List.of("project.read", "execution.run")
            )
        );
        assertValid(
            "project-member.schema.json",
            new MemberResponse(
                ID,
                "a@example.com",
                "A",
                "ACTIVE",
                "VIEWER",
                NOW
            )
        );
    }

    @Test
    void vaultResponsesMatchSchemas() {
        assertValid(
            "credential.schema.json",
            new CredentialView(
                ID,
                ID2,
                null,
                "openai",
                "API_KEY",
                "openai",
                null,
                "••••••••cdef",
                2,
                "ACTIVE",
                "k1",
                NOW,
                NOW,
                NOW,
                null
            )
        );
        assertValid(
            "auth-profile.schema.json",
            new AuthProfileView(
                ID,
                ID2,
                ID,
                "customer login",
                "USERNAME_PASSWORD",
                "customer",
                ID2,
                "https://qa.example.com/login",
                Map.of("usernameSelector", "#email"),
                false,
                NOW,
                NOW,
                0
            )
        );
        assertValid(
            "network-allowlist-entry.schema.json",
            new AllowlistEntry(ID, "CIDR", "10.20.0.0/16", "QA lab", ID2, NOW)
        );
    }

    @Test
    void credentialSchemaHasNoPlaceForSecrets() {
        Map<String, Object> leaked = new java.util.HashMap<>(
            Map.of(
                "id",
                ID.toString(),
                "projectId",
                ID2.toString(),
                "name",
                "x",
                "kind",
                "API_KEY",
                "maskedSecret",
                "••••••••",
                "secretVersion",
                1,
                "status",
                "ACTIVE",
                "encryptionKeyId",
                "k1",
                "createdAt",
                NOW.toString(),
                "updatedAt",
                NOW.toString()
            )
        );
        leaked.put("secret", "plaintext");
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("credential.schema.json"),
                leaked
            )
        ).isNotEmpty();
    }

    @Test
    void permissionCatalogMatchesTheContractEnum() {
        JsonNode codes = ContractSchemas.readData("permission.schema.json").path("$defs")
            .path("PermissionCode")
            .path("enum");
        Set<String> contract = new HashSet<>();
        codes.forEach(c -> contract.add(c.asText()));
        Set<String> java = new HashSet<>(
            Arrays.stream(Permission.values()).map(Permission::code).toList()
        );
        assertThat(java).isEqualTo(contract);
    }
}
