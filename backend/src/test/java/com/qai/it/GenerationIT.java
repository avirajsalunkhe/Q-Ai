package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qai.audit.AuditService.Actor;
import com.qai.common.io.Csv;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
 * Phase 6 acceptance tests against real MySQL and Redis: structured generation through the lease-bound runtime,
 * schema and evidence validation, traceability links, duplicate prevention (repeated generation from unchanged
 * evidence creates nothing), the approval policy, stable ids and versions, category filtering, export and validated
 * import, requirements and coverage.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GenerationIT {

    private static final String WORKER = "it-generation-worker";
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

    record Resp(int status, JsonNode body, String raw) {}

    record Graph(
        UUID project,
        UUID module,
        UUID page,
        UUID element,
        UUID endpoint
    ) {}

    private String admin;

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
    }

    @Test
    void generationIsEvidenceValidatedAndRepeatableWithoutDuplicates() {
        Graph g = graph("gen");
        UUID run1 = generationJob(g.project());

        Resp ctx = worker(HttpMethod.GET, run1, "/context", WORKER, null);
        assertThat(ctx.status()).as(ctx.raw()).isEqualTo(200);
        assertThat(ctx.body().path("pages")).hasSize(1);
        assertThat(ctx.body().path("elements").findValuesAsText("id")).contains(
            g.element().toString()
        );
        assertThat(
            ctx.body().path("endpoints").findValuesAsText("id")
        ).contains(g.endpoint().toString());
        assertThat(
            worker(
                HttpMethod.GET,
                run1,
                "/context",
                "it-forged-worker",
                null
            ).status()
        ).isEqualTo(409);

        List<Map<String, Object>> batch = List.of(
            draft(
                g.module(),
                "Inventory page renders its heading",
                "OBSERVED",
                ref("PAGE", g.page()),
                "NONE",
                "HIGH",
                "ui-rendering-design"
            ),
            draft(
                g.module(),
                "Search requires a value",
                "OBSERVED",
                ref("UI_ELEMENT", g.element()),
                "NONE",
                "HIGH",
                "ui-functionality-design"
            ),
            // the same scenario from a second agent in the same run
            draft(
                g.module(),
                "Inventory page renders its heading",
                "OBSERVED",
                ref("PAGE", g.page()),
                "NONE",
                "HIGH",
                "accessibility-test-design"
            ),
            // an invented reference: removed, the claim downgraded, confidence LOW -> held for approval
            draft(
                g.module(),
                "Hidden admin panel opens",
                "OBSERVED",
                ref("PAGE", UUID.randomUUID()),
                "NONE",
                "HIGH",
                "security-test-design"
            ),
            // a destructive scenario -> held for approval
            draft(
                g.module(),
                "Delete all products",
                "OBSERVED",
                ref("UI_ELEMENT", g.element()),
                "DESTRUCTIVE",
                "HIGH",
                "ui-functionality-design"
            ),
            // schema violation
            invalidDraft(g.module())
        );
        JsonNode first = drafts(run1, batch);
        assertThat(statuses(first)).containsExactly(
            "ACCEPTED",
            "ACCEPTED",
            "DUPLICATE",
            "PROPOSED",
            "PROPOSED",
            "INVALID"
        );
        assertThat(
            first.path("outcomes").get(3).path("reasonCode").asText()
        ).isEqualTo("LOW_CONFIDENCE");
        assertThat(
            first.path("outcomes").get(4).path("reasonCode").asText()
        ).isEqualTo("HIGH_RISK");
        assertThat(first.path("totals").path("created").asInt()).isEqualTo(2);
        UUID caseId = UUID.fromString(
            first.path("outcomes").get(0).path("testCaseId").asText()
        );
        String caseKey = first
            .path("outcomes")
            .get(0)
            .path("testCaseKey")
            .asText();

        // Generated cases start as DRAFT, keep their evidence links and are fully traceable.
        Resp tc = call(
            HttpMethod.GET,
            cases(g.project()) + "/" + caseId,
            admin,
            null
        );
        assertThat(tc.status()).as(tc.raw()).isEqualTo(200);
        assertThat(tc.body().path("status").asText()).isEqualTo("DRAFT");
        assertThat(tc.body().path("source").asText()).isEqualTo("GENERATED");
        assertThat(tc.body().path("basis").asText()).isEqualTo("OBSERVED");
        assertThat(
            tc
                .body()
                .path("content")
                .path("evidenceRefs")
                .get(0)
                .path("label")
                .asText()
        ).isNotBlank();
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_case_links WHERE test_case_id = ? AND target_kind = 'PAGE'",
                caseId.toString()
            )
        ).isEqualTo(1);
        Resp evidence = call(
            HttpMethod.GET,
            cases(g.project()) + "/" + caseId + "/evidence",
            admin,
            null
        );
        assertThat(
            evidence.body().get(0).path("missing").asBoolean()
        ).isFalse();

        // The invented reference never reached the case: the held draft is INFERRED, not executable.
        Resp held = call(
            HttpMethod.GET,
            base(g.project()) +
                "/generation/results?status=PROPOSED&jobId=" +
                run1,
            admin,
            null
        );
        assertThat(held.body().path("total").asInt()).isEqualTo(2);
        JsonNode ghost = findResult(held.body(), "Hidden admin panel opens");
        assertThat(ghost.path("content").path("evidenceRefs")).isEmpty();
        assertThat(
            ghost
                .path("content")
                .path("expectedResults")
                .get(0)
                .path("basis")
                .asText()
        ).isEqualTo("INFERRED");
        assertThat(
            ghost
                .path("content")
                .path("expectedResults")
                .get(0)
                .path("executable")
                .asBoolean()
        ).isFalse();

        // Repeating the run on unchanged evidence creates nothing and keeps ids.
        long before = count(
            "SELECT COUNT(*) FROM test_cases WHERE project_id = ?",
            g.project().toString()
        );
        UUID run2 = generationJob(g.project());
        JsonNode second = drafts(run2, batch.subList(0, 2));
        assertThat(statuses(second)).containsExactly("UNCHANGED", "UNCHANGED");
        assertThat(
            second.path("outcomes").get(0).path("testCaseKey").asText()
        ).isEqualTo(caseKey);
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_cases WHERE project_id = ?",
                g.project().toString()
            )
        ).isEqualTo(before);

        // A changed generated draft of the same scenario updates the case (same id, new version).
        Map<String, Object> changed = draft(
            g.module(),
            "Inventory page renders its heading",
            "OBSERVED",
            ref("PAGE", g.page()),
            "NONE",
            "HIGH",
            "ui-rendering-design"
        );
        castContent(changed).put("priority", "P1");
        JsonNode third = drafts(run2, List.of(changed));
        assertThat(statuses(third)).containsExactly("ACCEPTED");
        assertThat(
            third.path("outcomes").get(0).path("reasonCode").asText()
        ).isEqualTo("UPDATED");
        assertThat(
            third.path("outcomes").get(0).path("testCaseId").asText()
        ).isEqualTo(caseId.toString());
        assertThat(
            call(HttpMethod.GET, cases(g.project()) + "/" + caseId, admin, null)
                .body()
                .path("currentVersion")
                .asInt()
        ).isEqualTo(2);

        // Approving the destructive draft creates it; a rejected draft never does.
        JsonNode destructive = findResult(held.body(), "Delete all products");
        Resp approved = call(
            HttpMethod.POST,
            base(g.project()) +
                "/generation/results/" +
                destructive.path("id").asText() +
                "/approve",
            admin,
            null
        );
        assertThat(approved.status()).as(approved.raw()).isEqualTo(200);
        assertThat(approved.body().path("status").asText()).isEqualTo(
            "ACCEPTED"
        );
        assertThat(approved.body().path("testCaseKey").asText()).startsWith(
            "TC-"
        );
        Resp rejected = call(
            HttpMethod.POST,
            base(g.project()) +
                "/generation/results/" +
                ghost.path("id").asText() +
                "/reject",
            admin,
            Map.of("reason", "not in the app")
        );
        assertThat(rejected.body().path("status").asText()).isEqualTo(
            "REJECTED"
        );
        assertThat(
            call(
                HttpMethod.POST,
                base(g.project()) +
                    "/generation/results/" +
                    ghost.path("id").asText() +
                    "/approve",
                admin,
                null
            ).status()
        ).isEqualTo(409);

        // Run history carries the totals.
        Resp runs = call(
            HttpMethod.GET,
            base(g.project()) + "/generation/runs",
            admin,
            null
        );
        assertThat(runs.body().path("total").asInt()).isEqualTo(2);
    }

    @Test
    void reviewedCasesAreNeverOverwrittenByGenerationAndPolicyIsConfigurable() {
        Graph g = graph("pol");
        UUID run1 = generationJob(g.project());
        JsonNode first = drafts(
            run1,
            List.of(
                draft(
                    g.module(),
                    "Inventory list shows products",
                    "OBSERVED",
                    ref("PAGE", g.page()),
                    "NONE",
                    "HIGH",
                    "ui-rendering-design"
                )
            )
        );
        UUID caseId = UUID.fromString(
            first.path("outcomes").get(0).path("testCaseId").asText()
        );
        Resp validated = call(
            HttpMethod.POST,
            cases(g.project()) + "/" + caseId + "/status",
            admin,
            Map.of("status", "VALIDATED")
        );
        assertThat(validated.status()).as(validated.raw()).isEqualTo(200);

        UUID run2 = generationJob(g.project());
        Map<String, Object> changed = draft(
            g.module(),
            "Inventory list shows products",
            "OBSERVED",
            ref("PAGE", g.page()),
            "NONE",
            "HIGH",
            "ui-rendering-design"
        );
        castContent(changed).put("severity", "CRITICAL");
        JsonNode second = drafts(run2, List.of(changed));
        assertThat(statuses(second)).containsExactly("PROPOSED");
        assertThat(
            second.path("outcomes").get(0).path("reasonCode").asText()
        ).isEqualTo("REVIEWED_CASE_UPDATE");
        assertThat(
            call(HttpMethod.GET, cases(g.project()) + "/" + caseId, admin, null)
                .body()
                .path("status")
                .asText()
        ).isEqualTo("VALIDATED");

        // Policy: turn auto-accept off -> every new draft is held.
        Resp policy = call(
            HttpMethod.PUT,
            base(g.project()) + "/generation/policy",
            admin,
            Map.of(
                "autoAccept",
                false,
                "approveHighRisk",
                true,
                "approveLowConfidence",
                true,
                "approveUnverified",
                false,
                "maxCasesPerRun",
                50
            )
        );
        assertThat(policy.status()).as(policy.raw()).isEqualTo(200);
        JsonNode third = drafts(
            run2,
            List.of(
                draft(
                    g.module(),
                    "Inventory sorting by name",
                    "OBSERVED",
                    ref("PAGE", g.page()),
                    "NONE",
                    "HIGH",
                    "ui-functionality-design"
                )
            )
        );
        assertThat(
            third.path("outcomes").get(0).path("reasonCode").asText()
        ).isEqualTo("APPROVAL_REQUIRED");

        // Lifecycle guards: AUTOMATED needs a script; BLOCKED needs a reason.
        Resp automated = call(
            HttpMethod.POST,
            cases(g.project()) + "/" + caseId + "/status",
            admin,
            Map.of("status", "READY_FOR_AUTOMATION")
        );
        assertThat(automated.status()).as(automated.raw()).isEqualTo(200);
        assertThat(
            call(
                HttpMethod.POST,
                cases(g.project()) + "/" + caseId + "/status",
                admin,
                Map.of("status", "AUTOMATED")
            ).status()
        ).isEqualTo(409);
        assertThat(
            call(
                HttpMethod.POST,
                cases(g.project()) + "/" + caseId + "/status",
                admin,
                Map.of("status", "BLOCKED")
            ).status()
        ).isEqualTo(409);
    }

    @Test
    void manualCasesHaveStableIdsVersionsFiltersAndDuplicateChecks() {
        Graph g = graph("man");
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("moduleId", g.module().toString());
        input.put(
            "content",
            content(
                "Search finds a product by name",
                "DOCUMENTED",
                List.of(),
                "NONE",
                "HIGH"
            )
        );
        Resp created = call(HttpMethod.POST, cases(g.project()), admin, input);
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        String id = created.body().path("id").asText();
        String key = created.body().path("key").asText();
        assertThat(created.body().path("source").asText()).isEqualTo("MANUAL");
        assertThat(
            call(HttpMethod.POST, cases(g.project()), admin, input).status()
        ).isEqualTo(409);

        Map<String, Object> api = new LinkedHashMap<>(input);
        Map<String, Object> apiContent = content(
            "Products endpoint returns the list",
            "DOCUMENTED",
            List.of(),
            "NONE",
            "HIGH"
        );
        apiContent.put("category", "API");
        api.put("content", apiContent);
        assertThat(
            call(HttpMethod.POST, cases(g.project()), admin, api).status()
        ).isEqualTo(201);

        // Edit: same id and key, version 2; a stale base version is a conflict.
        Map<String, Object> edit = new LinkedHashMap<>(input);
        Map<String, Object> edited = content(
            "Search finds a product by name",
            "DOCUMENTED",
            List.of(),
            "NONE",
            "HIGH"
        );
        edited.put("priority", "P0");
        edit.put("content", edited);
        edit.put("baseVersion", 1);
        Resp updated = call(
            HttpMethod.PUT,
            cases(g.project()) + "/" + id,
            admin,
            edit
        );
        assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
        assertThat(updated.body().path("id").asText()).isEqualTo(id);
        assertThat(updated.body().path("key").asText()).isEqualTo(key);
        assertThat(updated.body().path("currentVersion").asInt()).isEqualTo(2);
        assertThat(
            call(
                HttpMethod.PUT,
                cases(g.project()) + "/" + id,
                admin,
                edit
            ).status()
        ).isEqualTo(409);

        Resp versions = call(
            HttpMethod.GET,
            cases(g.project()) + "/" + id + "/versions",
            admin,
            null
        );
        assertThat(versions.body()).hasSize(2);
        Resp compare = call(
            HttpMethod.GET,
            cases(g.project()) + "/" + id + "/compare?from=1&to=2",
            admin,
            null
        );
        assertThat(
            compare.body().path("changes").findValuesAsText("field")
        ).containsExactly("priority");

        // Category filter and module filter.
        Resp api1 = call(
            HttpMethod.GET,
            cases(g.project()) + "?category=API",
            admin,
            null
        );
        assertThat(api1.body().path("total").asInt()).isEqualTo(1);
        Resp byModule = call(
            HttpMethod.GET,
            cases(g.project()) + "?moduleId=" + g.module(),
            admin,
            null
        );
        assertThat(byModule.body().path("total").asInt()).isEqualTo(2);
        Resp legacy = call(
            HttpMethod.GET,
            cases(g.project()) + "?status=ACTIVE",
            admin,
            null
        );
        assertThat(legacy.status()).isEqualTo(200);

        // Bulk: tags on both, one unknown id fails on its own.
        Resp bulk = call(
            HttpMethod.POST,
            cases(g.project()) + "/bulk",
            admin,
            Map.of(
                "ids",
                List.of(id, UUID.randomUUID().toString()),
                "action",
                "ADD_TAGS",
                "tags",
                List.of("regression")
            )
        );
        assertThat(bulk.body().path("succeeded").asInt()).isEqualTo(1);
        assertThat(bulk.body().path("failed").asInt()).isEqualTo(1);
        Resp tagged = call(
            HttpMethod.GET,
            cases(g.project()) + "?tag=regression",
            admin,
            null
        );
        assertThat(tagged.body().path("total").asInt()).isEqualTo(1);
    }

    @Test
    void exportAndValidatedImportRoundTrip() throws Exception {
        Graph g = graph("io");
        for (String title : List.of("Export case one", "Export case two")) {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("moduleId", g.module().toString());
            input.put(
                "content",
                content(
                    title,
                    "DOCUMENTED",
                    List.of(ref("PAGE", g.page())),
                    "NONE",
                    "HIGH"
                )
            );
            assertThat(
                call(HttpMethod.POST, cases(g.project()), admin, input).status()
            ).isEqualTo(201);
        }
        byte[] jsonFile = download(cases(g.project()) + "/export?format=json");
        byte[] csvFile = download(cases(g.project()) + "/export?format=csv");
        byte[] xlsxFile = download(cases(g.project()) + "/export?format=xlsx");
        assertThat(xlsxFile[0]).isEqualTo((byte) 'P');

        // Unchanged files import as UNCHANGED, in every format.
        for (var file : List.of(
            Map.entry("cases.json", jsonFile),
            Map.entry("cases.csv", csvFile),
            Map.entry("cases.xlsx", xlsxFile)
        )) {
            Resp preview = upload(
                cases(g.project()) +
                    "/import?dryRun=true&fileName=" +
                    file.getKey(),
                file.getValue()
            );
            assertThat(preview.status()).as(preview.raw()).isEqualTo(200);
            assertThat(preview.body().path("summary").path("UNCHANGED").asInt())
                .as(file.getKey() + " " + preview.raw())
                .isEqualTo(2);
        }

        // Change a title, add a duplicate row and a new case: preview shows each, apply writes them.
        List<List<String>> rows = new ArrayList<>(
            Csv.parse(new String(csvFile, StandardCharsets.UTF_8), 100)
        );
        int title = rows.get(0).indexOf("title");
        int keyCol = rows.get(0).indexOf("key");
        int versionCol = rows.get(0).indexOf("version");
        List<String> changed = new ArrayList<>(rows.get(1));
        String changedKey = changed.get(keyCol);
        changed.set(title, changed.get(title) + " (edited)");
        List<String> duplicate = new ArrayList<>(rows.get(2));
        duplicate.set(keyCol, "");
        duplicate.set(versionCol, "");
        List<String> fresh = new ArrayList<>(rows.get(2));
        fresh.set(keyCol, "");
        fresh.set(versionCol, "");
        fresh.set(title, "Imported brand new case");
        rows.set(1, changed);
        rows.add(duplicate);
        rows.add(fresh);
        byte[] edited = Csv.write(rows).getBytes(StandardCharsets.UTF_8);

        Resp preview = upload(
            cases(g.project()) + "/import?dryRun=true&fileName=edit.csv",
            edited
        );
        assertThat(preview.body().path("summary").path("UPDATE").asInt())
            .as(preview.raw())
            .isEqualTo(1);
        assertThat(
            preview.body().path("summary").path("DUPLICATE").asInt()
        ).isEqualTo(1);
        assertThat(
            preview.body().path("summary").path("CREATE").asInt()
        ).isEqualTo(1);
        assertThat(
            preview
                .body()
                .path("rows")
                .get(0)
                .path("changes")
                .findValuesAsText("field")
        ).contains("title");
        long before = count(
            "SELECT COUNT(*) FROM test_cases WHERE project_id = ?",
            g.project().toString()
        );
        assertThat(preview.body().path("applied").asBoolean()).isFalse();

        Resp applied = upload(
            cases(g.project()) + "/import?dryRun=false&fileName=edit.csv",
            edited
        );
        assertThat(applied.body().path("applied").asBoolean())
            .as(applied.raw())
            .isTrue();
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_cases WHERE project_id = ?",
                g.project().toString()
            )
        ).isEqualTo(before + 1);
        Integer version = jdbc.queryForObject(
            "SELECT current_version FROM test_cases WHERE project_id = ? AND case_key = ?",
            Integer.class,
            g.project().toString(),
            changedKey
        );
        assertThat(version).isEqualTo(2);

        // Re-applying the stale file: every keyed row is now a version conflict, so nothing is written.
        Resp stale = upload(
            cases(g.project()) + "/import?dryRun=false&fileName=edit.csv",
            edited
        );
        assertThat(stale.body().path("summary").path("ERROR").asInt())
            .as(stale.raw())
            .isGreaterThan(0);
        assertThat(stale.body().path("applied").asBoolean()).isFalse();
        assertThat(
            count(
                "SELECT COUNT(*) FROM test_cases WHERE project_id = ?",
                g.project().toString()
            )
        ).isEqualTo(before + 1);

        // Formula injection is neutralised in exports.
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("moduleId", g.module().toString());
        input.put(
            "content",
            content(
                "=HYPERLINK(\"http://x\")",
                "DOCUMENTED",
                List.of(),
                "NONE",
                "HIGH"
            )
        );
        assertThat(
            call(HttpMethod.POST, cases(g.project()), admin, input).status()
        ).isEqualTo(201);
        assertThat(
            new String(
                download(cases(g.project()) + "/export?format=csv"),
                StandardCharsets.UTF_8
            )
        ).contains("'=HYPERLINK");
    }

    @Test
    void requirementsAreIdempotentAndCoverageReportsGapsSeparately() {
        Graph g = graph("req");
        String stories =
            "- As a buyer I want to search products so that I find them\n\n## Acceptance criteria\n" +
            "- Given products exist\n  When I search by name\n  Then matching products are listed\n";
        Resp up = call(
            HttpMethod.POST,
            base(g.project()) + "/requirements/sources",
            admin,
            Map.of(
                "kind",
                "USER_STORIES",
                "name",
                "stories.md",
                "content",
                stories
            )
        );
        assertThat(up.status()).as(up.raw()).isEqualTo(201);
        assertThat(up.body().path("created").asInt()).isEqualTo(2);
        Resp again = call(
            HttpMethod.POST,
            base(g.project()) + "/requirements/sources",
            admin,
            Map.of(
                "kind",
                "USER_STORIES",
                "name",
                "stories again.md",
                "content",
                stories
            )
        );
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().path("created").asInt()).isZero();

        Resp rules = call(
            HttpMethod.POST,
            base(g.project()) + "/requirements/sources",
            admin,
            Map.of(
                "kind",
                "BUSINESS_RULES",
                "name",
                "rules.md",
                "content",
                "- Orders over 500 need approval"
            )
        );
        assertThat(rules.body().path("created").asInt()).isEqualTo(1);
        Resp proposed = call(
            HttpMethod.GET,
            base(g.project()) + "/requirements?status=PROPOSED",
            admin,
            null
        );
        assertThat(proposed.body().path("total").asInt()).isEqualTo(1);
        String ruleId = proposed
            .body()
            .path("items")
            .get(0)
            .path("id")
            .asText();

        // Proposed rules never reach the generation context; approved ones do.
        UUID job = generationJob(g.project(), Map.of("allRequirements", true));
        assertThat(
            worker(HttpMethod.GET, job, "/context", WORKER, null)
                .body()
                .path("requirements")
        ).hasSize(2);
        assertThat(
            call(
                HttpMethod.PATCH,
                base(g.project()) + "/requirements/" + ruleId,
                admin,
                Map.of("status", "APPROVED")
            ).status()
        ).isEqualTo(200);
        assertThat(
            worker(HttpMethod.GET, job, "/context", WORKER, null)
                .body()
                .path("requirements")
        ).hasSize(3);

        // A DOCUMENTED draft citing the approved story becomes an executable, traceable case.
        Resp story = call(
            HttpMethod.GET,
            base(g.project()) + "/requirements?kind=USER_STORY",
            admin,
            null
        );
        UUID storyId = UUID.fromString(
            story.body().path("items").get(0).path("id").asText()
        );
        JsonNode out = drafts(
            job,
            List.of(
                draft(
                    g.module(),
                    "Search lists matching products",
                    "DOCUMENTED",
                    ref("REQUIREMENT", storyId),
                    "NONE",
                    "HIGH",
                    "ui-functionality-design"
                )
            )
        );
        assertThat(statuses(out)).containsExactly("ACCEPTED");

        Resp matrix = call(
            HttpMethod.GET,
            base(g.project()) + "/traceability?view=requirements",
            admin,
            null
        );
        assertThat(matrix.status()).as(matrix.raw()).isEqualTo(200);
        JsonNode storyRow = null;
        for (JsonNode row : matrix.body().path("items"))
            if (
                row
                    .path("target")
                    .path("id")
                    .asText()
                    .equals(storyId.toString())
            ) storyRow = row;
        assertThat(storyRow).isNotNull();
        assertThat(storyRow.path("testCases")).hasSize(1);

        Resp coverage = call(
            HttpMethod.GET,
            base(g.project()) + "/coverage",
            admin,
            null
        );
        assertThat(coverage.status()).as(coverage.raw()).isEqualTo(200);
        assertThat(
            coverage.body().path("requirements").path("total").asInt()
        ).isEqualTo(3);
        assertThat(
            coverage.body().path("requirements").path("covered").asInt()
        ).isEqualTo(1);
        assertThat(
            coverage
                .body()
                .path("discovered")
                .path("pages")
                .path("total")
                .asInt()
        ).isEqualTo(1);
        assertThat(
            coverage
                .body()
                .path("discovered")
                .path("pages")
                .path("covered")
                .asInt()
        ).isZero();
        assertThat(
            coverage.body().path("gaps").path("pagesWithoutCases")
        ).hasSize(1);
        assertThat(coverage.body().path("statement").asText()).contains(
            "never show complete application coverage"
        );
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private Graph graph(String label) {
        UUID project = createProject(label);
        UUID env = createEnvironment(project);
        Map<String, Object> payload = new HashMap<>();
        payload.put("environmentId", env.toString());
        payload.put("url", APP + "/");
        payload.put("maxPages", 10);
        payload.put("maxDepth", 2);
        payload.put("maxRunSeconds", 60);
        UUID job = submit(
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
                    Map.of("required", true, "maxLength", 50)
                )
            )
        );
        p.put("links", List.of());
        p.put(
            "apiCalls",
            List.of(
                Map.of(
                    "method",
                    "GET",
                    "url",
                    APP + "/api/products",
                    "status",
                    200,
                    "contentType",
                    "application/json"
                )
            )
        );
        p.put("evidenceIds", List.of());
        Resp r = internal(
            HttpMethod.POST,
            "/internal/v1/discovery/jobs/" + job + "/pages",
            WORKER,
            Map.of("pages", List.of(p))
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode page = r.body().path("pages").get(0);
        UUID pageId = UUID.fromString(page.path("pageId").asText());
        UUID module = UUID.fromString(page.path("moduleId").asText());
        UUID element = UUID.fromString(
            jdbc.queryForObject(
                "SELECT id FROM ui_elements WHERE page_id = ? AND name = 'Search'",
                String.class,
                pageId.toString()
            )
        );
        UUID endpoint = UUID.fromString(
            jdbc.queryForObject(
                "SELECT id FROM api_endpoints WHERE project_id = ? LIMIT 1",
                String.class,
                project.toString()
            )
        );
        return new Graph(project, module, pageId, element, endpoint);
    }

    private UUID generationJob(UUID project) {
        return generationJob(project, Map.of());
    }

    private UUID generationJob(UUID project, Map<String, Object> sources) {
        Map<String, Object> s = new HashMap<>(Map.of("exploration", true));
        s.putAll(sources);
        Resp r = call(
            HttpMethod.POST,
            base(project) + "/generation/runs",
            admin,
            Map.of("sources", s, "useAi", false)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(202);
        UUID id = UUID.fromString(r.body().path("job").path("id").asText());
        assertThat(r.body().path("job").path("type").asText()).isEqualTo(
            "generation.test-cases"
        );
        jobs.lease(id, new LeaseRequest(WORKER, 300));
        return id;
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

    private JsonNode drafts(UUID job, List<Map<String, Object>> drafts) {
        Resp r = worker(
            HttpMethod.POST,
            job,
            "/drafts",
            WORKER,
            Map.of("drafts", drafts)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body();
    }

    private static List<String> statuses(JsonNode result) {
        List<String> out = new ArrayList<>();
        result
            .path("outcomes")
            .forEach(o -> out.add(o.path("status").asText()));
        return out;
    }

    private static JsonNode findResult(JsonNode page, String title) {
        for (JsonNode r : page.path("items"))
            if (
                title.equals(r.path("content").path("title").asText())
            ) return r;
        throw new AssertionError("No result titled " + title + " in " + page);
    }

    private static Map<String, Object> ref(String kind, UUID id) {
        return Map.of("kind", kind, "id", id.toString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castContent(Map<String, Object> draft) {
        return (Map<String, Object>) draft.get("content");
    }

    private static Map<String, Object> draft(
        UUID module,
        String title,
        String basis,
        Map<String, Object> ref,
        String risk,
        String confidence,
        String agent
    ) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("moduleId", module.toString());
        d.put("agent", agent);
        d.put("content", content(title, basis, List.of(ref), risk, confidence));
        return d;
    }

    private static Map<String, Object> content(
        String title,
        String basis,
        List<Map<String, Object>> refs,
        String risk,
        String confidence
    ) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("title", title);
        c.put("category", "FUNCTIONAL");
        c.put("subcategory", "POSITIVE");
        c.put("priority", "P2");
        c.put("severity", "MAJOR");
        c.put("tags", List.of());
        c.put("preconditions", List.of("The inventory page is reachable"));
        c.put(
            "steps",
            List.of(
                Map.of("action", "Open the inventory page"),
                Map.of(
                    "action",
                    "Do: " + title,
                    "expected",
                    "Outcome of " + title,
                    "basis",
                    basis
                )
            )
        );
        c.put(
            "expectedResults",
            List.of(Map.of("text", "Outcome of " + title, "basis", basis))
        );
        c.put("evidenceRefs", refs);
        c.put("mutationRisk", risk);
        c.put("automationFeasibility", "AUTOMATABLE");
        c.put("confidence", confidence);
        return c;
    }

    private static Map<String, Object> invalidDraft(UUID module) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("title", "No steps at all");
        c.put("category", "NOT_A_CATEGORY");
        c.put("steps", List.of());
        return Map.of(
            "moduleId",
            module.toString(),
            "agent",
            "ui-functionality-design",
            "content",
            c
        );
    }

    private static String base(UUID project) {
        return "/api/v1/projects/" + project;
    }

    private static String cases(UUID project) {
        return base(project) + "/test-cases";
    }

    private byte[] download(String path) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(admin);
        ResponseEntity<byte[]> r = http.exchange(
            path,
            HttpMethod.GET,
            new HttpEntity<>(h),
            byte[].class
        );
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(
            r.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)
        ).contains("attachment");
        return r.getBody();
    }

    private Resp upload(String path, byte[] body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(admin);
        h.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        ResponseEntity<String> r = http.exchange(
            path,
            HttpMethod.POST,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody()
        );
    }

    private UUID createEnvironment(UUID project) {
        Resp r = call(
            HttpMethod.POST,
            base(project) + "/environments",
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
        Long n = jdbc.queryForObject(sql, Long.class, arg);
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
            "/internal/v1/generation/jobs/" + job + path,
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
        if (workerId != null) h.add("X-Qai-Worker-Id", workerId);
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
        if (token != null) h.setBearerAuth(token);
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
