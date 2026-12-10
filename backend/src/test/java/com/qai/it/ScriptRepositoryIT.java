package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qai.audit.AuditService.Actor;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.testrepository.PublicationService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
 * Phase 7 acceptance tests against real MySQL and Redis. The test plays the automation worker (its own pipeline
 * is tested in automation-engine): nothing is published before a valid build result, publication is atomic,
 * versioned and hashed, regenerating unchanged files creates no versions, a failed build or rejected edit leaves
 * the repository untouched, rollback is a new publication, and recovery aborts abandoned publications and
 * rebuilds a damaged tree.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScriptRepositoryIT {

    private static final String WORKER = "it-script-worker";
    private static final String APP = "http://93.184.215.14";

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

    @Autowired
    PublicationService publications;

    @Value("${qai.storage.repositories-root}")
    String repositoriesRoot;

    record Resp(int status, JsonNode body, String raw) {}

    record Setup(UUID project, UUID caseId, String key) {}

    private String admin;

    @BeforeAll
    void setUp() {
        admin = login();
    }

    @Test
    void generationPublishesAtomicallyAndRegenerationIsIdempotent() throws Exception {
        Setup s = setup("scr");
        UUID project = s.project();

        // A run is a job: nothing is published before the worker's validated result.
        Resp run = submitRun(project, Map.of("useAi", false));
        UUID runId = id(run.body());
        UUID job = leaseJob(run.body());
        assertThat(repositoryTree(project).path("files")).isEmpty();

        // Only the lease holder may read the context; it carries the eligible case with its evidence.
        assertThat(
            internal(
                HttpMethod.GET,
                job,
                "/context",
                "it-forged-worker",
                null
            ).status()
        ).isEqualTo(409);
        Resp ctx = internal(HttpMethod.GET, job, "/context", WORKER, null);
        assertThat(ctx.status()).as(ctx.raw()).isEqualTo(200);
        assertThat(ctx.body().path("mode").asText()).isEqualTo("GENERATE");
        assertThat(ctx.body().path("cases")).hasSize(1);
        assertThat(
            ctx.body().path("cases").get(0).path("id").asText()
        ).isEqualTo(s.caseId().toString());
        // The case carries its evidence (the observed page) for the renderer.
        assertThat(
            ctx.body().path("cases").get(0).path("evidence").path("pages")
        ).hasSize(1);
        assertThat(ctx.body().path("knownCaseIds").toString()).contains(
            s.caseId().toString()
        );

        // A second generation of the same project is refused while one is active.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/script-runs",
                Map.of("useAi", false)
            ).status()
        ).isEqualTo(409);

        String specPath =
            "ui/" +
            ctx.body().path("cases").get(0).path("directory").asText() +
            "/rendering.spec.ts";
        List<Map<String, Object>> files = framework();
        files.add(file(specPath, "SPEC", spec(s, "renders")));
        Resp ack = result(job, buildResult(files, s, specPath, List.of()));
        assertThat(ack.status()).as(ack.raw()).isEqualTo(200);
        assertThat(ack.body().path("state").asText()).isEqualTo("PUBLISHED");

        JsonNode view = call(
            HttpMethod.GET,
            base(project) + "/script-runs/" + runId,
            null
        ).body();
        assertThat(view.path("publicationNumber").asInt()).isEqualTo(1);
        assertThat(view.path("totals").path("added").asInt()).isEqualTo(
            files.size()
        );

        // The tree on disk is the published tree plus its manifest; hashes match the database.
        JsonNode tree = repositoryTree(project);
        assertThat(tree.path("publicationNumber").asInt()).isEqualTo(1);
        // The manifest is not a script: the tree carries its hash, the file sits next to the scripts.
        assertThat(
            tree.path("files").findValuesAsText("path")
        ).containsExactlyInAnyOrder(
            specPath,
            "playwright.config.ts",
            "fixtures/index.ts"
        );
        Path root = tests(project);
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            spec(s, "renders")
        );
        byte[] manifest = Files.readAllBytes(
            root.resolve("manifests/manifest.json")
        );
        assertThat(sha256(manifest)).isEqualTo(
            tree.path("manifestSha256").asText()
        );
        JsonNode m = json.readTree(manifest);
        assertThat(m.path("publication").asInt()).isEqualTo(1);
        assertThat(m.toString())
            .contains(s.caseId().toString())
            .contains(
                sha256(spec(s, "renders").getBytes(StandardCharsets.UTF_8))
            );
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_script_cases WHERE test_case_id = ?",
                s.caseId().toString()
            )
        ).isEqualTo(1);

        // The spec view maps the case; versions start at 1.
        UUID scriptId = scriptId(tree, specPath);
        JsonNode fileView = call(
            HttpMethod.GET,
            base(project) + "/repository/files/" + scriptId,
            null
        ).body();
        assertThat(fileView.path("content").asText()).isEqualTo(
            spec(s, "renders")
        );
        assertThat(
            fileView.path("cases").findValuesAsText("testCaseId")
        ).containsExactly(s.caseId().toString());
        assertThat(fileView.path("versions")).hasSize(1);

        // Regenerating identical files: no publication, no versions.
        Resp rerun = submitRun(project, Map.of("useAi", false));
        UUID job2 = leaseJob(rerun.body());
        Resp ack2 = result(job2, buildResult(files, s, specPath, List.of()));
        assertThat(ack2.body().path("state").asText()).isEqualTo("NO_CHANGES");
        assertThat(
            repositoryTree(project).path("publicationNumber").asInt()
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_script_versions WHERE test_script_id = ?",
                scriptId.toString()
            )
        ).isEqualTo(1);

        // A changed spec and a new helper: one new publication, one new version, the rest unchanged.
        List<Map<String, Object>> changed = framework();
        changed.add(file(specPath, "SPEC", spec(s, "renders its heading")));
        changed.add(
            file("helpers/api.ts", "HELPER", "export const helper = 1;\n")
        );
        UUID job3 = leaseJob(submitRun(project, Map.of("useAi", false)).body());
        Resp ack3 = result(job3, buildResult(changed, s, specPath, List.of()));
        assertThat(ack3.body().path("state").asText()).isEqualTo("PUBLISHED");
        assertThat(
            repositoryTree(project).path("publicationNumber").asInt()
        ).isEqualTo(2);
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_script_versions WHERE test_script_id = ?",
                scriptId.toString()
            )
        ).isEqualTo(2);
        assertThat(Files.exists(root.resolve("helpers/api.ts"))).isTrue();
        JsonNode compare = call(
            HttpMethod.GET,
            base(project) +
                "/repository/files/" +
                scriptId +
                "/compare?from=1&to=2",
            null
        ).body();
        assertThat(compare.path("fromContent").asText()).isEqualTo(
            spec(s, "renders")
        );
        assertThat(compare.path("toContent").asText()).isEqualTo(
            spec(s, "renders its heading")
        );

        // Rollback is a new publication restoring version 1's tree (the helper disappears again).
        Resp rollback = call(
            HttpMethod.POST,
            base(project) + "/repository/rollback",
            Map.of("publicationNumber", 1)
        );
        assertThat(rollback.status()).as(rollback.raw()).isEqualTo(201);
        assertThat(rollback.body().path("number").asInt()).isEqualTo(3);
        assertThat(rollback.body().path("kind").asText()).isEqualTo("ROLLBACK");
        assertThat(Files.exists(root.resolve("helpers/api.ts"))).isFalse();
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            spec(s, "renders")
        );
        // Rolling back to what is already live changes nothing and is refused.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/repository/rollback",
                Map.of("publicationNumber", 3)
            ).status()
        ).isEqualTo(409);

        JsonNode pubs = call(
            HttpMethod.GET,
            base(project) + "/repository/publications",
            null
        ).body();
        assertThat(pubs.path("items").findValuesAsText("state")).containsOnly(
            "COMMITTED"
        );
    }

    @Test
    void failedBuildsAndRejectedEditsNeverChangeTheRepository() throws Exception {
        Setup s = setup("scf");
        UUID project = s.project();
        UUID firstJob = leaseJob(
            submitRun(project, Map.of("useAi", false)).body()
        );
        JsonNode firstCtx = internal(
            HttpMethod.GET,
            firstJob,
            "/context",
            WORKER,
            null
        ).body();
        String specPath =
            "ui/" +
            firstCtx.path("cases").get(0).path("directory").asText() +
            "/rendering.spec.ts";
        List<Map<String, Object>> files = framework();
        files.add(file(specPath, "SPEC", spec(s, "renders")));
        assertThat(
            result(firstJob, buildResult(files, s, specPath, List.of()))
                .body()
                .path("state")
                .asText()
        ).isEqualTo("PUBLISHED");
        Path root = tests(project);
        byte[] before = Files.readAllBytes(
            root.resolve("manifests/manifest.json")
        );

        // A build whose framework failed validation: FAILED, nothing published.
        Map<String, Object> failed = new LinkedHashMap<>();
        failed.put("valid", false);
        failed.put("files", List.of());
        failed.put("tests", List.of());
        failed.put("rejected", List.of());
        failed.put("unrendered", List.of());
        failed.put(
            "checks",
            List.of(
                Map.of("name", "typescript", "status", "FAILED", "issues", 1)
            )
        );
        failed.put(
            "diagnostics",
            List.of(
                Map.of(
                    "check",
                    "typescript",
                    "severity",
                    "ERROR",
                    "path",
                    "fixtures/index.ts",
                    "message",
                    "Cannot find module at C:\\Users\\someone\\secret\\x.ts"
                )
            )
        );
        UUID failedRun = id(submitRun(project, Map.of("useAi", false)).body());
        UUID failedJob = jobOf(failedRun);
        assertThat(
            result(failedJob, failed).body().path("state").asText()
        ).isEqualTo("FAILED");
        JsonNode failedView = call(
            HttpMethod.GET,
            base(project) + "/script-runs/" + failedRun,
            null
        ).body();
        // Diagnostics are sanitized: no absolute local paths are stored or shown.
        assertThat(failedView.path("diagnostics").toString()).doesNotContain(
            "someone"
        );
        assertThat(
            Files.readAllBytes(root.resolve("manifests/manifest.json"))
        ).isEqualTo(before);

        // A rejected case goes to quarantine with its diagnostics; the other files still publish.
        List<Map<String, Object>> rejected = List.of(
            Map.of(
                "caseId",
                s.caseId().toString(),
                "path",
                specPath,
                "stage",
                "policy",
                "content",
                "await page.waitForTimeout(1000);",
                "diagnostics",
                List.of(
                    Map.of(
                        "check",
                        "policy",
                        "severity",
                        "ERROR",
                        "rule",
                        "fixed-wait",
                        "message",
                        "Fixed waits are not allowed"
                    )
                )
            )
        );
        List<Map<String, Object>> withoutSpec = framework();
        Map<String, Object> partial = buildResult(
            withoutSpec,
            s,
            specPath,
            rejected
        );
        partial.put("tests", List.of());
        assertThat(
            result(
                leaseJob(submitRun(project, Map.of("useAi", false)).body()),
                partial
            )
                .body()
                .path("state")
                .asText()
        ).isEqualTo("PUBLISHED");
        JsonNode quarantine = call(
            HttpMethod.GET,
            base(project) + "/repository/quarantine?open=true",
            null
        ).body();
        assertThat(quarantine.path("items").findValuesAsText("stage")).contains(
            "policy"
        );
        assertThat(
            quarantine.path("items").get(0).path("content").asText()
        ).contains("waitForTimeout");
        assertThat(Files.exists(root.resolve(specPath))).isFalse();

        // Put the spec back, then edit it: a stale base version is refused; a rejected edit changes nothing.
        result(
            leaseJob(submitRun(project, Map.of("useAi", false)).body()),
            buildResult(files, s, specPath, List.of())
        );
        JsonNode tree = repositoryTree(project);
        UUID scriptId = scriptId(tree, specPath);
        int version = tree
            .path("files")
            .findParents("path")
            .stream()
            .filter(f -> f.path("path").asText().equals(specPath))
            .findFirst()
            .orElseThrow()
            .path("currentVersion")
            .asInt();
        assertThat(
            call(
                HttpMethod.PUT,
                base(project) + "/repository/files/" + scriptId,
                Map.of("content", "x", "baseVersion", version + 5)
            ).status()
        ).isEqualTo(409);
        String badEdit = spec(s, "renders") + "\n// eval('x')\n";
        Resp edit = call(
            HttpMethod.PUT,
            base(project) + "/repository/files/" + scriptId,
            Map.of("content", badEdit, "baseVersion", version)
        );
        assertThat(edit.status()).as(edit.raw()).isEqualTo(202);
        assertThat(edit.body().path("kind").asText()).isEqualTo("VALIDATE");
        UUID editJob = leaseJob(edit.body());
        JsonNode editCtx = internal(
            HttpMethod.GET,
            editJob,
            "/context",
            WORKER,
            null
        ).body();
        assertThat(editCtx.path("mode").asText()).isEqualTo("VALIDATE");
        assertThat(editCtx.path("files").toString()).contains("eval('x')");
        Map<String, Object> reject = new LinkedHashMap<>(failed);
        reject.put(
            "diagnostics",
            List.of(
                Map.of(
                    "check",
                    "policy",
                    "severity",
                    "ERROR",
                    "path",
                    specPath,
                    "rule",
                    "global-eval",
                    "message",
                    "eval is not allowed"
                )
            )
        );
        assertThat(
            result(editJob, reject).body().path("state").asText()
        ).isEqualTo("REJECTED");
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            spec(s, "renders")
        );

        // A valid edit publishes through the same pipeline and is recorded as MANUAL.
        String goodEdit = spec(s, "renders (edited)");
        Resp edit2 = call(
            HttpMethod.PUT,
            base(project) + "/repository/files/" + scriptId,
            Map.of("content", goodEdit, "baseVersion", version)
        );
        UUID editJob2 = leaseJob(edit2.body());
        List<Map<String, Object>> edited = framework();
        edited.add(file(specPath, "SPEC", goodEdit));
        assertThat(
            result(editJob2, buildResult(edited, s, specPath, List.of()))
                .body()
                .path("state")
                .asText()
        ).isEqualTo("PUBLISHED");
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            goodEdit
        );
        JsonNode editedView = call(
            HttpMethod.GET,
            base(project) + "/repository/files/" + scriptId,
            null
        ).body();
        assertThat(editedView.path("entry").path("source").asText()).isEqualTo(
            "MANUAL"
        );

        // Recovery: an abandoned PREPARED publication is aborted; a damaged tree is rebuilt from the head.
        int head = repositoryTree(project).path("publicationNumber").asInt();
        jdbc.update(
            "INSERT INTO repository_publications (id, project_id, publication_number, base_number, kind, state, plan, created_at) " +
                "VALUES (?, ?, ?, ?, 'GENERATE', 'PREPARED', JSON_OBJECT('files', JSON_ARRAY(), 'removed', JSON_ARRAY()), DATE_SUB(NOW(6), INTERVAL 1 HOUR))",
            UUID.randomUUID().toString(),
            project.toString(),
            head + 1,
            head
        );
        assertThat(
            publications.recoverProject(project, Duration.ZERO)
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM repository_publications WHERE project_id = ? AND state = 'PREPARED'",
                project.toString()
            )
        ).isZero();
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            goodEdit
        );
        Files.delete(root.resolve("manifests/manifest.json"));
        Files.writeString(root.resolve(specPath), "tampered");
        assertThat(publications.verifyTree(project)).isTrue();
        assertThat(Files.readString(root.resolve(specPath))).isEqualTo(
            goodEdit
        );
        assertThat(
            sha256(Files.readAllBytes(root.resolve("manifests/manifest.json")))
        ).isEqualTo(repositoryTree(project).path("manifestSha256").asText());
    }

    // --- worker results ---------------------------------------------------------------------------------------------

    private static List<Map<String, Object>> framework() {
        List<Map<String, Object>> files = new ArrayList<>();
        files.add(
            file("playwright.config.ts", "CONFIG", "export default {};\n")
        );
        files.add(
            file(
                "fixtures/index.ts",
                "FIXTURE",
                "export { test, expect } from \"@playwright/test\";\n"
            )
        );
        return files;
    }

    private static Map<String, Object> file(
        String path,
        String kind,
        String content
    ) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", path);
        f.put("kind", kind);
        f.put("content", content);
        return f;
    }

    private static String spec(Setup s, String title) {
        return (
            "import { test, expect } from \"../../fixtures/index\";\n\n" +
            "test(\"" +
            s.key() +
            " " +
            title +
            "\", { tag: [\"@" +
            s.key() +
            "\"], annotation: [{ type: \"testCaseId\", description: \"" +
            s.caseId() +
            "\" }] }, async ({ page }) => {\n" +
            "  await page.goto(\"/inventory\");\n" +
            "  await expect(page).toHaveTitle(\"Inventory\");\n" +
            "});\n"
        );
    }

    private static Map<String, Object> buildResult(
        List<Map<String, Object>> files,
        Setup s,
        String specPath,
        List<Map<String, Object>> rejected
    ) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("valid", true);
        r.put("files", files);
        r.put(
            "tests",
            List.of(
                Map.of(
                    "caseId",
                    s.caseId().toString(),
                    "path",
                    specPath,
                    "title",
                    s.key() + " renders",
                    "line",
                    3
                )
            )
        );
        r.put("rejected", rejected);
        r.put("unrendered", List.of());
        r.put(
            "checks",
            List.of(
                Map.of("name", "typescript", "status", "PASSED", "issues", 0)
            )
        );
        r.put("diagnostics", List.of());
        r.put("listedTests", 1);
        r.put("playwrightVersion", "1.65.2");
        return r;
    }

    private Resp result(UUID job, Map<String, Object> result) {
        return internal(HttpMethod.POST, job, "/result", WORKER, result);
    }

    // --- setup ------------------------------------------------------------------------------------------------------

    /** A project with one discovered page and one approved (VALIDATED) test case observing it. */
    private Setup setup(String label) {
        UUID project = createProject(label);
        UUID env = createEnvironment(project);
        Map<String, Object> payload = new HashMap<>();
        payload.put("environmentId", env.toString());
        payload.put("url", APP + "/");
        payload.put("maxPages", 10);
        payload.put("maxDepth", 2);
        payload.put("maxRunSeconds", 60);
        UUID discovery = submit(
            project,
            "exploration.discover",
            "automation",
            payload
        );
        Map<String, Object> p = new HashMap<>();
        p.put("key", "inv");
        p.put("url", APP + "/inventory");
        p.put("title", "Inventory");
        p.put("depth", 0);
        p.put("status", 200);
        p.put("access", "VISIBLE");
        p.put("domSignature", "c".repeat(64));
        p.put(
            "breadcrumbs",
            List.of(Map.of("label", "Inventory", "url", APP + "/inventory"))
        );
        p.put("navPath", List.of());
        p.put("subNav", List.of());
        p.put("elements", List.of());
        p.put("links", List.of());
        p.put("apiCalls", List.of());
        p.put("evidenceIds", List.of());
        Resp r = rawInternal(
            HttpMethod.POST,
            "/internal/v1/discovery/jobs/" + discovery + "/pages",
            Map.of("pages", List.of(p))
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode page = r.body().path("pages").get(0);
        UUID pageId = UUID.fromString(page.path("pageId").asText());
        UUID module = UUID.fromString(page.path("moduleId").asText());

        Resp gen = call(
            HttpMethod.POST,
            base(project) + "/generation/runs",
            Map.of("sources", Map.of("exploration", true), "useAi", false)
        );
        assertThat(gen.status()).as(gen.raw()).isEqualTo(202);
        UUID genJob = UUID.fromString(
            gen.body().path("job").path("id").asText()
        );
        jobs.lease(genJob, new LeaseRequest(WORKER, 300));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("title", "Inventory page renders");
        content.put("intent", "render /inventory");
        content.put("category", "UI");
        content.put("subcategory", "POSITIVE");
        content.put("priority", "P2");
        content.put("severity", "MAJOR");
        content.put("tags", List.of());
        content.put("preconditions", List.of());
        content.put(
            "steps",
            List.of(
                Map.of(
                    "action",
                    "Open the inventory page",
                    "expected",
                    "The page shows Inventory",
                    "basis",
                    "OBSERVED"
                )
            )
        );
        content.put(
            "expectedResults",
            List.of(
                Map.of("text", "The page shows Inventory", "basis", "OBSERVED")
            )
        );
        content.put(
            "evidenceRefs",
            List.of(Map.of("kind", "PAGE", "id", pageId.toString()))
        );
        content.put("mutationRisk", "NONE");
        content.put("automationFeasibility", "AUTOMATABLE");
        content.put("confidence", "HIGH");
        Resp drafts = rawInternal(
            HttpMethod.POST,
            "/internal/v1/generation/jobs/" + genJob + "/drafts",
            Map.of(
                "drafts",
                List.of(
                    Map.of(
                        "moduleId",
                        module.toString(),
                        "agent",
                        "ui-rendering-design",
                        "content",
                        content
                    )
                )
            )
        );
        assertThat(drafts.status()).as(drafts.raw()).isEqualTo(200);
        JsonNode outcome = drafts.body().path("outcomes").get(0);
        assertThat(outcome.path("status").asText())
            .as(drafts.raw())
            .isEqualTo("ACCEPTED");
        UUID caseId = UUID.fromString(outcome.path("testCaseId").asText());
        Resp validated = call(
            HttpMethod.POST,
            base(project) + "/test-cases/" + caseId + "/status",
            Map.of("status", "VALIDATED", "reason", "reviewed")
        );
        assertThat(validated.status()).as(validated.raw()).isEqualTo(200);
        return new Setup(project, caseId, outcome.path("testCaseKey").asText());
    }

    private Resp submitRun(UUID project, Map<String, Object> body) {
        Resp r = call(HttpMethod.POST, base(project) + "/script-runs", body);
        assertThat(r.status()).as(r.raw()).isEqualTo(202);
        return r;
    }

    private UUID leaseJob(JsonNode run) {
        return jobOf(id(run));
    }

    /** Leases the run's current job as the worker. */
    private UUID jobOf(UUID runId) {
        UUID job = UUID.fromString(
            jdbc.queryForObject(
                "SELECT job_id FROM script_runs WHERE id = ?",
                String.class,
                runId.toString()
            )
        );
        jobs.lease(job, new LeaseRequest(WORKER, 300));
        return job;
    }

    private static UUID id(JsonNode run) {
        return UUID.fromString(run.path("id").asText());
    }

    private JsonNode repositoryTree(UUID project) {
        Resp r = call(HttpMethod.GET, base(project) + "/repository/tree", null);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body();
    }

    private static UUID scriptId(JsonNode tree, String path) {
        for (JsonNode f : tree.path("files"))
            if (path.equals(f.path("path").asText())) return UUID.fromString(
                f.path("scriptId").asText()
            );
        throw new AssertionError("No file " + path + " in " + tree);
    }

    private Path tests(UUID project) {
        return Path.of(repositoriesRoot)
            .resolve(project.toString())
            .resolve("tests");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(bytes)
        );
    }

    private UUID submit(
        UUID project,
        String type,
        String queue,
        Map<String, Object> payload
    ) {
        UUID id = jobs
            .submit(
                new SubmitJobRequest(
                    project,
                    type,
                    queue,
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
        jobs.lease(id, new LeaseRequest(WORKER, 300));
        return id;
    }

    private UUID createEnvironment(UUID project) {
        Resp r = call(
            HttpMethod.POST,
            base(project) + "/environments",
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
            Map.of("key", key, "name", key)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private String login() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange(
            "/api/v1/auth/login",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of(
                    "email",
                    ItEnv.ADMIN_EMAIL,
                    "password",
                    ItEnv.ADMIN_PASSWORD
                ),
                h
            ),
            String.class
        );
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return parse(r.getBody()).path("accessToken").asText();
    }

    private long count(String sql, Object arg) {
        Long n = jdbc.queryForObject(sql, Long.class, arg);
        return n == null ? 0 : n;
    }

    private static String base(UUID project) {
        return "/api/v1/projects/" + project;
    }

    private Resp internal(
        HttpMethod method,
        UUID job,
        String path,
        String workerId,
        Object body
    ) {
        return exchange(
            method,
            "/internal/v1/scripts/jobs/" + job + path,
            workerId,
            null,
            body
        );
    }

    private Resp rawInternal(HttpMethod method, String path, Object body) {
        return exchange(method, path, WORKER, null, body);
    }

    private Resp call(HttpMethod method, String path, Object body) {
        return exchange(method, path, null, admin, body);
    }

    private Resp exchange(
        HttpMethod method,
        String path,
        String workerId,
        String token,
        Object body
    ) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        else {
            h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
            h.add("X-Qai-Worker-Id", workerId);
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
            ObjectNode raw = json.createObjectNode();
            return raw.put("raw", body);
        }
    }
}
