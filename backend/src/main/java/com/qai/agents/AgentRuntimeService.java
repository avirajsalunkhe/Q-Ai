package com.qai.agents;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.ai.AiCatalogService;
import com.qai.ai.AiCatalogService.ProviderView;
import com.qai.ai.AiPolicyService;
import com.qai.ai.AiPolicyService.AgentOverride;
import com.qai.ai.AiPolicyService.PolicyView;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Backend side of the AI engine's orchestration: everything here is scoped to ONE job and callable only by the
 * worker that currently holds that job's lease (checked on every call), so an agent can never reach another
 * project's data. Provides the resolved AI configuration (credential ids, never secrets), the persisted task graph
 * (recovery after a worker restart), attempt records, reuse of unchanged outputs, bounded task context and evidence.
 */
@Service
public class AgentRuntimeService {

    public static final int MAX_TASKS_PER_JOB = 64;
    public static final int MAX_JSON_BYTES = 256 * 1024;
    private static final Pattern KEY = Pattern.compile(
        "^[a-z0-9][a-z0-9._-]{0,63}$"
    );
    private static final Pattern HASH = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> STATES = Set.of(
        "QUEUED",
        "RUNNING",
        "CANCELLED",
        "SUCCEEDED",
        "PARTIALLY_SUCCEEDED",
        "FAILED"
    );
    private static final Set<String> ATTEMPT_OUTCOMES = Set.of(
        "SUCCEEDED",
        "PARTIALLY_SUCCEEDED",
        "FAILED",
        "CANCELLED"
    );
    private static final Set<String> EVIDENCE_KINDS = Set.of(
        "DOM_SNAPSHOT",
        "ACCESSIBILITY_TREE",
        "NETWORK_LOG",
        "CONSOLE_LOG",
        "NOTE"
    );
    private static final TypeReference<Map<String, Object>> MAP =
        new TypeReference<>() {};
    private static final TypeReference<List<String>> STRINGS =
        new TypeReference<>() {};

    public record ModelConfig(
        String modelId,
        String tier,
        int maxOutputTokens,
        int contextWindowTokens
    ) {}

    public record ProviderConfig(
        String providerKey,
        String adapter,
        UUID credentialId,
        int maxConcurrency,
        int requestsPerMinute,
        int requestTimeoutMs,
        List<ModelConfig> models
    ) {}

    public record EngineConfig(
        UUID projectId,
        UUID jobId,
        List<ProviderConfig> providers,
        boolean fallbackEnabled,
        Long jobTokenBudget,
        Long jobCostBudgetMicros,
        int maxParallelAgents,
        Map<String, AgentOverride> agentOverrides
    ) {}

    public record TaskInput(
        String agentType,
        String kind,
        String state,
        List<String> dependsOn,
        String inputHash,
        Map<String, Object> input,
        Map<String, Object> output,
        Map<String, Object> error,
        int attempt,
        int maxAttempts,
        String provider,
        String model,
        long inputTokens,
        long outputTokens,
        long costMicros,
        Instant startedAt,
        Instant finishedAt
    ) {}

    public record TaskView(
        String taskKey,
        String agentType,
        String kind,
        String state,
        List<String> dependsOn,
        String inputHash,
        Map<String, Object> output,
        Map<String, Object> error,
        int attempt,
        int maxAttempts,
        String provider,
        String model,
        long inputTokens,
        long outputTokens,
        long costMicros,
        Instant startedAt,
        Instant finishedAt
    ) {}

    public record PageInput(String url, String title) {}

    public record NoteInput(String kind, String summary) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final JobService jobs;
    private final AiCatalogService catalog;
    private final AiPolicyService policies;
    private final ObjectMapper json;
    private final Clock clock;

    public AgentRuntimeService(
        NamedParameterJdbcTemplate jdbc,
        JobService jobs,
        AiCatalogService catalog,
        AiPolicyService policies,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.catalog = catalog;
        this.policies = policies;
        this.json = json;
        this.clock = clock;
    }

    /** The running job leased by this worker; 409 LEASE_NOT_HELD otherwise (also for unknown jobs). */
    public JobView requireLease(UUID jobId, String workerId) {
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        boolean held =
            job.state() == JobState.RUNNING &&
            workerId != null &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(clock.instant());
        if (!held) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        return job;
    }

