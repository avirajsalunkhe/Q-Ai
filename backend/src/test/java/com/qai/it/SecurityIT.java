package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService.Actor;
import com.qai.authentication.internal.RateLimiter;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Phase 2 acceptance tests over HTTP against real MySQL and Redis: authentication and token refresh, backend
 * permission enforcement, cross-project isolation, unauthorized API rejection, secret encryption and masking,
 * credential access auditing, environment and domain restrictions.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityIT {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.refresh-reuse-grace", () -> "0s"); // test theft detection without waiting
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
    }

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JobService jobs;

    @Autowired
    RateLimiter rateLimiter;

    record Session(String access, String refresh, String csrf) {}

    record Resp(int status, JsonNode body, HttpHeaders headers) {}

    private Session admin;
    private UUID projectA;
    private UUID projectB;

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
        projectA = createProject(admin, "sec-a-" + suffix());
        projectB = createProject(admin, "sec-b-" + suffix());
    }

    // --- authentication ----------------------------------------------------------------------------------------

    @Test
    void unauthenticatedAndForgedTokensAreRejected() {
        Resp none = call(HttpMethod.GET, "/api/v1/projects", null, null);
        assertThat(none.status()).isEqualTo(401);
        assertThat(none.body().path("code").asText()).isEqualTo(
            "UNAUTHENTICATED"
        );
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects",
                "garbage.token.value",
                null
            ).status()
        ).isEqualTo(401);
        // Well-formed but signed with another key.
        String forged =
            admin.access().substring(0, admin.access().lastIndexOf('.') + 1) +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", forged, null).status()
        ).isEqualTo(401);
        assertThat(
            call(HttpMethod.GET, "/api/v1/system/info", null, null).status()
        ).isEqualTo(200);
        assertThat(
            call(HttpMethod.GET, "/internal/v1/workers", null, null).status()
        ).isEqualTo(401);
        assertThat(
            call(HttpMethod.GET, "/actuator/env", null, null).status()
        ).isIn(401, 403, 404);
    }

    @Test
    void securityHeadersArePresent() {
        Resp r = call(HttpMethod.GET, "/api/v1/system/info", null, null);
        assertThat(r.headers().getFirst("X-Frame-Options")).isEqualTo("DENY");
        assertThat(r.headers().getFirst("X-Content-Type-Options")).isEqualTo(
            "nosniff"
        );
        assertThat(r.headers().getFirst("Content-Security-Policy")).contains(
            "frame-ancestors 'none'"
        );
    }

    @Test
    void loginSetsHardenedCookiesAndNeverReturnsTheRefreshToken() {
        ResponseEntity<String> r = http.postForEntity(
            "/api/v1/auth/login",
            jsonEntity(
                Map.of(
                    "email",
                    ItEnv.ADMIN_EMAIL,
                    "password",
                    ItEnv.ADMIN_PASSWORD
                ),
                null
            ),
            String.class
        );
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        String refreshCookie = cookieHeader(r.getHeaders(), "qai_refresh");
        assertThat(refreshCookie)
            .contains("HttpOnly")
            .contains("SameSite=Strict")
            .contains("Path=/api/v1/auth");
        assertThat(r.getBody()).doesNotContain(
            cookieValue(r.getHeaders(), "qai_refresh")
        );
        assertThat(r.getHeaders().getCacheControl()).contains("no-store");
    }

    @Test
    void refreshRotatesAndReuseRevokesTheSession() {
        String email = createActiveUser("rotate");
        Session first = login(email, password(email));
        Session second = refresh(first);
        assertThat(second.refresh()).isNotEqualTo(first.refresh());
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", second.access(), null).status()
        ).isEqualTo(200);

        // Missing CSRF header: rejected even with a valid cookie.
        Resp noCsrf = refreshRaw(second.refresh(), second.csrf(), null);
        assertThat(noCsrf.status()).isEqualTo(403);
        assertThat(noCsrf.body().path("code").asText()).isEqualTo(
            "CSRF_REJECTED"
        );

        // Replaying the already-used first token = theft: the whole session ends.
        assertThat(
            refreshRaw(first.refresh(), first.csrf(), first.csrf()).status()
        ).isEqualTo(401);
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", second.access(), null).status()
        ).isEqualTo(401);
        assertThat(
            refreshRaw(second.refresh(), second.csrf(), second.csrf()).status()
        ).isEqualTo(401);
        assertThat(auditCount("auth.refresh_reuse", "DENIED")).isPositive();
    }

    @Test
    void logoutEndsTheSessionImmediately() {
        String email = createActiveUser("logout");
        Session s = login(email, password(email));
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", s.access(), null).status()
        ).isEqualTo(200);
        HttpHeaders h = new HttpHeaders();
        h.add(
            HttpHeaders.COOKIE,
            "qai_refresh=" + s.refresh() + "; qai_csrf=" + s.csrf()
        );
        h.add("X-CSRF-Token", s.csrf());
        assertThat(
            http
                .exchange(
                    "/api/v1/auth/logout",
                    HttpMethod.POST,
                    new HttpEntity<>(h),
                    String.class
                )
                .getStatusCode()
                .value()
        ).isEqualTo(204);
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", s.access(), null).status()
        ).isEqualTo(401);
    }

    @Test
    void failedLoginsAreGenericAndLockTheAccount() {
        String email = createActiveUser("lockout");
        Resp unknown = loginRaw(
            "nobody-" + suffix() + "@qai.test",
            "whatever-password"
        );
        Resp wrong = loginRaw(email, "wrong-password-123");
        assertThat(unknown.status()).isEqualTo(401);
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown.body().path("detail").asText()).isEqualTo(
            wrong.body().path("detail").asText()
        );
        for (int i = 0; i < 4; i++) {
            loginRaw(email, "wrong-password-123");
        }
        assertThat(loginRaw(email, password(email)).status()).isEqualTo(401); // locked despite the right password
        assertThat(auditCount("auth.login", "DENIED")).isGreaterThanOrEqualTo(
            6
        );
    }

    @Test
    void deactivationRevokesSessionsAndBlocksLogin() {
        String email = createActiveUser("deact");
        Session s = login(email, password(email));
        UUID userId = userId(email);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/users/" + userId + "/deactivate",
                admin.access(),
                null
            ).status()
        ).isEqualTo(200);
        assertThat(
            call(HttpMethod.GET, "/api/v1/me", s.access(), null).status()
        ).isEqualTo(401);
        assertThat(loginRaw(email, password(email)).status()).isEqualTo(401);
    }

    @Test
    void loginRateLimiterUsesRedisWindows() {
        String key = "it-test:" + suffix();
        for (int i = 0; i < 3; i++) {
            assertThat(
                rateLimiter.tryAcquire(key, 3, Duration.ofMinutes(1)).allowed()
            ).isTrue();
        }
        RateLimiter.Decision blocked = rateLimiter.tryAcquire(
            key,
            3,
            Duration.ofMinutes(1)
        );
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.retryAfterSeconds()).isBetween(1L, 60L);
    }

    // --- authorization and isolation ---------------------------------------------------------------------------

    @Test
    void permissionsAreEnforcedByTheBackend() {
        String viewerEmail = createActiveUser("viewer");
        addMember(projectA, userId(viewerEmail), "VIEWER");
        Session viewer = login(viewerEmail, password(viewerEmail));

        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + projectA,
                viewer.access(),
                null
            ).status()
        ).isEqualTo(200);
        Resp patch = call(
            HttpMethod.PATCH,
            "/api/v1/projects/" + projectA,
            viewer.access(),
            Map.of("name", "hijacked")
        );
        assertThat(patch.status()).isEqualTo(403);
        assertThat(patch.body().path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + projectA + "/credentials",
                viewer.access(),
                null
            ).status()
        ).isEqualTo(403);
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + projectA + "/audit",
                viewer.access(),
                null
            ).status()
        ).isEqualTo(403);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + projectA + "/environments",
                viewer.access(),
                Map.of(
                    "key",
                    "x",
                    "name",
                    "x",
                    "kind",
                    "QA",
                    "baseUrl",
                    "http://93.184.215.14"
                )
            ).status()
        ).isEqualTo(403);
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/users",
                viewer.access(),
                null
            ).status()
        ).isEqualTo(403);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects",
                viewer.access(),
                Map.of("key", "nope-" + suffix(), "name", "n")
            ).status()
        ).isEqualTo(403);

        JsonNode perms = call(
            HttpMethod.GET,
            "/api/v1/projects/" + projectA + "/my-permissions",
            viewer.access(),
            null
        ).body();
        assertThat(perms.path("permissions").toString())
            .contains("project.read")
            .doesNotContain("project.update");
        assertThat(auditCount("access.denied", "DENIED")).isPositive();
    }

    @Test
    void projectsAreIsolatedFromNonMembers() {
        String email = createActiveUser("isolated");
        addMember(projectA, userId(email), "PROJECT_ADMIN");
        Session s = login(email, password(email));
        UUID secretOfB = createCredential(
            admin,
            projectB,
            "b-key",
            "API_KEY",
            "sk-b-" + suffix() + suffix()
        );

        Resp other = call(
            HttpMethod.GET,
            "/api/v1/projects/" + projectB,
            s.access(),
            null
        );
        assertThat(other.status()).isEqualTo(404); // existence is not disclosed
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + projectB + "/environments",
                s.access(),
                null
            ).status()
        ).isEqualTo(404);
        // Administrator of A asking for B's credential through A's URL.
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + projectA + "/credentials/" + secretOfB,
                s.access(),
                null
            ).status()
        ).isEqualTo(404);
        JsonNode list = call(
            HttpMethod.GET,
            "/api/v1/projects",
            s.access(),
            null
        ).body();
        List<String> ids = new ArrayList<>();
        list.path("items").forEach(p -> ids.add(p.path("id").asText()));
        assertThat(ids)
            .contains(projectA.toString())
            .doesNotContain(projectB.toString());
    }

    @Test
    void lastProjectAdminCannotBeRemoved() {
        UUID project = createProject(admin, "sec-last-" + suffix());
        UUID adminId = userId(ItEnv.ADMIN_EMAIL);
        Resp r = call(
            HttpMethod.DELETE,
            "/api/v1/projects/" + project + "/members/" + adminId,
            admin.access(),
            null
        );
        assertThat(r.status()).isEqualTo(409);
    }

    // --- credential vault --------------------------------------------------------------------------------------

    @Test
    void secretsAreEncryptedAtRestAndNeverReturned() {
        String secret = "sk-it-" + suffix() + suffix();
        Resp created = call(
            HttpMethod.POST,
            "/api/v1/projects/" + projectA + "/credentials",
            admin.access(),
            Map.of(
                "name",
                "openai-" + suffix(),
                "kind",
                "API_KEY",
                "provider",
                "openai",
                "secret",
                secret
            )
        );
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body().toString()).doesNotContain(secret);
        assertThat(created.body().path("maskedSecret").asText()).isEqualTo(
            "••••••••" + secret.substring(secret.length() - 4)
        );
        String id = created.body().path("id").asText();

        Resp list = call(
            HttpMethod.GET,
            "/api/v1/projects/" + projectA + "/credentials",
            admin.access(),
            null
        );
        assertThat(list.body().toString()).doesNotContain(secret);

        byte[] stored = jdbc.queryForObject(
            "SELECT secret_ciphertext FROM credentials WHERE id = ?",
            byte[].class,
            id
        );
        assertThat(
            new String(stored, StandardCharsets.ISO_8859_1)
        ).doesNotContain(secret);
        assertThat(
            jdbc.queryForObject(
                "SELECT encryption_key_id FROM credentials WHERE id = ?",
                String.class,
                id
            )
        ).isEqualTo("k1");

        Resp rotated = call(
            HttpMethod.POST,
            "/api/v1/projects/" + projectA + "/credentials/" + id + "/rotate",
            admin.access(),
            Map.of("secret", "sk-rotated-" + suffix() + suffix())
        );
        assertThat(rotated.body().path("secretVersion").asInt()).isEqualTo(2);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" +
                    projectA +
                    "/credentials/" +
                    id +
                    "/revoke",
                admin.access(),
                null
            )
                .body()
                .path("status")
                .asText()
        ).isEqualTo("REVOKED");
        assertThat(auditCount("credential.create", "SUCCESS")).isPositive();
        assertThat(auditCount("credential.rotate", "SUCCESS")).isPositive();
    }

    @Test
    void secretsAreRevealedOnlyToTheLeaseHolderAndEveryAccessIsAudited() {
        String secret = "sk-reveal-" + suffix() + suffix();
        UUID credentialId = createCredential(
            admin,
            projectA,
            "reveal-" + suffix(),
            "API_TOKEN",
            secret
        );
        JobView job = jobs
            .submit(
                new SubmitJobRequest(
                    projectA,
                    "system.echo",
                    "automation",
                    Map.of(),
                    null,
                    1,
                    null
                ),
                null,
                Actor.system("it")
            )
            .job();
        jobs.lease(job.id(), new LeaseRequest("it-reveal-worker", 60));

        Resp ok = reveal(credentialId, projectA, job.id(), "it-reveal-worker");
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.body().path("secret").asText()).isEqualTo(secret);

        assertThat(
            reveal(credentialId, projectA, job.id(), "another-worker").status()
        ).isEqualTo(403);
        assertThat(
            reveal(
                credentialId,
                projectB,
                job.id(),
                "it-reveal-worker"
            ).status()
        ).isIn(403, 404);
        HttpHeaders noToken = new HttpHeaders();
        noToken.setContentType(MediaType.APPLICATION_JSON);
        assertThat(
            http
                .exchange(
                    "/internal/v1/credentials/" + credentialId + "/reveal",
                    HttpMethod.POST,
                    new HttpEntity<>(
                        Map.of(
                            "projectId",
                            projectA,
                            "jobId",
                            job.id(),
                            "workerId",
                            "it-reveal-worker",
                            "purpose",
                            "x"
                        ),
                        noToken
                    ),
                    String.class
                )
                .getStatusCode()
                .value()
        ).isEqualTo(401);

        Integer allowed = jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_logs WHERE action = 'credential.reveal' AND outcome = 'SUCCESS' AND resource_id = ?",
            Integer.class,
            credentialId.toString()
        );
        Integer denied = jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_logs WHERE action = 'credential.reveal' AND outcome = 'DENIED' AND resource_id = ?",
            Integer.class,
            credentialId.toString()
        );
        assertThat(allowed).isEqualTo(1);
        assertThat(denied).isGreaterThanOrEqualTo(2);
        String auditPage = call(
            HttpMethod.GET,
            "/api/v1/projects/" + projectA + "/audit?action=credential.",
            admin.access(),
            null
        )
            .body()
            .toString();
        assertThat(auditPage)
            .contains("credential.reveal")
            .doesNotContain(secret);
    }

    // --- environments and network policy -----------------------------------------------------------------------

    @Test
    void environmentUrlsAreCheckedAgainstDomainsAndNetworkPolicy() {
        UUID project = createProject(admin, "sec-env-" + suffix());
        String base = "/api/v1/projects/" + project + "/environments";

        for (String url : List.of(
            "http://169.254.169.254/latest/meta-data/",
            "http://localhost:8080/",
            "http://127.0.0.1/",
            "file:///etc/passwd",
            "http://10.1.2.3/"
        )) {
            Resp r = call(
                HttpMethod.POST,
                base,
                admin.access(),
                env("e" + Math.abs(url.hashCode()), "QA", url)
            );
            assertThat(r.status()).as(url).isEqualTo(400);
            assertThat(r.body().path("code").asText())
                .as(url)
                .isEqualTo("URL_REJECTED");
        }
        // A public literal passes when the project has no domain restriction.
        assertThat(
            call(
                HttpMethod.POST,
                base,
                admin.access(),
                env("public", "QA", "http://93.184.215.14/")
            ).status()
        ).isEqualTo(201);

        // Administrator approves the private range: now allowed.
        Resp entry = call(
            HttpMethod.POST,
            "/api/v1/admin/network-allowlist",
            admin.access(),
            Map.of(
                "kind",
                "CIDR",
                "value",
                "10.1.0.0/16",
                "description",
                "QA lab"
            )
        );
        assertThat(entry.status()).isEqualTo(201);
        assertThat(
            call(
                HttpMethod.POST,
                base,
                admin.access(),
                env("private", "QA", "http://10.1.2.3/")
            ).status()
        ).isEqualTo(201);
        // Loopback can never be approved.
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/admin/network-allowlist",
                admin.access(),
                Map.of("kind", "CIDR", "value", "127.0.0.0/8")
            ).status()
        ).isEqualTo(400);
        call(
            HttpMethod.DELETE,
            "/api/v1/admin/network-allowlist/" +
                entry.body().path("id").asText(),
            admin.access(),
            null
        );

        // Allowed domains restrict targets.
        call(
            HttpMethod.PATCH,
            "/api/v1/projects/" + project,
            admin.access(),
            Map.of("allowedDomains", List.of("*.example.com"))
        );
        Resp outside = call(
            HttpMethod.POST,
            base,
            admin.access(),
            env("outside", "QA", "http://93.184.215.14/")
        );
        assertThat(outside.status()).isEqualTo(400);
        assertThat(outside.body().path("detail").asText()).contains(
            "allowed domains"
        );

        // Worker pre-flight check.
        HttpHeaders internal = new HttpHeaders();
        internal.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        internal.setContentType(MediaType.APPLICATION_JSON);
        JsonNode check = parse(
            http
                .exchange(
                    "/internal/v1/network/check",
                    HttpMethod.POST,
                    new HttpEntity<>(
                        Map.of(
                            "projectId",
                            project,
                            "url",
                            "http://169.254.169.254/"
                        ),
                        internal
                    ),
                    String.class
                )
                .getBody()
        );
        assertThat(check.path("allowed").asBoolean()).isFalse();
    }

    @Test
    void productionMutationIsBlockedByDefaultAndNeedsExplicitApproval() {
        UUID project = createProject(admin, "sec-prod-" + suffix());
        String base = "/api/v1/projects/" + project + "/environments";
        Resp prod = call(
            HttpMethod.POST,
            base,
            admin.access(),
            env("prod", "PROD", "http://93.184.215.14/")
        );
        assertThat(prod.status()).isEqualTo(201);
        assertThat(prod.body().path("allowMutation").asBoolean()).isFalse();
        Resp qa = call(
            HttpMethod.POST,
            base,
            admin.access(),
            env("qa", "QA", "http://93.184.215.14/")
        );
        assertThat(qa.body().path("allowMutation").asBoolean()).isTrue();

        String email = createActiveUser("prodadmin");
        addMember(project, userId(email), "PROJECT_ADMIN");
        Session projectAdmin = login(email, password(email));
        String prodUrl = base + "/" + prod.body().path("id").asText();
        assertThat(
            call(
                HttpMethod.PATCH,
                prodUrl,
                projectAdmin.access(),
                Map.of("allowMutation", true)
            ).status()
        ).isEqualTo(403);
        assertThat(
            auditCount("environment.production_mutation_enable", "DENIED")
        ).isPositive();
        Resp approved = call(
            HttpMethod.PATCH,
            prodUrl,
            admin.access(),
            Map.of("allowMutation", true)
        );
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.body().path("allowMutation").asBoolean()).isTrue();

        // Switching an environment to PROD turns mutation off again.
        String qaUrl = base + "/" + qa.body().path("id").asText();
        assertThat(
            call(
                HttpMethod.PATCH,
                qaUrl,
                admin.access(),
                Map.of("kind", "PROD")
            )
                .body()
                .path("allowMutation")
                .asBoolean()
        ).isFalse();
    }

    @Test
    void secretLikeEnvironmentVariablesAreRefused() {
        UUID project = createProject(admin, "sec-var-" + suffix());
        Map<String, Object> body = new HashMap<>(
            env("vars", "QA", "http://93.184.215.14/")
        );
        body.put("variables", Map.of("DB_PASSWORD", "x"));
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/environments",
            admin.access(),
            body
        );
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().path("detail").asText()).contains(
            "credential vault"
        );
    }

    @Test
    void archivedProjectsAreReadOnly() {
        UUID project = createProject(admin, "sec-arch-" + suffix());
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + project + "/archive",
                admin.access(),
                null
            )
                .body()
                .path("status")
                .asText()
        ).isEqualTo("ARCHIVED");
        Resp blocked = call(
            HttpMethod.PATCH,
            "/api/v1/projects/" + project,
            admin.access(),
            Map.of("name", "changed")
        );
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.body().path("code").asText()).isEqualTo(
            "PROJECT_ARCHIVED"
        );
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + project + "/restore",
                admin.access(),
                null
            ).status()
        ).isEqualTo(200);
        assertThat(
            call(
                HttpMethod.PATCH,
                "/api/v1/projects/" + project,
                admin.access(),
                Map.of("name", "changed")
            ).status()
        ).isEqualTo(200);
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private final Map<String, String> passwords = new HashMap<>();

    private String password(String email) {
        return passwords.get(email);
    }

    /** Admin creates the user; the user activates with the one-time link and a password. */
    private String createActiveUser(String label) {
        String email = label + "-" + suffix() + "@qai.test";
        Resp created = call(
            HttpMethod.POST,
            "/api/v1/users",
            admin.access(),
            Map.of("email", email, "displayName", label)
        );
        assertThat(created.status()).isEqualTo(201);
        assertThat(
            created.body().path("user").path("status").asText()
        ).isEqualTo("PENDING");
        String url = created.body().path("activationLink").path("url").asText();
        String token = url.substring(url.indexOf("#token=") + 7);
        String pw = "Pw-" + ItEnv.randomHex(12);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/auth/activate",
                null,
                Map.of("token", token, "password", pw)
            ).status()
        ).isEqualTo(204);
        // Single use.
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/auth/activate",
                null,
                Map.of("token", token, "password", pw)
            ).status()
        ).isEqualTo(401);
        passwords.put(email, pw);
        return email;
    }

    private UUID userId(String email) {
        return UUID.fromString(
            jdbc.queryForObject(
                "SELECT id FROM users WHERE email = ?",
                String.class,
                email
            )
        );
    }

    private UUID createProject(Session s, String key) {
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects",
            s.access(),
            Map.of("key", key, "name", key)
        );
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private void addMember(UUID project, UUID user, String role) {
        Resp r = call(
            HttpMethod.PUT,
            "/api/v1/projects/" + project + "/members/" + user,
            admin.access(),
            Map.of("role", role)
        );
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
    }

    private UUID createCredential(
        Session s,
        UUID project,
        String name,
        String kind,
        String secret
    ) {
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/credentials",
            s.access(),
            Map.of("name", name, "kind", kind, "secret", secret)
        );
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private static Map<String, Object> env(
        String key,
        String kind,
        String baseUrl
    ) {
        return Map.of(
            "key",
            key,
            "name",
            key,
            "kind",
            kind,
            "baseUrl",
            baseUrl
        );
    }

    private Resp reveal(
        UUID credentialId,
        UUID project,
        UUID jobId,
        String workerId
    ) {
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange(
            "/internal/v1/credentials/" + credentialId + "/reveal",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of(
                    "projectId",
                    project,
                    "jobId",
                    jobId,
                    "workerId",
                    workerId,
                    "purpose",
                    "it-test"
                ),
                h
            ),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getHeaders()
        );
    }

    private int auditCount(String action, String outcome) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_logs WHERE action = ? AND outcome = ?",
            Integer.class,
            action,
            outcome
        );
        return n == null ? 0 : n;
    }

    private Session login(String email, String password) {
        ResponseEntity<String> r = http.postForEntity(
            "/api/v1/auth/login",
            jsonEntity(Map.of("email", email, "password", password), null),
            String.class
        );
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return new Session(
            parse(r.getBody()).path("accessToken").asText(),
            cookieValue(r.getHeaders(), "qai_refresh"),
            cookieValue(r.getHeaders(), "qai_csrf")
        );
    }

    private Resp loginRaw(String email, String password) {
        ResponseEntity<String> r = http.postForEntity(
            "/api/v1/auth/login",
            jsonEntity(Map.of("email", email, "password", password), null),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getHeaders()
        );
    }

    private Session refresh(Session s) {
        HttpHeaders h = new HttpHeaders();
        h.add(
            HttpHeaders.COOKIE,
            "qai_refresh=" + s.refresh() + "; qai_csrf=" + s.csrf()
        );
        h.add("X-CSRF-Token", s.csrf());
        ResponseEntity<String> r = http.exchange(
            "/api/v1/auth/refresh",
            HttpMethod.POST,
            new HttpEntity<>(h),
            String.class
        );
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return new Session(
            parse(r.getBody()).path("accessToken").asText(),
            cookieValue(r.getHeaders(), "qai_refresh"),
            cookieValue(r.getHeaders(), "qai_csrf")
        );
    }

    private Resp refreshRaw(
        String refreshToken,
        String csrfCookie,
        String csrfHeader
    ) {
        HttpHeaders h = new HttpHeaders();
        h.add(
            HttpHeaders.COOKIE,
            "qai_refresh=" + refreshToken + "; qai_csrf=" + csrfCookie
        );
        if (csrfHeader != null) {
            h.add("X-CSRF-Token", csrfHeader);
        }
        ResponseEntity<String> r = http.exchange(
            "/api/v1/auth/refresh",
            HttpMethod.POST,
            new HttpEntity<>(h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getHeaders()
        );
    }

    private Resp call(
        HttpMethod method,
        String path,
        String accessToken,
        Object body
    ) {
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            jsonEntity(body, accessToken),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getHeaders()
        );
    }

    private static HttpEntity<Object> jsonEntity(
        Object body,
        String accessToken
    ) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (accessToken != null) {
            h.setBearerAuth(accessToken);
        }
        return new HttpEntity<>(body, h);
    }

    private JsonNode parse(String body) {
        try {
            return body == null || body.isBlank()
                ? json.createObjectNode()
                : json.readTree(body);
        } catch (Exception e) {
            return json.createObjectNode().put("raw", body);
        }
    }

    private static String cookieHeader(HttpHeaders headers, String name) {
        return headers
            .getOrEmpty(HttpHeaders.SET_COOKIE)
            .stream()
            .filter(c -> c.startsWith(name + "="))
            .findFirst()
            .orElseThrow(() -> new AssertionError("missing cookie " + name));
    }

    private static String cookieValue(HttpHeaders headers, String name) {
        String header = cookieHeader(headers, name);
        return header.substring(name.length() + 1, header.indexOf(';'));
    }

    private static String suffix() {
        return ItEnv.randomHex(4);
    }
}
