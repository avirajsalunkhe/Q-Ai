package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qai.audit.AuditService.Actor;
import com.qai.execution.ExecutionRuntimeService;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.scheduling.ScheduleService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;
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
 * Phase 8 acceptance tests against real MySQL and Redis. The test plays the execution workers (the real worker runs
 * real browsers in automation-engine's execution tests and in the smoke test): runs are resolved from the published
 * repository, split into lease-checked shard jobs, aggregate final outcomes apart from retries, recover a shard whose
 * worker died, finalize, merge reports, re-run failures, cancel, serve artifacts only to their project, and start
 * through CI tokens and schedules within the administrator's limits.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutionIT {

    private static final String WORKER = "it-exec-worker";
    private static final String APP = "http://93.184.215.14";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
        // The test drives reconciliation and schedules itself.
        registry.add("qai.executions.reconcile-initial-delay", () -> "PT1H");
        registry.add("qai.schedules.tick-initial-delay", () -> "PT1H");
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
    ExecutionRuntimeService runtime;

    @Autowired
    ScheduleService schedules;

    record Resp(int status, JsonNode body, String raw, HttpHeaders headers) {}

    record Setup(
        UUID project,
        UUID env,
        UUID caseId,
        String key,
        String specPath
    ) {}

    private String admin;

    @BeforeAll
    void setUp() {
        admin = login();
    }

    @Test
    void shardedRunAggregatesRecoversFinalizesAndReports() throws Exception {
        Setup s = publishedProject("exa");
        UUID project = s.project();

        // Preview resolves the selection from the published repository; nothing runs.
        Resp preview = call(
            HttpMethod.POST,
            base(project) + "/executions/preview",
            request(s, "PROJECT", 2, null)
        );
        assertThat(preview.status()).as(preview.raw()).isEqualTo(200);
        assertThat(preview.body().path("files").toString()).contains(
            s.specPath()
        );
        assertThat(preview.body().path("cases").asInt()).isEqualTo(1);

        // Limits are enforced: shards beyond the administrator maximum are refused.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/executions",
                request(s, "PROJECT", 99, null)
            ).status()
        ).isEqualTo(400);

        Resp started = call(
            HttpMethod.POST,
            base(project) + "/executions",
            request(s, "PROJECT", 2, null)
        );
        assertThat(started.status()).as(started.raw()).isEqualTo(202);
        UUID run = id(started.body());
        assertThat(started.body().path("state").asText()).isEqualTo("QUEUED");
        // One spec file: one shard (never more shards than files).
        assertThat(started.body().path("shards")).hasSize(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM jobs WHERE project_id = ? AND job_type = 'execution.run'",
                project.toString()
            )
        ).isEqualTo(1);
        UUID job = shardJob(run, 0);

        // Only the lease holder may read the context; it carries files, targets, roles and the snapshot hash.
        assertThat(
            worker(
                HttpMethod.GET,
                job,
                "/context",
                "it-forged-worker",
                null
            ).status()
        ).isEqualTo(409);
        Resp ctx = worker(HttpMethod.GET, job, "/context", WORKER, null);
        assertThat(ctx.status()).as(ctx.raw()).isEqualTo(200);
        assertThat(ctx.body().path("files").toString()).contains(s.specPath());
        assertThat(ctx.body().path("targets")).hasSize(2);
        assertThat(
            ctx.body().path("environment").path("baseUrl").asText()
        ).startsWith(APP);
        assertThat(ctx.body().path("isolation").asText()).isEqualTo("PROCESS");
        Resp snap = worker(HttpMethod.GET, job, "/snapshot", WORKER, null);
        assertThat(snap.status()).isEqualTo(200);
        for (JsonNode f : snap.body().path("files"))
            assertThat(sha256(f.path("content").asText())).isEqualTo(
                f.path("sha256").asText()
            );
        assertThat(view(project, run).path("state").asText()).isEqualTo(
            "PREPARING"
        );

        // Inventory: one test on two browser targets, a third target reported unavailable.
        String chromium = key("chromium-desktop");
        String firefox = key("firefox-desktop");
        Map<String, Object> inventory = new LinkedHashMap<>();
        inventory.put(
            "tests",
            List.of(
                test(s, chromium, "chromium-desktop"),
                test(s, firefox, "firefox-desktop")
            )
        );
        inventory.put(
            "browsers",
            List.of(
                Map.of(
                    "project",
                    "chromium-desktop",
                    "engine",
                    "CHROMIUM",
                    "device",
                    "DESKTOP",
                    "available",
                    true,
                    "version",
                    "141.0"
                ),
                Map.of(
                    "project",
                    "firefox-desktop",
                    "engine",
                    "FIREFOX",
                    "device",
                    "DESKTOP",
                    "available",
                    true,
                    "version",
                    "142.0"
                )
            )
        );
        inventory.put("notRun", List.of());
        Resp inv = worker(
            HttpMethod.POST,
            job,
            "/inventory",
            WORKER,
            inventory
        );
        assertThat(inv.status()).as(inv.raw()).isEqualTo(200);
        assertThat(view(project, run).path("state").asText()).isEqualTo(
            "RUNNING"
        );

        // The worker dies before reporting results: its lease expires, the job is re-queued and the shard follows.
        jdbc.update(
            "UPDATE jobs SET lease_expires_at = ? WHERE id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(60)),
            job.toString()
        );
        assertThat(jobs.reapExpiredLeases(100)).isGreaterThanOrEqualTo(1);
        runtime.reconcile();
        JsonNode shard = view(project, run).path("shards").get(0);
        assertThat(shard.path("state").asText()).isEqualTo("QUEUED");
        assertThat(shard.path("error").asText()).contains("stopped responding");
        assertThat(
            worker(HttpMethod.GET, job, "/context", WORKER, null).status()
        ).isEqualTo(409);

        // A new worker takes the retried job and re-runs the shard; a re-sent result replaces the earlier one.
        jdbc.update("UPDATE jobs SET next_attempt_at = ? WHERE id = ?", java.sql.Timestamp.from(Instant.now().minusSeconds(1)), job.toString());
        jobs.lease(job, new LeaseRequest(WORKER + "-2", 300));
        assertThat(
            worker(HttpMethod.GET, job, "/context", WORKER + "-2", null)
                .body()
                .path("attempt")
                .asInt()
        ).isEqualTo(2);
        assertThat(
            worker(
                HttpMethod.POST,
                job,
                "/inventory",
                WORKER + "-2",
                inventory
            ).status()
        ).isEqualTo(200);
        Map<String, Object> results = Map.of(
            "tests",
            List.of(
                report(
                    s,
                    chromium,
                    "chromium-desktop",
                    "FLAKY",
                    List.of(
                        attempt(
                            0,
                            "FAILED",
                            "expected \u001b[31mDashboard\u001b[0m token=abc123secret"
                        ),
                        attempt(1, "PASSED", null)
                    )
                ),
                report(
                    s,
                    firefox,
                    "firefox-desktop",
                    "FAILED",
                    List.of(
                        attempt(0, "FAILED", "Timeout"),
                        attempt(1, "FAILED", "Timeout")
                    )
                )
            )
        );
        assertThat(
            worker(
                HttpMethod.POST,
                job,
                "/results",
                WORKER + "-2",
                results
            ).status()
        ).isEqualTo(200);
        assertThat(
            worker(
                HttpMethod.POST,
                job,
                "/results",
                WORKER + "-2",
                results
            ).status()
        ).isEqualTo(200);

        // Artifacts: linked to the attempt, size-limited, hashed; blob reports for the merge.
        Resp shot = upload(
            job,
            WORKER + "-2",
            "SCREENSHOT",
            "f1/r0/test-failed-1.png",
            firefox,
            0,
            "image/png",
            new byte[] { (byte) 0x89, 'P', 'N', 'G' }
        );
        assertThat(shot.status()).as(shot.raw()).isEqualTo(201);
        assertThat(
            upload(
                job,
                WORKER + "-2",
                "SCREENSHOT",
                "../escape.png",
                null,
                null,
                "image/png",
                new byte[] { 1 }
            ).status()
        ).isEqualTo(400);
        assertThat(
            upload(
                job,
                WORKER + "-2",
                "REPORT_HTML",
                "index.html",
                null,
                null,
                "text/html",
                new byte[] { 1 }
            ).status()
        ).isEqualTo(400);
        assertThat(
            upload(
                job,
                WORKER + "-2",
                "BLOB",
                "blobs/s0.zip",
                null,
                null,
                "application/zip",
                "PK-blob".getBytes()
            ).status()
        ).isEqualTo(201);

        Resp finish = worker(
            HttpMethod.POST,
            job,
            "/finish",
            WORKER + "-2",
            Map.of("status", "COMPLETED", "durationMs", 1200)
        );
        assertThat(finish.status()).as(finish.raw()).isEqualTo(200);

        // Final outcomes and retries are counted apart.
        JsonNode done = view(project, run);
        assertThat(done.path("state").asText()).isEqualTo("COMPLETED");
        JsonNode counts = done.path("counts");
        assertThat(counts.path("selected").asInt()).isEqualTo(2);
        assertThat(counts.path("flaky").asInt()).isEqualTo(1);
        assertThat(counts.path("failed").asInt()).isEqualTo(1);
        assertThat(counts.path("passed").asInt()).isZero();
        assertThat(counts.path("retries").asInt()).isEqualTo(2);
        assertThat(done.path("browsers")).hasSize(2);
        assertThat(done.path("reportState").asText()).isEqualTo("PENDING");

        JsonNode tests = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/tests",
            null
        ).body();
        assertThat(tests.path("total").asInt()).isEqualTo(2);
        UUID failedTest = null;
        for (JsonNode t : tests.path("items"))
            if ("FAILED".equals(t.path("outcome").asText())) failedTest =
                UUID.fromString(t.path("id").asText());
        JsonNode detail = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/tests/" + failedTest,
            null
        ).body();
        assertThat(detail.path("attempts")).hasSize(2);
        assertThat(
            detail
                .path("attempts")
                .get(0)
                .path("artifacts")
                .get(0)
                .path("kind")
                .asText()
        ).isEqualTo("SCREENSHOT");
        // Errors are sanitized before storage.
        JsonNode flaky = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/tests?outcome=FLAKY",
            null
        ).body();
        UUID flakyId = UUID.fromString(
            flaky.path("items").get(0).path("id").asText()
        );
        String flakyDetail = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/tests/" + flakyId,
            null
        ).raw();
        assertThat(flakyDetail)
            .doesNotContain("abc123secret")
            .doesNotContain("\\u001b");
        assertThat(flakyDetail).contains("[redacted]");

        JsonNode summary = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/summary",
            null
        ).body();
        assertThat(summary.path("browsers")).hasSize(2);
        assertThat(
            summary.path("categories").get(0).path("key").asText()
        ).isEqualTo("ui");
        JsonNode trends = call(
            HttpMethod.GET,
            base(project) + "/executions/trends",
            null
        ).body();
        assertThat(trends.findValuesAsText("runId")).contains(run.toString());
        // The legacy listing reads the run's own state.
        JsonNode legacy = call(
            HttpMethod.GET,
            base(project) + "/execution-runs",
            null
        ).body();
        assertThat(
            legacy.path("items").get(0).path("state").asText()
        ).isEqualTo("COMPLETED");
        assertThat(legacy.path("items").get(0).path("flaky").asInt()).isEqualTo(
            1
        );

        // The report job merges the blobs; only its own run's blobs are readable.
        UUID reportJob = UUID.fromString(
            jdbc.queryForObject(
                "SELECT report_job_id FROM execution_runs WHERE id = ?",
                String.class,
                run.toString()
            )
        );
        jobs.lease(reportJob, new LeaseRequest(WORKER, 300));
        Resp rc = worker(
            HttpMethod.GET,
            reportJob,
            "/report-context",
            WORKER,
            null
        );
        assertThat(rc.body().path("blobs")).hasSize(1);
        String blobId = rc.body().path("blobs").get(0).path("id").asText();
        ResponseEntity<byte[]> blob = http.exchange(
            "/internal/v1/executions/jobs/" + reportJob + "/blobs/" + blobId,
            HttpMethod.GET,
            new HttpEntity<>(internalHeaders(WORKER)),
            byte[].class
        );
        assertThat(
            new String(blob.getBody(), StandardCharsets.UTF_8)
        ).isEqualTo("PK-blob");
        assertThat(
            upload(
                reportJob,
                WORKER,
                "REPORT_HTML",
                "index.html",
                null,
                null,
                "text/html",
                "<html>report</html>".getBytes()
            ).status()
        ).isEqualTo(201);
        assertThat(
            upload(
                reportJob,
                WORKER,
                "REPORT_HTML",
                "data/abc.zip",
                null,
                null,
                "application/zip",
                "z".getBytes()
            ).status()
        ).isEqualTo(201);
        assertThat(
            upload(
                reportJob,
                WORKER,
                "REPORT_JUNIT",
                "junit.xml",
                null,
                null,
                "application/xml",
                "<testsuites/>".getBytes()
            ).status()
        ).isEqualTo(201);
        assertThat(
            worker(
                HttpMethod.POST,
                reportJob,
                "/report-finish",
                WORKER,
                Map.of("ok", true)
            ).status()
        ).isEqualTo(200);
        assertThat(view(project, run).path("reportState").asText()).isEqualTo(
            "READY"
        );
        // Merged: the shards' blobs are removed.
        assertThat(
            count(
                "SELECT COUNT(*) FROM execution_artifacts WHERE run_id = ? AND kind = 'BLOB'",
                run.toString()
            )
        ).isZero();

        ResponseEntity<byte[]> zip = http.exchange(
            base(project) + "/executions/" + run + "/report.zip",
            HttpMethod.GET,
            new HttpEntity<>(bearer()),
            byte[].class
        );
        assertThat(zip.getStatusCode().value()).isEqualTo(200);
        List<String> entries = new ArrayList<>();
        try (
            ZipInputStream z = new ZipInputStream(
                new ByteArrayInputStream(zip.getBody())
            )
        ) {
            for (
                var e = z.getNextEntry();
                e != null;
                e = z.getNextEntry()
            ) entries.add(e.getName());
        }
        assertThat(entries).containsExactlyInAnyOrder(
            "playwright-report/index.html",
            "playwright-report/data/abc.zip"
        );

        // Artifact download: attachment, nosniff; another project never sees it (indistinguishable from missing).
        JsonNode artifacts = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/artifacts?kind=SCREENSHOT",
            null
        ).body();
        String artifactId = artifacts.get(0).path("id").asText();
        Resp own = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run + "/artifacts/" + artifactId,
            null
        );
        assertThat(own.status()).isEqualTo(200);
        assertThat(
            own.headers().getFirst(HttpHeaders.CONTENT_DISPOSITION)
        ).startsWith("attachment");
        assertThat(own.headers().getFirst("X-Content-Type-Options")).isEqualTo(
            "nosniff"
        );
        UUID other = createProject("exo");
        assertThat(
            call(
                HttpMethod.GET,
                base(other) + "/executions/" + run + "/artifacts/" + artifactId,
                null
            ).status()
        ).isEqualTo(404);
        assertThat(
            call(
                HttpMethod.GET,
                base(other) + "/executions/" + run,
                null
            ).status()
        ).isEqualTo(404);

        // The module records its last execution: one browser failed.
        assertThat(moduleStatus(s.caseId())).isEqualTo("FAILED");
        // Failing tests never promote a case.
        assertThat(
            call(HttpMethod.POST, base(project) + "/test-cases/" + s.caseId() + "/status", Map.of("status", "READY_FOR_AUTOMATION")).status()
        ).isEqualTo(200);

        // Re-run failed: a new run of exactly the failed test.
        Resp rerun = call(HttpMethod.POST, base(project) + "/executions/" + run + "/rerun-failed", null);
        assertThat(rerun.status()).as(rerun.raw()).isEqualTo(202);
        assertThat(rerun.body().path("mode").asText()).isEqualTo("RERUN_FAILED");
        assertThat(rerun.body().path("rerunOf").asText()).isEqualTo(run.toString());
        UUID rerunId = id(rerun.body());
        UUID rerunJob = shardJob(rerunId, 0);
        JsonNode rerunCtx = worker(HttpMethod.GET, rerunJob, "/context", WORKER, null).body();
        assertThat(rerunCtx.path("rerunKeys").toString()).contains(firefox).doesNotContain(chromium);
        Map<String, Object> rerunInventory = new LinkedHashMap<>();
        rerunInventory.put("tests", List.of(test(s, firefox, "firefox-desktop")));
        rerunInventory.put(
            "browsers",
            List.of(Map.of("project", "firefox-desktop", "engine", "FIREFOX", "device", "DESKTOP", "available", true, "version", "142.0"))
        );
        rerunInventory.put("notRun", List.of());
        assertThat(worker(HttpMethod.POST, rerunJob, "/inventory", WORKER, rerunInventory).status()).isEqualTo(200);
        assertThat(
            worker(
                HttpMethod.POST,
                rerunJob,
                "/results",
                WORKER,
                Map.of("tests", List.of(report(s, firefox, "firefox-desktop", "PASSED", List.of(attempt(0, "PASSED", null)))))
            ).status()
        ).isEqualTo(200);
        assertThat(worker(HttpMethod.POST, rerunJob, "/finish", WORKER, Map.of("status", "COMPLETED", "durationMs", 900)).status()).isEqualTo(200);
        assertThat(view(project, rerunId).path("state").asText()).isEqualTo("COMPLETED");
        // Its script passed: the READY_FOR_AUTOMATION case becomes AUTOMATED and the module's status follows.
        JsonNode caseView = call(HttpMethod.GET, base(project) + "/test-cases/" + s.caseId(), null).body();
        assertThat(caseView.path("status").asText()).isEqualTo("AUTOMATED");
        assertThat(moduleStatus(s.caseId())).isEqualTo("PASSED");

        // Graceful cancel: the shard job becomes CANCELLING, the worker reports what ran and finishes CANCELLED.
        Resp another = call(HttpMethod.POST, base(project) + "/executions", request(s, "PROJECT", 1, null));
        assertThat(another.status()).as(another.raw()).isEqualTo(202);
        UUID anotherId = id(another.body());
        UUID anotherJob = shardJob(anotherId, 0);
        Resp cancel = call(HttpMethod.POST, base(project) + "/executions/" + anotherId + "/cancel", null);
        assertThat(cancel.status()).as(cancel.raw()).isEqualTo(202);
        runtime.reconcile();
        assertThat(worker(HttpMethod.POST, anotherJob, "/finish", WORKER, Map.of("status", "CANCELLED", "durationMs", 5)).status()).isEqualTo(200);
        assertThat(view(project, anotherId).path("state").asText()).isEqualTo("CANCELLED");
        assertThat(call(HttpMethod.POST, base(project) + "/executions/" + anotherId + "/cancel", null).status()).isEqualTo(409);
    }

    private String moduleStatus(UUID caseId) {
        return jdbc.queryForObject(
            "SELECT m.last_execution_status FROM application_modules m JOIN test_cases tc ON tc.project_id = m.project_id AND tc.module_id = m.id WHERE tc.id = ?",
            String.class,
            caseId.toString()
        );
    }

    @Test
    void concurrencyMutationGateCiTokensAndSchedules() {
        Setup s = publishedProject("exb");
        UUID project = s.project();

        // An unapproved create/update/delete scenario is blocked (never run) and reported.
        jdbc.update(
            "UPDATE test_cases SET mutation_risk = 'HIGH' WHERE id = ?",
            s.caseId().toString()
        );
        Map<String, Object> mutating = request(s, "PROJECT", 1, null);
        ((Map<String, Object>) mutating.get("config")).put(
            "includeMutations",
            true
        );
        JsonNode preview = call(
            HttpMethod.POST,
            base(project) + "/executions/preview",
            mutating
        ).body();
        assertThat(preview.path("blockedTests").asInt()).isEqualTo(1);
        assertThat(preview.path("blocked").toString()).contains(
            "not approved for mutation testing"
        );
        jdbc.update(
            "UPDATE test_cases SET mutation_risk = 'NONE' WHERE id = ?",
            s.caseId().toString()
        );

        // Idempotency: the same key returns the same run.
        Resp a = call(
            HttpMethod.POST,
            base(project) + "/executions",
            request(s, "CASES", 1, List.of(s.caseId())),
            "it-key-1"
        );
        Resp a2 = call(
            HttpMethod.POST,
            base(project) + "/executions",
            request(s, "CASES", 1, List.of(s.caseId())),
            "it-key-1"
        );
        assertThat(a.status()).as(a.raw()).isEqualTo(202);
        assertThat(id(a2.body())).isEqualTo(id(a.body()));
        // Project policy: at most 2 active runs.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/executions",
                request(s, "SMOKE", 1, null)
            ).status()
        ).isIn(202, 400);
        call(
            HttpMethod.POST,
            base(project) + "/executions",
            request(s, "PROJECT", 1, null)
        );
        Resp third = call(
            HttpMethod.POST,
            base(project) + "/executions",
            request(s, "PROJECT", 1, null)
        );
        assertThat(third.status()).as(third.raw()).isEqualTo(409);
        jdbc.update(
            "UPDATE execution_runs SET state = 'CANCELLED' WHERE project_id = ?",
            project.toString()
        );

        // CI tokens: shown once, hashed, start and read runs of their project only, revocable.
        Resp created = call(
            HttpMethod.POST,
            base(project) + "/ci-tokens",
            Map.of("name", "pipeline", "expiresInDays", 30)
        );
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        String token = created.body().path("token").asText();
        assertThat(token).startsWith("qci_");
        assertThat(
            count(
                "SELECT COUNT(*) FROM ci_tokens WHERE token_sha256 = ?",
                sha256(token)
            )
        ).isEqualTo(1);
        assertThat(
            call(HttpMethod.GET, base(project) + "/ci-tokens", null).raw()
        ).doesNotContain(token);
        Resp ci = ci(
            HttpMethod.POST,
            "/api/v1/ci/executions",
            token,
            request(s, "PROJECT", 1, null)
        );
        assertThat(ci.status()).as(ci.raw()).isEqualTo(202);
        assertThat(ci.body().path("trigger").asText()).isEqualTo("CI");
        assertThat(
            ci(
                HttpMethod.GET,
                "/api/v1/ci/executions/" + id(ci.body()),
                token,
                null
            )
                .body()
                .path("state")
                .asText()
        ).isEqualTo("QUEUED");
        // Regression gate: never passes while the run is unfinished.
        Resp gate = ci(
            HttpMethod.GET,
            "/api/v1/ci/executions/" + id(ci.body()) + "/gate?minPassRate=90",
            token,
            null
        );
        assertThat(gate.status()).as(gate.raw()).isEqualTo(200);
        assertThat(
            com.qai.contracts.ContractSchemas.validate(
                com.qai.contracts.ContractSchemas.schema("execution.schema.json", "CiGateResult"),
                gate.body()
            )
        ).isEmpty();
        assertThat(gate.body().path("finished").asBoolean()).isFalse();
        assertThat(gate.body().path("passed").asBoolean()).isFalse();
        // A callback URL the network policy rejects fails the request before any run starts.
        long runsBefore = count(
            "SELECT COUNT(*) FROM execution_runs WHERE project_id = ?",
            project.toString()
        );
        HttpHeaders loopback = new HttpHeaders();
        loopback.setContentType(MediaType.APPLICATION_JSON);
        loopback.add("X-Qai-Ci-Token", token);
        loopback.add("X-Qai-Callback-Url", "http://127.0.0.1:9/cb");
        assertThat(
            http
                .exchange(
                    "/api/v1/ci/executions",
                    HttpMethod.POST,
                    new HttpEntity<>(request(s, "PROJECT", 1, null), loopback),
                    String.class
                )
                .getStatusCode()
                .value()
        ).isEqualTo(400);
        assertThat(
            count(
                "SELECT COUNT(*) FROM execution_runs WHERE project_id = ?",
                project.toString()
            )
        ).isEqualTo(runsBefore);
        assertThat(
            ci(
                HttpMethod.GET,
                "/api/v1/ci/executions/" + id(ci.body()),
                "qci_wrong",
                null
            ).status()
        ).isEqualTo(401);
        assertThat(
            ci(
                HttpMethod.GET,
                "/api/v1/ci/executions/" + id(ci.body()),
                null,
                null
            ).status()
        ).isEqualTo(401);
        // A CI token is not a user credential.
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Ci-Token", token);
        assertThat(
            http
                .exchange(
                    base(project) + "/executions",
                    HttpMethod.GET,
                    new HttpEntity<>(h),
                    String.class
                )
                .getStatusCode()
                .value()
        ).isEqualTo(401);
        UUID tokenId = UUID.fromString(
            created.body().path("view").path("id").asText()
        );
        assertThat(
            call(
                HttpMethod.DELETE,
                base(project) + "/ci-tokens/" + tokenId,
                null
            ).status()
        ).isEqualTo(204);
        assertThat(
            ci(
                HttpMethod.GET,
                "/api/v1/ci/executions/" + id(ci.body()),
                token,
                null
            ).status()
        ).isEqualTo(401);
        jdbc.update(
            "UPDATE execution_runs SET state = 'CANCELLED' WHERE project_id = ?",
            project.toString()
        );

        // Schedules: cron in a time zone, at most every 5 minutes, one run per occurrence.
        Map<String, Object> sched = new LinkedHashMap<>();
        sched.put("name", "nightly");
        sched.put("environmentId", s.env().toString());
        sched.put("cronExpression", "* * * * *");
        sched.put("timezone", "Asia/Kolkata");
        sched.put("selection", Map.of("mode", "PROJECT"));
        sched.put(
            "config",
            Map.of(
                "browsers",
                List.of(Map.of("engine", "CHROMIUM", "device", "DESKTOP"))
            )
        );
        assertThat(
            call(HttpMethod.POST, base(project) + "/schedules", sched).status()
        ).isEqualTo(400);
        sched.put("cronExpression", "0 2 * * *");
        Resp schedule = call(
            HttpMethod.POST,
            base(project) + "/schedules",
            sched
        );
        assertThat(schedule.status()).as(schedule.raw()).isEqualTo(201);
        UUID scheduleId = id(schedule.body());
        assertThat(schedule.body().path("nextRunAt").asText()).endsWith(
            "20:30:00Z"
        );
        jdbc.update(
            "UPDATE schedules SET next_run_at = ? WHERE id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(5)),
            scheduleId.toString()
        );
        assertThat(schedules.tick()).isGreaterThanOrEqualTo(1);
        assertThat(schedules.tick()).isZero();
        JsonNode after = call(
            HttpMethod.GET,
            base(project) + "/schedules/" + scheduleId,
            null
        ).body();
        assertThat(after.path("lastRunId").asText()).isNotBlank();
        assertThat(after.path("nextRunAt").asText()).isNotBlank();
        JsonNode scheduledRun = view(
            project,
            UUID.fromString(after.path("lastRunId").asText())
        );
        assertThat(scheduledRun.path("trigger").asText()).isEqualTo("SCHEDULE");
        assertThat(scheduledRun.path("scheduleId").asText()).isEqualTo(
            scheduleId.toString()
        );
        assertThat(
            call(
                HttpMethod.DELETE,
                base(project) + "/schedules/" + scheduleId,
                null
            ).status()
        ).isEqualTo(204);

        // Administrator limits: headed runs are refused unless allowed.
        Map<String, Object> headed = request(s, "PROJECT", 1, null);
        ((Map<String, Object>) headed.get("config")).put("headless", false);
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/executions/preview",
                headed
            ).status()
        ).isEqualTo(400);
        JsonNode limits = call(
            HttpMethod.GET,
            "/api/v1/admin/execution-limits",
            null
        ).body();
        assertThat(limits.path("maxWorkers").asInt()).isPositive();
    }

    // --- worker protocol --------------------------------------------------------------------------------------------

    private static Map<String, Object> test(
        Setup s,
        String key,
        String project
    ) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("testKey", key);
        t.put("path", s.specPath());
        t.put("title", s.key() + " renders");
        t.put("project", project);
        t.put("line", 3);
        t.put("caseId", s.caseId().toString());
        return t;
    }

    private static Map<String, Object> report(
        Setup s,
        String key,
        String project,
        String outcome,
        List<Map<String, Object>> attempts
    ) {
        return Map.of(
            "test",
            test(s, key, project),
            "outcome",
            outcome,
            "attempts",
            attempts
        );
    }

    private static Map<String, Object> attempt(
        int retry,
        String status,
        String error
    ) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("retry", retry);
        a.put("status", status);
        a.put("durationMs", 800 + retry);
        a.put("startedAt", Instant.now().toString());
        if (error != null) a.put("error", Map.of("message", error));
        return a;
    }

    private static String key(String project) {
        return sha256(project + "-" + UUID.randomUUID());
    }

    private Map<String, Object> request(
        Setup s,
        String mode,
        int shards,
        List<UUID> caseIds
    ) {
        Map<String, Object> selection = new LinkedHashMap<>();
        selection.put("mode", mode);
        if (caseIds != null) selection.put(
            "caseIds",
            caseIds.stream().map(UUID::toString).toList()
        );
        Map<String, Object> config = new LinkedHashMap<>();
        config.put(
            "browsers",
            List.of(
                Map.of("engine", "CHROMIUM", "device", "DESKTOP"),
                Map.of("engine", "FIREFOX", "device", "DESKTOP")
            )
        );
        config.put("shards", shards);
        config.put("retries", 1);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("environmentId", s.env().toString());
        r.put("selection", selection);
        r.put("config", config);
        return r;
    }

    private UUID shardJob(UUID run, int shard) {
        UUID job = UUID.fromString(
            jdbc.queryForObject(
                "SELECT job_id FROM execution_shards WHERE run_id = ? AND shard_index = ?",
                String.class,
                run.toString(),
                shard
            )
        );
        jobs.lease(job, new LeaseRequest(WORKER, 300));
        return job;
    }

    private JsonNode view(UUID project, UUID run) {
        Resp r = call(
            HttpMethod.GET,
            base(project) + "/executions/" + run,
            null
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.body();
    }

    private Resp worker(
        HttpMethod method,
        UUID job,
        String path,
        String workerId,
        Object body
    ) {
        HttpHeaders h = internalHeaders(workerId);
        h.setContentType(MediaType.APPLICATION_JSON);
        return exchange(
            "/internal/v1/executions/jobs/" + job + path,
            method,
            h,
            body
        );
    }

    private Resp upload(
        UUID job,
        String workerId,
        String kind,
        String name,
        String testKey,
        Integer retry,
        String type,
        byte[] bytes
    ) {
        HttpHeaders h = internalHeaders(workerId);
        h.setContentType(MediaType.parseMediaType(type));
        StringBuilder q = new StringBuilder(
            "?kind=" +
                kind +
                "&name=" +
                java.net.URLEncoder.encode(name, StandardCharsets.UTF_8)
        );
        if (testKey != null) q.append("&testKey=").append(testKey);
        if (retry != null) q.append("&retry=").append(retry);
        ResponseEntity<String> r = http.exchange(
            java.net.URI.create(
                http.getRootUri() +
                    "/internal/v1/executions/jobs/" +
                    job +
                    "/artifacts" +
                    q
            ),
            HttpMethod.POST,
            new HttpEntity<>(bytes, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody(),
            r.getHeaders()
        );
    }

    private static HttpHeaders internalHeaders(String workerId) {
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        h.add("X-Qai-Worker-Id", workerId);
        return h;
    }

    private Resp ci(HttpMethod method, String path, String token, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.add("X-Qai-Ci-Token", token);
        return exchange(path, method, h, body);
    }

    // --- setup (published repository with one approved case) ----------------------------------------------------------

    private Setup publishedProject(String label) {
        UUID project = createProject(label);
        UUID env = createEnvironment(project);
        UUID discovery = submit(
            project,
            "exploration.discover",
            "automation",
            Map.of(
                "environmentId",
                env.toString(),
                "url",
                APP + "/",
                "maxPages",
                10,
                "maxDepth",
                2,
                "maxRunSeconds",
                60
            )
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
        Resp r = internalRaw(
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
        content.put("priority", "P0");
        content.put("severity", "MAJOR");
        content.put("tags", List.of("smoke"));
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
        Resp drafts = internalRaw(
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
        UUID caseId = UUID.fromString(outcome.path("testCaseId").asText());
        String key = outcome.path("testCaseKey").asText();
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/test-cases/" + caseId + "/status",
                Map.of("status", "VALIDATED", "reason", "reviewed")
            ).status()
        ).isEqualTo(200);

        Resp run = call(
            HttpMethod.POST,
            base(project) + "/script-runs",
            Map.of("useAi", false)
        );
        assertThat(run.status()).as(run.raw()).isEqualTo(202);
        UUID job = UUID.fromString(
            jdbc.queryForObject(
                "SELECT job_id FROM script_runs WHERE id = ?",
                String.class,
                id(run.body()).toString()
            )
        );
        jobs.lease(job, new LeaseRequest(WORKER, 300));
        JsonNode ctx = exchange(
            "/internal/v1/scripts/jobs/" + job + "/context",
            HttpMethod.GET,
            internalHeaders(WORKER),
            null
        ).body();
        String specPath =
            "ui/" +
            ctx.path("cases").get(0).path("directory").asText() +
            "/rendering.spec.ts";
        String spec =
            "import { test, expect } from \"../../fixtures/index\";\n\ntest(\"" +
            key +
            " renders\", { tag: [\"@" +
            key +
            "\"], annotation: [{ type: \"testCaseId\", description: \"" +
            caseId +
            "\" }] }, async ({ page }) => {\n  await page.goto(\"/inventory\");\n  await expect(page).toHaveTitle(\"Inventory\");\n});\n";
        List<Map<String, Object>> files = List.of(
            Map.of(
                "path",
                "playwright.config.ts",
                "kind",
                "CONFIG",
                "content",
                "export default {};\n"
            ),
            Map.of(
                "path",
                "fixtures/index.ts",
                "kind",
                "FIXTURE",
                "content",
                "export { test, expect } from \"@playwright/test\";\n"
            ),
            Map.of("path", specPath, "kind", "SPEC", "content", spec)
        );
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("valid", true);
        result.put("files", files);
        result.put(
            "tests",
            List.of(
                Map.of(
                    "caseId",
                    caseId.toString(),
                    "path",
                    specPath,
                    "title",
                    key + " renders",
                    "line",
                    3
                )
            )
        );
        result.put("rejected", List.of());
        result.put("unrendered", List.of());
        result.put(
            "checks",
            List.of(
                Map.of("name", "typescript", "status", "PASSED", "issues", 0)
            )
        );
        result.put("diagnostics", List.of());
        result.put("listedTests", 1);
        result.put("playwrightVersion", "1.65.2");
        HttpHeaders h = internalHeaders(WORKER);
        h.setContentType(MediaType.APPLICATION_JSON);
        Resp ack = exchange(
            "/internal/v1/scripts/jobs/" + job + "/result",
            HttpMethod.POST,
            h,
            result
        );
        assertThat(ack.body().path("state").asText())
            .as(ack.raw())
            .isEqualTo("PUBLISHED");
        return new Setup(project, env, caseId, key, specPath);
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

    private HttpHeaders bearer() {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(admin);
        return h;
    }

    private long count(String sql, Object arg) {
        Long n = jdbc.queryForObject(sql, Long.class, arg);
        return n == null ? 0 : n;
    }

    private static String base(UUID project) {
        return "/api/v1/projects/" + project;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.path("id").asText());
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.UTF_8)
                )
            );
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Resp internalRaw(HttpMethod method, String path, Object body) {
        HttpHeaders h = internalHeaders(WORKER);
        h.setContentType(MediaType.APPLICATION_JSON);
        return exchange(path, method, h, body);
    }

    private Resp call(HttpMethod method, String path, Object body) {
        return call(method, path, body, null);
    }

    private Resp call(
        HttpMethod method,
        String path,
        Object body,
        String idempotencyKey
    ) {
        HttpHeaders h = bearer();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) h.add("Idempotency-Key", idempotencyKey);
        return exchange(path, method, h, body);
    }

    private Resp exchange(
        String path,
        HttpMethod method,
        HttpHeaders h,
        Object body
    ) {
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody(),
            r.getHeaders()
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
