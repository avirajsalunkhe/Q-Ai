package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.contracts.ContractSchemas;
import com.qai.events.StreamNames;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.api.JobOutcome;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol.CompleteRequest;
import com.qai.orchestration.api.WorkerProtocol.HeartbeatRequest;
import com.qai.orchestration.api.WorkerProtocol.LeaseRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end job lifecycle against real MySQL (qai_it, rebuilt from the Flyway migrations) and real Redis (logical
 * database 15). Scheduled maintenance is disabled so recovery steps are triggered explicitly; the outbox relay runs
 * for real.
 */
@RequiresInfrastructure
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
class JobLifecycleIT {

    private static final String TOKEN = randomToken();
    private static final Actor TEST_ACTOR = Actor.system("integration-test");

    private static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", ItEnv::dbUrl);
        registry.add("spring.datasource.username", () ->
            ItEnv.get("QAI_DB_USERNAME", "qai")
        );
        registry.add("spring.datasource.password", () ->
            ItEnv.get("QAI_DB_PASSWORD", "")
        );
        registry.add("spring.flyway.clean-disabled", () -> "false");
        registry.add("spring.data.redis.host", ItEnv::redisHost);
        registry.add("spring.data.redis.port", ItEnv::redisPort);
        registry.add("spring.data.redis.password", () ->
            ItEnv.get("QAI_REDIS_PASSWORD", "")
        );
        registry.add(
            "spring.data.redis.database",
            () -> ItEnv.REDIS_TEST_DATABASE
        );
        registry.add("qai.security.internal.token", () -> TOKEN);
        registry.add("qai.jobs.maintenance-enabled", () -> "false");
        registry.add("qai.outbox.relay-interval", () -> "100ms");
        // Under target/ so `mvnw clean` removes it; no leftovers in the system temp folder.
        Path storage = Files.createDirectories(
            Path.of("target", "it-storage")
        ).toAbsolutePath();
        registry.add("qai.storage.root", storage::toString);
    }

    @TestConfiguration
    static class CleanDatabase {

        /** Rebuilds the schema from the migrations, refusing to clean anything that is not an *_it database. */
        @Bean
        FlywayMigrationStrategy cleanThenMigrate() {
            return (Flyway flyway) -> {
                String url = ItEnv.dbUrl();
                if (!url.contains("/qai_it?")) {
                    throw new IllegalStateException(
                        "Refusing to clean a non-test database"
                    );
                }
                flyway.clean();
                flyway.migrate();
            };
        }
    }

    @Autowired
    JobService jobs;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void cleanRedisTestDatabase() {
        // Connected to the dedicated test database (15) only.
        redis.execute(
            (org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
                connection.serverCommands().flushDb();
                return null;
            }
        );
    }

    private static SubmitJobRequest echo(
        String queue,
        int maxAttempts,
        String key
    ) {
        return new SubmitJobRequest(
            null,
            "system.echo",
            queue,
            Map.of("n", 1),
            null,
            maxAttempts,
            key
        );
    }

    private static <T> T eventually(
        Supplier<T> supplier,
        java.util.function.Predicate<T> done,
        String what
    ) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        T value = supplier.get();
        while (!done.test(value)) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError(
                    "Timed out waiting for " + what + "; last value: " + value
                );
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
            value = supplier.get();
        }
        return value;
    }

    private List<JsonNode> streamMessages(String stream) {
        List<MapRecord<String, Object, Object>> records = redis
            .opsForStream()
            .range(stream, Range.unbounded());
        List<JsonNode> messages = new ArrayList<>();
        if (records != null) {
            for (MapRecord<String, Object, Object> record : records) {
                try {
                    messages.add(
                        objectMapper.readTree(
                            (String) record
                                .getValue()
                                .get(StreamNames.MESSAGE_FIELD)
                        )
                    );
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new AssertionError("Stream message is not JSON", e);
                }
            }
        }
        return messages;
    }

    private HttpHeaders internalHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Qai-Internal-Token", TOKEN);
        return headers;
    }

    @Test
    void migrationsAppliedAndReadinessIsUp() {
        Integer applied = jdbc.queryForObject(
            "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1 AND version IS NOT NULL",
            Integer.class
        );
        assertThat(applied).isEqualTo(6);
        ResponseEntity<String> readiness = http.getForEntity(
            "/actuator/health/readiness",
            String.class
        );
        assertThat(readiness.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(readiness.getBody()).contains("\"UP\"");
    }

    @Test
    void submitDispatchesAContractValidEnvelopeThroughTheOutbox() {
        JobView job = jobs.submit(echo("ai", 3, null), null, TEST_ACTOR).job();
        assertThat(job.state()).isEqualTo(JobState.QUEUED);

        // Streams are shared with other tests (the relay may publish their rows late), so select by job id.
        String jobId = job.id().toString();
        List<JsonNode> envelopes = eventually(
            () -> ofJob(streamMessages("qai:jobs:ai"), jobId),
            m -> !m.isEmpty(),
            "dispatch message on qai:jobs:ai"
        );
        assertThat(envelopes).hasSize(1);
        assertThat(
            ContractSchemas.schema("job-envelope.schema.json").validate(
                envelopes.getFirst()
            )
        ).isEmpty();

        List<JsonNode> events = eventually(
            () -> ofJob(streamMessages(StreamNames.EVENT_STREAM), jobId),
            m -> !m.isEmpty(),
            "job.created event"
        );
        assertThat(events.getFirst().get("eventType").asText()).isEqualTo(
            "job.created"
        );
        assertThat(
            ContractSchemas.schema("application-event.schema.json").validate(
                events.getFirst()
            )
        ).isEmpty();
    }

    private static List<JsonNode> ofJob(List<JsonNode> messages, String jobId) {
        return messages
            .stream()
            .filter(
                m ->
                    m.hasNonNull("jobId") &&
                    jobId.equals(m.get("jobId").asText())
            )
            .toList();
    }

    @Test
    void fullLeaseHeartbeatCompleteCycleIsRecorded() {
        UUID id = jobs
            .submit(echo("automation", 3, null), null, TEST_ACTOR)
            .job()
            .id();
        JobView leased = jobs.lease(id, new LeaseRequest("it-worker-1", 30));
        assertThat(leased.state()).isEqualTo(JobState.RUNNING);
        assertThat(leased.attempt()).isEqualTo(1);

        assertThatThrownBy(() ->
            jobs.lease(id, new LeaseRequest("it-worker-2", 30))
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.JOB_NOT_LEASABLE);
        assertThatThrownBy(() ->
            jobs.heartbeat(id, new HeartbeatRequest("it-worker-2", 30, null))
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.LEASE_NOT_HELD);

        var beat = jobs.heartbeat(
            id,
            new HeartbeatRequest("it-worker-1", 30, Map.of("step", 1))
        );
        assertThat(beat.cancelRequested()).isFalse();

        JobView done = jobs.complete(
            id,
            new CompleteRequest(
                "it-worker-1",
                JobOutcome.SUCCEEDED,
                Map.of("ok", true),
                null,
                null
            )
        );
        assertThat(done.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(done.result()).containsEntry("ok", true);
        assertThat(done.progress()).containsEntry("step", 1);
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("job.schema.json"),
                done
            )
        ).isEmpty();

        assertThat(
            jdbc.queryForObject(
                "SELECT outcome FROM job_attempts WHERE job_id = ? AND attempt_number = 1",
                String.class,
                id.toString()
            )
        ).isEqualTo("SUCCEEDED");
        assertThat(
            jdbc.queryForList(
                "SELECT event_type FROM application_events WHERE job_id = ? ORDER BY occurred_at",
                String.class,
                id.toString()
            )
        ).containsExactly(
            "job.created",
            "job.state_changed",
            "job.state_changed"
        );
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE resource_id = ? AND action = 'job.submit'",
                Integer.class,
                id.toString()
            )
        ).isEqualTo(1);
    }

    @Test
    void retryableFailuresRetryThenDeadLetter() {
        UUID id = jobs
            .submit(echo("ai", 2, null), null, TEST_ACTOR)
            .job()
            .id();
        ErrorInfo transientError = ErrorInfo.of(
            "UPSTREAM_TIMEOUT",
            "slow upstream",
            true
        );

        jobs.lease(id, new LeaseRequest("it-worker-1", 30));
        JobView retried = jobs.complete(
            id,
            new CompleteRequest(
                "it-worker-1",
                JobOutcome.FAILED,
                null,
                null,
                transientError
            )
        );
        assertThat(retried.state()).isEqualTo(JobState.QUEUED);
        assertThat(retried.nextAttemptAt()).isAfter(Instant.now());

        // Not due yet: a duplicate/early dispatch cannot lease it.
        assertThatThrownBy(() ->
            jobs.lease(id, new LeaseRequest("it-worker-1", 30))
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.JOB_NOT_LEASABLE);
        jdbc.update(
            "UPDATE jobs SET next_attempt_at = UTC_TIMESTAMP(6) WHERE id = ?",
            id.toString()
        );

        jobs.lease(id, new LeaseRequest("it-worker-1", 30));
        JobView failed = jobs.complete(
            id,
            new CompleteRequest(
                "it-worker-1",
                JobOutcome.FAILED,
                null,
                null,
                transientError
            )
        );
        assertThat(failed.state()).isEqualTo(JobState.FAILED);
        assertThat(failed.attempt()).isEqualTo(2);
        assertThat(failed.deadLetteredAt()).isNotNull();

        List<JsonNode> deadLetters = eventually(
            () -> streamMessages(StreamNames.DEAD_LETTER_STREAM),
            m -> !m.isEmpty(),
            "dead-letter message"
        );
        assertThat(deadLetters.getFirst().get("jobId").asText()).isEqualTo(
            id.toString()
        );
        assertThat(deadLetters.getFirst().get("errorCode").asText()).isEqualTo(
            "UPSTREAM_TIMEOUT"
        );
    }

    @Test
    void expiredLeasesAreReapedAndRedispatched() {
        UUID id = jobs
            .submit(echo("automation", 3, null), null, TEST_ACTOR)
            .job()
            .id();
        jobs.lease(id, new LeaseRequest("it-crashed-worker", 30));
        jdbc.update(
            "UPDATE jobs SET lease_expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = ?",
            id.toString()
        );

        assertThat(jobs.reapExpiredLeases(100)).isEqualTo(1);
        JobView requeued = jobs.get(id);
        assertThat(requeued.state()).isEqualTo(JobState.QUEUED);
        assertThat(requeued.leaseOwner()).isNull();
        assertThat(requeued.error().code()).isEqualTo("LEASE_EXPIRED");
        assertThat(
            jdbc.queryForObject(
                "SELECT outcome FROM job_attempts WHERE job_id = ? AND attempt_number = 1",
                String.class,
                id.toString()
            )
        ).isEqualTo("LEASE_EXPIRED");

        // The old owner can no longer complete it.
        assertThatThrownBy(() ->
            jobs.complete(
                id,
                new CompleteRequest(
                    "it-crashed-worker",
                    JobOutcome.SUCCEEDED,
                    null,
                    null,
                    null
                )
            )
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.LEASE_NOT_HELD);

        jdbc.update(
            "UPDATE jobs SET next_attempt_at = UTC_TIMESTAMP(6) WHERE id = ?",
            id.toString()
        );
        assertThat(jobs.dispatchDueJobs(100)).isEqualTo(1);
        assertThat(
            jobs.lease(id, new LeaseRequest("it-worker-2", 30)).attempt()
        ).isEqualTo(2);
    }

    @Test
    void cancellationOfARunningJobIsCooperative() {
        UUID id = jobs
            .submit(echo("ai", 3, null), null, TEST_ACTOR)
            .job()
            .id();
        jobs.lease(id, new LeaseRequest("it-worker-1", 30));

        assertThat(jobs.cancel(id, TEST_ACTOR).state()).isEqualTo(
            JobState.CANCELLING
        );
        assertThat(jobs.cancel(id, TEST_ACTOR).state())
            .as("idempotent")
            .isEqualTo(JobState.CANCELLING);
        assertThat(
            jobs
                .heartbeat(id, new HeartbeatRequest("it-worker-1", 30, null))
                .cancelRequested()
        ).isTrue();

        JobView cancelled = jobs.complete(
            id,
            new CompleteRequest(
                "it-worker-1",
                JobOutcome.CANCELLED,
                null,
                null,
                null
            )
        );
        assertThat(cancelled.state()).isEqualTo(JobState.CANCELLED);
        assertThatThrownBy(() -> jobs.resume(id, TEST_ACTOR))
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.INVALID_STATE_TRANSITION);
    }

    @Test
    void pauseAndResumeKeepTheCheckpoint() {
        UUID id = jobs
            .submit(echo("ai", 3, null), null, TEST_ACTOR)
            .job()
            .id();
        jobs.lease(id, new LeaseRequest("it-worker-1", 30));
        jobs.pause(id, TEST_ACTOR);
        assertThat(
            jobs
                .heartbeat(id, new HeartbeatRequest("it-worker-1", 30, null))
                .pauseRequested()
        ).isTrue();
        JobView paused = jobs.complete(
            id,
            new CompleteRequest(
                "it-worker-1",
                JobOutcome.PAUSED,
                null,
                Map.of("page", 4),
                null
            )
        );
        assertThat(paused.state()).isEqualTo(JobState.PAUSED);

        JobView resumed = jobs.resume(id, TEST_ACTOR);
        assertThat(resumed.state()).isEqualTo(JobState.QUEUED);
        assertThat(
            jobs.lease(id, new LeaseRequest("it-worker-2", 30)).checkpoint()
        ).containsEntry("page", 4);
    }

    @Test
    void concurrentSubmissionsWithOneIdempotencyKeyCreateOneJob() throws Exception {
        String key = "it-" + UUID.randomUUID();
        List<Callable<UUID>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() ->
                jobs
                    .submit(echo("ai", 3, key), null, TEST_ACTOR)
                    .job()
                    .id()
            );
        }
        Set<UUID> ids = new java.util.HashSet<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (Future<UUID> f : pool.invokeAll(calls)) {
                ids.add(f.get());
            }
        }
        assertThat(ids).hasSize(1);
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM jobs WHERE idempotency_key = ?",
                Integer.class,
                key
            )
        ).isEqualTo(1);
    }

    @Test
    void internalHttpApiEnforcesTokenAndIdempotencyStatusCodes() {
        String body =
            "{\"type\":\"system.echo\",\"queue\":\"ai\",\"payload\":{}}";
        HttpHeaders noToken = new HttpHeaders();
        noToken.setContentType(MediaType.APPLICATION_JSON);
        assertThat(
            http
                .exchange(
                    "/internal/v1/jobs",
                    HttpMethod.POST,
                    new HttpEntity<>(body, noToken),
                    String.class
                )
                .getStatusCode()
        ).isEqualTo(HttpStatus.UNAUTHORIZED);

        HttpHeaders headers = internalHeaders();
        headers.set("Idempotency-Key", "it-http-" + UUID.randomUUID());
        ResponseEntity<JobView> first = http.exchange(
            "/internal/v1/jobs",
            HttpMethod.POST,
            new HttpEntity<>(body, headers),
            JobView.class
        );
        ResponseEntity<JobView> second = http.exchange(
            "/internal/v1/jobs",
            HttpMethod.POST,
            new HttpEntity<>(body, headers),
            JobView.class
        );
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().id()).isEqualTo(first.getBody().id());

        ResponseEntity<String> unknownQueue = http.exchange(
            "/internal/v1/jobs",
            HttpMethod.POST,
            new HttpEntity<>(
                "{\"type\":\"system.echo\",\"queue\":\"nope\"}",
                internalHeaders()
            ),
            String.class
        );
        assertThat(unknownQueue.getStatusCode()).isEqualTo(
            HttpStatus.BAD_REQUEST
        );
    }
}
