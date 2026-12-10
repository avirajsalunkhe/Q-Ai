package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService.Actor;
import com.qai.contracts.ContractSchemas;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Phase 3 acceptance tests over HTTP against real MySQL and Redis: gap-free per-project event sequencing, the
 * authenticated SSE stream (ordering, Last-Event-ID replay, access revocation), project isolation, secret redaction,
 * capability-gated dispatch, AI Studio preflight/submission, the project job API and dashboard empty states.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ObservabilityIT {

    private static final String PUBLIC_URL = "http://93.184.215.14/";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
        registry.add("qai.events.stream.poll-interval", () -> "200ms");
        registry.add("qai.events.stream.access-recheck-interval", () -> "1s");
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ProjectEventLog eventLog;

    @Autowired
    JobService jobs;

    @Autowired
    TransactionTemplate tx;

    record Resp(int status, JsonNode body, String raw) {}

    record Sse(String event, String id, String data) {}

    private String admin;
    private final HttpClient client = HttpClient.newHttpClient();
    private final Map<String, String> passwords = new HashMap<>();

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
    }

    // --- event log ---------------------------------------------------------------------------------------------

    @Test
    void sequenceNumbersAreGapFreeAndUniqueUnderConcurrentAppends() throws Exception {
        UUID project = createProject("seq");
        int threads = 8;
        int perThread = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            futures.add(
                pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        int n = i;
                        tx.executeWithoutResult(s ->
                            eventLog.append(
                                info(project, "t" + thread + "-" + n)
                            )
                        );
                    }
                })
            );
        }
        for (Future<?> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();
        List<Long> seqs = jdbc.queryForList(
            "SELECT sequence_number FROM event_log WHERE project_id = ? ORDER BY sequence_number",
            Long.class,
            project.toString()
        );
        assertThat(seqs).hasSize(threads * perThread);
        for (int i = 0; i < seqs.size(); i++) {
            assertThat(seqs.get(i)).isEqualTo(i + 1L);
        }
    }

    @Test
    void historyPagesAreOrderedAndMatchTheContract() {
        UUID project = createProject("hist");
        for (int i = 1; i <= 7; i++) {
            appendInfo(project, "event-" + i);
        }
        Resp newest = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/events?limit=3",
            admin,
            null
        );
        assertThat(newest.status()).isEqualTo(200);
        assertThat(seqs(newest.body().path("items"))).containsExactly(
            5L,
            6L,
            7L
        );
        assertThat(newest.body().path("hasMore").asBoolean()).isTrue();
        assertThat(newest.body().path("latestSequence").asLong()).isEqualTo(7);
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema(
                    "platform-event.schema.json",
                    "EventPage"
                ),
                newest.body()
            )
        ).isEmpty();

        Resp older = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/events?limit=3&before=5",
            admin,
            null
        );
        assertThat(seqs(older.body().path("items"))).containsExactly(
            2L,
            3L,
            4L
        );
        Resp after = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/events?after=5",
            admin,
            null
        );
        assertThat(seqs(after.body().path("items"))).containsExactly(6L, 7L);
        assertThat(after.body().path("hasMore").asBoolean()).isFalse();
        Resp search = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/events?q=event-3",
            admin,
            null
        );
        assertThat(seqs(search.body().path("items"))).containsExactly(3L);

        ResponseEntity<String> export = http.exchange(
            "/api/v1/projects/" + project + "/events/export",
            HttpMethod.GET,
            entity(null, admin),
            String.class
        );
        assertThat(export.getStatusCode().value()).isEqualTo(200);
        assertThat(export.getBody().strip().split("\n")).hasSize(7);
        assertThat(export.getHeaders().getContentType().toString()).startsWith(
            "application/x-ndjson"
        );
    }

    // --- streaming ---------------------------------------------------------------------------------------------

    @Test
    void streamDeliversEventsInOrderAndResumesFromLastEventId() throws Exception {
        UUID project = createProject("stream");
        appendInfo(project, "before subscribe");
        long lastSeen;
        try (SseConnection s = open(project, admin, null)) {
            Sse ready = s.next("ready");
            assertThat(
                json.readTree(ready.data()).path("latestSequence").asLong()
            ).isEqualTo(1);
            for (int i = 0; i < 5; i++) {
                appendInfo(project, "live " + i);
            }
            List<Long> ids = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Sse e = s.next("platform-event");
                JsonNode event = json.readTree(e.data());
                assertThat(Long.parseLong(e.id())).isEqualTo(
                    event.path("sequenceNumber").asLong()
                );
                assertThat(
                    ContractSchemas.validate(
                        ContractSchemas.schema("platform-event.schema.json"),
                        event
                    )
                ).isEmpty();
                ids.add(Long.parseLong(e.id()));
            }
            assertThat(ids).containsExactly(2L, 3L, 4L, 5L, 6L);
            lastSeen = ids.get(ids.size() - 1);
        }
        // Missed while disconnected: replayed exactly once, in order, after reconnecting with Last-Event-ID.
        for (int i = 0; i < 3; i++) {
            appendInfo(project, "missed " + i);
        }
        try (SseConnection s = open(project, admin, String.valueOf(lastSeen))) {
            s.next("ready");
            List<Long> replay = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                replay.add(Long.parseLong(s.next("platform-event").id()));
            }
            assertThat(replay).containsExactly(7L, 8L, 9L);
            appendInfo(project, "after replay");
            assertThat(s.next("platform-event").id()).isEqualTo("10");
            assertThat(
                s.poll(Duration.ofMillis(800), "platform-event")
            ).isNull(); // no duplicates
        }
    }

    @Test
    void streamEndsWhenMembershipIsRevoked() throws Exception {
        UUID project = createProject("revoke");
        String email = createActiveUser("revoked");
        addMember(project, userId(email), "VIEWER");
        String token = login(email, passwords.get(email));
        try (SseConnection s = open(project, token, null)) {
            s.next("ready");
            assertThat(
                call(
                    HttpMethod.DELETE,
                    "/api/v1/projects/" + project + "/members/" + userId(email),
                    admin,
                    null
                ).status()
            ).isIn(200, 204);
            Sse revoked = s.next("revoked");
            assertThat(revoked.data()).contains("access_revoked");
        }
    }

    // --- isolation and redaction -------------------------------------------------------------------------------

    @Test
    void projectsAreIsolatedAndAnonymousCallsRejected() throws Exception {
        UUID mine = createProject("iso-a");
        UUID other = createProject("iso-b");
        String email = createActiveUser("outsider");
        addMember(other, userId(email), "QA_ENGINEER");
        String outsider = login(email, passwords.get(email));
        appendInfo(mine, "private event");

        for (String path : List.of(
            "/events",
            "/events/export",
            "/jobs",
            "/studio/options",
            "/modules/tree",
            "/agents/monitor",
            "/test-cases",
            "/execution-runs"
        )) {
            assertThat(
                call(
                    HttpMethod.GET,
                    "/api/v1/projects/" + mine + path,
                    outsider,
                    null
                ).status()
            )
                .as(path)
                .isEqualTo(404);
            assertThat(
                call(
                    HttpMethod.GET,
                    "/api/v1/projects/" + mine + path,
                    null,
                    null
                ).status()
            )
                .as(path)
                .isEqualTo(401);
        }
        HttpResponse<String> stream = client.send(
            HttpRequest.newBuilder(
                URI.create(
                    base() + "/api/v1/projects/" + mine + "/events/stream"
                )
            )
                .header("Authorization", "Bearer " + outsider)
                .timeout(Duration.ofSeconds(10))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertThat(stream.statusCode()).isEqualTo(404);
        assertThat(
            call(
                HttpMethod.GET,
                "/api/v1/dashboard/overview?projectId=" + mine,
                outsider,
                null
            ).status()
        ).isEqualTo(404);
        Resp overview = call(
            HttpMethod.GET,
            "/api/v1/dashboard/overview",
            outsider,
            null
        );
        assertThat(overview.status()).isEqualTo(200);
        assertThat(overview.raw())
            .doesNotContain(mine.toString())
            .doesNotContain("private event")
            .contains(other.toString());
    }

    @Test
    void workerEventsAreSanitizedAndOnlyAcceptedFromTheLeaseHolder() {
        UUID project = createProject("redact");
        UUID jobId = jobs
            .submit(
                new SubmitJobRequest(
                    project,
                    "system.echo",
                    "ai",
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
        HttpHeaders internal = internalHeaders();
        assertThat(
            http
                .exchange(
                    "/internal/v1/jobs/" + jobId + "/lease",
                    HttpMethod.POST,
                    new HttpEntity<>(
                        Map.of("workerId", "it-worker-1", "leaseSeconds", 60),
                        internal
                    ),
                    String.class
                )
                .getStatusCode()
                .value()
        ).isEqualTo(200);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("password", "hunter2-secret");
        metadata.put(
            "headers",
            Map.of("authorization", "Bearer abcdefghijklmnopqrst")
        );
        metadata.put(
            "url",
            "https://user:pa55word@shop.test/cart?token=tok-987654321&page=2"
        );
        metadata.put("totalTokens", 321);
        Map<String, Object> event = Map.of(
            "eventType",
            "exploration.page_visited",
            "stage",
            "EXPLORATION",
            "severity",
            "INFO",
            "message",
            "Visited cart with api_key=sk-THISISASECRETKEY123 ok",
            "progressPercent",
            40,
            "metadata",
            metadata
        );
        ResponseEntity<String> other = http.exchange(
            "/internal/v1/jobs/" + jobId + "/events",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of("workerId", "it-worker-2", "events", List.of(event)),
                internal
            ),
            String.class
        );
        assertThat(other.getStatusCode().value()).isEqualTo(409);
        ResponseEntity<String> ok = http.exchange(
            "/internal/v1/jobs/" + jobId + "/events",
            HttpMethod.POST,
            new HttpEntity<>(
                Map.of("workerId", "it-worker-1", "events", List.of(event)),
                internal
            ),
            String.class
        );
        assertThat(ok.getStatusCode().value()).as(ok.getBody()).isEqualTo(200);

        Resp history = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/events?q=cart",
            admin,
            null
        );
        assertThat(history.raw())
            .doesNotContain("hunter2-secret")
            .doesNotContain("abcdefghijklmnopqrst")
            .doesNotContain("pa55word")
            .doesNotContain("tok-987654321")
            .doesNotContain("THISISASECRETKEY123")
            .contains("[REDACTED]");
        JsonNode stored = history.body().path("items").get(0);
        assertThat(stored.path("jobId").asText()).isEqualTo(jobId.toString());
        assertThat(stored.path("agentId").asText()).isEqualTo("it-worker-1");
        assertThat(
            stored.path("metadata").path("totalTokens").asInt()
        ).isEqualTo(321);
        assertThat(stored.path("progressPercent").asInt()).isEqualTo(40);
    }

    // --- studio, gated dispatch, job API -----------------------------------------------------------------------

    @Test
    void studioRecordsAQueuedJobThatWaitsForACapableWorker() {
        UUID project = createProject("studio");
        UUID env = createEnvironment(project);
        // An automation worker is registered, but it cannot run exploration.run.
        HttpHeaders internal = internalHeaders();
        assertThat(
            http
                .exchange(
                    "/internal/v1/workers/heartbeat",
                    HttpMethod.POST,
                    new HttpEntity<>(
                        Map.of(
                            "workerId",
                            "it-automation-" + suffix(),
                            "service",
                            "automation-engine",
                            "queues",
                            List.of("automation"),
                            "concurrency",
                            1,
                            "activeJobs",
                            0,
                            "version",
                            "it",
                            "jobTypes",
                            List.of("automation.browser-check", "system.echo")
                        ),
                        internal
                    ),
                    String.class
                )
                .getStatusCode()
                .is2xxSuccessful()
        ).isTrue();

        Map<String, Object> request = studioRequest(
            env,
            "anthropic",
            "READ_ONLY"
        );
        Resp noProvider = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/studio/preflight",
            admin,
            request
        );
        assertThat(noProvider.status()).isEqualTo(200);
        assertThat(noProvider.body().path("ok").asBoolean()).isFalse();
        assertThat(check(noProvider.body(), "ai_provider")).isEqualTo("FAIL");
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + project + "/studio/requests",
                admin,
                request
            ).status()
        ).isEqualTo(400);

        Resp cred = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/credentials",
            admin,
            Map.of(
                "name",
                "anthropic-key",
                "kind",
                "API_KEY",
                "provider",
                "anthropic",
                "secret",
                "it-secret-" + ItEnv.randomHex(12)
            )
        );
        assertThat(cred.status()).as(cred.raw()).isEqualTo(201);

        Resp mutation = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/studio/preflight",
            admin,
            studioRequest(env, "anthropic", "MUTATION")
        );
        assertThat(check(mutation.body(), "mutation")).isEqualTo("FAIL");

        Resp preflight = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/studio/preflight",
            admin,
            request
        );
        assertThat(preflight.body().path("ok").asBoolean())
            .as(preflight.raw())
            .isTrue();
        assertThat(check(preflight.body(), "worker")).isEqualTo("WARN");
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("studio.schema.json", "PreflightResult"),
                preflight.body()
            )
        ).isEmpty();

        Resp options = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/studio/options",
            admin,
            null
        );
        assertThat(options.body().path("providers").toString()).isEqualTo(
            "[\"anthropic\"]"
        );
        assertThat(
            options.body().path("explorationWorkerAvailable").asBoolean()
        ).isFalse();
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("studio.schema.json", "StudioOptions"),
                options.body()
            )
        ).isEmpty();
        assertThat(options.raw()).doesNotContain("it-secret-");

        String key = "studio-" + ItEnv.randomHex(8);
        Resp submitted = callWithKey(
            "/api/v1/projects/" + project + "/studio/requests",
            request,
            key
        );
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(201);
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema(
                    "studio.schema.json",
                    "StudioSubmission"
                ),
                submitted.body()
            )
        ).isEmpty();
        JsonNode job = submitted.body().path("job");
        String jobId = job.path("job").path("id").asText();
        assertThat(job.path("job").path("state").asText()).isEqualTo("QUEUED");
        assertThat(job.path("job").path("type").asText()).isEqualTo(
            "exploration.run"
        );
        assertThat(job.path("workerAvailable").asBoolean()).isFalse();
        // Retrying with the same key returns the same job and does not record a second request.
        assertThat(
            callWithKey(
                "/api/v1/projects/" + project + "/studio/requests",
                request,
                key
            )
                .body()
                .path("job")
                .path("job")
                .path("id")
                .asText()
        ).isEqualTo(jobId);
        assertThat(
            count("SELECT COUNT(*) FROM exploration_jobs WHERE id = ?", jobId)
        ).isEqualTo(1);
        // Held: no dispatch message, and Live Logs says why.
        assertThat(
            count(
                "SELECT COUNT(*) FROM outbox_events WHERE message_type = 'job.dispatch' AND aggregate_id = ?",
                jobId
            )
        ).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE job_id = ? AND event_type = 'job.awaiting_worker'",
                jobId
            )
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE job_id = ? AND event_type = 'studio.request_submitted'",
                jobId
            )
        ).isEqualTo(1);

        // Viewer can see exploration jobs (if permitted) but never control them.
        String email = createActiveUser("viewer");
        addMember(project, userId(email), "VIEWER");
        String viewer = login(email, passwords.get(email));
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + project + "/jobs/" + jobId + "/cancel",
                viewer,
                null
            ).status()
        ).isEqualTo(403);
        assertThat(
            call(
                HttpMethod.POST,
                "/api/v1/projects/" + project + "/studio/requests",
                viewer,
                request
            ).status()
        ).isEqualTo(403);

        Resp paused = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/jobs/" + jobId + "/pause",
            admin,
            null
        );
        assertThat(paused.body().path("job").path("state").asText())
            .as(paused.raw())
            .isEqualTo("PAUSED");
        Resp resumed = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/jobs/" + jobId + "/resume",
            admin,
            null
        );
        assertThat(resumed.body().path("job").path("state").asText()).isEqualTo(
            "QUEUED"
        );
        Resp cancelled = call(
            HttpMethod.POST,
            "/api/v1/projects/" + project + "/jobs/" + jobId + "/cancel",
            admin,
            null
        );
        assertThat(
            cancelled.body().path("job").path("state").asText()
        ).isEqualTo("CANCELLED");
        assertThat(
            count(
                "SELECT COUNT(*) FROM event_log WHERE job_id = ? AND event_type = 'job.state_changed'",
                jobId
            )
        ).isEqualTo(3);
        assertThat(
            count(
                "SELECT COUNT(*) FROM outbox_events WHERE message_type = 'job.dispatch' AND aggregate_id = ?",
                jobId
            )
        ).isZero();

        Resp list = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/jobs?family=exploration",
            admin,
            null
        );
        assertThat(list.body().path("total").asLong()).isEqualTo(1);
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("listing.schema.json", "ProjectJob"),
                list.body().path("items").get(0)
            )
        ).isEmpty();

        Resp monitor = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/agents/monitor",
            admin,
            null
        );
        assertThat(monitor.status()).isEqualTo(200);
        assertThat(monitor.body().path("unavailable").size()).isPositive();
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("dashboard.schema.json", "AgentMonitor"),
                monitor.body()
            )
        ).isEmpty();
    }

    // --- dashboard ---------------------------------------------------------------------------------------------

    @Test
    void emptyProjectShowsZerosNotFabricatedNumbers() {
        UUID project = createProject("empty");
        Resp overview = call(
            HttpMethod.GET,
            "/api/v1/dashboard/overview?projectId=" + project,
            admin,
            null
        );
        assertThat(overview.status()).isEqualTo(200);
        JsonNode o = overview.body();
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("dashboard.schema.json"),
                o
            )
        ).isEmpty();
        assertThat(o.path("projects").path("total").asLong()).isEqualTo(1);
        assertThat(o.path("modules").path("total").asLong()).isZero();
        assertThat(o.path("testCases").path("total").asLong()).isZero();
        assertThat(o.path("testCases").path("byCategory").size()).isZero();
        assertThat(o.path("scripts").path("published").asLong()).isZero();
        assertThat(o.path("results").path("total").asLong()).isZero();
        assertThat(o.path("browsers").size()).isZero();
        assertThat(o.path("aiUsage").path("totalTokens").asLong()).isZero();
        assertThat(o.path("restricted").size()).isZero();

        Resp tree = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/modules/tree",
            admin,
            null
        );
        assertThat(tree.body().path("modules").size()).isZero();
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("dashboard.schema.json", "ModuleTree"),
                tree.body()
            )
        ).isEmpty();
        Resp trends = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/analytics/trends?days=7",
            admin,
            null
        );
        assertThat(trends.body().path("days").size()).isEqualTo(7);
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("dashboard.schema.json", "Trends"),
                trends.body()
            )
        ).isEmpty();
        for (String path : List.of(
            "/test-cases",
            "/test-scripts",
            "/repository/manifests",
            "/execution-runs",
            "/schedules",
            "/pages"
        )) {
            Resp r = call(
                HttpMethod.GET,
                "/api/v1/projects/" + project + path,
                admin,
                null
            );
            assertThat(r.status()).as(path).isEqualTo(200);
            assertThat(r.body().path("total").asLong()).as(path).isZero();
        }
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    /** A live SSE connection read on a background thread; events are queued in arrival order. */
    private final class SseConnection implements AutoCloseable {

        final LinkedBlockingQueue<Sse> events = new LinkedBlockingQueue<>();
        final Stream<String> lines;
        final Thread reader;

        SseConnection(HttpResponse<Stream<String>> response) {
            this.lines = response.body();
            this.reader = Thread.ofVirtual().start(() -> {
                String event = null;
                String id = null;
                StringBuilder data = new StringBuilder();
                for (String line : (Iterable<String>) lines::iterator) {
                    if (line.isEmpty()) {
                        if (event != null || data.length() > 0) {
                            events.add(
                                new Sse(
                                    event == null ? "message" : event,
                                    id,
                                    data.toString()
                                )
                            );
                        }
                        event = null;
                        id = null;
                        data.setLength(0);
                    } else if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("id:")) {
                        id = line.substring(3).trim();
                    } else if (line.startsWith("data:")) {
                        if (data.length() > 0) data.append('\n');
                        data.append(line.substring(5).stripLeading());
                    }
                }
            });
        }

        Sse next(String name) throws InterruptedException {
            Sse e = poll(Duration.ofSeconds(15), name);
            assertThat(e)
                .as("expected SSE event " + name)
                .isNotNull();
            return e;
        }

        Sse poll(Duration timeout, String name) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                Sse e = events.poll(
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000),
                    TimeUnit.MILLISECONDS
                );
                if (e != null && e.event().equals(name)) {
                    return e;
                }
            }
            return null;
        }

        @Override
        public void close() {
            lines.close();
            reader.interrupt();
        }
    }

    private SseConnection open(UUID project, String token, String lastEventId)
        throws IOException, InterruptedException
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(
            URI.create(
                base() + "/api/v1/projects/" + project + "/events/stream"
            )
        )
            .header("Authorization", "Bearer " + token)
            .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            b.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<Stream<String>> r = client.send(
            b.build(),
            HttpResponse.BodyHandlers.ofLines()
        );
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(
            r.headers().firstValue("Content-Type").orElse("")
        ).startsWith("text/event-stream");
        return new SseConnection(r);
    }

    private static EventDraft info(UUID project, String message) {
        return EventDraft.of(
            "it.test_event",
            project,
            EventStage.SYSTEM,
            EventSeverity.INFO,
            message
        );
    }

    private void appendInfo(UUID project, String message) {
        tx.executeWithoutResult(s -> eventLog.append(info(project, message)));
    }

    private static List<Long> seqs(JsonNode items) {
        List<Long> out = new ArrayList<>();
        items.forEach(i -> out.add(i.path("sequenceNumber").asLong()));
        return out;
    }

    private static String check(JsonNode preflight, String id) {
        for (JsonNode c : preflight.path("checks")) {
            if (id.equals(c.path("id").asText())) {
                return c.path("status").asText();
            }
        }
        return "MISSING";
    }

    private static Map<String, Object> studioRequest(
        UUID env,
        String provider,
        String mode
    ) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("environmentId", env.toString());
        r.put("url", PUBLIC_URL);
        r.put("moduleName", "Checkout");
        r.put("categories", List.of("FUNCTIONAL", "SMOKE"));
        r.put("explorationDepth", 2);
        r.put("provider", provider);
        r.put("model", "claude-sonnet-5-5");
        r.put("maxTokens", 200000);
        r.put("browsers", List.of("CHROMIUM"));
        r.put("mode", mode);
        return r;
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
                PUBLIC_URL
            )
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private UUID createProject(String label) {
        String key = label + "-" + suffix();
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects",
            admin,
            Map.of("key", key, "name", key)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private String createActiveUser(String label) {
        String email = label + "-" + suffix() + "@qai.test";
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

    private UUID userId(String email) {
        return UUID.fromString(
            jdbc.queryForObject(
                "SELECT id FROM users WHERE email = ?",
                String.class,
                email
            )
        );
    }

    private void addMember(UUID project, UUID user, String role) {
        Resp r = call(
            HttpMethod.PUT,
            "/api/v1/projects/" + project + "/members/" + user,
            admin,
            Map.of("role", role)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
    }

    private String login(String email, String password) {
        ResponseEntity<String> r = http.postForEntity(
            "/api/v1/auth/login",
            entity(Map.of("email", email, "password", password), null),
            String.class
        );
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return parse(r.getBody()).path("accessToken").asText();
    }

    private long count(String sql, Object arg) {
        Long n = jdbc.queryForObject(sql, Long.class, arg);
        return n == null ? 0 : n;
    }

    private HttpHeaders internalHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.add("X-Qai-Internal-Token", ItEnv.INTERNAL_TOKEN);
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    private Resp callWithKey(String path, Object body, String key) {
        HttpEntity<Object> base = entity(body, admin);
        HttpHeaders h = new HttpHeaders();
        h.putAll(base.getHeaders());
        h.add("Idempotency-Key", key);
        ResponseEntity<String> r = http.exchange(
            path,
            HttpMethod.POST,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody()
        );
    }

    private Resp call(
        HttpMethod method,
        String path,
        String token,
        Object body
    ) {
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            entity(body, token),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody()
        );
    }

    private static HttpEntity<Object> entity(Object body, String token) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            h.setBearerAuth(token);
        }
        return new HttpEntity<>(body, h);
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

    private String base() {
        return "http://localhost:" + port;
    }

    private static String suffix() {
        return ItEnv.randomHex(4);
    }
}
