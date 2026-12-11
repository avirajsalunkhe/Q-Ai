package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService.Actor;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * Phase 4 acceptance tests against real MySQL and Redis: the AI provider catalogue (admin only, data-sharing
 * approval gates use), lease-bound engine endpoints, the shared per-project provider key, concurrency-safe budget
 * reservations, exactly-once settlement, task persistence and output reuse, and policy validation.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AiOrchestrationIT {

    private static final String WORKER = "it-ai-worker";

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
    private final String provider = "it-" + ItEnv.randomHex(3);
    private final String model = "it-model-" + ItEnv.randomHex(3);

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
        Resp p = upsertProvider(false);
        assertThat(p.status()).as(p.raw()).isEqualTo(200);
        Map<String, Object> m = new HashMap<>();
        m.put("modelId", model);
        m.put("tier", "BALANCED");
        m.put("inputUsdPerMtok", 3);
        m.put("outputUsdPerMtok", 15);
        m.put("maxOutputTokens", 32000);
        m.put("contextWindowTokens", 200000);
        Resp added = call(
            HttpMethod.POST,
            "/api/v1/admin/ai/providers/" + provider + "/models",
            admin,
            m
        );
        assertThat(added.status()).as(added.raw()).isEqualTo(201);
    }

    @Test
    void onlyApprovedProvidersWithAProjectKeyReachTheEngineAndOnlyForTheLeaseHolder() {
        UUID project = createProject("cfg");
        UUID credential = createApiKey(project);
        UUID job = leasedJob(project);

        // Not approved for data sharing yet: the engine is offered no provider.
        upsertProvider(false);
        Resp before = engine(HttpMethod.GET, job, "/config", WORKER, null);
        assertThat(before.status()).as(before.raw()).isEqualTo(200);
        assertThat(providerKeys(before.body())).doesNotContain(provider);

        Resp approved = upsertProvider(true);
        assertThat(
            approved.body().path("approvedBy").isMissingNode()
        ).isFalse();
        Resp after = engine(HttpMethod.GET, job, "/config", WORKER, null);
        JsonNode entry = providerEntry(after.body());
        assertThat(entry).isNotNull();
        assertThat(entry.path("credentialId").asText()).isEqualTo(
            credential.toString()
        );
        assertThat(after.raw()).doesNotContain("sk-it-");

        // Another worker (or a forged id) gets nothing.
        Resp stolen = engine(
            HttpMethod.GET,
            job,
            "/config",
            "it-other-worker",
            null
        );
        assertThat(stolen.status()).isEqualTo(409);
        assertThat(stolen.body().path("code").asText()).isEqualTo(
            "LEASE_NOT_HELD"
        );

        // A project policy that excludes the provider removes it again.
        Map<String, Object> policy = new HashMap<>();
        policy.put("allowedProviders", List.of());
        policy.put("fallbackEnabled", false);
        assertThat(
            call(
                HttpMethod.PUT,
                "/api/v1/projects/" + project + "/ai/policy",
                admin,
                policy
            ).status()
        ).isEqualTo(200);
        policy.put("allowedProviders", List.of(provider));
        assertThat(
            call(
                HttpMethod.PUT,
                "/api/v1/projects/" + project + "/ai/policy",
                admin,
                policy
            ).status()
        ).isEqualTo(200);
        assertThat(
            providerKeys(
                engine(HttpMethod.GET, job, "/config", WORKER, null).body()
            )
        ).containsExactly(provider);
    }

    @Test
    void allAgentsOfAJobShareTheProjectKeyRevealedOnlyToTheLeaseHolder() {
        UUID project = createProject("key");
        UUID credential = createApiKey(project);
        UUID job = leasedJob(project);
        Map<String, Object> body = Map.of(
            "projectId",
            project.toString(),
            "jobId",
            job.toString(),
            "workerId",
            WORKER,
            "purpose",
            "ai-provider"
        );
        Resp revealed = internal(
            HttpMethod.POST,
            "/internal/v1/credentials/" + credential + "/reveal",
            null,
            body
        );
        assertThat(revealed.status()).as(revealed.raw()).isEqualTo(200);
        assertThat(revealed.body().path("secret").asText()).startsWith(
            "sk-it-"
        );

        Map<String, Object> forged = new HashMap<>(body);
        forged.put("workerId", "it-other-worker");
        assertThat(
            internal(
                HttpMethod.POST,
                "/internal/v1/credentials/" + credential + "/reveal",
                null,
                forged
            ).status()
        ).isEqualTo(403);
        // The secret never reaches the event log or the audit trail.
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE CONCAT(message, COALESCE(CAST(metadata AS CHAR), '')) LIKE ?",
                "%sk-it-%"
            )
        ).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM audit_logs WHERE CAST(details AS CHAR) LIKE ?",
                "%sk-it-%"
            )
        ).isZero();
    }

    @Test
    void concurrentReservationsNeverExceedTheJobBudgetAndSettleExactlyOnce() throws Exception {
        UUID project = createProject("budget");
        upsertProvider(true);
        Map<String, Object> policy = new HashMap<>();
        policy.put("allowedProviders", List.of());
        policy.put("fallbackEnabled", false);
        policy.put("jobTokenBudget", 1000);
        Resp set = call(
            HttpMethod.PUT,
            "/api/v1/projects/" + project + "/ai/policy",
            admin,
            policy
        );
        assertThat(set.status()).as(set.raw()).isEqualTo(200);
        UUID job = leasedJob(project);

        Map<String, Object> reserve = Map.of(
            "provider",
            provider,
            "model",
            model,
            "promptTokens",
            100,
            "maxOutputTokens",
            300
        );
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Resp>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Callable<Resp> c = () ->
                engine(
                    HttpMethod.POST,
                    job,
                    "/budget/reserve",
                    WORKER,
                    reserve
                );
            results.add(pool.submit(c));
        }
        List<String> granted = new ArrayList<>();
        int exhausted = 0;
        for (Future<Resp> f : results) {
            Resp r = f.get(60, TimeUnit.SECONDS);
            if (r.status() == 200) {
                granted.add(r.body().path("id").asText());
            } else {
                assertThat(r.status()).as(r.raw()).isEqualTo(409);
                assertThat(r.body().path("code").asText()).isEqualTo(
                    "AI_BUDGET_EXHAUSTED"
                );
                exhausted++;
            }
        }
        pool.shutdown();
        assertThat(granted).hasSize(2);
        assertThat(exhausted).isEqualTo(6);
        // Six concurrent refusals record exactly one budget.exhausted event for the job (BUDGET_EXHAUSTED source).
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM event_log WHERE project_id = ? AND job_id = ? AND event_type = 'budget.exhausted'",
                Integer.class,
                project.toString(),
                job.toString()
            )
        ).isEqualTo(1);

        Map<String, Object> usage = Map.of(
            "provider",
            provider,
            "model",
            model,
            "inputTokens",
            80,
            "outputTokens",
            20,
            "cacheReadTokens",
            0,
            "cacheWriteTokens",
            0,
            "latencyMs",
            1200
        );
        Resp settled = engine(
            HttpMethod.POST,
            job,
            "/budget/" + granted.get(0) + "/settle",
            WORKER,
            usage
        );
        assertThat(settled.status()).as(settled.raw()).isEqualTo(200);
        // Cost is computed by the server from the catalogue: 80 × $3 + 20 × $15 per million tokens = 540 micro-USD.
        assertThat(settled.body().path("costMicros").asLong()).isEqualTo(540);
        assertThat(
            engine(
                HttpMethod.POST,
                job,
                "/budget/" + granted.get(0) + "/settle",
                WORKER,
                usage
            ).status()
        ).isEqualTo(409);
        assertThat(
            count(
                "SELECT COUNT(*) FROM ai_usage WHERE job_id = ?",
                job.toString()
            )
        ).isEqualTo(1);

        // Released and settled reservations free the budget; settled usage (100 tokens) still counts:
        // 100 + 400 + 400 fits in 1000, a third 400 does not.
        assertThat(
            engine(
                HttpMethod.POST,
                job,
                "/budget/" + granted.get(1) + "/release",
                WORKER,
                Map.of()
            ).status()
        ).isEqualTo(204);
        assertThat(
            engine(
                HttpMethod.POST,
                job,
                "/budget/reserve",
                WORKER,
                reserve
            ).status()
        ).isEqualTo(200);
        assertThat(
            engine(
                HttpMethod.POST,
                job,
                "/budget/reserve",
                WORKER,
                reserve
            ).status()
        ).isEqualTo(200);
        assertThat(
            engine(
                HttpMethod.POST,
                job,
                "/budget/reserve",
                WORKER,
                reserve
            ).status()
        ).isEqualTo(409);
    }

    @Test
    void studioMaximumTokenBudgetCapsTheRunWithoutAPolicyBudget() {
        UUID project = createProject("runcap");
        upsertProvider(true);
        // No job or monthly budget in the policy: only the run's own maximum (Studio maxTokens) applies.
        UUID job = leasedJob(project, Map.of("maxTokens", 1000));
        Map<String, Object> reserve = Map.of(
            "provider",
            provider,
            "model",
            model,
            "promptTokens",
            100,
            "maxOutputTokens",
            300
        );
        assertThat(engine(HttpMethod.POST, job, "/budget/reserve", WORKER, reserve).status()).isEqualTo(200);
        assertThat(engine(HttpMethod.POST, job, "/budget/reserve", WORKER, reserve).status()).isEqualTo(200);
        Resp refused = engine(HttpMethod.POST, job, "/budget/reserve", WORKER, reserve);
        assertThat(refused.status()).as(refused.raw()).isEqualTo(409);
        assertThat(refused.body().path("code").asText()).isEqualTo("AI_BUDGET_EXHAUSTED");
        assertThat(refused.body().path("detail").asText()).contains("maximum token budget of the run (1000 tokens)");

        // A job without a cap is not limited by another job's cap.
        UUID uncapped = leasedJob(project);
        for (int i = 0; i < 3; i++) {
            assertThat(engine(HttpMethod.POST, uncapped, "/budget/reserve", WORKER, reserve).status()).isEqualTo(200);
        }
    }

    @Test
    void tasksArePersistedPerJobAndValidatedOutputsAreReusable() {
        UUID project = createProject("tasks");
        UUID job = leasedJob(project);
        Map<String, Object> task = new HashMap<>();
        task.put("agentType", "api-analysis");
        task.put("kind", "analysis");
        task.put("state", "SUCCEEDED");
        task.put("dependsOn", List.of("discovery"));
        task.put("inputHash", "a".repeat(64));
        task.put(
            "output",
            Map.of(
                "summary",
                "ok",
                "findings",
                List.of(),
                "testIdeas",
                List.of()
            )
        );
        task.put("attempt", 1);
        task.put("maxAttempts", 2);
        task.put("inputTokens", 10);
        task.put("outputTokens", 5);
        task.put("costMicros", 1);
        Resp saved = engine(
            HttpMethod.PUT,
            job,
            "/tasks/api-analysis",
            WORKER,
            task
        );
        assertThat(saved.status()).as(saved.raw()).isIn(200, 204);
        // Upsert, not duplicate.
        assertThat(
            engine(
                HttpMethod.PUT,
                job,
                "/tasks/api-analysis",
                WORKER,
                task
            ).status()
        ).isIn(200, 204);
        Resp list = engine(HttpMethod.GET, job, "/tasks", WORKER, null);
        assertThat(list.body()).hasSize(1);
        assertThat(
            list.body().get(0).path("dependsOn").get(0).asText()
        ).isEqualTo("discovery");

        Resp attempt = engine(
            HttpMethod.POST,
            job,
            "/tasks/api-analysis/attempts",
            WORKER,
            Map.of("attemptNumber", 1)
        );
        assertThat(attempt.status()).as(attempt.raw()).isEqualTo(200);
        assertThat(attempt.body().path("attemptId").asText()).isNotBlank();

        UUID other = leasedJob(project);
        Resp reuse = engine(
            HttpMethod.GET,
            other,
            "/reuse?agentType=api-analysis&inputHash=" + "a".repeat(64),
            WORKER,
            null
        );
        assertThat(reuse.status()).as(reuse.raw()).isEqualTo(200);
        assertThat(reuse.body().path("summary").asText()).isEqualTo("ok");
        assertThat(
            engine(
                HttpMethod.GET,
                other,
                "/reuse?agentType=api-analysis&inputHash=" + "b".repeat(64),
                WORKER,
                null
            ).status()
        ).isEqualTo(404);

        // Another project's job cannot reuse it.
        UUID foreign = leasedJob(createProject("tasks-x"));
        assertThat(
            engine(
                HttpMethod.GET,
                foreign,
                "/reuse?agentType=api-analysis&inputHash=" + "a".repeat(64),
                WORKER,
                null
            ).status()
        ).isEqualTo(404);
    }

    @Test
    void catalogueIsAdminOnlyAndPoliciesAreValidated() {
        String user = createActiveUser("ai-user");
        String token = login(user, passwords.get(user));
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/admin/ai/providers",
                token,
                null
            ).status()
        ).isEqualTo(403);
        Map<String, Object> p = Map.of("displayName", "x", "adapter", "OPENAI");
        assertThat(
            call(
                HttpMethod.PUT,
                "/api/v1/admin/ai/providers/it-evil",
                token,
                p
            ).status()
        ).isEqualTo(403);

        UUID project = createProject("policy");
        Map<String, Object> unknown = new HashMap<>();
        unknown.put("allowedProviders", List.of("no-such-provider"));
        unknown.put("fallbackEnabled", true);
        assertThat(
            call(
                HttpMethod.PUT,
                "/api/v1/projects/" + project + "/ai/policy",
                admin,
                unknown
            ).status()
        ).isEqualTo(400);
        Map<String, Object> noOrchestrator = new HashMap<>();
        noOrchestrator.put("allowedProviders", List.of());
        noOrchestrator.put("fallbackEnabled", false);
        noOrchestrator.put(
            "agentOverrides",
            Map.of("orchestrator", Map.of("enabled", false))
        );
        assertThat(
            call(
                HttpMethod.PUT,
                "/api/v1/projects/" + project + "/ai/policy",
                admin,
                noOrchestrator
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/projects/" + project + "/ai/policy",
                token,
                null
            ).status()
        ).isIn(403, 404);
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private Resp upsertProvider(boolean approved) {
        Map<String, Object> p = new HashMap<>();
        p.put("displayName", "IT provider");
        p.put("adapter", "ANTHROPIC");
        p.put("enabled", true);
        p.put("dataSharingApproved", approved);
        p.put("maxConcurrency", 4);
        return call(
            HttpMethod.PUT,
            "/api/v1/admin/ai/providers/" + provider,
            admin,
            p
        );
    }

    private UUID createApiKey(UUID project) {
        Map<String, Object> c = new HashMap<>();
        c.put("name", "AI key");
        c.put("kind", "API_KEY");
        c.put("provider", provider);
        c.put("secret", "sk-it-" + ItEnv.randomHex(16));
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/credentials",
            admin,
            c
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private UUID leasedJob(UUID project) {
        return leasedJob(project, Map.of());
    }

    private UUID leasedJob(UUID project, Map<String, Object> payload) {
        UUID id = jobs
            .submit(
                new SubmitJobRequest(
                    project,
                    "ai.orchestrate",
                    "ai",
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

    private List<String> providerKeys(JsonNode config) {
        List<String> keys = new ArrayList<>();
        config
            .path("providers")
            .forEach(p -> keys.add(p.path("providerKey").asText()));
        return keys;
    }

    private JsonNode providerEntry(JsonNode config) {
        for (JsonNode p : config.path("providers")) {
            if (provider.equals(p.path("providerKey").asText())) {
                return p;
            }
        }
        return null;
    }

    private Resp engine(
        HttpMethod method,
        UUID job,
        String path,
        String worker,
        Object body
    ) {
        return internal(
            method,
            "/internal/v1/ai/jobs/" + job + path,
            worker,
            body
        );
    }

    private Resp internal(
        HttpMethod method,
        String path,
        String worker,
        Object body
    ) {
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        if (worker != null) {
            h.add("X-Qai-Worker-Id", worker);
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

    private final Map<String, String> passwords = new HashMap<>();

    private String createActiveUser(String label) {
        String email = label + "-" + ItEnv.randomHex(4) + "@qai.test";
        Resp created = call(
            HttpMethod.POST,
            "/api/v1/users",
            admin,
            Map.of("email", email, "displayName", label)
        );
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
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
        passwords.put(email, pw);
        return email;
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
