package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService.Actor;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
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
 * Phase 5 acceptance tests against real MySQL and Redis: the lease-bound discovery runtime, canonical module
 * identity (child before parent, subsection URL given as a module, re-exploration, several URLs of one page,
 * identical names in different branches, duplicate merge with a stable id), evidence identity and redaction, and
 * the human-authorized manual sign-in with encrypted session capture.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DiscoveryIT {

    private static final String WORKER = "it-discovery-worker";
    private static final String APP = "http://93.184.215.14";
    private static final String SIG_A = "a".repeat(64);
    private static final String SIG_B = "b".repeat(64);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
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

    record Resp(int status, JsonNode body, String raw) {}

    private String admin;

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
    }

    @Test
    void contextIsLeaseBoundAndNeverApprovesUnapprovedMutation() {
        UUID project = createProject("ctx");
        UUID env = createEnvironment(project);
        UUID job = discoverJob(
            project,
            env,
            Map.of("mode", "MUTATION", "moduleName", "Users")
        );

        Resp ctx = worker(HttpMethod.GET, job, "/context", WORKER, null);
        assertThat(ctx.status()).as(ctx.raw()).isEqualTo(200);
        assertThat(ctx.body().path("mutationAllowed").asBoolean()).isFalse();
        assertThat(
            ctx.body().path("environment").path("id").asText()
        ).isEqualTo(env.toString());
        assertThat(ctx.body().has("authProfile")).isFalse();
        assertThat(
            count(
                "SELECT COUNT(*) FROM exploration_jobs WHERE id = ?",
                job.toString()
            )
        ).isEqualTo(1);

        Resp stolen = worker(
            HttpMethod.GET,
            job,
            "/context",
            "it-forged-worker",
            null
        );
        assertThat(stolen.status()).isEqualTo(409);
        assertThat(stolen.body().path("code").asText()).isEqualTo(
            "LEASE_NOT_HELD"
        );

        // A job of another type cannot use the discovery runtime even when leased.
        UUID other = jobs
            .submit(
                new SubmitJobRequest(
                    project,
                    "system.echo",
                    "automation",
                    Map.of(),
                    null,
                    null,
                    null
                ),
                null,
                Actor.system("it")
            )
            .job()
            .id();
        jobs.lease(other, new LeaseRequest(WORKER, 120));
        assertThat(
            worker(HttpMethod.GET, other, "/context", WORKER, null).status()
        ).isEqualTo(409);
    }

    @Test
    void modulesKeepOneCanonicalIdentityAcrossOrderNestingAndReExploration() {
        UUID project = createProject("graph");
        UUID env = createEnvironment(project);

        // 1. A subsection URL is given as a module before anything else is known: provisional root module.
        UUID first = discoverJob(
            project,
            env,
            Map.of("url", APP + "/admin/users", "moduleName", "Users")
        );
        JsonNode users1 = pages(
            first,
            page(
                "u1",
                APP + "/admin/users",
                SIG_A,
                List.of(),
                List.of(),
                List.of()
            )
        ).get(0);
        UUID usersId = UUID.fromString(users1.path("moduleId").asText());
        assertThat(users1.path("modulePath").asText()).isEqualTo("users");

        // 2. The parent is explored later; its verified sub-navigation lists the child (route prefix matches):
        //    the child moves under it and keeps its id.
        UUID second = discoverJob(project, env, Map.of("url", APP + "/admin"));
        JsonNode admin1 = pages(
            second,
            page(
                "a1",
                APP + "/admin",
                SIG_A,
                List.of(
                    crumb("Home", APP + "/"),
                    crumb("Administration", APP + "/admin")
                ),
                List.of(),
                List.of(
                    crumb("Users", APP + "/admin/users"),
                    crumb("Settings", APP + "/admin/settings")
                )
            )
        ).get(0);
        UUID adminId = UUID.fromString(admin1.path("moduleId").asText());
        assertThat(admin1.path("modulePath").asText()).isEqualTo(
            "administration"
        );
        assertThat(admin1.path("modulesMoved").asInt()).isEqualTo(1);
        assertThat(parentOf(usersId)).isEqualTo(adminId);

        // 3. Re-exploration of the child with full breadcrumbs: same module, same logical page, nothing new.
        JsonNode users2 = pages(
            second,
            page(
                "u2",
                APP + "/admin/users/?tab=list",
                SIG_A,
                List.of(
                    crumb("Home", APP + "/"),
                    crumb("Administration", APP + "/admin"),
                    crumb("Users", APP + "/admin/users")
                ),
                List.of(),
                List.of()
            )
        ).get(0);
        assertThat(users2.path("moduleId").asText()).isEqualTo(
            usersId.toString()
        );
        assertThat(users2.path("modulePath").asText()).isEqualTo(
            "administration/users"
        );
        assertThat(users2.path("pageId").asText()).isEqualTo(
            users1.path("pageId").asText()
        );
        assertThat(users2.path("modulesCreated").asInt()).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM page_urls WHERE page_id = ?",
                users1.path("pageId").asText()
            )
        ).isEqualTo(2);

        // 4. Identical display names in different branches stay different modules, even when one route serves both.
        JsonNode adminSettings = pages(
            second,
            page(
                "s1",
                APP + "/settings?section=admin",
                SIG_A,
                List.of(
                    crumb("Administration", APP + "/admin"),
                    crumb("Settings", APP + "/settings?section=admin")
                ),
                List.of(),
                List.of()
            )
        ).get(0);
        JsonNode reportSettings = pages(
            second,
            page(
                "s2",
                APP + "/settings?section=reports",
                SIG_B,
                List.of(
                    crumb("Reports", APP + "/reports"),
                    crumb("Settings", APP + "/settings?section=reports")
                ),
                List.of(),
                List.of()
            )
        ).get(0);
        assertThat(adminSettings.path("modulePath").asText()).isEqualTo(
            "administration/settings"
        );
        assertThat(reportSettings.path("modulePath").asText()).isEqualTo(
            "reports/settings"
        );
        assertThat(reportSettings.path("moduleId").asText()).isNotEqualTo(
            adminSettings.path("moduleId").asText()
        );

        // 5. Several URLs of one logical page (record detail): one page, attached to the parent module.
        List<LinkLike> detailCrumbs = List.of(
            crumb("Inventory", APP + "/inventory"),
            crumb("Products", APP + "/inventory/products"),
            crumb("Widget", null)
        );
        JsonNode d1 = pages(
            second,
            page(
                "d1",
                APP + "/inventory/products/101",
                SIG_A,
                detailCrumbs,
                List.of(),
                List.of()
            )
        ).get(0);
        JsonNode d2 = pages(
            second,
            page(
                "d2",
                APP + "/inventory/products/202",
                SIG_A,
                detailCrumbs,
                List.of(),
                List.of()
            )
        ).get(0);
        assertThat(d2.path("pageId").asText()).isEqualTo(
            d1.path("pageId").asText()
        );
        assertThat(d1.path("modulePath").asText()).isEqualTo(
            "inventory/products"
        );

        // 6. Duplicate position: a provisional root module is placed where breadcrumbs created a same-named module:
        //    the older module keeps its id, the other becomes MERGED into it.
        UUID third = discoverJob(
            project,
            env,
            Map.of("url", APP + "/admin/audit", "moduleName", "Audit")
        );
        UUID auditOld = UUID.fromString(
            pages(
                third,
                page(
                    "x1",
                    APP + "/admin/audit",
                    SIG_A,
                    List.of(),
                    List.of(),
                    List.of()
                )
            )
                .get(0)
                .path("moduleId")
                .asText()
        );
        UUID auditNew = UUID.fromString(
            pages(
                third,
                page(
                    "x2",
                    APP + "/admin/audit-trail",
                    SIG_B,
                    List.of(
                        crumb("Administration", APP + "/admin"),
                        crumb("Audit", null)
                    ),
                    List.of(),
                    List.of()
                )
            )
                .get(0)
                .path("moduleId")
                .asText()
        );
        assertThat(auditNew).isNotEqualTo(auditOld);
        JsonNode merged = pages(
            third,
            page(
                "x3",
                APP + "/admin/audit",
                SIG_A,
                List.of(
                    crumb("Administration", APP + "/admin"),
                    crumb("Audit", APP + "/admin/audit")
                ),
                List.of(),
                List.of()
            )
        ).get(0);
        assertThat(merged.path("moduleId").asText()).isEqualTo(
            auditOld.toString()
        );
        assertThat(parentOf(auditOld)).isEqualTo(adminId);
        assertThat(
            jdbc.queryForObject(
                "SELECT status FROM application_modules WHERE id = ?",
                String.class,
                auditNew.toString()
            )
        ).isEqualTo("MERGED");
        assertThat(
            jdbc.queryForObject(
                "SELECT merged_into_id FROM application_modules WHERE id = ?",
                String.class,
                auditNew.toString()
            )
        ).isEqualTo(auditOld.toString());
        assertThat(
            count(
                "SELECT COUNT(*) FROM application_pages WHERE module_id = ?",
                auditNew.toString()
            )
        ).isZero();

        // No duplicate ACTIVE module under one parent, ever.
        assertThat(
            count(
                "SELECT COUNT(*) FROM (SELECT parent_scope, slug FROM application_modules WHERE project_id = ? AND status = 'ACTIVE' " +
                    "GROUP BY parent_scope, slug HAVING COUNT(*) > 1) d",
                project.toString()
            )
        ).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE project_id = ? AND event_type IN ('discovery.module_moved','discovery.module_merged')",
                project.toString()
            )
        ).isGreaterThanOrEqualTo(2);
    }

    @Test
    void graphRecordsElementsEndpointsLinksAndRoleAccess() {
        UUID project = createProject("els");
        UUID env = createEnvironment(project);
        UUID job = discoverJob(project, env, Map.of());
        Map<String, Object> p = page(
            "e1",
            APP + "/inventory",
            SIG_A,
            List.of(crumb("Inventory", APP + "/inventory")),
            List.of(),
            List.of()
        );
        p.put(
            "elements",
            List.of(
                Map.of(
                    "kind",
                    "INPUT",
                    "name",
                    "Search",
                    "locator",
                    "getByRole('searchbox', { name: 'Search' })",
                    "attributes",
                    Map.of(
                        "required",
                        true,
                        "maxLength",
                        50,
                        "placeholder",
                        "mail me at a@b.example"
                    )
                ),
                Map.of(
                    "kind",
                    "BUTTON",
                    "name",
                    "Delete all",
                    "locator",
                    "getByRole('button', { name: 'Delete all' })",
                    "safety",
                    "BLOCKED"
                )
            )
        );
        p.put(
            "apiCalls",
            List.of(
                Map.of(
                    "method",
                    "GET",
                    "url",
                    APP + "/api/products/17",
                    "status",
                    200,
                    "contentType",
                    "application/json",
                    "responseShape",
                    Map.of("id", "number", "name", "string")
                ),
                Map.of(
                    "method",
                    "GET",
                    "url",
                    APP + "/api/products/18",
                    "status",
                    404
                ),
                Map.of(
                    "method",
                    "DELETE",
                    "url",
                    APP + "/api/products/18",
                    "blocked",
                    true
                )
            )
        );
        p.put(
            "links",
            List.of(
                crumb("Products", APP + "/inventory/products"),
                crumb("External", "https://cdn.example.net/x")
            )
        );
        JsonNode r = pages(job, p).get(0);
        String pageId = r.path("pageId").asText();

        assertThat(
            count("SELECT COUNT(*) FROM ui_elements WHERE page_id = ?", pageId)
        ).isEqualTo(2);
        assertThat(
            jdbc.queryForObject(
                "SELECT JSON_EXTRACT(attributes, '$.placeholder') FROM ui_elements WHERE page_id = ? AND kind = 'INPUT'",
                String.class,
                pageId
            )
        ).doesNotContain("a@b.example");
        assertThat(
            count(
                "SELECT COUNT(*) FROM api_endpoints WHERE project_id = ?",
                project.toString()
            )
        ).isEqualTo(2);
        assertThat(
            jdbc.queryForObject(
                "SELECT JSON_LENGTH(statuses) FROM api_endpoints WHERE project_id = ? AND method = 'GET'",
                Integer.class,
                project.toString()
            )
        ).isEqualTo(2);
        assertThat(
            jdbc.queryForObject(
                "SELECT route FROM api_endpoints WHERE project_id = ? AND method = 'GET'",
                String.class,
                project.toString()
            )
        ).isEqualTo("/api/products/{id}");
        assertThat(
            count(
                "SELECT COUNT(*) FROM graph_edges WHERE from_ref = ? AND relation = 'NAVIGATES_TO'",
                pageId
            )
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM graph_edges WHERE from_ref = ? AND relation = 'CALLS'",
                pageId
            )
        ).isEqualTo(2);
        assertThat(
            jdbc.queryForObject(
                "SELECT access FROM page_access WHERE page_id = ? AND app_role = ''",
                String.class,
                pageId
            )
        ).isEqualTo("VISIBLE");

        // A page the role cannot open is recorded as such and does not create modules.
        Map<String, Object> denied = page(
            "e2",
            APP + "/admin/secrets",
            SIG_B,
            List.of(crumb("Admin", APP + "/admin")),
            List.of(),
            List.of()
        );
        denied.put("access", "DENIED");
        denied.put("status", 403);
        JsonNode d = pages(job, denied).get(0);
        assertThat(d.path("moduleId").isNull()).isTrue();
        assertThat(
            jdbc.queryForObject(
                "SELECT access FROM page_access WHERE page_id = ?",
                String.class,
                d.path("pageId").asText()
            )
        ).isEqualTo("DENIED");
    }

    @Test
    void evidenceIsHashVerifiedRedactedAndDeduplicated() throws Exception {
        UUID project = createProject("ev");
        UUID env = createEnvironment(project);
        UUID job = discoverJob(project, env, Map.of());

        String dom =
            "<main><p>Owner: jane.roe@example.com</p><p>Total 12</p></main>";
        Resp first = evidence(
            job,
            "DOM_SNAPSHOT",
            "text/html",
            dom.getBytes(StandardCharsets.UTF_8),
            null
        );
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.body().path("deduplicated").asBoolean()).isFalse();
        Resp again = evidence(
            job,
            "DOM_SNAPSHOT",
            "text/html",
            dom.getBytes(StandardCharsets.UTF_8),
            null
        );
        assertThat(again.body().path("evidenceId").asText()).isEqualTo(
            first.body().path("evidenceId").asText()
        );
        assertThat(again.body().path("deduplicated").asBoolean()).isTrue();
        // Stored content is the redacted text; its hash is what the receipt reports.
        assertThat(first.body().path("sha256").asText()).isNotEqualTo(
            sha(dom.getBytes(StandardCharsets.UTF_8))
        );
        assertThat(
            count(
                "SELECT COUNT(*) FROM artifacts WHERE project_id = ? AND storage_area = 'EVIDENCE'",
                project.toString()
            )
        ).isEqualTo(1);

        Resp tampered = evidence(
            job,
            "NOTE",
            "text/plain",
            "x".getBytes(StandardCharsets.UTF_8),
            "0".repeat(64)
        );
        assertThat(tampered.status()).isEqualTo(400);
        Resp notPng = evidence(
            job,
            "SCREENSHOT",
            "text/plain",
            "x".getBytes(StandardCharsets.UTF_8),
            null
        );
        assertThat(notPng.status()).isEqualTo(400);

        // Evidence ids attach to the page that cites them; foreign ids are ignored.
        Map<String, Object> p = page(
            "p",
            APP + "/inventory",
            SIG_A,
            List.of(crumb("Inventory", APP + "/inventory")),
            List.of(),
            List.of()
        );
        p.put(
            "evidenceIds",
            List.of(
                first.body().path("evidenceId").asText(),
                UUID.randomUUID().toString()
            )
        );
        String pageId = pages(job, p).get(0).path("pageId").asText();
        assertThat(
            jdbc.queryForObject(
                "SELECT page_id FROM exploration_evidence WHERE id = ?",
                String.class,
                first.body().path("evidenceId").asText()
            )
        ).isEqualTo(pageId);
    }

    @Test
    void manualSignInIsCompletedByAPersonAndTheSessionIsStoredEncrypted() {
        UUID project = createProject("auth");
        UUID env = createEnvironment(project);
        Resp profile = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/auth-profiles",
            admin,
            Map.of(
                "environmentId",
                env.toString(),
                "name",
                "Back office",
                "kind",
                "MANUAL_BROWSER",
                "appRole",
                "admin"
            )
        );
        assertThat(profile.status()).as(profile.raw()).isEqualTo(201);
        UUID profileId = UUID.fromString(profile.body().path("id").asText());
        UUID job = discoverJob(
            project,
            env,
            Map.of("authProfileId", profileId.toString())
        );

        Resp ctx = worker(HttpMethod.GET, job, "/context", WORKER, null);
        assertThat(
            ctx.body().path("authProfile").path("kind").asText()
        ).isEqualTo("MANUAL_BROWSER");
        assertThat(
            ctx
                .body()
                .path("authProfile")
                .path("requiresInteraction")
                .asBoolean()
        ).isTrue();

        Resp asked = worker(
            HttpMethod.POST,
            job,
            "/auth/interaction",
            WORKER,
            Map.of("reason", "MFA required")
        );
        assertThat(asked.status()).as(asked.raw()).isEqualTo(200);
        assertThat(asked.body().path("status").asText()).isEqualTo("PENDING");
        String interaction = asked.body().path("id").asText();
        assertThat(
            worker(HttpMethod.POST, job, "/auth/interaction", WORKER, Map.of())
                .body()
                .path("id")
                .asText()
        ).isEqualTo(interaction);

        String state =
            "{\"cookies\":[{\"name\":\"sid\",\"value\":\"it-session-" +
            ItEnv.randomHex(8) +
            "\"}],\"origins\":[]}";
        Resp early = worker(
            HttpMethod.POST,
            job,
            "/auth/session",
            WORKER,
            Map.of("storageState", state)
        );
        assertThat(early.status()).isEqualTo(409);

        Resp visible = call(
            HttpMethod.GET,
            "/api/v1/projects/" +
                project +
                "/discovery/jobs/" +
                job +
                "/auth-interaction",
            admin,
            null
        );
        assertThat(visible.body().path("status").asText()).isEqualTo("PENDING");
        Resp done = call(
            HttpMethod.POST,
            "/api/v1/projects/" +
                project +
                "/discovery/jobs/" +
                job +
                "/auth-interaction/" +
                interaction,
            admin,
            Map.of("action", "COMPLETE")
        );
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(
            worker(
                HttpMethod.GET,
                job,
                "/auth/interaction/" + interaction,
                WORKER,
                null
            )
                .body()
                .path("status")
                .asText()
        ).isEqualTo("COMPLETED");
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" +
                    project +
                    "/discovery/jobs/" +
                    job +
                    "/auth-interaction/" +
                    interaction,
                admin,
                Map.of("action", "CANCEL")
            ).status()
        ).isEqualTo(409);

        Resp stored = worker(
            HttpMethod.POST,
            job,
            "/auth/session",
            WORKER,
            Map.of("storageState", state)
        );
        assertThat(stored.status()).as(stored.raw()).isEqualTo(200);
        String credentialId = stored.body().path("credentialId").asText();
        assertThat(
            jdbc.queryForObject(
                "SELECT credential_id FROM auth_profiles WHERE id = ?",
                String.class,
                profileId.toString()
            )
        ).isEqualTo(credentialId);
        assertThat(
            jdbc.queryForObject(
                "SELECT kind FROM credentials WHERE id = ?",
                String.class,
                credentialId
            )
        ).isEqualTo("STORAGE_STATE");
        Resp again = worker(
            HttpMethod.POST,
            job,
            "/auth/session",
            WORKER,
            Map.of("storageState", state)
        );
        assertThat(again.body().path("credentialId").asText()).isEqualTo(
            credentialId
        );
        assertThat(
            jdbc.queryForObject(
                "SELECT secret_version FROM credentials WHERE id = ?",
                Integer.class,
                credentialId
            )
        ).isEqualTo(2);

        // The lease holder can reveal it for the run; the session value never reaches logs or audit details.
        Resp reveal = internal(
            HttpMethod.POST,
            "/internal/v1/credentials/" + credentialId + "/reveal",
            null,
            Map.of(
                "projectId",
                project.toString(),
                "jobId",
                job.toString(),
                "workerId",
                WORKER,
                "purpose",
                "exploration-session"
            )
        );
        assertThat(reveal.status()).as(reveal.raw()).isEqualTo(200);
        assertThat(reveal.body().path("secret").asText()).isEqualTo(state);
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE project_id = ? AND (message LIKE '%it-session-%' OR CAST(metadata AS CHAR) LIKE '%it-session-%')",
                project.toString()
            )
        ).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM audit_logs WHERE CAST(details AS CHAR) LIKE '%it-session-%'",
                null
            )
        ).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE project_id = ? AND event_type = 'auth.interaction_required'",
                project.toString()
            )
        ).isEqualTo(1);
    }

    @Test
    void directDiscoveryRequestsAreValidatedBeforeTheyAreQueued() {
        UUID project = createProject("req");
        UUID env = createEnvironment(project);
        String base = "/api/v1/projects/" + project + "/discovery/requests";

        Resp ok = call(
            HttpMethod.POST,
            base,
            admin,
            Map.of(
                "environmentId",
                env.toString(),
                "url",
                APP + "/",
                "maxPages",
                5
            )
        );
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(ok.body().path("job").path("type").asText()).isEqualTo(
            "exploration.discover"
        );
        assertThat(ok.body().path("job").path("queue").asText()).isEqualTo(
            "automation"
        );
        assertThat(
            ok.body().path("job").path("payload").path("mode").asText()
        ).isEqualTo("READ_ONLY");
        assertThat(
            count(
                "SELECT COUNT(*) FROM exploration_jobs WHERE id = ?",
                ok.body().path("job").path("id").asText()
            )
        ).isEqualTo(1);

        Resp loopback = call(
            HttpMethod.POST,
            base,
            admin,
            Map.of(
                "environmentId",
                env.toString(),
                "url",
                "http://127.0.0.1:9/"
            )
        );
        assertThat(loopback.status()).isEqualTo(400);
        Resp mutation = call(
            HttpMethod.POST,
            base,
            admin,
            Map.of(
                "environmentId",
                env.toString(),
                "url",
                APP + "/",
                "mode",
                "MUTATION"
            )
        );
        assertThat(mutation.status()).isEqualTo(400);
        assertThat(mutation.raw()).contains("read-only");
    }

    // --- helpers --------------------------------------------------------------------------------------------------

    private interface LinkLike {}

    private record Crumb(String label, String url) implements LinkLike {}

    private static LinkLike crumb(String label, String url) {
        return new Crumb(label, url);
    }

    private static List<Map<String, Object>> links(List<LinkLike> links) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LinkLike l : links) {
            Crumb c = (Crumb) l;
            Map<String, Object> m = new HashMap<>();
            m.put("label", c.label());
            if (c.url() != null) {
                m.put("url", c.url());
            }
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> page(
        String key,
        String url,
        String signature,
        List<LinkLike> breadcrumbs,
        List<LinkLike> navPath,
        List<LinkLike> subNav
    ) {
        Map<String, Object> p = new HashMap<>();
        p.put("key", key);
        p.put("url", url);
        p.put("title", "Page " + key);
        p.put("depth", 0);
        p.put("status", 200);
        p.put("access", "VISIBLE");
        p.put("domSignature", signature);
        p.put("breadcrumbs", links(breadcrumbs));
        p.put("navPath", links(navPath));
        p.put("subNav", links(subNav));
        p.put("elements", List.of());
        p.put("links", List.of());
        p.put("apiCalls", List.of());
        p.put("evidenceIds", List.of());
        return p;
    }

    private List<JsonNode> pages(UUID job, Map<String, Object> page) {
        Resp r = worker(
            HttpMethod.POST,
            job,
            "/pages",
            WORKER,
            Map.of("pages", List.of(page))
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        List<JsonNode> out = new ArrayList<>();
        r.body().path("pages").forEach(out::add);
        return out;
    }

    private Resp evidence(
        UUID job,
        String kind,
        String type,
        byte[] content,
        String forcedSha
    ) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("contentType", type);
        body.put("contentBase64", Base64.getEncoder().encodeToString(content));
        body.put("sha256", forcedSha == null ? sha(content) : forcedSha);
        body.put("summary", "it evidence");
        return worker(HttpMethod.POST, job, "/evidence", WORKER, body);
    }

    private static String sha(byte[] content) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(content)
        );
    }

    private UUID parentOf(UUID module) {
        String parent = jdbc.queryForObject(
            "SELECT parent_module_id FROM application_modules WHERE id = ?",
            String.class,
            module.toString()
        );
        return parent == null ? null : UUID.fromString(parent);
    }

    private UUID discoverJob(
        UUID project,
        UUID env,
        Map<String, Object> extra
    ) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("environmentId", env.toString());
        payload.put("url", APP + "/");
        payload.put("maxPages", 10);
        payload.put("maxDepth", 2);
        payload.put("maxRunSeconds", 60);
        payload.putAll(extra);
        UUID id = jobs
            .submit(
                new SubmitJobRequest(
                    project,
                    "exploration.discover",
                    "automation",
                    payload,
                    null,
                    null,
                    null
                ),
                null,
                Actor.system("it")
            )
            .job()
            .id();
        jobs.lease(id, new LeaseRequest(WORKER, 120));
        return id;
    }

    private UUID createEnvironment(UUID project) {
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/environments",
            admin,
            Map.of(
                "key",
                "qa",
                "name",
                "QA",
                "kind",
                "QA",
                "baseUrl",
                APP + "/"
            )
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private UUID createProject(String label) {
        String key = label + "-" + ItEnv.randomHex(4);
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects",
            admin,
            Map.of("key", key, "name", key)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private String login(String email, String password) {
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/auth/login",
            null,
            Map.of("email", email, "password", password)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body().path("accessToken").asText();
    }

    private long count(String sql, Object arg) {
        Long n =
            arg == null
                ? jdbc.queryForObject(sql, Long.class)
                : jdbc.queryForObject(sql, Long.class, arg);
        return n == null ? 0 : n;
    }

    private Resp worker(
        HttpMethod method,
        UUID job,
        String path,
        String workerId,
        Object body
    ) {
        return internal(
            method,
            "/internal/v1/discovery/jobs/" + job + path,
            workerId,
            body
        );
    }

    private Resp internal(
        HttpMethod method,
        String path,
        String workerId,
        Object body
    ) {
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        if (workerId != null) {
            h.add("X-Qai-Worker-Id", workerId);
        }
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody()
        );
    }

    private Resp call(
        HttpMethod method,
        String path,
        String token,
        Object body
    ) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            h.setBearerAuth(token);
        }
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody()
        );
    }

    private JsonNode parse(String body) {
        try {
            return body == null || body.isBlank()
                ? json.createObjectNode()
                : json.readTree(body);
        } catch (IOException e) {
            return json.createObjectNode().put("raw", body);
        }
    }
}
