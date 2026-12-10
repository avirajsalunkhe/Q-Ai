package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qai.audit.AuditService.Actor;
import com.qai.maintenance.MaintenanceService;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobOutcome;
import com.qai.orchestration.api.WorkerProtocol.CompleteRequest;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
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
 * Phase 9 acceptance tests against real MySQL and Redis. The test plays the discovery and script workers (their
 * own pipelines are tested in automation-engine); its script "renderer" is deterministic like the real one: a file's
 * content is a function of the cases and the evidence in the build context.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MaintenanceIT {

    private static final String WORKER = "it-maintenance-worker";
    private static final String APP = "http://93.184.215.14";

    private static Path GIT_ROOT;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
        // The test drives every maintenance step itself.
        registry.add("qai.maintenance.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.reconcile-initial-delay", () -> "PT1H");
        GIT_ROOT = Files.createTempDirectory("qai-it-git");
        registry.add("qai.maintenance.git-root", GIT_ROOT::toString);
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
    MaintenanceService maintenance;

    @Value("${qai.storage.repositories-root}")
    String repositoriesRoot;

    @Value("${qai.maintenance.git-root}")
    String gitRoot;

    record Resp(int status, JsonNode body, String raw) {}

    private String admin;

    @BeforeAll
    void setUp() {
        admin = login();
    }

    /** Removes the temporary Git root; Git object files are read-only on Windows, so the flag is cleared first. */
    @AfterAll
    static void removeGitRoot() throws IOException {
        if (GIT_ROOT == null || !Files.exists(GIT_ROOT)) return;
        try (var paths = Files.walk(GIT_ROOT)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                path.toFile().setWritable(true);
                Files.delete(path);
            }
        }
    }

    @Test
    void reExplorationDrivesSelectiveMaintenanceWithoutDeletingAnything() throws Exception {
        UUID project = createProject("mnt");
        UUID env = createEnvironment(project);

        // 1. First exploration: the baseline. Inventory (save button, quantity field, items API) and a settings page.
        explore(
            project,
            env,
            List.of(
                inventory("Inventory (12 items)", "#save", "10"),
                settings()
            )
        );
        assertThat(maintenance.processChanges()).isEqualTo(1);
        JsonNode baseline = latestReport(project);
        assertThat(baseline.path("state").asText()).isEqualTo("BASELINE");
        assertThat(baseline.path("regeneration").asText()).isEqualTo("NONE");

        // Two validated cases: a UI case citing the button and the field, an API case citing the endpoint.
        String page = id(
            "SELECT id FROM application_pages WHERE project_id = ? AND route_key = '/inventory'",
            project
        );
        String module = id(
            "SELECT module_id FROM application_pages WHERE id = ?",
            page
        );
        String save = id(
            "SELECT id FROM ui_elements WHERE project_id = ? AND locator = '#save'",
            project
        );
        String qty = id(
            "SELECT id FROM ui_elements WHERE project_id = ? AND locator = '#qty'",
            project
        );
        String endpoint = id(
            "SELECT id FROM api_endpoints WHERE project_id = ?",
            project
        );
        Map<String, UUID> cases = createCases(
            project,
            module,
            List.of(
                caseContent(
                    "Save the inventory",
                    "UI",
                    List.of(
                        ref("PAGE", page),
                        ref("UI_ELEMENT", save),
                        ref("UI_ELEMENT", qty)
                    )
                ),
                caseContent(
                    "Items API answers",
                    "API",
                    List.of(ref("API_ENDPOINT", endpoint))
                )
            )
        );
        UUID uiCase = cases.get("Save the inventory");
        UUID apiCase = cases.get("Items API answers");

        UUID firstRun = submitRun(project);
        publish(project, firstRun);
        JsonNode tree1 = tree(project);
        Map<String, Integer> versions1 = versions(tree1);
        String uiPath = pathOf(versions1, "ui/");
        String apiPath = pathOf(versions1, "api/");
        long runsBefore = count(
            "SELECT COUNT(*) FROM script_runs WHERE project_id = ?",
            project
        );
        long publicationsBefore = count(
            "SELECT COUNT(*) FROM repository_publications WHERE project_id = ?",
            project
        );

        // 2. Unchanged re-exploration (only a dynamic count in the title differs): no change, no regeneration,
        //    no new run, no new file version.
        explore(
            project,
            env,
            List.of(
                inventory("Inventory (13 items)", "#save", "10"),
                settings()
            )
        );
        maintenance.processChanges();
        JsonNode unchanged = latestReport(project);
        assertThat(unchanged.path("state").asText())
            .as(unchanged.toString())
            .isEqualTo("NO_CHANGES");
        assertThat(unchanged.path("regeneration").asText()).isEqualTo(
            "SKIPPED"
        );
        assertThat(
            count(
                "SELECT COUNT(*) FROM script_runs WHERE project_id = ?",
                project
            )
        ).isEqualTo(runsBefore);
        assertThat(
            count(
                "SELECT COUNT(*) FROM repository_publications WHERE project_id = ?",
                project
            )
        ).isEqualTo(publicationsBefore);
        assertThat(versions(tree(project))).isEqualTo(versions1);

        // 3. The save button got a new locator (same role and name), the quantity limit changed, and the settings page
        //    was not visited. High-confidence repairs may be published automatically by policy.
        Resp policy = call(
            HttpMethod.PUT,
            base(project) + "/maintenance/policy",
            Map.of(
                "autoRegenerate",
                true,
                "autoPublishRepairs",
                true,
                "flakyWindow",
                10,
                "flakyThreshold",
                2,
                "restoreAfterPasses",
                3
            )
        );
        assertThat(policy.status()).as(policy.raw()).isEqualTo(200);
        int uiVersionBefore = caseVersion(uiCase);
        explore(
            project,
            env,
            List.of(inventory("Inventory (13 items)", "[data-test=save]", "20"))
        );
        maintenance.processChanges();
        JsonNode changed = latestReport(project);
        assertThat(changed.path("state").asText()).isEqualTo("CHANGES");
        JsonNode detail = call(
            HttpMethod.GET,
            base(project) +
                "/maintenance/change-reports/" +
                changed.path("id").asText(),
            null
        ).body();
        Map<String, String> classes = new TreeMap<>();
        for (JsonNode i : detail.path("items"))
            classes.put(
                i.path("summary").asText(),
                i.path("classification").asText()
            );
        assertThat(classes.values()).contains(
            "LOCATOR",
            "BUSINESS_RULE",
            "UNCERTAIN"
        );
        assertThat(classes.values()).doesNotContain("REMOVED");
        // Missing evidence deleted nothing: the settings page and every case are still there.
        assertThat(
            count(
                "SELECT COUNT(*) FROM application_pages WHERE project_id = ? AND route_key = '/settings'",
                project
            )
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_cases WHERE project_id = ? AND status = 'ARCHIVED'",
                project
            )
        ).isZero();
        // The rule change on a cited field is proposed for review, never applied.
        assertThat(
            count(
                "SELECT COUNT(*) FROM change_sets WHERE project_id = ? AND kind = 'TEST_CASES' AND status = 'PROPOSED'",
                project
            )
        ).isEqualTo(1);

        // The locator repair was applied automatically (HIGH confidence + policy): only the evidence moved.
        JsonNode repairs = call(
            HttpMethod.GET,
            base(project) + "/maintenance/repairs",
            null
        ).body();
        assertThat(repairs).hasSize(1);
        JsonNode repair = repairs.get(0);
        assertThat(repair.path("state").asText()).isEqualTo("APPLIED");
        assertThat(repair.path("confidence").asText()).isEqualTo("HIGH");
        assertThat(repair.path("originalLocator").asText()).isEqualTo("#save");
        assertThat(repair.path("candidateLocator").asText()).isEqualTo(
            "[data-test=save]"
        );
        assertThat(caseVersion(uiCase)).isEqualTo(uiVersionBefore + 1);
        assertThat(caseStatus(uiCase)).isEqualTo("VALIDATED");
        JsonNode compare = call(
            HttpMethod.GET,
            base(project) +
                "/test-cases/" +
                uiCase +
                "/compare?from=" +
                uiVersionBefore +
                "&to=" +
                (uiVersionBefore + 1),
            null
        ).body();
        List<String> fields = new ArrayList<>();
        compare
            .path("changes")
            .forEach(c -> fields.add(c.path("field").asText()));
        assertThat(fields).containsExactly("evidenceRefs");
        // The original element row is kept (history), the old case version too.
        assertThat(
            count("SELECT COUNT(*) FROM ui_elements WHERE id = ?", save)
        ).isEqualTo(1);

        // 4. The repair's regeneration: only the UI spec changes; the API spec keeps its version.
        UUID repairRun = UUID.fromString(repair.path("scriptRunId").asText());
        publish(project, repairRun);
        Map<String, Integer> versions2 = versions(tree(project));
        assertThat(versions2.get(uiPath)).isEqualTo(versions1.get(uiPath) + 1);
        assertThat(versions2.get(apiPath)).isEqualTo(versions1.get(apiPath));
        assertThat(Files.readString(tests(project).resolve(uiPath)))
            .contains("[data-test=save]")
            .doesNotContain("'#save'");
        maintenance.followRepairs(project);
        assertThat(
            call(HttpMethod.GET, base(project) + "/maintenance/repairs", null)
                .body()
                .get(0)
                .path("state")
                .asText()
        ).isEqualTo("PUBLISHED");
        assertThat(caseStatus(apiCase)).isEqualTo("VALIDATED");

        // 5. Repository reconciliation: a file edited outside Q-AI, a deleted file and an unknown file are found; the
        //    repair quarantines (never deletes) and restores the trusted version.
        Path root = tests(project);
        Files.writeString(root.resolve(uiPath), "// edited by hand\n");
        Files.delete(root.resolve(apiPath));
        Files.createDirectories(root.resolve("ui/stray"));
        Files.writeString(
            root.resolve("ui/stray/extra.spec.ts"),
            "// unknown\n"
        );
        JsonNode check = call(
            HttpMethod.POST,
            base(project) + "/maintenance/reconciliations",
            Map.of("mode", "CHECK")
        ).body();
        assertThat(check.path("state").asText()).isEqualTo("INCONSISTENT");
        assertThat(
            check.path("counts").path("MODIFIED_FILE").asInt()
        ).isEqualTo(1);
        assertThat(check.path("counts").path("MISSING_FILE").asInt()).isEqualTo(
            1
        );
        assertThat(
            check.path("counts").path("ORPHANED_FILE").asInt()
        ).isEqualTo(1);
        assertThat(
            Files.exists(root.resolve("ui/stray/extra.spec.ts"))
        ).isTrue(); // a check changes nothing
        JsonNode repaired = call(
            HttpMethod.POST,
            base(project) + "/maintenance/reconciliations",
            Map.of("mode", "REPAIR")
        ).body();
        assertThat(repaired.path("state").asText())
            .as(repaired.toString())
            .isEqualTo("REPAIRED");
        assertThat(Files.readString(root.resolve(uiPath))).contains(
            "[data-test=save]"
        );
        assertThat(Files.exists(root.resolve(apiPath))).isTrue();
        assertThat(
            Files.exists(root.resolve("ui/stray/extra.spec.ts"))
        ).isFalse();
        JsonNode again = call(
            HttpMethod.POST,
            base(project) + "/maintenance/reconciliations",
            Map.of("mode", "CHECK")
        ).body();
        assertThat(again.path("state").asText())
            .as(again.toString())
            .isEqualTo("CONSISTENT");
        assertThat(
            count(
                "SELECT COUNT(*) FROM audit_logs WHERE project_id = ? AND action = 'repository.reconcile_repair'",
                project
            )
        ).isEqualTo(1);

        // 6. Rollback restores a validated version (a new publication of the old tree) and reconciliation agrees.
        int head = tree(project).path("publicationNumber").asInt();
        Resp rollback = call(
            HttpMethod.POST,
            base(project) + "/repository/rollback",
            Map.of("publicationNumber", head - 1)
        );
        assertThat(rollback.status()).as(rollback.raw()).isEqualTo(201);
        assertThat(Files.readString(root.resolve(uiPath))).contains("'#save'");
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/maintenance/reconciliations",
                Map.of()
            )
                .body()
                .path("state")
                .asText()
        ).isEqualTo("CONSISTENT");

        // 7. Git: protected branches are refused; a commit per validated version; manual work is never overwritten.
        Resp protectedBranch = call(
            HttpMethod.PUT,
            base(project) + "/maintenance/git",
            Map.of("enabled", true, "branch", "main")
        );
        assertThat(protectedBranch.status()).isEqualTo(400);
        Resp enabled = call(
            HttpMethod.PUT,
            base(project) + "/maintenance/git",
            Map.of("enabled", true, "branch", "qai/tests")
        );
        assertThat(enabled.status()).as(enabled.raw()).isEqualTo(200);
        if (enabled.body().path("gitAvailable").asBoolean()) {
            JsonNode commit = call(
                HttpMethod.POST,
                base(project) + "/maintenance/git/export",
                null
            ).body();
            assertThat(commit.path("state").asText())
                .as(commit.toString())
                .isEqualTo("COMMITTED");
            assertThat(commit.path("commit").asText()).hasSize(40);
            Path repo = Path.of(gitRoot).resolve(project.toString());
            assertThat(Files.readString(repo.resolve(uiPath))).contains(
                "'#save'"
            );
            assertThat(git(repo, "log", "--format=%s")).contains(
                "Q-AI test repository version " + (head + 1)
            );
            assertThat(
                call(
                    HttpMethod.POST,
                    base(project) + "/maintenance/git/export",
                    null
                )
                    .body()
                    .path("state")
                    .asText()
            ).isEqualTo("NO_CHANGES");
            // A person commits on the branch; the next version is refused instead of overwriting it.
            Files.writeString(repo.resolve("NOTES.md"), "manual\n");
            git(repo, "add", "NOTES.md");
            git(
                repo,
                "-c",
                "user.name=it",
                "-c",
                "user.email=it@example.invalid",
                "commit",
                "-q",
                "-m",
                "manual"
            );
            call(
                HttpMethod.POST,
                base(project) + "/repository/rollback",
                Map.of("publicationNumber", head)
            );
            JsonNode refused = call(
                HttpMethod.POST,
                base(project) + "/maintenance/git/export",
                null
            ).body();
            assertThat(refused.path("state").asText()).isEqualTo("REFUSED");
            assertThat(git(repo, "log", "-1", "--format=%s")).contains(
                "manual"
            );
        }
    }

    @Test
    void moduleMovesKeepTestIdentityAndRunsFeedFlakyHistoryAndFailureAnalysis() throws Exception {
        UUID project = createProject("own");
        UUID env = createEnvironment(project);

        // A child section explored first becomes a root module; a case belongs to it.
        explore(
            project,
            env,
            List.of(
                simplePage("u1", "/admin/users", "Users", "a".repeat(64), List.of(Map.of("label", "Users", "url", APP + "/admin/users")),
                    List.of()
                )
            )
        );
        maintenance.processChanges();
        String page = id(
            "SELECT id FROM application_pages WHERE project_id = ? AND route_key = '/admin/users'",
            project
        );
        String usersModule = id(
            "SELECT module_id FROM application_pages WHERE id = ?",
            page
        );
        UUID caseId = createCases(
            project,
            usersModule,
            List.of(
                caseContent(
                    "Users page renders",
                    "UI",
                    List.of(ref("PAGE", page))
                )
            )
        ).get("Users page renders");
        String key = jdbc.queryForObject(
            "SELECT case_key FROM test_cases WHERE id = ?",
            String.class,
            caseId.toString()
        );
        UUID run1 = submitRun(project);
        publish(project, run1);
        String oldPath = pathOf(versions(tree(project)), "ui/");

        // The parent is explored later and lists the child: the child module moves under it (same id).
        explore(
            project,
            env,
            List.of(
                simplePage(
                    "a1",
                    "/admin",
                    "Administration",
                    "b".repeat(64),
                    List.of(
                        Map.of("label", "Administration", "url", APP + "/admin")
                    ),
                    List.of(
                        Map.of("label", "Users", "url", APP + "/admin/users")
                    )
                )
            )
        );
        maintenance.processChanges();
        JsonNode report = latestReport(project);
        JsonNode detail = call(
            HttpMethod.GET,
            base(project) +
                "/maintenance/change-reports/" +
                report.path("id").asText(),
            null
        ).body();
        boolean moved = false;
        for (JsonNode i : detail.path("items"))
            if (
                "MODULE".equals(i.path("targetKind").asText()) &&
                i.path("summary").asText().contains("moved")
            ) moved = true;
        assertThat(moved).as(detail.toString()).isTrue();
        assertThat(report.path("regeneration").asText()).isEqualTo("QUEUED");
        UUID regen = UUID.fromString(report.path("scriptRunId").asText());
        publish(project, regen);
        // Same case id and key; the file moved with its module; the old file's history is kept.
        assertThat(
            jdbc.queryForObject(
                "SELECT module_id FROM test_cases WHERE id = ?",
                String.class,
                caseId.toString()
            )
        ).isEqualTo(usersModule);
        assertThat(
            jdbc.queryForObject(
                "SELECT case_key FROM test_cases WHERE id = ?",
                String.class,
                caseId.toString()
            )
        ).isEqualTo(key);
        String newPath = pathOf(versions(tree(project)), "ui/");
        assertThat(newPath).isNotEqualTo(oldPath).contains("users");
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_scripts WHERE project_id = ? AND status = 'DEPRECATED'",
                project
            )
        )
            .as(jdbc.queryForList("SELECT script_path, status FROM test_scripts WHERE project_id = ?", project.toString()).toString())
            .isEqualTo(1);
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM test_script_cases WHERE project_id = ? AND test_case_id = ?",
                Long.class,
                project.toString(),
                caseId.toString()
            )
        ).isEqualTo(1);

        // Execution history feeds flaky management and failure analysis (inferences, never confirmed by themselves).
        String scriptId = id(
            "SELECT id FROM test_scripts WHERE project_id = ? AND status = 'ACTIVE' AND kind = 'SPEC'",
            project
        );
        String testKey = "f".repeat(64);
        for (String outcome : List.of("FLAKY", "PASSED", "FLAKY", "FAILED")) {
            fakeRun(
                project,
                env,
                scriptId,
                caseId,
                testKey,
                outcome,
                "FAILED".equals(outcome)
                    ? "locator.click: Timeout 5000ms exceeded. waiting for getByRole('button')"
                    : "Timeout"
            );
        }
        JsonNode flaky = call(
            HttpMethod.GET,
            base(project) + "/maintenance/flaky",
            null
        ).body();
        assertThat(flaky).hasSize(1);
        assertThat(flaky.get(0).path("state").asText()).isEqualTo("FLAKY");
        assertThat(flaky.get(0).path("flakyRuns").asInt()).isEqualTo(2);
        // No automatic disable: only a person quarantines, with a reason.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/maintenance/flaky/" + testKey + "/decision",
                Map.of("state", "QUARANTINED")
            ).status()
        ).isEqualTo(400);
        JsonNode quarantined = call(
            HttpMethod.POST,
            base(project) + "/maintenance/flaky/" + testKey + "/decision",
            Map.of("state", "QUARANTINED", "reason", "intermittent timeout")
        ).body();
        assertThat(quarantined.path("state").asText()).isEqualTo("QUARANTINED");
        JsonNode analyses = call(
            HttpMethod.GET,
            base(project) + "/maintenance/failures",
            null
        ).body();
        assertThat(analyses).isNotEmpty();
        for (JsonNode a : analyses) {
            assertThat(a.path("review").asText()).isEqualTo("UNREVIEWED");
            if (
                "FLAKY".equals(a.path("category").asText()) &&
                "HIGH".equals(a.path("confidence").asText())
            ) assertThat(a.path("basis").asText()).isEqualTo("SIGNAL");
            else assertThat(a.path("basis").asText()).isEqualTo("INFERENCE");
        }
        boolean locator = false;
        for (JsonNode a : analyses)
            if ("LOCATOR".equals(a.path("category").asText())) locator = true;
        assertThat(locator).isTrue();
        JsonNode confirmed = call(
            HttpMethod.POST,
            base(project) +
                "/maintenance/failures/" +
                analyses.get(0).path("id").asText() +
                "/review",
            Map.of("review", "CONFIRMED")
        ).body();
        assertThat(confirmed.path("review").asText()).isEqualTo("CONFIRMED");
        // Processing is idempotent: the same runs are never counted twice.
        health.processRuns();
        assertThat(
            call(HttpMethod.GET, base(project) + "/maintenance/flaky", null)
                .body()
                .get(0)
                .path("runsObserved")
                .asInt()
        ).isEqualTo(4);
    }

    // --- execution history ------------------------------------------------------------------------------------

    @Autowired
    com.qai.maintenance.TestHealthService health;

    /** A finished run with one test (written directly: the execution pipeline itself is covered by ExecutionIT). */
    private void fakeRun(
        UUID project,
        UUID env,
        String scriptId,
        UUID caseId,
        String testKey,
        String outcome,
        String message
    ) {
        String run = UUID.randomUUID().toString();
        jdbc.update(
            "INSERT INTO execution_runs (id, project_id, environment_id, trigger_type, state, mode, created_at, updated_at, finished_at) " +
                "VALUES (?, ?, ?, 'MANUAL', ?, 'CASES', NOW(6), NOW(6), NOW(6))",
            run,
            project.toString(),
            env.toString(),
            "PASSED".equals(outcome) || "FLAKY".equals(outcome)
                ? "COMPLETED"
                : "FAILED"
        );
        jdbc.update(
            "INSERT INTO execution_tests (id, project_id, run_id, test_key, test_script_id, test_case_id, path, title, project_name, outcome, " +
                "attempts, error, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'ui/users/rendering.spec.ts', 'Users page renders', " +
                "'chromium-desktop', ?, 2, ?, NOW(6), NOW(6))",
            UUID.randomUUID().toString(),
            project.toString(),
            run,
            testKey,
            scriptId,
            caseId.toString(),
            outcome,
            "PASSED".equals(outcome)
                ? null
                : "{\"message\":" + json.valueToTree(message) + "}"
        );
        health.processRun(project, UUID.fromString(run));
    }

    // --- exploration ------------------------------------------------------------------------------------------

    private Map<String, Object> inventory(
        String title,
        String saveLocator,
        String max
    ) {
        Map<String, Object> qtyAttrs = new LinkedHashMap<>();
        qtyAttrs.put("type", "number");
        qtyAttrs.put("max", max);
        return pageMap(
            "inv",
            "/inventory",
            title,
            "c".repeat(64),
            List.of(Map.of("label", "Inventory", "url", APP + "/inventory")),
            List.of(),
            List.of(
                element("BUTTON", "button", "Save", saveLocator, null),
                element("INPUT", "spinbutton", "Quantity", "#qty", qtyAttrs)
            ),
            List.of(
                Map.of(
                    "method",
                    "GET",
                    "url",
                    APP + "/api/items",
                    "status",
                    200,
                    "contentType",
                    "application/json",
                    "responseShape",
                    Map.of(
                        "items",
                        List.of(Map.of("id", "number", "name", "string"))
                    )
                )
            )
        );
    }

    private Map<String, Object> settings() {
        return simplePage(
            "set",
            "/settings",
            "Settings",
            "d".repeat(64),
            List.of(Map.of("label", "Settings", "url", APP + "/settings")),
            List.of()
        );
    }

    private Map<String, Object> simplePage(
        String key,
        String path,
        String title,
        String dom,
        List<Map<String, Object>> breadcrumbs,
        List<Map<String, Object>> subNav
    ) {
        return pageMap(
            key,
            path,
            title,
            dom,
            breadcrumbs,
            subNav,
            List.of(),
            List.of()
        );
    }

    private Map<String, Object> pageMap(
        String key,
        String path,
        String title,
        String dom,
        List<Map<String, Object>> breadcrumbs,
        List<Map<String, Object>> subNav,
        List<Map<String, Object>> elements,
        List<Map<String, Object>> apiCalls
    ) {
        Map<String, Object> p = new HashMap<>();
        p.put("key", key);
        p.put("url", APP + path);
        p.put("title", title);
        p.put("depth", 0);
        p.put("status", 200);
        p.put("access", "VISIBLE");
        p.put("domSignature", dom);
        p.put("breadcrumbs", breadcrumbs);
        p.put("navPath", List.of());
        p.put("subNav", subNav);
        p.put("elements", elements);
        p.put("links", List.of());
        p.put("apiCalls", apiCalls);
        p.put("evidenceIds", List.of());
        return p;
    }

    private static Map<String, Object> element(
        String kind,
        String role,
        String name,
        String locator,
        Map<String, Object> attrs
    ) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("kind", kind);
        e.put("role", role);
        e.put("name", name);
        e.put("locator", locator);
        if (attrs != null) e.put("attributes", attrs);
        e.put("safety", "UNCLASSIFIED");
        return e;
    }

    /** One complete exploration: pages, final statistics (snapshot), job SUCCEEDED. */
    private UUID explore(
        UUID project,
        UUID env,
        List<Map<String, Object>> pages
    ) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("environmentId", env.toString());
        payload.put("url", APP + "/");
        payload.put("maxPages", 10);
        payload.put("maxDepth", 2);
        payload.put("maxRunSeconds", 60);
        UUID job = jobs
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
        jobs.lease(job, new LeaseRequest(WORKER, 300));
        for (Map<String, Object> p : pages) {
            Resp r = exchange(
                HttpMethod.POST,
                "/internal/v1/discovery/jobs/" + job + "/pages",
                WORKER,
                null,
                Map.of("pages", List.of(p))
            );
            assertThat(r.status()).as(r.raw()).isEqualTo(200);
        }
        Resp done = exchange(
            HttpMethod.POST,
            "/internal/v1/discovery/jobs/" + job + "/complete",
            WORKER,
            null,
            Map.of("stats", Map.of("pages", pages.size()))
        );
        assertThat(done.status()).as(done.raw()).isEqualTo(204);
        jobs.complete(
            job,
            new CompleteRequest(
                WORKER,
                JobOutcome.SUCCEEDED,
                Map.of(),
                null,
                null
            )
        );
        return job;
    }

    private JsonNode latestReport(UUID project) {
        Resp r = call(
            HttpMethod.GET,
            base(project) + "/maintenance/change-reports?size=1",
            null
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body().path("items").get(0);
    }

    // --- cases and scripts ------------------------------------------------------------------------------------

    private static Map<String, Object> ref(String kind, String id) {
        return Map.of("kind", kind, "id", id);
    }

    private static Map<String, Object> caseContent(
        String title,
        String category,
        List<Map<String, Object>> refs
    ) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("title", title);
        content.put("intent", title);
        content.put("category", category);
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
                    "Do: " + title,
                    "expected",
                    title + " works",
                    "basis",
                    "OBSERVED"
                )
            )
        );
        content.put(
            "expectedResults",
            List.of(Map.of("text", title + " works", "basis", "OBSERVED"))
        );
        content.put("evidenceRefs", refs);
        content.put("mutationRisk", "NONE");
        content.put("automationFeasibility", "AUTOMATABLE");
        content.put("confidence", "HIGH");
        return content;
    }

    /** Creates validated cases through the generation draft flow; returns title → id. */
    private Map<String, UUID> createCases(
        UUID project,
        String module,
        List<Map<String, Object>> contents
    ) {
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
        List<Map<String, Object>> drafts = new ArrayList<>();
        for (Map<String, Object> c : contents)
            drafts.add(
                Map.of(
                    "moduleId",
                    module,
                    "agent",
                    "ui-rendering-design",
                    "content",
                    c
                )
            );
        Resp r = exchange(
            HttpMethod.POST,
            "/internal/v1/generation/jobs/" + genJob + "/drafts",
            WORKER,
            null,
            Map.of("drafts", drafts)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        Map<String, UUID> out = new LinkedHashMap<>();
        int i = 0;
        for (JsonNode o : r.body().path("outcomes")) {
            assertThat(o.path("status").asText())
                .as(r.raw())
                .isEqualTo("ACCEPTED");
            UUID id = UUID.fromString(o.path("testCaseId").asText());
            Resp v = call(
                HttpMethod.POST,
                base(project) + "/test-cases/" + id + "/status",
                Map.of("status", "VALIDATED", "reason", "reviewed")
            );
            assertThat(v.status()).as(v.raw()).isEqualTo(200);
            out.put(contents.get(i++).get("title").toString(), id);
        }
        return out;
    }

    private UUID submitRun(UUID project) {
        Resp r = call(
            HttpMethod.POST,
            base(project) + "/script-runs",
            Map.of("useAi", false)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(202);
        return UUID.fromString(r.body().path("id").asText());
    }

    /**
     * Plays the automation worker for a run: a deterministic rendering of the context (one spec per category and
     * module directory, each case's evidence locators and endpoints written into its test), preserved files kept.
     */
    private void publish(UUID project, UUID runId) {
        UUID job = UUID.fromString(
            jdbc.queryForObject(
                "SELECT job_id FROM script_runs WHERE id = ?",
                String.class,
                runId.toString()
            )
        );
        jobs.lease(job, new LeaseRequest(WORKER, 300));
        Resp ctx = exchange(
            HttpMethod.GET,
            "/internal/v1/scripts/jobs/" + job + "/context",
            WORKER,
            null,
            null
        );
        assertThat(ctx.status()).as(ctx.raw()).isEqualTo(200);
        Map<String, StringBuilder> specs = new TreeMap<>();
        List<Map<String, Object>> tests = new ArrayList<>();
        for (JsonNode c : ctx.body().path("cases")) {
            String category = "API".equals(c.path("category").asText())
                ? "api"
                : "ui";
            String path =
                category +
                "/" +
                c.path("directory").asText() +
                "/" +
                ("api".equals(category) ? "contract" : "rendering") +
                ".spec.ts";
            StringBuilder body = specs.computeIfAbsent(path, k ->
                new StringBuilder(
                    "import { test, expect } from \"../../fixtures/index\";\n"
                )
            );
            String title =
                c.path("key").asText() + " " + c.path("title").asText();
            int line = body.toString().split("\n", -1).length + 1;
            body.append("\ntest(\"")
                .append(title)
                .append("\", { tag: [\"@")
                .append(c.path("key").asText())
                .append(
                    "\"], annotation: [{ type: \"testCaseId\", description: \""
                )
                .append(c.path("id").asText())
                .append("\" }] }, async ({ page, request }) => {\n");
            for (JsonNode e : c.path("evidence").path("elements"))
                body.append("  await expect(page.locator('")
                    .append(e.path("locator").asText())
                    .append("')).toBeVisible();\n");
            for (JsonNode e : c.path("evidence").path("endpoints"))
                body.append("  expect((await request.get('")
                    .append(e.path("route").asText())
                    .append("')).ok()).toBeTruthy();\n");
            for (JsonNode p : c.path("evidence").path("pages"))
                body.append("  await page.goto('")
                    .append(p.path("route").asText("/"))
                    .append("');\n");
            body.append("});\n");
            tests.add(
                Map.of(
                    "caseId",
                    c.path("id").asText(),
                    "path",
                    path,
                    "title",
                    title,
                    "line",
                    line
                )
            );
        }
        List<Map<String, Object>> files = new ArrayList<>();
        files.add(
            Map.of(
                "path",
                "playwright.config.ts",
                "kind",
                "CONFIG",
                "content",
                "export default {};\n"
            )
        );
        files.add(
            Map.of(
                "path",
                "fixtures/index.ts",
                "kind",
                "FIXTURE",
                "content",
                "export { test, expect } from \"@playwright/test\";\n"
            )
        );
        specs.forEach((path, body) ->
            files.add(
                Map.of("path", path, "kind", "SPEC", "content", body.toString())
            )
        );
        for (JsonNode f : ctx.body().path("preserved"))
            files.add(
                Map.of(
                    "path",
                    f.path("path").asText(),
                    "kind",
                    f.path("kind").asText(),
                    "content",
                    f.path("content").asText()
                )
            );
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", true);
        result.put("files", files);
        result.put("tests", tests);
        result.put("rejected", List.of());
        result.put("unrendered", List.of());
        result.put(
            "checks",
            List.of(
                Map.of("name", "typescript", "status", "PASSED", "issues", 0)
            )
        );
        result.put("diagnostics", List.of());
        result.put("listedTests", tests.size());
        result.put("playwrightVersion", "1.65.2");
        Resp ack = exchange(
            HttpMethod.POST,
            "/internal/v1/scripts/jobs/" + job + "/result",
            WORKER,
            null,
            result
        );
        assertThat(ack.status()).as(ack.raw()).isEqualTo(200);
        JsonNode run = call(
            HttpMethod.GET,
            base(project) + "/script-runs/" + runId,
            null
        ).body();
        assertThat(run.path("state").asText())
            .as(run.toString())
            .isIn("PUBLISHED", "NO_CHANGES");
    }

    private JsonNode tree(UUID project) {
        Resp r = call(HttpMethod.GET, base(project) + "/repository/tree", null);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body();
    }

    private static Map<String, Integer> versions(JsonNode tree) {
        Map<String, Integer> out = new TreeMap<>();
        for (JsonNode f : tree.path("files"))
            out.put(f.path("path").asText(), f.path("currentVersion").asInt());
        return out;
    }

    private static String pathOf(Map<String, Integer> versions, String prefix) {
        return versions
            .keySet()
            .stream()
            .filter(p -> p.startsWith(prefix))
            .findFirst()
            .orElseThrow(() ->
                new AssertionError("no " + prefix + " in " + versions)
            );
    }

    private Path tests(UUID project) {
        return Path.of(repositoriesRoot)
            .resolve(project.toString())
            .resolve("tests");
    }

    private int caseVersion(UUID caseId) {
        Integer v = jdbc.queryForObject(
            "SELECT current_version FROM test_cases WHERE id = ?",
            Integer.class,
            caseId.toString()
        );
        return v == null ? 0 : v;
    }

    private String caseStatus(UUID caseId) {
        return jdbc.queryForObject(
            "SELECT status FROM test_cases WHERE id = ?",
            String.class,
            caseId.toString()
        );
    }

    private static String git(Path repo, String... args)
        throws IOException, InterruptedException
    {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd)
            .directory(repo.toFile())
            .redirectErrorStream(true)
            .start();
        String out = new String(
            p.getInputStream().readAllBytes(),
            StandardCharsets.UTF_8
        );
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        return out;
    }

    // --- plumbing ---------------------------------------------------------------------------------------------

    private String id(String sql, Object arg) {
        return jdbc.queryForObject(sql, String.class, arg.toString());
    }

    private long count(String sql, Object arg) {
        Long n = jdbc.queryForObject(sql, Long.class, arg.toString());
        return n == null ? 0 : n;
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

    private static String base(UUID project) {
        return "/api/v1/projects/" + project;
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