    /**
     * Providers this job may use, in preference order: enabled, approved for data sharing, allowed by the project
     * policy (all usable ones when the policy lists none) and backed by an ACTIVE API key credential of the project.
     */
    @Transactional(readOnly = true)
    public EngineConfig config(JobView job) {
        PolicyView policy = policies.policyFor(job.projectId());
        List<ProviderView> usable = catalog.usableProviders();
        List<ProviderView> ordered = new ArrayList<>();
        if (policy.allowedProviders().isEmpty()) {
            ordered.addAll(usable);
        } else {
            for (String key : policy.allowedProviders()) {
                usable
                    .stream()
                    .filter(p -> p.providerKey().equals(key))
                    .findFirst()
                    .ifPresent(ordered::add);
            }
        }
        List<ProviderConfig> providers = new ArrayList<>();
        for (ProviderView p : ordered) {
            Optional<UUID> credential = credentialFor(
                job.projectId(),
                p.providerKey()
            );
            if (credential.isEmpty() || p.models().isEmpty()) {
                continue;
            }
            providers.add(
                new ProviderConfig(
                    p.providerKey(),
                    p.adapter().name(),
                    credential.get(),
                    p.maxConcurrency(),
                    p.requestsPerMinute(),
                    p.requestTimeoutMs(),
                    p
                        .models()
                        .stream()
                        .map(m ->
                            new ModelConfig(
                                m.modelId(),
                                m.tier().name(),
                                m.maxOutputTokens(),
                                m.contextWindowTokens()
                            )
                        )
                        .toList()
                )
            );
        }
        return new EngineConfig(
            job.projectId(),
            job.id(),
            providers,
            policy.fallbackEnabled(),
            policy.jobTokenBudget(),
            policy.jobCostBudgetMicros(),
            policy.maxParallelAgents(),
            policy.agentOverrides()
        );
    }

    // --- task graph --------------------------------------------------------------------------------------------

