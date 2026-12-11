package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.events.EventDraft;
import com.qai.contracts.ContractSchemas;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.notifications.NotificationDispatcher;
import com.qai.scheduling.ScheduleService;
import com.sun.net.httpserver.HttpServer;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Phase 10 acceptance tests against real MySQL and Redis: signed webhook notifications delivered to a real HTTP
 * receiver (bound to a private IPv4 of this machine, approved through the network allowlist; skipped when the machine
 * has none, since loopback is never allowed), retries and dead letters, the in-app inbox, CI callbacks, schedule kinds,
 * one-time schedules, the missed-occurrence policy, pause/resume, and the analytics insights.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProductionReadinessIT {

    private static final String APP = "http://93.184.215.14";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
        // The test drives every sweep itself.
        registry.add("qai.notifications.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.schedules.tick-initial-delay", () -> "PT1H");
        registry.add("qai.notifications.retention-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.reconcile-initial-delay", () -> "PT1H");
    }

    record Received(
        String path,
        Map<String, List<String>> headers,
        String body
    ) {}

    record Resp(int status, JsonNode body, String raw) {}

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    NotificationDispatcher dispatcher;

    @Autowired
    ScheduleService schedules;

    @Autowired
    ProjectEventLog events;

    @Autowired
    PlatformTransactionManager transactions;

    private String admin;
    private HttpServer receiver;
    private String receiverBase;
    private String allowlistId;
    private final List<Received> received = new CopyOnWriteArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        admin = login();
        String ip = privateIpv4();
        if (ip == null) return;
        receiver = HttpServer.create(
            new InetSocketAddress(InetAddress.getByName(ip), 0),
            0
        );
        receiver.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            received.add(
                new Received(
                    path,
                    Map.copyOf(exchange.getRequestHeaders()),
                    new String(body, StandardCharsets.UTF_8)
                )
            );
            exchange.sendResponseHeaders(
                path.startsWith("/fail") ? 500 : 204,
                -1
            );
            exchange.close();
        });
        receiver.start();
        receiverBase = "http://" + ip + ":" + receiver.getAddress().getPort();
        Resp entry = call(
            HttpMethod.POST,
            "/api/v1/admin/network-allowlist",
            Map.of(
                "kind",
                "CIDR",
                "value",
                ip + "/32",
                "description",
                "IT webhook receiver"
            )
        );
        assertThat(entry.status()).as(entry.raw()).isEqualTo(201);
        allowlistId = entry.body().path("id").asText();
    }

    @AfterAll
    void tearDown() {
        if (receiver != null) receiver.stop(0);
        if (allowlistId != null) call(
            HttpMethod.DELETE,
            "/api/v1/admin/network-allowlist/" + allowlistId,
            null
        );
    }

    @Test
    void notableEventsBecomeSignedWebhooksAndInAppNotifications() throws Exception {
        Assumptions.assumeTrue(
            receiver != null,
            "No private IPv4 on this machine (loopback is never allowed)"
        );
        UUID project = createProject("ntf");

        // Loopback targets are rejected by the network policy; topics are validated.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/notifications/channels",
                channel("bad", "http://127.0.0.1:9/x", List.of("JOB_FAILED"))
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/notifications/channels",
                channel("bad", receiverBase + "/x", List.of("NOPE"))
            ).status()
        ).isEqualTo(400);

        Resp created = call(
            HttpMethod.POST,
            base(project) + "/notifications/channels",
            channel(
                "ops",
                receiverBase + "/hook",
                List.of("TESTS_FAILED", "EXECUTION_COMPLETED")
            )
        );
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        assertContract("notification.schema.json", "NotificationChannelCreated", created.body());
        String secret = created.body().path("signingSecret").asText();
        UUID channelId = UUID.fromString(
            created.body().path("channel").path("id").asText()
        );
        assertThat(secret).isNotBlank();
        Resp listed = call(
            HttpMethod.GET,
            base(project) + "/notifications/channels",
            null
        );
        assertThat(listed.raw()).doesNotContain(secret);
        for (JsonNode c : listed.body()) assertContract("notification.schema.json", "NotificationChannel", c);
        Resp failing = call(
            HttpMethod.POST,
            base(project) + "/notifications/channels",
            channel("broken", receiverBase + "/fail", List.of("JOB_FAILED"))
        );
        assertThat(failing.status()).as(failing.raw()).isEqualTo(201);

        // The first ingestion only places the cursor: history is not replayed as notifications.
        append(
            project,
            "execution.finished",
            Map.of("state", "COMPLETED", "counts", Map.of("failed", 3)),
            null
        );
        assertThat(dispatcher.ingest(project)).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM project_notifications WHERE project_id = ?",
                project
            )
        ).isZero();

        // A finished scheduled run with failures: one notification, one delivery to the matching channel.
        UUID runId = UUID.randomUUID();
        append(
            project,
            "execution.finished",
            Map.of(
                "state",
                "COMPLETED",
                "counts",
                Map.of("passed", 4, "failed", 1),
                "trigger",
                "SCHEDULE"
            ),
            runId
        );
        append(project, "job.state_changed", Map.of("to", "RUNNING"), null);
        assertThat(dispatcher.ingest(project)).isEqualTo(1);
        assertThat(dispatcher.ingest(project)).isZero();
        assertThat(
            count(
                "SELECT COUNT(*) FROM notification_deliveries WHERE project_id = ?",
                project
            )
        ).isEqualTo(1);
        assertThat(dispatcher.deliver()).isEqualTo(1);

        Received hook = received
            .stream()
            .filter(r -> r.path().equals("/hook"))
            .findFirst()
            .orElseThrow();
        long ts = Long.parseLong(header(hook, "X-qai-timestamp"));
        assertThat(header(hook, "X-qai-signature")).isEqualTo(
            "sha256=" +
                NotificationDispatcher.sign(
                    secret,
                    ts,
                    hook.body().getBytes(StandardCharsets.UTF_8)
                )
        );
        assertThat(header(hook, "X-qai-topic")).isEqualTo("TESTS_FAILED");
        JsonNode payload = json.readTree(hook.body());
        assertThat(payload.path("topics").toString()).contains(
            "TESTS_FAILED",
            "EXECUTION_COMPLETED",
            "SCHEDULED_RESULT"
        );
        assertThat(payload.path("event").path("runId").asText()).isEqualTo(
            runId.toString()
        );
        assertThat(
            payload
                .path("event")
                .path("metadata")
                .path("counts")
                .path("passed")
                .asInt()
        ).isEqualTo(4);

        Resp inbox = call(
            HttpMethod.GET,
            base(project) + "/notifications/inbox",
            null
        );
        assertThat(inbox.body().path("unread").asLong()).isEqualTo(1);
        assertContract("notification.schema.json", "NotificationInbox", inbox.body());
        assertThat(
            inbox.body().path("items").get(0).path("topic").asText()
        ).isEqualTo("TESTS_FAILED");
        long seq = inbox
            .body()
            .path("items")
            .get(0)
            .path("sequenceNumber")
            .asLong();
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/notifications/inbox/read",
                Map.of("upTo", seq)
            )
                .body()
                .path("unread")
                .asLong()
        ).isZero();

        // A failing receiver: retried with backoff, then dead-lettered; a person can replay it.
        append(
            project,
            "job.state_changed",
            Map.of("to", "FAILED", "errorCode", "AI_BUDGET_EXHAUSTED"),
            null
        );
        assertThat(dispatcher.ingest(project)).isEqualTo(1);
        jdbc.update(
            "UPDATE notification_deliveries SET max_attempts = 2 WHERE project_id = ? AND topic = 'JOB_FAILED'",
            project.toString()
        );
        assertThat(dispatcher.deliver()).isZero();
        assertThat(deliveryState(project, "JOB_FAILED")).isEqualTo("RETRYING");
        jdbc.update(
            "UPDATE notification_deliveries SET next_attempt_at = ? WHERE project_id = ?",
            Timestamp.from(Instant.now().minusSeconds(1)),
            project.toString()
        );
        assertThat(dispatcher.deliver()).isZero();
        assertThat(deliveryState(project, "JOB_FAILED")).isEqualTo("DEAD");
        String dead = jdbc.queryForObject(
            "SELECT id FROM notification_deliveries WHERE project_id = ? AND topic = 'JOB_FAILED'",
            String.class,
            project.toString()
        );
        JsonNode replayed = call(
            HttpMethod.POST,
            base(project) + "/notifications/deliveries/" + dead + "/retry",
            null
        ).body();
        assertContract("notification.schema.json", "NotificationDelivery", replayed);
        assertThat(replayed.path("state").asText()).isEqualTo("PENDING");
        assertThat(
            call(
                HttpMethod.GET,
                base(project) + "/notifications/channels",
                null
            ).raw()
        ).contains("HTTP 500");
        // A job that failed on its budget is JOB_FAILED only: BUDGET_EXHAUSTED comes once per job from the budget
        // service's own budget.exhausted event (AiOrchestrationIT), so it is never announced twice.
        assertThat(
            count(
                "SELECT COUNT(*) FROM project_notifications WHERE project_id = ? AND topic = 'JOB_FAILED' " +
                    "AND title = 'Job failed: AI budget exhausted'",
                project
            )
        ).isEqualTo(1);
        assertThat(
            count(
                "SELECT COUNT(*) FROM project_notifications WHERE project_id = ? AND topic = 'BUDGET_EXHAUSTED'",
                project
            )
        ).isZero();

        // Test delivery and secret rotation.
        Resp rotated = call(
            HttpMethod.POST,
            base(project) +
                "/notifications/channels/" +
                channelId +
                "/rotate-secret",
            null
        );
        String newSecret = rotated.body().path("signingSecret").asText();
        assertThat(newSecret).isNotEqualTo(secret);
        assertThat(
            call(
                HttpMethod.POST,
                base(project) +
                    "/notifications/channels/" +
                    channelId +
                    "/test",
                null
            ).status()
        ).isEqualTo(202);
        dispatcher.deliver();
        Received test = received
            .stream()
            .filter(r -> "TEST".equals(headerOrNull(r, "X-qai-topic")))
            .findFirst()
            .orElseThrow();
        long testTs = Long.parseLong(header(test, "X-qai-timestamp"));
        assertThat(header(test, "X-qai-signature")).isEqualTo(
            "sha256=" +
                NotificationDispatcher.sign(
                    newSecret,
                    testTs,
                    test.body().getBytes(StandardCharsets.UTF_8)
                )
        );

        // CI callback: signed with the SHA-256 (hex) of the CI token, delivered once when the run finishes.
        UUID ciRun = UUID.randomUUID();
        String token = "qci_it_" + ItEnv.randomHex(8);
        dispatcher.registerCiCallback(
            project,
            ciRun,
            UUID.randomUUID(),
            token,
            receiverBase + "/ci"
        );
        append(
            project,
            "execution.finished",
            Map.of("state", "COMPLETED", "counts", Map.of("passed", 2)),
            ciRun
        );
        dispatcher.ingest(project);
        dispatcher.deliver();
        Received cb = received
            .stream()
            .filter(r -> r.path().equals("/ci"))
            .findFirst()
            .orElseThrow();
        long cbTs = Long.parseLong(header(cb, "X-qai-timestamp"));
        assertThat(header(cb, "X-qai-signature")).isEqualTo(
            "sha256=" +
                NotificationDispatcher.sign(
                    sha256(token),
                    cbTs,
                    cb.body().getBytes(StandardCharsets.UTF_8)
                )
        );
        assertThat(
            count(
                "SELECT COUNT(*) FROM ci_callbacks WHERE run_id = ? AND queued_at IS NOT NULL",
                ciRun
            )
        ).isEqualTo(1);

        // Retention: finished deliveries and old in-app notifications expire; pending ones stay.
        jdbc.update(
            "UPDATE notification_deliveries SET created_at = ? WHERE project_id = ? AND state = 'DELIVERED'",
            Timestamp.from(Instant.now().minus(40, ChronoUnit.DAYS)),
            project.toString()
        );
        long delivered = count(
            "SELECT COUNT(*) FROM notification_deliveries WHERE project_id = ? AND state = 'DELIVERED'",
            project
        );
        assertThat(delivered).isPositive();
        assertThat(dispatcher.purge(30, 90)).isGreaterThanOrEqualTo((int) delivered);
        assertThat(
            count(
                "SELECT COUNT(*) FROM notification_deliveries WHERE project_id = ? AND state = 'DELIVERED'",
                project
            )
        ).isZero();
        assertThat(
            count("SELECT COUNT(*) FROM project_notifications WHERE project_id = ?", project)
        ).isPositive();

        // Deleting a channel removes its deliveries.
        assertThat(
            call(
                HttpMethod.DELETE,
                base(project) + "/notifications/channels/" + channelId,
                null
            ).status()
        ).isEqualTo(204);
        assertThat(
            count(
                "SELECT COUNT(*) FROM notification_deliveries WHERE channel_id = ?",
                channelId
            )
        ).isZero();
    }

    @Test
    void schedulesCoverKindsOneTimeRunsMissedOccurrencesAndPause() {
        UUID project = createProject("sch");
        UUID env = createEnvironment(project);
        Map<String, Object> exploration = Map.of(
            "environmentId",
            env.toString(),
            "url",
            APP + "/",
            "maxPages",
            3
        );

        // Validation: either cron or runAt; EXPLORATION needs its request.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/schedules",
                Map.of(
                    "name",
                    "x",
                    "environmentId",
                    env.toString(),
                    "kind",
                    "EXPLORATION"
                )
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/schedules",
                Map.of(
                    "name",
                    "x",
                    "environmentId",
                    env.toString(),
                    "kind",
                    "EXPLORATION",
                    "cronExpression",
                    "0 3 * * *",
                    "runAt",
                    Instant.now().plus(1, ChronoUnit.DAYS).toString(),
                    "exploration",
                    exploration
                )
            ).status()
        ).isEqualTo(400);

        // Recurring re-exploration: a due occurrence starts exactly one discovery job.
        Resp nightly = call(
            HttpMethod.POST,
            base(project) + "/schedules",
            Map.of(
                "name",
                "nightly",
                "environmentId",
                env.toString(),
                "kind",
                "EXPLORATION",
                "cronExpression",
                "0 3 * * *",
                "timezone",
                "Asia/Kolkata",
                "exploration",
                exploration
            )
        );
        assertThat(nightly.status()).as(nightly.raw()).isEqualTo(201);
        assertContract("execution.schema.json", "ScheduleView", nightly.body());
        assertThat(
            nightly.body().path("exploration").path("url").asText()
        ).isEqualTo(APP + "/");
        String nightlyId = nightly.body().path("id").asText();
        due(nightlyId, Instant.now().minusSeconds(60));
        long before = discoveryJobs(project);
        assertThat(schedules.tick()).isEqualTo(1);
        assertThat(schedules.tick()).isZero();
        assertThat(discoveryJobs(project)).isEqualTo(before + 1);
        JsonNode view = call(
            HttpMethod.GET,
            base(project) + "/schedules/" + nightlyId,
            null
        ).body();
        assertThat(view.path("lastRunId").asText()).isNotBlank();
        assertThat(absent(view.path("lastError"))).isTrue();
        // The scheduled exploration's terminal state is a SCHEDULED_RESULT (cancelled here: no worker runs in ITs).
        dispatcher.ingest(project); // the first ingestion only places the project's cursor
        Resp cancelled = call(
            HttpMethod.POST,
            base(project) +
                "/jobs/" +
                view.path("lastRunId").asText() +
                "/cancel",
            null
        );
        assertThat(cancelled.status()).as(cancelled.raw()).isEqualTo(200);
        dispatcher.ingest(project);
        assertThat(
            count(
                "SELECT COUNT(*) FROM project_notifications WHERE project_id = ? AND topic = 'SCHEDULED_RESULT' " +
                    "AND title = 'Scheduled exploration finished (cancelled)'",
                project
            )
        ).isEqualTo(1);
        assertThat(Instant.parse(view.path("nextRunAt").asText())).isAfter(
            Instant.now()
        );

        // Missed occurrence with SKIP: nothing starts, the miss is counted, the next occurrence is in the future.
        Resp skip = call(
            HttpMethod.POST,
            base(project) + "/schedules",
            Map.of(
                "name",
                "skipper",
                "environmentId",
                env.toString(),
                "kind",
                "EXPLORATION",
                "cronExpression",
                "0 4 * * *",
                "missedPolicy",
                "SKIP",
                "exploration",
                exploration
            )
        );
        String skipId = skip.body().path("id").asText();
        due(skipId, Instant.now().minus(2, ChronoUnit.HOURS));
        before = discoveryJobs(project);
        assertThat(schedules.tick()).isZero();
        assertThat(discoveryJobs(project)).isEqualTo(before);
        JsonNode skipped = call(
            HttpMethod.GET,
            base(project) + "/schedules/" + skipId,
            null
        ).body();
        assertThat(skipped.path("missedCount").asInt()).isEqualTo(1);
        assertThat(Instant.parse(skipped.path("nextRunAt").asText())).isAfter(
            Instant.now()
        );

        // Missed occurrence with RUN_ONCE (default): one late run for however many occurrences were missed.
        due(nightlyId, Instant.now().minus(3, ChronoUnit.DAYS));
        assertThat(schedules.tick()).isEqualTo(1);
        assertThat(
            call(
                HttpMethod.GET,
                base(project) + "/schedules/" + nightlyId,
                null
            )
                .body()
                .path("missedCount")
                .asInt()
        ).isEqualTo(1);

        // Pause: a due paused schedule never starts; resume continues from the next future occurrence.
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/schedules/" + nightlyId + "/pause",
                null
            )
                .body()
                .path("enabled")
                .asBoolean()
        ).isFalse();
        due(nightlyId, Instant.now().minusSeconds(60));
        assertThat(schedules.tick()).isZero();
        JsonNode resumed = call(
            HttpMethod.POST,
            base(project) + "/schedules/" + nightlyId + "/resume",
            null
        ).body();
        assertThat(resumed.path("enabled").asBoolean()).isTrue();
        assertThat(Instant.parse(resumed.path("nextRunAt").asText())).isAfter(
            Instant.now()
        );

        // One-time: fires once, then has no next occurrence; it cannot be resumed after its time.
        Instant at = Instant.now().plus(1, ChronoUnit.DAYS);
        Resp once = call(
            HttpMethod.POST,
            base(project) + "/schedules",
            Map.of(
                "name",
                "once",
                "environmentId",
                env.toString(),
                "kind",
                "EXPLORATION",
                "runAt",
                at.toString(),
                "exploration",
                exploration
            )
        );
        assertThat(once.status()).as(once.raw()).isEqualTo(201);
        assertThat(absent(once.body().path("cronExpression"))).isTrue();
        String onceId = once.body().path("id").asText();
        jdbc.update(
            "UPDATE schedules SET run_at = ?, next_run_at = ? WHERE id = ?",
            Timestamp.from(Instant.now().minusSeconds(30)),
            Timestamp.from(Instant.now().minusSeconds(30)),
            onceId
        );
        assertThat(schedules.tick()).isEqualTo(1);
        assertThat(schedules.tick()).isZero();
        assertThat(
            absent(
                call(HttpMethod.GET, base(project) + "/schedules/" + onceId, null)
                    .body()
                    .path("nextRunAt")
            )
        ).isTrue();
        call(
            HttpMethod.POST,
            base(project) + "/schedules/" + onceId + "/pause",
            null
        );
        assertThat(
            call(
                HttpMethod.POST,
                base(project) + "/schedules/" + onceId + "/resume",
                null
            ).status()
        ).isEqualTo(409);
        assertThat(
            call(HttpMethod.GET, base(project) + "/schedules", null).raw()
        ).contains("\"kind\":\"EXPLORATION\"");
    }

    @Test
    void insightsLabelMeasuredAndEstimatedSections() {
        UUID project = createProject("ins");
        Resp r = call(
            HttpMethod.GET,
            base(project) + "/analytics/insights?days=7",
            null
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        JsonNode body = r.body();
        assertContract("analytics.schema.json", "Insights", body);
        assertThat(body.path("windowDays").asInt()).isEqualTo(7);
        for (String section : List.of(
            "runs",
            "flaky",
            "browsers",
            "slowest",
            "agents",
            "queues",
            "workers"
        ))
            assertThat(body.path(section).path("basis").asText())
                .as(section)
                .isEqualTo("MEASURED");
        assertThat(body.path("ai").path("costBasis").asText()).isEqualTo(
            "ESTIMATED"
        );
        assertThat(
            body.path("runs").path("runDurationMs").path("samples").asInt()
        ).isZero();
        assertThat(
            call(
                HttpMethod.GET,
                base(UUID.randomUUID()) + "/analytics/insights",
                null
            ).status()
        ).isIn(403, 404);
    }

    // --- helpers -------------------------------------------------------------------------------------------------

    private void append(
        UUID project,
        String type,
        Map<String, Object> metadata,
        UUID runId
    ) {
        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            EventDraft draft = EventDraft.of(
                type,
                project,
                EventStage.EXECUTION,
                EventSeverity.INFO,
                "IT event " + type
            ).withMetadata(metadata);
            events.append(runId == null ? draft : draft.withRun(runId));
        });
    }

    /** Null fields are omitted from responses (NON_NULL), so a missing node counts as null. */
    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private void due(String scheduleId, Instant at) {
        jdbc.update(
            "UPDATE schedules SET next_run_at = ? WHERE id = ?",
            Timestamp.from(at),
            scheduleId
        );
    }

    private long discoveryJobs(UUID project) {
        return count(
            "SELECT COUNT(*) FROM jobs WHERE project_id = ? AND job_type LIKE 'exploration.%'",
            project
        );
    }

    private String deliveryState(UUID project, String topic) {
        return jdbc.queryForObject(
            "SELECT state FROM notification_deliveries WHERE project_id = ? AND topic = ?",
            String.class,
            project.toString(),
            topic
        );
    }

    private static Map<String, Object> channel(
        String name,
        String url,
        List<String> topics
    ) {
        return Map.of("name", name, "url", url, "topics", topics);
    }

    private static String header(Received r, String name) {
        String v = headerOrNull(r, name);
        assertThat(v).as(name).isNotNull();
        return v;
    }

    private static String headerOrNull(Received r, String name) {
        for (Map.Entry<String, List<String>> e : r.headers().entrySet())
            if (e.getKey().equalsIgnoreCase(name)) return e.getValue().get(0);
        return null;
    }

    private static String sha256(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(
                value.getBytes(StandardCharsets.UTF_8)
            )
        );
    }

    private static String privateIpv4() throws Exception {
        for (NetworkInterface n : Collections.list(
            NetworkInterface.getNetworkInterfaces()
        )) {
            if (!n.isUp() || n.isLoopback() || n.isVirtual()) continue;
            for (InetAddress a : Collections.list(n.getInetAddresses())) {
                if (
                    a instanceof Inet4Address && a.isSiteLocalAddress()
                ) return a.getHostAddress();
            }
        }
        return null;
    }

    /** The response matches its shared contract (packages/contracts), not just the fields asserted here. */
    private static void assertContract(String file, String def, JsonNode body) {
        assertThat(ContractSchemas.validate(ContractSchemas.schema(file, def), body))
            .as(def + " " + body)
            .isEmpty();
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
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(admin);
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
        } catch (Exception e) {
            throw new IllegalStateException("Not JSON: " + body, e);
        }
    }
}