    @Transactional
    public TaskView upsertTask(JobView job, String taskKey, TaskInput in) {
        requireKey(taskKey, "task key");
        if (!AiPolicyService.AGENT_TYPES.contains(in.agentType())) {
            throw invalid("Unknown agent type");
        }
        requireKey(in.kind(), "kind");
        if (!STATES.contains(in.state())) {
            throw invalid("Unknown task state");
        }
        List<String> deps = in.dependsOn() == null ? List.of() : in.dependsOn();
        if (deps.size() > MAX_TASKS_PER_JOB) {
            throw invalid("Too many dependencies");
        }
        deps.forEach(d -> requireKey(d, "dependency"));
        if (in.inputHash() != null && !HASH.matcher(in.inputHash()).matches()) {
            throw invalid("inputHash must be a SHA-256 hex digest");
        }
        if (in.attempt() < 0 || in.maxAttempts() < 1 || in.maxAttempts() > 20) {
            throw invalid("Invalid attempt counters");
        }
        if (
            in.inputTokens() < 0 || in.outputTokens() < 0 || in.costMicros() < 0
        ) {
            throw invalid("Usage must not be negative");
        }
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("j", job.id().toString())
            .addValue("p", job.projectId().toString())
            .addValue("k", taskKey);
        Integer existing = jdbc.queryForObject(
            "SELECT COUNT(*) FROM agent_tasks WHERE job_id = :j AND task_key = :k",
            p,
            Integer.class
        );
        if (existing == null || existing == 0) {
            Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_tasks WHERE job_id = :j",
                p,
                Integer.class
            );
            if (count != null && count >= MAX_TASKS_PER_JOB) {
                throw invalid(
                    "A job may have at most " +
                        MAX_TASKS_PER_JOB +
                        " agent tasks"
                );
            }
        }
        Timestamp now = Timestamp.from(clock.instant());
        p.addValue("id", Ids.newId().toString())
            .addValue("agent", in.agentType())
            .addValue("kind", in.kind())
            .addValue("deps", write(deps))
            .addValue("hash", in.inputHash())
            .addValue("state", in.state())
            .addValue("input", in.input() == null ? null : write(in.input()))
            .addValue("output", in.output() == null ? null : write(in.output()))
            .addValue("error", in.error() == null ? null : write(in.error()))
            .addValue("attempt", in.attempt())
            .addValue("max", in.maxAttempts())
            .addValue("provider", in.provider())
            .addValue("model", in.model())
            .addValue("in", in.inputTokens())
            .addValue("out", in.outputTokens())
            .addValue("cost", in.costMicros())
            .addValue("started", ts(in.startedAt()))
            .addValue("finished", ts(in.finishedAt()))
            .addValue("corr", job.correlationId())
            .addValue("now", now);
        jdbc.update(
            "INSERT INTO agent_tasks (id, project_id, job_id, task_key, agent_type, kind, depends_on, input_hash, state, " +
                "input, output, error, attempt, max_attempts, provider, model, input_tokens, output_tokens, cost_micros, " +
                "started_at, finished_at, correlation_id, created_at, updated_at) VALUES (:id, :p, :j, :k, :agent, :kind, " +
                "CAST(:deps AS JSON), :hash, :state, CAST(:input AS JSON), CAST(:output AS JSON), CAST(:error AS JSON), " +
                ":attempt, :max, :provider, :model, :in, :out, :cost, :started, :finished, :corr, :now, :now) " +
                "ON DUPLICATE KEY UPDATE agent_type = VALUES(agent_type), kind = VALUES(kind), depends_on = VALUES(depends_on), " +
                "input_hash = VALUES(input_hash), state = VALUES(state), input = COALESCE(VALUES(input), input), " +
                "output = VALUES(output), error = VALUES(error), attempt = VALUES(attempt), max_attempts = VALUES(max_attempts), " +
                "provider = VALUES(provider), model = VALUES(model), input_tokens = VALUES(input_tokens), " +
                "output_tokens = VALUES(output_tokens), cost_micros = VALUES(cost_micros), " +
                "started_at = COALESCE(VALUES(started_at), started_at), finished_at = VALUES(finished_at), " +
                "updated_at = VALUES(updated_at), version = version + 1",
            p
        );
        return tasks(job)
            .stream()
            .filter(t -> t.taskKey().equals(taskKey))
            .findFirst()
            .orElseThrow();
    }

    @Transactional(readOnly = true)
    public List<TaskView> tasks(JobView job) {
        return jdbc.query(
            "SELECT * FROM agent_tasks WHERE project_id = :p AND job_id = :j AND task_key IS NOT NULL " +
                "ORDER BY created_at, task_key LIMIT " +
                MAX_TASKS_PER_JOB,
            new MapSqlParameterSource()
                .addValue("p", job.projectId().toString())
                .addValue("j", job.id().toString()),
            (rs, i) -> taskRow(rs)
        );
    }

    /** Opens (or re-opens after a restart) the attempt record of a task; returns its id. */
    @Transactional
    public UUID startAttempt(
        JobView job,
        String taskKey,
        int attemptNumber,
        String provider,
        String model
    ) {
        requireKey(taskKey, "task key");
        if (attemptNumber < 1 || attemptNumber > 20) {
            throw invalid("Invalid attempt number");
        }
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", job.projectId().toString())
            .addValue("j", job.id().toString())
            .addValue("k", taskKey);
        List<String> task = jdbc.queryForList(
            "SELECT id FROM agent_tasks WHERE project_id = :p AND job_id = :j AND task_key = :k",
            p,
            String.class
        );
        if (task.isEmpty()) {
            throw QaiException.notFound("Agent task", taskKey);
        }
        p.addValue("task", task.get(0))
            .addValue("n", attemptNumber)
            .addValue("provider", provider)
            .addValue("model", model)
            .addValue("now", Timestamp.from(clock.instant()));
        List<String> existing = jdbc.queryForList(
            "SELECT id FROM agent_attempts WHERE agent_task_id = :task AND attempt_number = :n",
            p,
            String.class
        );
        if (!existing.isEmpty()) {
            jdbc.update(
                "UPDATE agent_attempts SET outcome = 'RUNNING', provider = :provider, model = :model, error = NULL, " +
                    "started_at = :now, finished_at = NULL WHERE id = :id",
                p.addValue("id", existing.get(0))
            );
            return UUID.fromString(existing.get(0));
        }
        UUID id = Ids.newId();
        jdbc.update(
            "INSERT INTO agent_attempts (id, project_id, agent_task_id, attempt_number, provider, model, outcome, started_at) " +
                "VALUES (:id, :p, :task, :n, :provider, :model, 'RUNNING', :now)",
            p.addValue("id", id.toString())
        );
        return id;
    }

    @Transactional
    public void finishAttempt(
        JobView job,
        UUID attemptId,
        String outcome,
        Map<String, Object> error
    ) {
        if (!ATTEMPT_OUTCOMES.contains(outcome)) {
            throw invalid("Unknown attempt outcome");
        }
        int n = jdbc.update(
            "UPDATE agent_attempts a JOIN agent_tasks t ON t.id = a.agent_task_id " +
                "SET a.outcome = :outcome, a.error = CAST(:error AS JSON), a.finished_at = :now " +
                "WHERE a.id = :id AND a.project_id = :p AND t.job_id = :j",
            new MapSqlParameterSource()
                .addValue("id", attemptId.toString())
                .addValue("p", job.projectId().toString())
                .addValue("j", job.id().toString())
                .addValue("outcome", outcome)
                .addValue("error", error == null ? null : write(error))
                .addValue("now", Timestamp.from(clock.instant()))
        );
        if (n == 0) {
            throw QaiException.notFound("Agent attempt", attemptId);
        }
    }

    /** The newest successful output of the same agent for the same input hash in this project (unchanged input). */
    @Transactional(readOnly = true)
    public Optional<Map<String, Object>> reusableOutput(
        JobView job,
        String agentType,
        String inputHash
    ) {
        if (inputHash == null || !HASH.matcher(inputHash).matches()) {
            throw invalid("inputHash must be a SHA-256 hex digest");
        }
        return jdbc
            .query(
                "SELECT CAST(output AS CHAR) o FROM agent_tasks WHERE project_id = :p AND agent_type = :a " +
                    "AND input_hash = :h AND state = 'SUCCEEDED' AND output IS NOT NULL ORDER BY updated_at DESC LIMIT 1",
                new MapSqlParameterSource()
                    .addValue("p", job.projectId().toString())
                    .addValue("a", agentType)
                    .addValue("h", inputHash),
                (rs, i) -> read(rs.getString("o"), MAP)
            )
            .stream()
            .findFirst();
    }

    // --- context and evidence ------------------------------------------------------------------------------------

    /**
     * Bounded, project-scoped context for agents: the exploration request of this job, known modules and pages,
     * existing test cases, this job's evidence and recent change sets. Text is truncated; no secrets are stored in
     * these tables.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> context(JobView job) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", job.projectId().toString())
            .addValue("j", job.id().toString());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(
            "exploration",
            jdbc
                .queryForList(
                    "SELECT environment_id environmentId, start_url startUrl, CAST(scope AS CHAR) scope " +
                        "FROM exploration_jobs WHERE project_id = :p AND id = :j",
                    p
                )
                .stream()
                .findFirst()
                .orElse(null)
        );
        out.put(
            "modules",
            jdbc.queryForList(
                "SELECT module_key moduleKey, name, LEFT(description, 500) description FROM application_modules " +
                    "WHERE project_id = :p ORDER BY name LIMIT 200",
                p
            )
        );
        out.put(
            "pages",
            jdbc.queryForList(
                "SELECT url, title FROM application_pages WHERE project_id = :p ORDER BY last_seen_at DESC LIMIT 200",
                p
            )
        );
        out.put(
            "testCases",
            jdbc.queryForList(
                "SELECT case_key caseKey, title, priority, status FROM test_cases WHERE project_id = :p " +
                    "ORDER BY updated_at DESC LIMIT 300",
                p
            )
        );
        out.put(
            "evidence",
            jdbc.queryForList(
                "SELECT kind, LEFT(summary, 4000) summary FROM exploration_evidence WHERE project_id = :p " +
                    "AND exploration_job_id = :j ORDER BY captured_at LIMIT 200",
                p
            )
        );
        out.put(
            "changeSets",
            jdbc.queryForList(
                "SELECT kind, status, title FROM change_sets WHERE project_id = :p ORDER BY created_at DESC LIMIT 20",
                p
            )
        );
        return out;
    }

    /** Stores crawl evidence of this job's exploration (page inventory upsert plus bounded evidence notes). */
    @Transactional
    public int recordEvidence(
        JobView job,
        List<PageInput> pages,
        List<NoteInput> notes
    ) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", job.projectId().toString())
            .addValue("j", job.id().toString());
        List<String> env = jdbc.queryForList(
            "SELECT environment_id FROM exploration_jobs WHERE project_id = :p AND id = :j",
            p,
            String.class
        );
        if (env.isEmpty()) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Evidence can only be recorded for exploration jobs"
            );
        }
        Timestamp now = Timestamp.from(clock.instant());
        int written = 0;
        for (PageInput page : pages == null ? List.<PageInput>of() : pages) {
            if (page.url() == null || page.url().length() > 2048) {
                continue;
            }
            jdbc.update(
                "INSERT INTO application_pages (id, project_id, environment_id, url, url_sha256, route_key, route_sha256, title, first_seen_at, " +
                    "last_seen_at, created_at, updated_at) VALUES (:id, :p, :env, :url, :sha, LEFT(:url, 1000), :sha, :title, :now, :now, :now, :now) " +
                    "ON DUPLICATE KEY UPDATE title = VALUES(title), last_seen_at = VALUES(last_seen_at), updated_at = VALUES(updated_at)",
                new MapSqlParameterSource()
                    .addValue("id", Ids.newId().toString())
                    .addValue("p", job.projectId().toString())
                    .addValue("env", env.get(0))
                    .addValue("url", page.url())
                    .addValue("sha", sha256(page.url()))
                    .addValue("title", truncate(page.title(), 500))
                    .addValue("now", now)
            );
            written++;
        }
        for (NoteInput note : notes == null ? List.<NoteInput>of() : notes) {
            if (!EVIDENCE_KINDS.contains(note.kind())) {
                throw invalid("Unknown evidence kind");
            }
            jdbc.update(
                "INSERT INTO exploration_evidence (id, project_id, exploration_job_id, kind, summary, captured_at, correlation_id) " +
                    "VALUES (:id, :p, :j, :kind, :summary, :now, :corr)",
                new MapSqlParameterSource()
                    .addValue("id", Ids.newId().toString())
                    .addValue("p", job.projectId().toString())
                    .addValue("j", job.id().toString())
                    .addValue("kind", note.kind())
                    .addValue("summary", truncate(note.summary(), 8000))
                    .addValue("now", now)
                    .addValue("corr", job.correlationId())
            );
            written++;
        }
        return written;
    }

    // --- internals ---------------------------------------------------------------------------------------------

    private Optional<UUID> credentialFor(UUID projectId, String provider) {
        return jdbc
            .queryForList(
                "SELECT id FROM credentials WHERE project_id = :p AND kind = 'API_KEY' AND status = 'ACTIVE' " +
                    "AND provider = :provider ORDER BY environment_id IS NULL DESC, updated_at DESC LIMIT 1",
                new MapSqlParameterSource()
                    .addValue("p", projectId.toString())
                    .addValue("provider", provider),
                String.class
            )
            .stream()
            .findFirst()
            .map(UUID::fromString);
    }

    private TaskView taskRow(ResultSet rs) throws SQLException {
        String deps = rs.getString("depends_on");
        String output = rs.getString("output");
        String error = rs.getString("error");
        Timestamp started = rs.getTimestamp("started_at");
        Timestamp finished = rs.getTimestamp("finished_at");
        return new TaskView(
            rs.getString("task_key"),
            rs.getString("agent_type"),
            rs.getString("kind"),
            rs.getString("state"),
            deps == null ? List.of() : read(deps, STRINGS),
            rs.getString("input_hash"),
            output == null ? null : read(output, MAP),
            error == null ? null : read(error, MAP),
            rs.getInt("attempt"),
            rs.getInt("max_attempts"),
            rs.getString("provider"),
            rs.getString("model"),
            rs.getLong("input_tokens"),
            rs.getLong("output_tokens"),
            rs.getLong("cost_micros"),
            started == null ? null : started.toInstant(),
            finished == null ? null : finished.toInstant()
        );
    }

    private String write(Object value) {
        String s;
        try {
            s = json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw invalid("Value is not serializable");
        }
        if (s.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES) {
            throw new QaiException(
                ErrorCode.PAYLOAD_TOO_LARGE,
                "Agent task documents are limited to " +
                    MAX_JSON_BYTES +
                    " bytes"
            );
        }
        return s;
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored agent task JSON is unreadable",
                e
            );
        }
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(
                    s.getBytes(StandardCharsets.UTF_8)
                )
            );
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void requireKey(String value, String what) {
        if (value == null || !KEY.matcher(value).matches()) {
            throw invalid("Invalid " + what);
        }
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
